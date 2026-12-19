package com.bilipnp.app.feature.music

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.zip.Inflater

/**
 * 歌词多源适配（阻塞调用，工作线程执行）。
 *
 * 源：网易云（YRC 逐字 / LRC）、QQ 音乐（QRC 逐字 / LRC）、酷狗（KRC 逐字，解密后解析）、
 * B 站字幕（整句时间轴，兜底）。
 *
 * 规则（2026-12-19）：
 * - **时长硬门槛**：候选与视频时长差超过 `max(10s, 15%)` 直接淘汰（见 [LyricMatch.durationCompatible]）；
 * - 自动匹配按分数选最优；**匹配不上就用 B 站字幕**；
 * - 每首歌记住选中的歌词文件（`MusicStore.selectedLyric`），播放页「歌词来源」可手动换；
 * - 偏移按「视频 + 歌词文件」分别存（`MusicStore.lyricOffset/saveLyricOffset`）。
 */
internal object LyricRepo {

    private const val TAG = "BiliNP-Music"
    private const val SEARCH_LIMIT = 8

    /** KRC 解密密钥（酷狗客户端公开常量）。 */
    private val KRC_KEY = intArrayOf(
        0x40, 0x47, 0x61, 0x77, 0x5e, 0x32, 0x74, 0x47,
        0x51, 0x36, 0x31, 0x2d, 0xce, 0xd2, 0x6e, 0x69,
    )

    // ---------------------------------------------------------------- 对外入口

    /**
     * 加载歌词。
     * @param chosen 指定候选（播放页「歌词来源」里选的）；为空则走「上次选中 → 自动匹配 → 字幕兜底」。
     */
    fun load(ctx: Context, track: MusicTrack, force: Boolean = false, chosen: LyricCandidate? = null): LyricDoc? {
        val app = ctx.applicationContext
        if (chosen != null) {
            val doc = fetchCandidate(app, track, chosen)
            if (doc != null) {
                MusicStore.saveSelectedLyric(app, track.bvid, chosen.key)
                MusicStore.saveLyric(app, track.bvid, doc)
                return doc
            }
            Log.w(TAG, "chosen lyric failed key=${chosen.source}")
        }

        val selectedKey = MusicStore.selectedLyric(app, track.bvid)
        if (!force) {
            val cached = MusicStore.loadLyric(app, track.bvid)
            if (cached != null && cached.lines.isNotEmpty() && cacheUsable(cached, selectedKey)) return cached
        }

        // 上次选中的歌词文件（强制重取 / 缓存失效时）
        if (selectedKey.isNotBlank()) {
            val c = candidates(app, track).firstOrNull { it.key == selectedKey }
            if (c != null) {
                val doc = fetchCandidate(app, track, c)
                if (doc != null) {
                    MusicStore.saveLyric(app, track.bvid, doc)
                    return doc
                }
            }
        }

        // 自动匹配：平台源按「分数 + 时长硬门槛」选最优
        val cands = candidates(app, track)
        val best = cands.filter { !it.isSubtitle }.maxByOrNull { it.score }
        if (best != null && best.score >= LyricMatch.THRESHOLD) {
            val doc = fetchCandidate(app, track, best)
            if (doc != null) {
                MusicStore.saveSelectedLyric(app, track.bvid, best.key)
                MusicStore.saveLyric(app, track.bvid, doc)
                return doc
            }
        }
        // 匹配不上就用 B 站字幕
        val sub = cands.firstOrNull { it.isSubtitle }
        if (sub != null) {
            val doc = fetchCandidate(app, track, sub)
            if (doc != null) {
                MusicStore.saveSelectedLyric(app, track.bvid, sub.key)
                MusicStore.saveLyric(app, track.bvid, doc)
                return doc
            }
        }
        Log.i(TAG, "lyric none for bvid=${track.bvid} candidates=${cands.size}")
        return null
    }

