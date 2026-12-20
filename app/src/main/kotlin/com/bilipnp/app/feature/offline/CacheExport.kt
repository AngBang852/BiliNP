package com.bilipnp.app.feature.offline

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/**
 * 缓存视频导出（杂项 → 缓存视频导出）。
 *
 * ## 缓存目录结构（9.24 真机实证）
 * ```
 * /sdcard/Android/data/tv.danmaku.bili/download/<avid>/c_<cid>/
 *   entry.json          标题/avid/cid/清晰度…
 *   cover.jpg
 *   danmaku.xml / danmaku.pb
 *   subtitles/（每个字幕一个 .subtitle 文件）
 *   <quality>/video.m4s  audio.m4s  index.json
 * ```
 * `video.m4s` / `audio.m4s` 是 **faststart 的 fMP4**（文件头就是 `ftyp` + `moov`），
 * 所以 `MediaExtractor` 能直接读、`MediaMuxer` 能重封装成普通 mp4。
 *
 * ## 两种导出
 * - **raw**：把 `c_<cid>` 整个目录（视频/音频分片、字幕、弹幕、封面）按原目录结构拷到
 *   `Download/BiliNP/<标题>/`；
 * - **mp4**：`MediaExtractor`(video) + `MediaExtractor`(audio) → `MediaMuxer` 合成单文件；
 *   任何一步失败自动回落 raw，并在结果里说明。
 *
 * 写入一律走 MediaStore（API 29+），不需要存储权限；API < 29 直接写公共目录。
 */
internal object CacheExport {

    internal data class Item(
        val dir: File,
        val title: String,
        val avid: String,
        val cid: String,
        val qualityDir: File?,
        val sizeBytes: Long,
        val part: String = "",
    ) {
        /** 稳定 id：相对 download 根的目录路径（avidDir/c_xxx），与标题/排序/大小无关。 */
        val id: String get() = (dir.parentFile?.name ?: avid) + "/" + dir.name

        /** 列表与导出文件名：多 P 时拼上分 P 名，避免不同分 P 撞名。 */
        val displayName: String
            get() = if (part.isNotBlank() && part != title) "$title - $part" else title
    }

    internal enum class Mode(val value: String, val label: String) {
        RAW("raw", "原样导出（分片+字幕+弹幕）"),
        MP4("mp4", "合成单文件 MP4"),
        ;

        companion object {
            fun of(value: String?): Mode = entries.firstOrNull { it.value == value } ?: RAW
        }
    }

    private const val DOWNLOAD_ROOT = "/storage/emulated/0/Android/data/tv.danmaku.bili/download"

    fun root(ctx: Context): File =
        File(ctx.getExternalFilesDir(null)?.parentFile, "download")
            .takeIf { it.isDirectory }
            ?: File(DOWNLOAD_ROOT)

    /** 扫描所有已完成的缓存项。 */
    fun scan(ctx: Context): List<Item> {
        val root = root(ctx)
        if (!root.isDirectory) return emptyList()
        val out = ArrayList<Item>()
        for (avidDir in root.listFiles().orEmpty()) {
            if (!avidDir.isDirectory) continue
            for (cidDir in avidDir.listFiles().orEmpty()) {
                if (!cidDir.isDirectory) continue
                val entry = File(cidDir, "entry.json")
                if (!entry.isFile) continue
                val json = runCatching { JSONObject(entry.readText()) }.getOrNull() ?: continue
                // 只列已下载完成的，避免导出半截文件。
                if (json.optBoolean("is_completed", false).not()) continue
                val page = json.optJSONObject("page_data")
                val title = json.optString("title").trim().ifBlank { cidDir.name }
                val part = page?.optString("part")?.trim().orEmpty()
                val avid = json.optString("avid").trim().ifBlank { avidDir.name }
                val cid = page?.optString("cid").orEmpty().trim()
                    .ifBlank { cidDir.name.removePrefix("c_") }
                // 优先按 entry.json 指定的清晰度选目录；缺失时取体积最大的一个。
                val preferred = json.optInt("prefered_quality", 0)
                    .let { if (it > 0) it else json.optInt("quality", 0) }
                val dirs = cidDir.listFiles().orEmpty().filter {
                    it.isDirectory && File(it, "video.m4s").isFile
                }
                val qualityDir = dirs.firstOrNull { preferred > 0 && it.name == preferred.toString() }
                    ?: dirs.maxByOrNull { File(it, "video.m4s").length() }
                val size = qualityDir?.let { q ->
                    File(q, "video.m4s").length() +
                        File(q, "audio.m4s").let { if (it.isFile) it.length() else 0L }
                } ?: 0L
                out += Item(
                    dir = cidDir,
                    title = title,
                    avid = avid,
                    cid = cid.ifBlank { cidDir.name },
                    qualityDir = qualityDir,
                    sizeBytes = size,
                    part = part,
                )
            }
        }
        return out.sortedByDescending { it.dir.lastModified() }
    }

    /** 导出入口：返回一段可直接展示的结果说明。 */
    fun export(ctx: Context, item: Item, mode: Mode): String {
        return if (mode == Mode.MP4) {
            runCatching { exportMp4(ctx, item) }.getOrElse { e ->
                Logger.w("offline", "mp4 export failed: ${e.javaClass.simpleName}: ${e.message}")
                val raw = runCatching { exportRaw(ctx, item) }.getOrElse { rawErr ->
                    return "导出失败：${rawErr.message ?: rawErr.javaClass.simpleName}"
                }
                "$raw（MP4 合成失败，已回落原样导出）"
            }
        } else {
            runCatching { exportRaw(ctx, item) }.getOrElse {
                "导出失败：${it.message ?: it.javaClass.simpleName}"
            }
        }
    }

