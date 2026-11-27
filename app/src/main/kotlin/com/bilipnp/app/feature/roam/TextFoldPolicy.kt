package com.bilipnp.app.feature.roam

/**
 * 文本折叠纯逻辑（2026-10-16，对齐 BiliRoamingX
 * `integrations/.../patches/TextFoldPatch.java` + `Constants.java`）。
 *
 * 上游语义（逐字翻译）：
 * ```
 * getCommentMaxLines(orig) = if (cfg != 6) cfg else orig
 * getDynMaxLines(orig)     = if (orig == 4 && cfg != 4) cfg else orig
 * getDynLinesToAll(orig)   = if (cfg != 10) cfg else orig
 * ```
 * 三个默认值与宿主一致（`DEF_COMMENT_MAX_LINES = 6` / `DEF_DYN_MAX_LINES = 4` /
 * `DEF_DYN_LINES_TO_ALL = 10`）——**值等于默认即「不介入」**，原值透传。
 *
 * [dynMaxLines] 多一个 `original == DEF_DYN_MAX_LINES` 前置条件，是上游故意的：动态文本
 * 在新版本里可能自己改行数，只覆盖仍停留在默认值的那些实例。
 */
internal object TextFoldPolicy {

    /** 宿主 `Constants.DEF_COMMENT_MAX_LINES`。 */
    const val DEF_COMMENT_MAX_LINES = 6

    /** 宿主 `Constants.DEF_DYN_MAX_LINES`。 */
    const val DEF_DYN_MAX_LINES = 4

    /** 宿主 `Constants.DEF_DYN_LINES_TO_ALL`。 */
    const val DEF_DYN_LINES_TO_ALL = 10

    /** 评论最大行数（`ReplyControl#getMaxLine()` 的返回值）。 */
    fun commentMaxLines(original: Long, configured: Int): Long =
        if (configured != DEF_COMMENT_MAX_LINES) configured.toLong() else original

    /** 动态文本最大行数（`EllipsizingTextView#setMaxLines(int)` 的入参）。 */
    fun dynMaxLines(original: Int, configured: Int): Int =
        if (original == DEF_DYN_MAX_LINES && configured != DEF_DYN_MAX_LINES) configured else original

    /** 动态文本「展开全文」阈值行数（`EllipsizingTextView#setLineToAllCount(int)` 的入参）。 */
    fun dynLinesToAll(original: Int, configured: Int): Int =
        if (configured != DEF_DYN_LINES_TO_ALL) configured else original
}
