package com.bilipnp.app.feature.music

/**
 * 从视频标题 + 简介里识别「歌名 / 歌手」（2026-12-19 初版，2026-12-28 重写）。
 *
 * 纯逻辑，JVM 单测守护。按证据强弱依次取：
 * 1. 简介里的显式标签：`歌名：xxx`、`歌手：xxx`、`原唱：xxx`、`翻唱：xxx`、`曲名：xxx`；
 * 2. 标题里的书名号：《歌名》（跳过「电影《X》」「《X》OST」这类作品名，取后面的歌名）；
 * 3. 书名号前的文字去掉质量标签/开场白（「在百万豪装录音棚大声听 」）后剩下的就是歌手；
 * 4. 书名号后紧跟的「- 歌手」尾巴（「《歌名》- Glass Animals【Hi-Res】」）；
 * 5. 没有书名号时按 `-` / `—` / `|` / `｜` / `_` 拆两段：先用简介里的《》判断哪边是歌名
 *    （「李玖哲 - 夏天 MV」+ 简介里《夏天MV》→ 歌名=夏天、歌手=李玖哲）；判断不出就按
 *    「歌名 - 歌手」的常规写法；
 * 6. 都失败就退回清洗后的整串当歌名，歌手回落 UP 主。
 *
 * [Result.confident] 表示「有明确证据」（标签 / 书名号 / 简介里的书名号对上了），
 * 界面上会优先于歌词源给的名字——歌词源匹配错歌时（如把《Susan说》匹配成《飞机场的10:30》）
 * 不能把页面上的歌名歌手带偏。
 *
 * 识别只是「建议」：用户可在播放页手动改（手动值优先，且不再被自动匹配覆盖）。
 */
internal object MetaInfer {

    data class Result(val title: String, val artist: String, val confident: Boolean = false)

    private val TAG = Regex("<[^>]+>")
    private val ENT = listOf(
        "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"",
        "&#39;" to "'", "&#x27;" to "'", "&apos;" to "'", "&nbsp;" to " ",
    )
    private val SONG_LABEL = Regex("(?:歌名|歌曲名|歌曲|曲名|音乐名|BGM|bgm)\\s*[:：]\\s*([^\\n\\r]{1,60})")
    private val ARTIST_LABEL = Regex(
        "(?:歌手|原唱|演唱|翻唱|作者|艺人|Artist|artist|Cover|cover)\\s*[:：]\\s*([^\\n\\r]{1,40})",
    )

    /** 书名号 / 引号里的曲名（也用于简介里找书名号提示）。 */
    private val QUOTED = Regex("[《「『]([^》」』]{1,80})[》」』]")

    /** 书名号后面跟着这些词 → 这是作品名（电影/游戏/专辑）不是歌名。 */
    private val WORK_AFTER = Regex("^(?:OST|ost|原声带?|主题曲|片头曲|片尾曲|插曲|宣传曲|推广曲|BGM|bgm|歌单|专辑)")

    /** 书名号前面紧挨着这些词 → 同上。 */
    private val WORK_BEFORE = Regex("(?:电影|动画|电视剧|番剧|游戏|纪录片|综艺|剧场版|系列)\\s*$")

    /** 歌名尾部可能粘着的质量词（只处理尾部，不动歌名中间的括号/版本说明）。 */
    private val SONG_TAIL_NOISE = Regex(
        "(?i)\\s*(?:官方)?(?:mv|完整版|高清|4k|无损|现场版|伴奏|纯享版?|官方版)\\s*$",
    )

    /** 书名号前的是这些词就不是歌手（节目/开场白/标签）。 */
    private val ARTIST_DENY = Regex(
        "(?i)(官方|原创|完整|现场|合集|精选|歌单|系列|翻唱|教程|伴奏|动态|字幕|高清|无损|插曲|主题曲|原曲|作曲|作词|纯音乐|音乐|歌曲|片头|片尾|剪辑|混剪|直播|修复|电影|电视剧|动画|游戏|纪录片|综艺|4k|mv)",
    )

    /** 书名号前常见的「开场白」：…大声听 / …试听 / …欣赏，后面才是歌手。 */
    private val LISTEN_PREFIX = Regex("^.*(?:听|欣赏)\\s*")