    /** 列出所有候选歌词（播放页「歌词来源」选择器）。 */
    fun candidates(ctx: Context, track: MusicTrack): List<LyricCandidate> {
        val out = ArrayList<LyricCandidate>()
        val seen = HashSet<String>()
        val qTitle = track.shownTitle
        val qArtist = track.shownArtist
        val dur = track.durationMs
        val queries = LyricMatch.queries(qTitle, qArtist)

        // 1) 平台源：网易云 / QQ / 酷狗
        runCatching { neteaseCandidates(queries, qTitle, qArtist, dur) }.getOrNull()?.forEach {
            if (seen.add(it.key)) out.add(it)
        }
        runCatching { qqCandidates(queries, qTitle, qArtist, dur) }.getOrNull()?.forEach {
            if (seen.add(it.key)) out.add(it)
        }
        runCatching { kugouCandidates(queries, qTitle, qArtist, dur) }.getOrNull()?.forEach {
            if (seen.add(it.key)) out.add(it)
        }
        out.sortWith(compareByDescending<LyricCandidate> { it.score }
            .thenBy { kotlin.math.abs(it.durationMs - dur) })

        // 2) B 站字幕（时长天然一致，放最后当兜底；但可选）
        val cid = if (track.cid > 0L) track.cid else BiliMusicApi.view(track.bvid)?.cid ?: 0L
        if (cid > 0L) {
            val urls = BiliMusicApi.subtitleUrls(track.bvid, cid)
            urls.forEachIndexed { i, u ->
                if (seen.add("B站字幕|$u")) {
                    out.add(
                        LyricCandidate(
                            source = "B站字幕", id = u, title = track.title,
                            artist = track.artist, durationMs = dur, score = 0,
                            note = if (urls.size > 1) "字幕 ${i + 1}" else "",
                        ),
                    )
                }
            }
        }
        return out
    }

    /** 清空本地歌词缓存（设置页「清空歌词缓存」）。 */
    fun clearCache(ctx: Context) {
        MusicStore.clearLyrics(ctx)
    }

    // ---------------------------------------------------------------- 缓存 / 候选抓取

    private fun cacheUsable(doc: LyricDoc, selectedKey: String): Boolean {
        // 旧版缓存没有 key → 视为过期，重匹配一次（新缓存一定带 key，用于偏移和换源）
        if (selectedKey.isNotBlank()) return doc.key == selectedKey && doc.lines.isNotEmpty()
        return doc.lines.isNotEmpty() && doc.key.isNotBlank()
    }

    private fun fetchCandidate(app: Context, track: MusicTrack, c: LyricCandidate): LyricDoc? {
        val doc = when {
            c.isSubtitle -> {
                val body = BiliMusicApi.subtitleJson(c.id) ?: return null
                // B 站新版 AI 字幕有 TTML 形态；JSON 解析不出就用 TTML
                val json = LyricParser.fromSubtitleJson(body)
                if (json.lines.isNotEmpty()) json
                else LyricParser.parseAuto(body, "B站字幕").takeIf { it.lines.isNotEmpty() }
            }
            c.source.contains("网易") -> neteaseLyric(c.id, c.title, c.artist, c.key)
            c.source.contains("QQ") -> qqLyric(c.id, c.title, c.artist, c.key)
            c.source.contains("酷狗") -> kugouLyric(c.id, c.title, c.artist, c.key)
            else -> null
        } ?: return null
        val fixed = if (c.isSubtitle) doc.copy(key = c.key) else doc.copy(
            key = c.key, songTitle = c.title, songArtist = c.artist,
        )
        return fixed.takeIf { it.lines.isNotEmpty() }
    }

    // ---------------------------------------------------------------- 网易云

