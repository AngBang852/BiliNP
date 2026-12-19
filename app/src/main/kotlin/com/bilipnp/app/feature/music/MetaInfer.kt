package com.bilipnp.app.feature.music

/**
 * 从视频标题 + 简介里识别「歌名 / 歌手」（2026-12-19）。
 *
 * 纯逻辑，JVM 单测守护。识别顺序：
 * 1. 简介里的显式标签：`歌名：xxx`、`歌手：xxx`、`原唱：xxx`、`翻唱：xxx`、`曲名：xxx`；
 * 2. 标题里的书名号：《歌名》/「歌名」/『歌名』；
 * 3. 标题按 `-` / `—` / `|` / `｜` / `_` 拆两段，短的一段当歌手；
 * 4. 都失败就退回 [TitleClean.songTitle]（清洗后的整串），歌手留空。
 *
 * 识别只是「建议」：用户可在播放页手动改（手动值优先，且不再被自动匹配覆盖）。
 */
internal object MetaInfer {

    data class Result(val title: String, val artist: String)

    private val TAG = Regex("<[^>]+>")
    private val ENT = listOf(
        "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"",
        "&#39;" to "'", "&#x27;" to "'", "&apos;" to "'", "&nbsp;" to " ",
    )
    private val SONG_LABEL = Regex("(?:歌名|歌曲|曲名|音乐名|BGM|bgm)\\s*[:：]\\s*([^\\n\\r]{1,60})")
    private val ARTIST_LABEL = Regex(
        "(?:歌手|原唱|演唱|翻唱|作者|艺人|Artist|artist|Cover|cover)\\s*[:：]\\s*([^\\n\\r]{1,40})",
    )
    private val QUOTED = Regex("[《「『]([^》」』]{1,60})[》」』]")
    private val SPLIT = Regex("\\s*[-—–|｜]\\s*")
    private val UNDERSCORE = Regex("\\s*_\\s*")
    private val NOISE_HINT = Regex(
        "(?i)(官方|MV|完整|现场|live|歌词|伴奏|翻唱|教程|合集|纯享|版|4K|1080|高清|无损|混剪|动态)",
    )
    private val ONLY_SEP = Regex("^[\\s\\-—–·|｜_]*$")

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

        // 1) 简介标签
        SONG_LABEL.find(d)?.groupValues?.getOrNull(1)?.trim()?.let { v ->
            if (v.isNotBlank()) song = TitleClean.clean(v)
        }
        ARTIST_LABEL.find(d)?.groupValues?.getOrNull(1)?.trim()?.let { v ->
            if (v.isNotBlank()) artist = TitleClean.clean(v)
        }

        // 2) 标题里的书名号/引号
        if (song.isBlank()) {
            QUOTED.find(t)?.groupValues?.getOrNull(1)?.trim()?.let { v ->
                if (v.isNotBlank()) song = TitleClean.clean(v)
            }
        }

        // 3) 标题拆「A - B」
        val parts = splitTitle(t)
        if (artist.isBlank() && parts.size >= 2) {
            val left = parts[0]
            val right = parts[1]
            val leftQuoted = QUOTED.containsMatchIn(left)
            val rightQuoted = QUOTED.containsMatchIn(right)
            if (rightQuoted && !leftQuoted) artist = left
            else if (leftQuoted && !rightQuoted && right.length <= 24 && !NOISE_HINT.containsMatchIn(right)) artist = right
        }
        if (song.isBlank() && parts.size >= 2) {
            val left = parts[0]
            val right = parts[1]
            val leftQuoted = QUOTED.containsMatchIn(left)
            val rightQuoted = QUOTED.containsMatchIn(right)
            val rightLooksNoise = NOISE_HINT.containsMatchIn(right)
            when {
                rightQuoted && !leftQuoted -> { song = stripQuotes(right); if (artist.isBlank()) artist = left }
                leftQuoted -> { song = stripQuotes(left); if (artist.isBlank() && !rightLooksNoise) artist = right }
                right.length <= 24 && !rightLooksNoise -> { song = left; if (artist.isBlank()) artist = right }
                else -> song = left
            }
        }
        if (song.isBlank()) song = TitleClean.clean(parts.firstOrNull() ?: t)
        if (song.isBlank()) song = TitleClean.clean(t).ifBlank { t }
        if (artist.isBlank() && parts.size >= 2 && !QUOTED.containsMatchIn(t)) {
            val right = parts[1]
            if (right.length <= 24 && !NOISE_HINT.containsMatchIn(right)) artist = right
        }
        if (artist.isBlank()) artist = upName.trim()
        // 去掉歌手两边的噪声词（「Taylor Swift 官方」→「Taylor Swift」）
        artist = TitleClean.clean(artist).ifBlank { artist }
        // 歌名如果还带括号噪声，再洗一遍
        song = TitleClean.clean(song).ifBlank { song }
        return Result(song, artist)
    }

    private fun stripQuotes(s: String): String =
        QUOTED.replace(s) { it.groupValues[1] }.trim()

    /** 按 `-`/`—`/`|`/`｜` 拆；拆不出两段时再试 `_`。 */
    private fun splitTitle(t: String): List<String> {
        var parts = SPLIT.split(t).map { it.trim() }.filter { it.isNotBlank() && !ONLY_SEP.matches(it) }
        if (parts.size < 2) {
            parts = UNDERSCORE.split(t).map { it.trim() }.filter { it.isNotBlank() && !ONLY_SEP.matches(it) }
        }
        return parts
    }
}
