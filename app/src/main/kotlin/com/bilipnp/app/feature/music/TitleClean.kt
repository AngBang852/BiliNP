package com.bilipnp.app.feature.music

/**
 * B 站视频标题清洗（纯逻辑，JVM 单测守护）。
 *
 * 用途：搜索歌词时把「【周杰伦】晴天 (官方MV 4K修复)」洗成「周杰伦 晴天」。
 * 只做保守替换：噪声词从列表里删，括号里若是噪声标签整段删、否则保留内容。
 */
internal object TitleClean {

    private val TAG_RE = Regex("<[^>]+>")
    private val BRACKET = Regex("[【\\[（(][^】\\]）)]*[】\\]）)]")
    private val SEP = Regex("[|｜_]+")
    private val SPACE = Regex("\\s+")

    private val ENTITIES = listOf(
        "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"",
        "&#39;" to "'", "&#x27;" to "'", "&apos;" to "'", "&nbsp;" to " ",
    )

    /** 按长度降序，先删长词（「官方MV」先于「MV」）。 */
    private val NOISE = listOf(
        "官方MV", "官方mv", "官方完整版", "官方版", "高清MV", "高音质", "无损音质", "无损",
        "杜比全景声", "Hi-Res", "hi-res", "HiRes", "沉浸声",
        "动态歌词", "滚动歌词", "滚动", "歌词版", "中文字幕", "现场版", "完整版", "纯享版", "纯享",
        "1080P", "1080p", "2160P", "2160p", "720P", "720p", "4K", "4k",
        "60帧", "120帧", "最高画质", "画质", "杜比视界", "HDR", "hdr", "无损音质",
        // 2026-12-28：搬运号常见的封装/音质标签（「【4K顶级修复】」「MV Flac无损音质封装！」）
        // 只放不会误伤英文歌名的词：APE/WAV/HQ/SQ 这类子串太常见（Shape、Wave、Square）不放。
        "顶级画质", "顶级", "封装", "Flac", "FLAC", "flac", "MP3", "mp3", "320K", "320k", "音质", "音源", "片源",
        "超清", "高清", "中字", "字幕", "歌词",
        "LIVE", "Live", "live", "翻唱", "伴奏", "原唱", "杜比",
        "MV", "mv", "1080", "60FPS", "60fps", "修复",
    )

    fun clean(raw: String): String {
        var s = raw
        s = TAG_RE.replace(s, "")
        for ((k, v) in ENTITIES) s = s.replace(k, v)
        s = s.replace('\u00A0', ' ').trim()
        // 括号里若是噪声标签（去噪后为空）整段删；【周杰伦】这种保留内容
        s = BRACKET.replace(s) { m ->
            var inner = m.value.substring(1, m.value.length - 1).trim()
            for (n in NOISE) inner = inner.replace(n, " ")
            inner = inner.replace(Regex("[\\s\\-_/|·]+"), " ").trim()
            if (inner.isEmpty()) "" else " $inner "
        }
        for (n in NOISE) s = s.replace(n, " ")
        s = SEP.replace(s, " ")
        s = s.replace(Regex("\\s+[-—–]\\s+"), " ")
        s = SPACE.replace(s, " ").trim()
        s = s.trim(' ', '-', '—', '–', '·', '：', ':', ',', '，', '!', '！', '~', '～')
        return s.ifBlank { raw.trim() }
    }

    /** 「歌名 - 歌手」里的分隔符（含无空格的 `-` / `–` / `—` / `|` / `｜` / `_`）。 */
    private val SONG_SPLIT = Regex("\\s*[-—–|｜_]\\s*")
    private val QUOTED = Regex("《([^》]{1,60})》")
    private val ONLY_NOISE = Regex("^[\\s\\-—–·|｜]*$")

    /** 只做「去 HTML / 实体 / 首尾空白」，保留分隔符，供拆歌名-歌手用。 */
    private fun pre(raw: String): String {
        var s = TAG_RE.replace(raw, "")
        for ((k, v) in ENTITIES) s = s.replace(k, v)
        return s.replace('\u00A0', ' ').trim()
    }

    /**
     * 从视频标题里猜歌名（只是兜底，展示优先用歌词源匹配到的曲名）。
     * 规则：优先《歌名》；其次「X - Y」左半；最后整串清洗。
     */
    fun songTitle(raw: String): String {
        val p = pre(raw)
        if (p.isBlank()) return raw.trim()
        QUOTED.find(p)?.groupValues?.getOrNull(1)?.trim()?.let { if (it.isNotBlank()) return it }
        val parts = SONG_SPLIT.split(p).map { clean(it).trim(' ', '|', '｜', '-', '—', '·') }
            .filter { it.isNotBlank() && !ONLY_NOISE.matches(it) }
        return parts.firstOrNull() ?: clean(p).trim(' ', '|', '｜', '-', '—', '·')
    }
    /** 从标题「X - Y」的 Y 猜歌手；Only 认 `-`/`—`（`｜` 在 B 站多用来挂标签，不是歌手）。 */
    fun songArtist(raw: String): String {
        val p = pre(raw)
        if (p.isBlank()) return ""
        val parts = DASH_SPLIT.split(p).map { clean(it).trim(' ', '|', '｜', '-', '—', '·') }
            .filter { it.isNotBlank() && !ONLY_NOISE.matches(it) }
        if (parts.size < 2) return ""
        val right = parts[1]
        // 右半太长基本是副标题（「全站最走心英文歌教程」），不当歌手
        return if (right.length <= 24) right else ""
    }

    private val DASH_SPLIT = Regex("\\s*[-—–]\\s*")
}