    private val TAIL_VERB = Regex("(?i)\\s*(?:演唱|翻唱|原唱|cover|feat\\.?|ft\\.?)\\s*$")
    private const val TRIM_CHARS = " \t-—–|｜_:：·~～!！、,，"

    fun pre(raw: String): String {
        var s = TAG.replace(raw, "")
        for ((k, v) in ENT) s = s.replace(k, v)
        return s.replace('\u00A0', ' ').trim()
    }

    fun infer(title: String, desc: String, upName: String = ""): Result {
        val t = pre(title)
        val d = pre(desc)

        var song = ""
        var artist = ""
        var confident = false

        // 1) 简介标签（最强证据）
        SONG_LABEL.find(d)?.groupValues?.getOrNull(1)?.let { v ->
            val s = cleanSong(v)
            if (s.isNotBlank()) { song = s; confident = true }
        }
        ARTIST_LABEL.find(d)?.groupValues?.getOrNull(1)?.let { v ->
            val a = cleanArtist(v)
            if (a.isNotBlank()) artist = a
        }

        // 2) 标题里的书名号 = 歌名
        val quote = pickQuoted(t)
        if (song.isBlank() && quote != null) {
            val s = cleanSong(quote.groupValues[1])
            if (s.isNotBlank()) {
                song = s
                confident = true
                // 简介里写法大小写更准（susan说 → Susan说）就沿用简介的
                descQuoteVariant(d, s)?.let { song = it }
            }
        }

        // 3) 歌手：书名号前的「…听 歌手」，再试书名号后的「- 歌手」
        if (artist.isBlank() && quote != null) {
            artist = artistBefore(t, quote.range.first) ?: artistAfter(t, quote.range.last + 1).orEmpty()
        }

        // 4) 没有书名号 → 拆「A - B」，用简介里的《》判断哪边是歌名
        val parts = splitTitle(t)
        if (parts.size >= 2) {
            val left = cleanPart(parts[0])
            val right = cleanPart(parts[1])
            if (song.isBlank() && left.isNotBlank() && right.isNotBlank()) {
                val hints = descSongHints(d)
                val rightHit = hints.any { matches(right, it) }
                val leftHit = hints.any { matches(left, it) }
                when {
                    rightHit && !leftHit -> {
                        song = right
                        if (artist.isBlank()) artist = left
                        confident = true
                    }
                    leftHit && !rightHit -> {
                        song = left
                        if (artist.isBlank()) artist = right
                        confident = true
                    }
                    else -> {
                        // 没有简介证据：左段以【…】/[…] 标签开头 → 搬运号常见的「【4K修复】歌手 - 歌名 MV」，
                        // 否则按「歌名 - 歌手」的常规写法。
                        val rawLeft = parts[0].trimStart()
                        val tagFirst = rawLeft.startsWith("【") || rawLeft.startsWith("[") ||
                            rawLeft.startsWith("（") || rawLeft.startsWith("(")
                        if (tagFirst) {
                            song = right
                            if (artist.isBlank()) artist = left
                        } else {
                            song = left
                            if (artist.isBlank()) artist = right
                        }
                    }
                }
            } else if (artist.isBlank() && right.isNotBlank()) {
                // 歌名已从书名号拿到，横杠右边那段就是歌手
                artist = right
            }
        }

        // 5) 兜底：清洗后的整串当歌名；歌手回落 UP 主
        if (song.isBlank()) song = cleanSong(TitleClean.songTitle(t)).ifBlank { cleanSong(t) }
        if (song.isBlank()) song = t
        if (artist.isBlank()) artist = upName.trim()
        return Result(song, artist.trim(), confident)
    }

    // ---------------------------------------------------------------- 书名号

    /** 取标题里第一个「像歌名」的书名号；「电影《X》」「《X》OST」跳过。 */
    private fun pickQuoted(t: String): MatchResult? {
        val all = QUOTED.findAll(t).toList()
        if (all.isEmpty()) return null
        var firstUsable: MatchResult? = null
        for (m in all) {
            val inner = m.groupValues[1].trim()
            if (inner.isBlank()) continue
            if (firstUsable == null) firstUsable = m
            val after = t.substring(m.range.last + 1)
            val before = t.substring(0, m.range.first)
            if (WORK_AFTER.containsMatchIn(after.trimStart()) || WORK_BEFORE.containsMatchIn(before)) continue
            return m
        }
        return firstUsable
    }

