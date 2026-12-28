package com.bilipnp.app.feature.music

import com.bilipnp.app.core.util.Logger
import android.content.Context
import android.util.Base64
import com.bilipnp.app.core.config.Prefs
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
            Logger.d("music", "chosen lyric failed key=${chosen.source}")
            return null
        }

        val selectedKey = MusicStore.selectedLyric(app, track.bvid)
        if (!force) {
            val cached = MusicStore.loadLyric(app, track.bvid)
            if (cached != null && cached.lines.isNotEmpty() && cacheUsable(cached, selectedKey)) return cached
        }

        // 上次选中的歌词文件（强制重取 / 缓存失效时）
        if (selectedKey.isNotBlank()) {
            val cands0 = candidates(app, track)
            val exact = cands0.firstOrNull { it.key == selectedKey }
            // 2026-12-28：B 站字幕候选的 key 带字幕 URL（签名会过期）——退出再进后 URL 变了 key 就对不上；
            // 这时按「同类型字幕」取第一个字幕候选兜底，避免「选过的字幕退出再进就没了」。
            val c = exact ?: if (selectedKey.startsWith("B站字幕")) cands0.firstOrNull { it.isSubtitle } else null
            if (c != null) {
                val doc = fetchCandidate(app, track, c)
                if (doc != null) {
                    MusicStore.saveLyric(app, track.bvid, doc)
                    return doc
                }
            }
        }

        // 2026-12-28 改回「平台歌词优先」：① 歌名/歌手推断修好后，平台搜索用的是正确曲名+歌手；
        // ② B 站 AI 字幕是整条视频的语音识别（试听视频里的闲聊也会被转写、歌词还常听错字，
        //    如《悬溺》字幕只剩 15 行「出张纸折过来就放任」），只适合当兜底，不能压过平台歌词。
        // 顺序：AMLL（逐字+译文）→ 平台最高分 → B 站字幕（取第一条）。
        val cands = candidates(app, track)
        for (c in autoPickOrder(cands, track.durationMs)) {
            val doc = fetchCandidate(app, track, c) ?: continue
            MusicStore.saveSelectedLyric(app, track.bvid, "")
            MusicStore.saveLyric(app, track.bvid, doc)
            return doc
        }
        Logger.d("music", "lyric none for bvid=${track.bvid} candidates=${cands.size}")
        return null
    }

    /**
     * 自动匹配的完整顺序（纯逻辑，单测守护）：AMLL → 平台最高分 → B 站字幕（按分数/时长排）。
     * 平台候选必须过了 [LyricMatch.THRESHOLD]；B 站字幕兜底不看分数。
     */
    internal fun autoPickOrder(cands: List<LyricCandidate>, trackDurationMs: Long): List<LyricCandidate> {
        val subs = cands.filter { it.isSubtitle }
            .sortedWith(compareByDescending<LyricCandidate> { it.score }
                .thenBy { kotlin.math.abs(it.durationMs - trackDurationMs) })
        return autoLyricOrder(cands) + subs
    }

    /**
     * 自动匹配顺序：AMLL（若候选存在）→ 平台最高分。
     * 只返回过了分数门槛的非字幕候选；字幕由调用方兜底。
     */
    internal fun autoLyricOrder(cands: List<LyricCandidate>): List<LyricCandidate> {
        val amll = cands.firstOrNull {
            it.source.startsWith("AMLL") && it.score >= LyricMatch.THRESHOLD
        }
        val platform = cands
            .filter { !it.isSubtitle && !it.source.startsWith("AMLL") }
            .maxByOrNull { it.score }
            ?.takeIf { it.score >= LyricMatch.THRESHOLD }
        return listOfNotNull(amll, platform)
    }

    /** 设置页“歌词来源”过滤：netease / qq / subtitle 是互斥单选；auto 全开。 */
    internal fun allowedBySourcePref(mode: String, kind: String): Boolean = when (mode) {
        "netease" -> kind == "netease"
        "qq" -> kind == "qq"
        "subtitle" -> kind == "subtitle"
        "auto", "" -> true
        else -> true
    }

    private fun lyricSourcePref(ctx: Context): String = runCatching {
        Prefs.string(Prefs.K_ROAM_MUSIC_LYRIC_SOURCE, "auto").ifBlank { "auto" }
    }.getOrDefault("auto")

    /** 列出所有候选歌词（播放页「歌词来源」选择器）。 */
    fun candidates(ctx: Context, track: MusicTrack): List<LyricCandidate> {
        val out = ArrayList<LyricCandidate>()
        val seen = HashSet<String>()
        // 2026-12-28：查询词用手动值/标题推断（queryTitle/queryArtist），不再用歌词源回填的 shownTitle——
        // 否则歌词源匹配错一次，后续搜索就拿着错歌名当关键词，越搜越偏。
        val qTitle = track.queryTitle
        val qArtist = track.queryArtist
        val dur = track.durationMs
        val queries = LyricMatch.queries(qTitle, qArtist)
        val mode = lyricSourcePref(ctx)

        // 1) 平台源：网易云 / QQ / 酷狗（设置页“歌词来源”只开放对应源）
        if (allowedBySourcePref(mode, "netease")) {
            runCatching { neteaseCandidates(queries, qTitle, qArtist, dur) }.getOrNull()?.forEach {
                if (seen.add(it.key)) out.add(it)
            }
        }
        if (allowedBySourcePref(mode, "qq")) {
            runCatching { qqCandidates(queries, qTitle, qArtist, dur) }.getOrNull()?.forEach {
                if (seen.add(it.key)) out.add(it)
            }
        }
        if (allowedBySourcePref(mode, "kugou")) {
            runCatching { kugouCandidates(queries, qTitle, qArtist, dur) }.getOrNull()?.forEach {
                if (seen.add(it.key)) out.add(it)
            }
        }
        out.sortWith(compareByDescending<LyricCandidate> { it.score }
            .thenBy { kotlin.math.abs(it.durationMs - dur) })

        // 2) AMLL TTML 库：用平台 id 直接查（有就用逐字 + 译文那份）
        if (allowedBySourcePref(mode, "amll")) {
            for ((pf, c) in listOf("ncm" to out.firstOrNull { it.source.contains("网易") },
                "qq" to out.firstOrNull { it.source.contains("QQ") })) {
                if (c == null) continue
                if (!amllAvailable(pf, c.id)) continue
                val key = "AMLL TTML|$pf:${c.id}"
                if (seen.add(key)) {
                    out.add(
                        LyricCandidate(
                            source = "AMLL TTML", id = "$pf:${c.id}", title = c.title,
                            artist = c.artist, durationMs = c.durationMs, score = c.score + 5,
                            note = "逐字 + 译文（AMLL 库）",
                        ),
                    )
                }
            }
            out.sortWith(compareByDescending<LyricCandidate> { it.score }
                .thenBy { kotlin.math.abs(it.durationMs - dur) })
        }

        // 3) B 站字幕（时长天然一致，放最后当兜底；但可选）
        //    字幕有两种数据形态：老版 JSON（body[]）与新版 TTML（<tt><p begin=…>）。
        //    这里探一下真实格式，候选里直接标出来，用户能看到「B站字幕 · TTML」（2026-12-19）。
        if (allowedBySourcePref(mode, "subtitle")) {
            val cid = if (track.cid > 0L) track.cid else BiliMusicApi.view(track.bvid)?.cid ?: 0L
            if (cid > 0L) {
                val urls = BiliMusicApi.subtitleUrls(track.bvid, cid)
                urls.forEachIndexed { i, u ->
                    if (seen.add("B站字幕|$u")) {
                        val fmt = probeSubtitleFormat(u)
                        out.add(
                            LyricCandidate(
                                source = if (fmt == "TTML") "B站字幕 · TTML" else "B站字幕",
                                id = u, title = track.title,
                                artist = track.artist, durationMs = dur, score = 0,
                                note = buildString {
                                    if (urls.size > 1) append("字幕 ${i + 1}")
                                    if (fmt.isNotBlank()) {
                                        if (isNotEmpty()) append(" · ")
                                        append(fmt)
                                    }
                                },
                            ),
                        )
                    }
                }
            }
        }
        return out
    }

    /** 探测字幕文件格式：`<tt` 开头即 TTML，`{"body"` 即 JSON。失败返回空串。 */
    private fun probeSubtitleFormat(url: String): String = runCatching {
        val head = BiliMusicApi.getText(url)?.trimStart()?.take(64).orEmpty()
        when {
            head.startsWith("<") || head.contains("<tt", ignoreCase = true) -> "TTML"
            head.startsWith("{") -> "JSON"
            else -> ""
        }
    }.getOrDefault("")

    /**
     * 用 B 站字幕给「平台歌词」自动对齐（2026-12-19）。
     *
     * B 站字幕的时间轴天然对准这个视频（它就是对这条视频做的），所以拿它当基准：
     * 1. 拉当前视频的字幕行（`from` 秒 → 毫秒）；
     * 2. 对每条字幕，在平台歌词里找**文本最相似**的那一行（归一化后相同 = 1.0，否则按交集比例）；
     * 3. 相似度过线（≥0.6）的样本取 `歌词时间 - 字幕时间` 的**中位数**，即自动偏移量
     *    （偏移约定：正数 = 歌词提前显示，负数 = 歌词延后显示）；
     * 4. 样本太少（<3）就返回 null，不动用户设置。
     */
    fun alignWithSubtitle(ctx: Context, track: MusicTrack, doc: LyricDoc): Long? {
        if (doc.lines.isEmpty()) return null
        val cid = if (track.cid > 0L) track.cid else BiliMusicApi.view(track.bvid)?.cid ?: 0L
        if (cid <= 0L) return null
        val urls = BiliMusicApi.subtitleUrls(track.bvid, cid)
        if (urls.isEmpty()) return null
        val subLines = runCatching {
            for (u in urls) {
                val body = BiliMusicApi.subtitleJson(u) ?: continue
                val sub = LyricParser.fromSubtitleJson(body)
                if (sub.lines.isNotEmpty()) return@runCatching sub.lines
                val ttml = LyricParser.parseAuto(body, "B站字幕")
                if (ttml.lines.isNotEmpty()) return@runCatching ttml.lines
            }
            emptyList<LyricLine>()
        }.getOrDefault(emptyList())
        if (subLines.size < 3) return null

        val deltas = ArrayList<Long>()
        for (sub in subLines) {
            val key = norm(sub.text)
            if (key.length < 2) continue
            var bestIdx = -1
            var bestScore = 0.0
            for ((i, l) in doc.lines.withIndex()) {
                val lk = norm(l.text)
                if (lk.isEmpty()) continue
                val score = when {
                    lk == key -> 1.0
                    lk.contains(key) || key.contains(lk) ->
                        minOf(lk.length, key.length).toDouble() / maxOf(lk.length, key.length)
                    else -> commonRatio(lk, key)
                }
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            if (bestIdx >= 0 && bestScore >= 0.6) {
                deltas.add(doc.lines[bestIdx].startMs - sub.startMs)
            }
        }
        if (deltas.size < 3) return null
        deltas.sort()
        val offset = deltas[deltas.size / 2]
        // 偏移过大（>30s）说明匹配到了错的句子，宁可不改
        if (kotlin.math.abs(offset) > 30_000L) return null
        Logger.d("music", "align by subtitle: samples=${deltas.size} offset=${offset}ms")
        return offset
    }

    private fun norm(s: String): String =
        s.lowercase().replace(Regex("[\\s\\p{Punct}，。！？、；：\"'（）《》【】·…—～]"), "")

    private fun commonRatio(a: String, b: String): Double {
        var hit = 0
        val bb = b.toCharArray().toMutableList()
        for (ch in a) {
            val idx = bb.indexOf(ch)
            if (idx >= 0) {
                hit++
                bb.removeAt(idx)
            }
        }
        return if (a.isEmpty()) 0.0 else hit.toDouble() / a.length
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
                val doc = if (json.lines.isNotEmpty()) json
                else LyricParser.parseAuto(body, "B站字幕").takeIf { it.lines.isNotEmpty() }
                // 2026-12-28 诊断：记下这次字幕的行数/首句（日志脱敏规则会整条吞掉带 bvid=/cid= 的行，所以不写 KV）
                Logger.d(
                    "music",
                    "subtitle fetched n ${doc?.lines?.size ?: 0} first ${doc?.lines?.firstOrNull()?.text?.take(16).orEmpty()}",
                )
                doc
            }
            c.source.contains("AMLL") -> amllLyric(c.id, c.title, c.artist, c.key)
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

    // ---------------------------------------------------------------- AMLL TTML DB

    /** AMLL TTML DB 的原始文件地址：[platform] 取 `ncm` / `qq`，[id] 是对应平台的歌曲 id。 */
    private fun amllUrl(platform: String, id: String): String {
        val dir = if (platform == "ncm") "ncm-lyrics" else "qq-lyrics"
        return "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/refs/heads/main/$dir/$id.ttml"
    }

    /** 拉 AMLL 的 TTML（逐字 + 译文/音译都在这一个文件里）。[id] 形如 `ncm:123456` / `qq:003xxxx`。 */
    private fun amllLyric(id: String, songTitle: String, songArtist: String, key: String): LyricDoc? = runCatching {
        val platform = id.substringBefore(':')
        val songId = id.substringAfter(':')
        if (songId.isBlank()) return@runCatching null
        val body = BiliMusicApi.getText(amllUrl(platform, songId)) ?: return@runCatching null
        if (!body.contains("<tt", ignoreCase = true)) return@runCatching null
        val doc = LyricParser.parseTtml(body, "AMLL TTML")
        if (doc.lines.isEmpty()) return@runCatching null
        Logger.d("music", "amll hit id=$id lines=${doc.lines.size} trans=${doc.translations.size}")
        doc.copy(songTitle = songTitle, songArtist = songArtist, key = key)
    }.onFailure { Logger.d("music", "amll failed ${it.javaClass.simpleName}") }.getOrNull()

    /** 探测某个平台 id 在 AMLL 库里有没有 TTML。 */
    private fun amllAvailable(platform: String, songId: String): Boolean = runCatching {
        val body = BiliMusicApi.getText(amllUrl(platform, songId)) ?: return@runCatching false
        body.contains("<tt", ignoreCase = true)
    }.getOrDefault(false)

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
            Logger.d("music", "kugou download no text")
            return@runCatching null
        }
        val root = JSONObject(txt)
        val b64 = root.optString("content")
        Logger.d("music", "kugou download status=${root.optInt("status")} contentLen=${b64.length} fmt=${root.optString("fmt")}")
        if (b64.isBlank()) return@runCatching null
        val plain = decodeKrc(b64) ?: run {
            Logger.d("music", "kugou decode failed")
            return@runCatching null
        }
        Logger.d("music", "kugou decoded len=${plain.length} head=${plain.take(8).replace("\n", " ")}")
        val doc = LyricParser.parseKrc(plain, "酷狗")
        if (doc.lines.isEmpty()) return@runCatching null
        doc.copy(songTitle = songTitle, songArtist = songArtist, key = key)
    }.onFailure { Logger.d("music", "kugou failed ${it.javaClass.simpleName}") }.getOrNull()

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