    // ---------------------------------------------------------------- raw

    /**
     * 缓存目录内文件的相对路径 → MediaStore 的 `RELATIVE_PATH` 目录（**不含文件名**）。
     * 例：`80/video.m4s` → `<base>/80`，`entry.json` → `<base>`。
     */
    internal fun rawRelDir(base: String, relPath: String): String {
        val rel = relPath.replace('\\', '/')
        val parent = rel.substringBeforeLast('/', "")
        return if (parent.isEmpty()) base else "$base/$parent"
    }

    private fun exportRaw(ctx: Context, item: Item): String {
        var count = 0
        var bytes = 0L
        val base = "BiliNP/" + sanitize(item.displayName).ifBlank { "bili-${item.cid}" }
        for (f in item.dir.walkTopDown().filter { it.isFile }) {
            if (!f.name.endsWith(".m4s") && !f.name.endsWith(".json") && !f.name.endsWith(".xml") &&
                !f.name.endsWith(".pb") && !f.name.endsWith(".jpg") && !f.name.endsWith(".jpeg") &&
                !f.name.endsWith(".png") && !f.name.endsWith(".webp") && !f.name.endsWith(".subtitle")
            ) continue
            val rel = f.relativeTo(item.dir).path.replace('\\', '/')
            val relDir = rawRelDir(base, rel)
            f.inputStream().use { input ->
                writeToDownloads(ctx, relDir, f.name, guessMime(f.name), input)
            }
            count++
            bytes += f.length()
        }
        return "已原样导出 ${item.displayName}（$count 个文件，${bytes / 1024 / 1024}MB）"
    }

    // ---------------------------------------------------------------- mp4

    private fun exportMp4(ctx: Context, item: Item): String {
        val q = item.qualityDir ?: error("找不到 video.m4s")
        val video = File(q, "video.m4s")
        val audio = File(q, "audio.m4s")
        if (!video.isFile) error("缺少 video.m4s")

        val outFile = File(ctx.cacheDir, "export-${item.cid}.mp4")
        if (outFile.exists()) outFile.delete()
        var muxer: MediaMuxer? = null
        var vEx: MediaExtractor? = null
        var aEx: MediaExtractor? = null
        var started = false
        try {
            val m = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val ve = MediaExtractor().apply { setDataSource(video.absolutePath) }
            vEx = ve
            val vIndex = (0 until ve.trackCount).firstOrNull {
                ve.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
            } ?: error("video.m4s 没有视频轨")
            ve.selectTrack(vIndex)
            val vTrack = m.addTrack(ve.getTrackFormat(vIndex))

            var aTrack = -1
            var ae: MediaExtractor? = null
            if (audio.isFile) {
                val ax = MediaExtractor().apply { setDataSource(audio.absolutePath) }
                aEx = ax
                val aIndex = (0 until ax.trackCount).firstOrNull {
                    ax.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
                } ?: -1
                if (aIndex >= 0) {
                    ax.selectTrack(aIndex)
                    aTrack = m.addTrack(ax.getTrackFormat(aIndex))
                    ae = ax
                }
            }
            m.start()
            started = true
            val buf = java.nio.ByteBuffer.allocateDirect(2 * 1024 * 1024)
            copyTrack(ve, m, vTrack, buf)
            if (ae != null && aTrack >= 0) copyTrack(ae, m, aTrack, buf)
            m.stop()
            started = false
            if (outFile.length() <= 0) error("合成结果为空")
            val name = sanitize(item.displayName).ifBlank { "bili-${item.cid}" } + ".mp4"
            val mb = outFile.length() / 1024 / 1024
            outFile.inputStream().use { input ->
                writeToDownloads(ctx, "BiliNP", name, "video/mp4", input)
            }
            return "已合成 MP4：$name（${mb}MB）"
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { vEx?.release() }
            runCatching { aEx?.release() }
            runCatching { outFile.delete() }
        }
    }

    private fun copyTrack(ex: MediaExtractor, muxer: MediaMuxer, track: Int, buf: java.nio.ByteBuffer) {
        val info = android.media.MediaCodec.BufferInfo()
        while (true) {
            val size = ex.readSampleData(buf, 0)
            if (size < 0) break
            info.set(0, size, ex.sampleTime, ex.sampleFlags)
            muxer.writeSampleData(track, buf, info)
            ex.advance()
        }
    }

    // ---------------------------------------------------------------- io

    private fun writeToDownloads(ctx: Context, relDir: String, name: String, mime: String, input: InputStream) {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/$relDir")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert failed")
            try {
                val out = resolver.openOutputStream(uri) ?: error("openOutputStream failed")
                out.use { dst -> input.use { src -> src.copyTo(dst) } }
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                // 半截写入失败时删掉 IS_PENDING 行，避免 Download 里留一条看不见的残骸。
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), relDir)
            dir.mkdirs()
            input.use { src ->
                File(dir, name).outputStream().use { dst -> src.copyTo(dst) }
            }
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").trim().take(80)

    private fun guessMime(name: String): String = when {
        name.endsWith(".m4s") -> if (name.startsWith("audio", true)) "audio/mp4" else "video/mp4"
        name.endsWith(".mp4") -> "video/mp4"
        name.endsWith(".jpg") || name.endsWith(".jpeg") -> "image/jpeg"
        name.endsWith(".png") -> "image/png"
        name.endsWith(".webp") -> "image/webp"
        name.endsWith(".json") -> "application/json"
        name.endsWith(".xml") || name.endsWith(".subtitle") -> "text/plain"
        else -> "application/octet-stream"
    }
}