    private fun neteaseCandidates(
        queries: List<String>, qTitle: String, qArtist: String, qDurationMs: Long,
    ): List<LyricCandidate> {
        val out = ArrayList<LyricCandidate>()
        for (query in queries.take(3)) {
            val q = URLEncoder.encode(query, "UTF-8")
            val txt = BiliMusicApi.getText(
                "https://music.163.com/api/search/get/web?s=$q&type=1&limit=$SEARCH_LIMIT&offset=0",
                mapOf("Referer" to "https://music.163.com/"),
            ) ?: continue
            val songs = JSONObject(txt).optJSONObject("result")?.optJSONArray("songs") ?: continue
            for (i in 0 until songs.length()) {
                val s = songs.optJSONObject(i) ?: continue
                val id = s.optLong("id", 0L)
                if (id <= 0L) continue
                val artists = ArrayList<String>()
                s.optJSONArray("artists")?.let { arr ->
                    for (j in 0 until arr.length()) arr.optJSONObject(j)?.optString("name")?.let { artists.add(it) }
                }
                val cDur = s.optLong("duration", 0L)
                if (!LyricMatch.durationCompatible(qDurationMs, cDur)) continue
                val score = LyricMatch.score(qTitle, qArtist, qDurationMs, s.optString("name"), artists, cDur)
                if (score < LyricMatch.THRESHOLD) continue
                out.add(
                    LyricCandidate(
                        "网易云", id.toString(), s.optString("name"), artists.joinToString("/"),
                        cDur, score,
                    ),
                )
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    private fun neteaseLyric(id: String, songTitle: String, songArtist: String, key: String): LyricDoc? = runCatching {
        val lyricTxt = BiliMusicApi.getText(
            "https://music.163.com/api/song/lyric/v1?id=$id&lv=0&kv=0&tv=0&rv=0&yv=1",
            mapOf("Referer" to "https://music.163.com/"),
        ) ?: return@runCatching null
        val root = JSONObject(lyricTxt)
        val trans = root.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        val roma = root.optJSONObject("romalrc")?.optString("lyric").orEmpty()
        val transLines = if (trans.isNotBlank()) LyricParser.parseLrc(trans).lines else emptyList()
        val romaLines = if (roma.isNotBlank()) LyricParser.parseLrc(roma).lines else emptyList()
        val yrc = root.optJSONObject("yrc")?.optString("lyric").orEmpty()
        if (yrc.isNotBlank() && yrc.contains("(")) {
            val doc = LyricParser.parseYrc(yrc, "网易云")
            if (doc.lines.isNotEmpty()) {
                return@runCatching doc.copy(
                    songTitle = songTitle, songArtist = songArtist, key = key,
                    translations = transLines, roman = romaLines,
                )
            }
        }
        val lrc = root.optJSONObject("lrc")?.optString("lyric").orEmpty()
        if (lrc.isNotBlank()) {
            val doc = LyricParser.parseLrc(lrc, "网易云")
            if (doc.lines.isNotEmpty()) {
                return@runCatching doc.copy(
                    songTitle = songTitle, songArtist = songArtist, key = key,
                    translations = transLines, roman = romaLines,
                )
            }
        }
        null
    }.getOrNull()

    // ---------------------------------------------------------------- QQ 音乐

    private fun qqCandidates(
        queries: List<String>, qTitle: String, qArtist: String, qDurationMs: Long,
    ): List<LyricCandidate> {
        val out = ArrayList<LyricCandidate>()
        for (query in queries.take(3)) {
            val q = URLEncoder.encode(query, "UTF-8")
            val txt = BiliMusicApi.getText(
                "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=$q&format=json&p=1&n=$SEARCH_LIMIT",
                mapOf("Referer" to "https://y.qq.com/"),
            ) ?: continue
            val list = JSONObject(txt).optJSONObject("data")?.optJSONObject("song")
                ?.optJSONArray("list") ?: continue
            for (i in 0 until list.length()) {
                val s = list.optJSONObject(i) ?: continue
                val mid = s.optString("songmid")
                if (mid.isBlank()) continue
                val singers = ArrayList<String>()
                s.optJSONArray("singer")?.let { arr ->
                    for (j in 0 until arr.length()) arr.optJSONObject(j)?.optString("name")?.let { singers.add(it) }
                }
                val cDur = s.optLong("interval", 0L) * 1000L
                if (!LyricMatch.durationCompatible(qDurationMs, cDur)) continue
                val score = LyricMatch.score(qTitle, qArtist, qDurationMs, s.optString("songname"), singers, cDur)
                if (score < LyricMatch.THRESHOLD) continue
                out.add(
                    LyricCandidate(
                        "QQ音乐", mid, s.optString("songname"), singers.joinToString("/"), cDur, score,
                    ),
                )
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    private fun qqLyric(mid: String, songTitle: String, songArtist: String, key: String): LyricDoc? = runCatching {
        val lyricTxt = BiliMusicApi.getText(
            "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid&format=json&nobase64=1&g_tk=5381",
            mapOf("Referer" to "https://y.qq.com/"),
        ) ?: return@runCatching null
        val root = JSONObject(lyricTxt)
        val transRaw = decodeEntities(root.optString("trans"))
        val romaRaw = decodeEntities(root.optString("roma"))
        val transLines = if (transRaw.isNotBlank()) LyricParser.parseLrc(transRaw).lines else emptyList()
        val romaLines = if (romaRaw.isNotBlank()) LyricParser.parseLrc(romaRaw).lines else emptyList()
        val qrc = decodeEntities(root.optString("qrc"))
        if (qrc.isNotBlank()) {
            val doc = LyricParser.parseQrc(qrc, "QQ音乐")
            if (doc.lines.isNotEmpty()) {
                return@runCatching doc.copy(
                    songTitle = songTitle, songArtist = songArtist, key = key,
                    translations = transLines, roman = romaLines,
                )
            }
        }
        val lrc = decodeEntities(root.optString("lyric"))
        if (lrc.isNotBlank()) {
            val doc = LyricParser.parseLrc(lrc, "QQ音乐")
            if (doc.lines.isNotEmpty()) {
                return@runCatching doc.copy(
                    songTitle = songTitle, songArtist = songArtist, key = key,
                    translations = transLines, roman = romaLines,
                )
            }
        }
        null
    }.getOrNull()

    // ---------------------------------------------------------------- 酷狗（KRC 逐字）

    private fun kugouCandidates(
        queries: List<String>, qTitle: String, qArtist: String, qDurationMs: Long,
    ): List<LyricCandidate> {
        val out = ArrayList<LyricCandidate>()
        val seen = HashSet<String>()
        for (query in queries.take(3)) {
            val q = URLEncoder.encode(query, "UTF-8")
            val txt = BiliMusicApi.getText(
                "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=$q&duration=$qDurationMs&hash=",
            ) ?: continue
            val arr = JSONObject(txt).optJSONArray("candidates") ?: continue
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val id = c.optString("id")
                val access = c.optString("accesskey")
                if (id.isBlank() || access.isBlank()) continue
                val cDur = c.optLong("duration", 0L)
                if (!LyricMatch.durationCompatible(qDurationMs, cDur)) continue
                val singer = c.optString("singer")
                val song = c.optString("song")
                val score = LyricMatch.score(qTitle, qArtist, qDurationMs, song, listOf(singer), cDur)
                if (score < LyricMatch.THRESHOLD) continue
                // 同一首歌可能有多个 id 指向同一歌词：按「歌名+歌手+时长」去重，只留第一个
                val sig = "$song|$singer|$cDur"
                if (!seen.add(sig)) continue
                out.add(LyricCandidate("酷狗", "$id:$access", song, singer, cDur, score))
                if (out.size >= 4) break
            }
            if (out.isNotEmpty()) break
        }
        return out
    }

    private fun kugouLyric(idAccess: String, songTitle: String, songArtist: String, key: String): LyricDoc? = runCatching {
        val id = idAccess.substringBefore(':')
        val access = idAccess.substringAfter(':')
        val txt = BiliMusicApi.getText(
            "https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$access&fmt=krc&charset=utf8",
            mapOf("Referer" to "https://www.kugou.com/"),
        ) ?: run {
            Log.w(TAG, "kugou download no text")
            return@runCatching null
        }
        val root = JSONObject(txt)
        val b64 = root.optString("content")
        Log.i(TAG, "kugou download status=${root.optInt("status")} contentLen=${b64.length} fmt=${root.optString("fmt")}")
        if (b64.isBlank()) return@runCatching null
        val plain = decodeKrc(b64) ?: run {
            Log.w(TAG, "kugou decode failed")
            return@runCatching null
        }
        Log.i(TAG, "kugou decoded len=${plain.length} head=${plain.take(8).replace("\n", " ")}")
        val doc = LyricParser.parseKrc(plain, "酷狗")
        if (doc.lines.isEmpty()) return@runCatching null
        doc.copy(songTitle = songTitle, songArtist = songArtist, key = key)
    }.onFailure { Log.w(TAG, "kugou failed ${it.javaClass.simpleName}") }.getOrNull()

    /** 酷狗 KRC：base64 → 跳过 "krc1" 魔数后逐字节 XOR(KRC_KEY) → zlib inflate。 */
    internal fun decodeKrc(base64: String): String? = runCatching {
        val raw = Base64.decode(base64, Base64.DEFAULT)
        if (raw.size <= 4) return@runCatching null
        // 魔数 4 字节（"krc1"）不参与 XOR；从第 4 字节起用 key[0..] 逐字节异或
        for (i in 4 until raw.size) {
            val k = KRC_KEY[(i - 4) % KRC_KEY.size]
            raw[i] = (raw[i].toInt() xor k).toByte()
        }
        val inflater = Inflater()
        inflater.setInput(raw, 4, raw.size - 4)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!inflater.finished()) {
            val n = inflater.inflate(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        inflater.end()
        String(out.toByteArray(), Charsets.UTF_8)
    }.getOrNull()

    private fun decodeEntities(s: String): String {
        if (s.isEmpty()) return s
        return s.replace("&apos;", "'").replace("&quot;", "\"").replace("&#39;", "'")
            .replace("&#58;", ":").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    }
}