    /** 简介里书名号内的同名写法（忽略大小写），保留它的大小写/标点。 */
    private fun descQuoteVariant(d: String, song: String): String? {
        if (d.isEmpty()) return null
        for (m in QUOTED.findAll(d).take(6)) {
            val v = m.groupValues[1].trim()
            if (v.equals(song, ignoreCase = true)) return v
        }
        return null
    }

    /** 简介里书名号（去掉尾部质量词）= 判断横杠方向 / 验证歌名的提示。 */
    private fun descSongHints(d: String): List<String> {
        if (d.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        for (m in QUOTED.findAll(d).take(6)) {
            val v = cleanSong(m.groupValues[1])
            if (v.isNotBlank() && v.length <= 40) out.add(v)
        }
        return out
    }

    private fun matches(side: String, hint: String): Boolean {
        if (side.isBlank() || hint.isBlank()) return false
        if (side.equals(hint, ignoreCase = true)) return true
        return hint.length >= 2 && side.length >= 2 &&
            (side.contains(hint, ignoreCase = true) || hint.contains(side, ignoreCase = true))
    }

    // ---------------------------------------------------------------- 歌手

    /** 书名号前：「【4K修复】陶喆《susan说》」→ 陶喆；「在百万豪装录音棚大声听 葛东琪」→ 葛东琪。 */
    private fun artistBefore(t: String, quoteStart: Int): String? {
        if (quoteStart <= 0) return null
        var p = TitleClean.clean(t.substring(0, quoteStart))
        p = LISTEN_PREFIX.replace(p, "")
        p = TAIL_VERB.replace(p, "")
        p = p.trim(*TRIM_CHARS.toCharArray())
        return p.takeIf { looksLikeArtist(it) }
    }

    /** 书名号后：「《The Other Side Of Paradise》- Glass Animals【Hi-Res】」→ Glass Animals。 */
    private fun artistAfter(t: String, from: Int): String? {
        if (from >= t.length) return null
        var tail = t.substring(from)
        // 注意：不能停在逗号——「Charlie Puth，Selena Gomez」这种多歌手是用逗号分开的
        tail = tail.takeWhile { it != '【' && it != '[' && it != '（' && it != '(' }
        tail = tail.trim(*TRIM_CHARS.toCharArray())
        if (tail.isEmpty()) return null
        tail = TitleClean.clean(tail)
        tail = TAIL_VERB.replace(tail, "")
        tail = tail.trim(*TRIM_CHARS.toCharArray())
        return tail.takeIf { looksLikeArtist(it) }
    }

    private fun looksLikeArtist(s: String): Boolean {
        if (s.isEmpty() || s.length > 40) return false
        if (s.contains('《') || s.contains('》')) return false
        return !ARTIST_DENY.containsMatchIn(s)
    }

    // ---------------------------------------------------------------- 清理

    /** 歌名只做轻量清理：去首尾空白/分隔符，去掉尾部粘着的「MV / 完整版 / 4K」等质量词。 */
    private fun cleanSong(raw: String): String {
        var v = raw.trim()
        var guard = 0
        while (guard++ < 3) {
            val nv = SONG_TAIL_NOISE.replace(v, "").trim(*TRIM_CHARS.toCharArray())
            if (nv == v) break
            v = nv
        }
        return v
    }

    private fun cleanArtist(raw: String): String {
        var v = TitleClean.clean(raw)
        v = TAIL_VERB.replace(v, "")
        return v.trim(*TRIM_CHARS.toCharArray())
    }

    /** 横杠左右两段各自清洗（去掉【4K顶级修复】这类纯质量标签）。 */
    private fun cleanPart(raw: String): String =
        TitleClean.clean(raw).trim(*TRIM_CHARS.toCharArray())

    /** 按 `-`/`—`/`|`/`｜` 拆；拆不出两段时再试 `_`。 */
    private fun splitTitle(t: String): List<String> {
        val sep = Regex("\\s*[-—–|｜]\\s*")
        val under = Regex("\\s*_\\s*")
        val onlySep = Regex("^[\\s\\-—–·|｜_]*$")
        var parts = sep.split(t).map { it.trim() }.filter { it.isNotBlank() && !onlySep.matches(it) }
        if (parts.size < 2) {
            parts = under.split(t).map { it.trim() }.filter { it.isNotBlank() && !onlySep.matches(it) }
        }
        return parts
    }
}
