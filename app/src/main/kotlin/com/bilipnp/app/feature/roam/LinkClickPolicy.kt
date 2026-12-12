package com.bilipnp.app.feature.roam

/**
 * 「链接可直接点击」的纯逻辑部分：从一段文本里找出可点击的 http(s) 链接。
 *
 * 宿主（哔哩哔哩）在视频简介、评论、动态、用户空间简介里把 URL 画成**灰色纯文本**，
 * 既没有 `URLSpan` 也没有 `MovementMethod`，长按只能复制。这里只负责"哪些区间是链接"，
 * 装 Span / 挂点击由 [LinkClickableFeature] 负责，判定逻辑与平台无关，可被 JVM 单测覆盖。
 */
internal object LinkClickPolicy {

    /** 超过这个长度的文本不扫（列表里偶见超长文案，避免在主线程上做无用正则）。 */
    const val MAX_SCAN = 8192

    /**
     * `http(s)://` 起头，遇到空白、尖括号、引号、反引号或中文标点即止。
     *
     * 中文正文里链接后面常直接跟中文（"看这个https://b23.tv/xxx很好笑"），
     * 所以不能只用 `\s` 断句；把 CJK 与全角标点都排除掉才能截干净。
     */
    private val URL = Regex(
        """(?i)https?://[^\s\u3000<>"'`\u4e00-\u9fff\u3001\u3002\uff0c\uff1b\uff1a\uff01\uff1f\uff08\uff09\u3010\u3011\u300a\u300b\u201c\u201d\u2018\u2019]+""",
    )

    /** 英文句末常见的悬挂标点：不属于 URL 本体。 */
    private val TRAILING = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '\'', '"')

    /** 太短的（`https://a.b`）不处理：多半是占位或误匹配。 */
    private const val MIN_LENGTH = 12

    fun find(text: CharSequence): List<IntRange> {
        if (text.isEmpty() || text.length > MAX_SCAN) return emptyList()
        if (!text.contains("http", ignoreCase = true)) return emptyList()
        val raw = text.toString()
        val out = ArrayList<IntRange>(2)
        for (match in URL.findAll(raw)) {
            var end = match.range.last
            while (end > match.range.first && raw[end] in TRAILING) end--
            if (end - match.range.first + 1 >= MIN_LENGTH) out.add(match.range.first..end)
        }
        return out
    }

    /** 只要这段文本里有一个可点击链接就返回 true（装 Span 前的快速判定）。 */
    fun hasLink(text: CharSequence): Boolean = find(text).isNotEmpty()
}
