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
 * - **raw**：把 `c_<cid>` 整个目录（视频/音频分片、字幕、弹幕、封面）原样拷到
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
    ) {
        /** 选择列表里用的稳定 id（相对 download 根的路径）。 */
        val id: String get() = dir.absolutePath.substringAfter("/download/", dir.name)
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
                val title = json.optString("title").ifBlank { cidDir.name }
                val avid = json.optString("avid", avidDir.name)
                val cid = json.optJSONObject("page_data")?.optString("cid").orEmpty()
                    .ifBlank { cidDir.name.removePrefix("c_") }
                val qualityDir = cidDir.listFiles().orEmpty().firstOrNull {
                    it.isDirectory && File(it, "video.m4s").isFile
                }
                val size = (qualityDir?.let { File(it, "video.m4s").length() } ?: 0L) +
                    (qualityDir?.let { File(it, "audio.m4s").length() } ?: 0L)
                out += Item(cidDir, title, avid, cid.ifBlank { cidDir.name }, qualityDir, size)
            }
        }
        return out.sortedByDescending { it.dir.lastModified() }
    }

    /** 导出入口：返回一段可直接展示的结果说明。 */
    fun export(ctx: Context, item: Item, mode: Mode): String {
        return if (mode == Mode.MP4) {
            runCatching { exportMp4(ctx, item) }.getOrElse { e ->
                Logger.w("offline", "mp4 export failed: ${e.javaClass.simpleName}: ${e.message}")
                val raw = runCatching { exportRaw(ctx, item) }.getOrElse { return "导出失败：${e.message}" }
                "$raw（MP4 合成失败，已回落原样导出）"
            }
        } else {
            runCatching { exportRaw(ctx, item) }.getOrElse { "导出失败：${it.message}" }
        }
    }

    // ---------------------------------------------------------------- raw

    private fun exportRaw(ctx: Context, item: Item): String {
        var count = 0
        for (f in item.dir.walkTopDown().filter { it.isFile }) {
            if (!f.name.endsWith(".m4s") && !f.name.endsWith(".json") && !f.name.endsWith(".xml") &&
                !f.name.endsWith(".pb") && !f.name.endsWith(".jpg") && !f.name.endsWith(".subtitle")
            ) continue
            val rel = f.relativeTo(item.dir).path.replace('\\', '/')
            writeToDownloads(ctx, "BiliNP/${sanitize(item.title)}/$rel", f.name, guessMime(f.name), f.inputStream())
            count++
        }
        return "已原样导出 ${item.title}（$count 个文件）"
    }

    // ---------------------------------------------------------------- mp4

    private fun exportMp4(ctx: Context, item: Item): String {
        val q = item.qualityDir ?: error("找不到 video.m4s")
        val video = File(q, "video.m4s")
        val audio = File(q, "audio.m4s")
        if (!video.isFile) error("缺少 video.m4s")

        val outFile = File(ctx.cacheDir, "export-${item.cid}.mp4")
        if (outFile.exists()) outFile.delete()
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var vTrack = -1
        var aTrack = -1
        var started = false
        val buf = java.nio.ByteBuffer.allocateDirect(2 * 1024 * 1024)
        try {
            val vEx = MediaExtractor().apply { setDataSource(video.absolutePath) }
            val vIndex = (0 until vEx.trackCount).firstOrNull {
                vEx.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")
            } ?: error("video.m4s 没有视频轨")
            vEx.selectTrack(vIndex)
            val vFmt = vEx.getTrackFormat(vIndex)
            vTrack = muxer.addTrack(vFmt)
            val aEx = if (audio.isFile) MediaExtractor().apply { setDataSource(audio.absolutePath) } else null
            val aIndex = aEx?.let { ex ->
                (0 until ex.trackCount).firstOrNull {
                    ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
                }
            } ?: -1
            if (aEx != null && aIndex >= 0) {
                aEx.selectTrack(aIndex)
                aTrack = muxer.addTrack(aEx.getTrackFormat(aIndex))
            }
            muxer.start()
            started = true
            copyTrack(vEx, muxer, vTrack, buf)
            if (aEx != null && aTrack >= 0) copyTrack(aEx, muxer, aTrack, buf)
            vEx.release()
            aEx?.release()
        } finally {
            if (started) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
        if (outFile.length() <= 0) error("合成结果为空")
        val name = sanitize(item.title).ifBlank { "bili-${item.cid}" } + ".mp4"
        writeToDownloads(ctx, "BiliNP", name, "video/mp4", outFile.inputStream())
        val mb = outFile.length() / 1024 / 1024
        outFile.delete()
        return "已合成 MP4：$name（${mb}MB）"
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

    private fun writeToDownloads(ctx: Context, relDir: String, name: String, mime: String, input: java.io.InputStream) {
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
            resolver.openOutputStream(uri)?.use { input.copyTo(it) } ?: error("openOutputStream failed")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), relDir)
            dir.mkdirs()
            File(dir, name).outputStream().use { input.copyTo(it) }
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\n\\r]"), "_").trim().take(80)

    private fun guessMime(name: String): String = when {
        name.endsWith(".m4s") || name.endsWith(".mp4") -> "video/mp4"
        name.endsWith(".jpg") || name.endsWith(".png") -> "image/jpeg"
        name.endsWith(".json") -> "application/json"
        name.endsWith(".xml") || name.endsWith(".subtitle") -> "text/plain"
        else -> "application/octet-stream"
    }
}
