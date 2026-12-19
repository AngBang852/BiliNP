package com.bilipnp.app.feature.music

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 音乐播放器的本地存储（宿主 filesDir 下，不放 Prefs）。
 *
 * 路径：`filesDir/bilipnp/music/queue.json`、`state.json`、`lyrics/<bvid>.v2.json`、
 * `lyric_sel.json`（每首歌选中的歌词文件）、`offsets.json`（按视频+歌词文件存的偏移）。
 * 全部原子写（先写 .tmp 再改名），失败静默降级（不影响播放）。
 */
internal object MusicStore {

    private const val DIR = "bilipnp/music"

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { mkdirs() }
    private fun lyricsDir(ctx: Context): File = File(dir(ctx), "lyrics").apply { mkdirs() }

    private fun writeAtomic(file: File, text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        val src = tmp.toPath()
        val dst = file.toPath()
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            runCatching { Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING) }
                .onFailure {
                    file.writeText(text, Charsets.UTF_8)
                    tmp.delete()
                }
        }
    }

    fun saveQueue(ctx: Context, tracks: List<MusicTrack>) {
        runCatching {
            val arr = JSONArray()
            for (t in tracks) {
                arr.put(
                    JSONObject().put("bvid", t.bvid).put("cid", t.cid).put("title", t.title)
                        .put("artist", t.artist).put("cover", t.cover)
                        .put("durationMs", t.durationMs).put("aid", t.aid)
                        .put("desc", t.desc)
                        .put("songTitle", t.songTitle).put("songArtist", t.songArtist)
                        .put("metaManual", t.metaManual),
                )
            }
            writeAtomic(File(dir(ctx), "queue.json"), arr.toString())
        }
    }

    fun loadQueue(ctx: Context): List<MusicTrack> = runCatching {
        val f = File(dir(ctx), "queue.json")
        if (!f.isFile) return@runCatching emptyList<MusicTrack>()
        val arr = JSONArray(f.readText(Charsets.UTF_8))
        val out = ArrayList<MusicTrack>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val bvid = o.optString("bvid")
            if (bvid.isBlank()) continue
            out.add(
                MusicTrack(
                    bvid = bvid,
                    cid = o.optLong("cid"),
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    cover = o.optString("cover"),
                    durationMs = o.optLong("durationMs"),
                    aid = o.optLong("aid"),
                    desc = o.optString("desc"),
                    songTitle = o.optString("songTitle"),
                    songArtist = o.optString("songArtist"),
                    metaManual = o.optBoolean("metaManual", false),
                ),
            )
        }
        out
    }.getOrDefault(emptyList())

    data class SavedState(val index: Int, val mode: String)

    fun saveState(ctx: Context, state: SavedState) {
        runCatching {
            writeAtomic(
                File(dir(ctx), "state.json"),
                JSONObject().put("index", state.index).put("mode", state.mode).toString(),
            )
        }
    }

    fun loadState(ctx: Context): SavedState? = runCatching {
        val f = File(dir(ctx), "state.json")
        if (!f.isFile) return@runCatching null
        val o = JSONObject(f.readText(Charsets.UTF_8))
        SavedState(o.optInt("index", 0), o.optString("mode", PlayMode.LIST_LOOP.name))
    }.getOrNull()

    // ---------------------------------------------------------------- 歌词缓存

    fun clearLyrics(ctx: Context) {
        runCatching { lyricsDir(ctx).listFiles()?.forEach { it.delete() } }
    }

    private fun linesToJson(lines: List<LyricLine>): JSONArray {
        val arr = JSONArray()
        for (l in lines) {
            val words = JSONArray()
            for (w in l.words) {
                words.put(JSONArray().put(w.startMs).put(w.endMs).put(w.text))
            }
            arr.put(
                JSONObject().put("s", l.startMs).put("e", l.endMs)
                    .put("t", l.text).put("w", words),
            )
        }
        return arr
    }

    private fun linesFromJson(arr: JSONArray?): List<LyricLine> {
        if (arr == null) return emptyList()
        val lines = ArrayList<LyricLine>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val words = ArrayList<LyricWord>()
            val wa = o.optJSONArray("w")
            if (wa != null) {
                for (j in 0 until wa.length()) {
                    val w = wa.optJSONArray(j) ?: continue
                    words.add(LyricWord(w.optLong(0), w.optLong(1), w.optString(2)))
                }
            }
            lines.add(LyricLine(o.optLong("s"), o.optLong("e"), o.optString("t"), words))
        }
        return lines
    }

    fun saveLyric(ctx: Context, bvid: String, doc: LyricDoc) {
        if (bvid.isBlank()) return
        runCatching {
            val root = JSONObject().put("source", doc.source)
                .put("offsetMs", doc.offsetMs).put("lines", linesToJson(doc.lines))
                .put("songTitle", doc.songTitle).put("songArtist", doc.songArtist)
                .put("key", doc.key)
                .put("translations", linesToJson(doc.translations))
                .put("roman", linesToJson(doc.roman))
            writeAtomic(File(lyricsDir(ctx), "$bvid.v2.json"), root.toString())
        }
    }

    fun loadLyric(ctx: Context, bvid: String): LyricDoc? = runCatching {
        val f = File(lyricsDir(ctx), "$bvid.v2.json")
        if (!f.isFile) return@runCatching null
        val root = JSONObject(f.readText(Charsets.UTF_8))
        val lines = linesFromJson(root.optJSONArray("lines"))
        if (lines.isEmpty()) return@runCatching null
        LyricDoc(
            root.optString("source", "缓存"), lines, root.optLong("offsetMs", 0L),
            root.optString("songTitle"), root.optString("songArtist"), root.optString("key"),
            linesFromJson(root.optJSONArray("translations")),
            linesFromJson(root.optJSONArray("roman")),
        )
    }.getOrNull()

    // ---------------------------------------------------------------- 每首选中歌词 / 每份歌词偏移

    private fun loadMap(ctx: Context, name: String): MutableMap<String, String> {
        val out = LinkedHashMap<String, String>()
        runCatching {
            val f = File(dir(ctx), name)
            if (!f.isFile) return@runCatching
            val o = JSONObject(f.readText(Charsets.UTF_8))
            for (k in o.keys()) out[k] = o.optString(k)
        }
        return out
    }

    private fun saveMap(ctx: Context, name: String, map: Map<String, String>) {
        runCatching {
            val o = JSONObject()
            for ((k, v) in map) o.put(k, v)
            writeAtomic(File(dir(ctx), name), o.toString())
        }
    }

    /** 每首歌手动选中的歌词文件（bvid → LyricCandidate.key）；空 = 自动匹配。 */
    fun selectedLyric(ctx: Context, bvid: String): String = loadMap(ctx, "lyric_sel.json")[bvid].orEmpty()

    fun saveSelectedLyric(ctx: Context, bvid: String, key: String) {
        val m = loadMap(ctx, "lyric_sel.json")
        if (key.isBlank()) m.remove(bvid) else m[bvid] = key
        saveMap(ctx, "lyric_sel.json", m)
    }

    /** 按「视频 + 歌词文件」存的偏移（毫秒）：key = `bvid|lyricKey`。 */
    fun lyricOffset(ctx: Context, bvid: String, lyricKey: String): Long =
        loadMap(ctx, "offsets.json")["$bvid|$lyricKey"]?.toLongOrNull() ?: 0L

    fun saveLyricOffset(ctx: Context, bvid: String, lyricKey: String, offsetMs: Long) {
        val m = loadMap(ctx, "offsets.json")
        val k = "$bvid|$lyricKey"
        if (offsetMs == 0L) m.remove(k) else m[k] = offsetMs.toString()
        saveMap(ctx, "offsets.json", m)
    }
}
