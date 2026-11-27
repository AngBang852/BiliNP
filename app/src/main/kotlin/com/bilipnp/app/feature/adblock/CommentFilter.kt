package com.bilipnp.app.feature.adblock

/**
 * 评论过滤纯逻辑（哔哩漫游 B 类批1，2026-10-13）。
 *
 * 锚点实测（classes13 dexdump）：
 * - `ReplyMoss.mainList(MainListReq) -> MainListReply{replies_, topReplies_}`
 * - `ReplyMoss.dialogList(DialogListReq) -> DialogListReply{replies_}`
 * - `ReplyMoss.previewList(PreviewListReq) -> PreviewListReply{replies_}`
 * - 每条 `ReplyInfo.getContent().getMessage()` 是评论文本；
 *   `ReplyInfo.getMember().getLevel()` 是用户等级（J）。
 *
 * 判定纪律与 [AdFilter] 一致：判定失败 / 输入为空 → 不过滤（宁可漏放不可误杀）。
 */
object CommentFilter {

    /**
     * @token：@ + 连续的「字母/数字/下划线/常用汉字」。
     *
     * 故意不含标点：`"@某人，你好"` 里的逗号不是昵称的一部分——若用 `@\S+`
     * 会把后面的正文一起吃掉，造成误杀。残留的标点/URL 使评论**保留**（从严）。
     */
    private val AT_TOKEN = Regex("@[\\w\\u4e00-\\u9fa5]+")

    /**
     * 「只含@的评论」：把 @token 全部去掉后没有可见内容。
     * - `"@某人"` → true
     * - `"@某人 你好"` → false（还有正文）
     * - `"@某人。"` → false（句号残留 → 保留，从严不误杀）
     * - null / 空白串 → false（没有评论内容的不算“只含@”）
     */
    fun isOnlyAtMessage(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return AT_TOKEN.replace(message, "").isBlank()
    }

    /**
     * 关键词命中。
     * - plain 模式：不区分大小写的包含匹配；
     * - regex 模式：逐条按正则解释，**非法正则跳过不抛**；
     * - 空关键词集 / 空评论 → 不命中。
     *
     * ★ 2026-11-08 审核修复 L-2：
     * 1. `Regex(kw)` 从"每条评论 × 每个关键词"改成走 [RegexCache] —— 旧实现是
     *    列表刷新时的纯浪费；
     * 2. 正则模式**先截断输入**。用户正则由 `adblock.comment.regex` 开启后原样执行，
     *    而 Kotlin 的 `Regex` **没有超时**：`(a+)+$` 这类模式在长文本上会灾难性回溯，
     *    这条链路又跑在宿主回调线程上（可能是主线程）。B 站评论上限 1000 字，
     *    这里取 2048 作安全余量 —— 对真实数据不会有任何行为变化。
     */
    fun matchesKeyword(message: String?, keywords: Set<String>, regexMode: Boolean): Boolean {
        if (message.isNullOrEmpty() || keywords.isEmpty()) return false
        val subject = if (regexMode && message.length > MAX_REGEX_INPUT) {
            message.substring(0, MAX_REGEX_INPUT)
        } else {
            message
        }
        for (kw in keywords) {
            if (kw.isBlank()) continue
            if (regexMode) {
                val re = com.bilipnp.app.core.util.RegexCache.compile(kw) ?: continue
                if (re.containsMatchIn(subject)) return true
            } else {
                if (message.contains(kw, ignoreCase = true)) return true
            }
        }
        return false
    }

    /** 正则模式的输入上限（见 [matchesKeyword] 的说明）。 */
    private const val MAX_REGEX_INPUT = 2048

    /**
     * 等级过滤：作者等级低于阈值即过滤。
     * [threshold] <= 0 = 关闭；[authorLevel] < 0 表示等级取不到 → 保留（fail-open）。
     */
    fun isBelowLevel(authorLevel: Long, threshold: Int): Boolean =
        threshold > 0 && authorLevel >= 0 && authorLevel < threshold

    // ---- 带货评论（上游 `ReplyListBase.needRemove(goods=…)`，2026-10-16） ----------------

    /**
     * 评论里的一个 URL 探测结果（由调用方从 `ReplyInfo.content.urlsMap` 反射读出）。
     *
     * 只带**判定所需的四个值**，把反射留在调用方 —— 这样纯逻辑可单测，
     * 也符合本文件「判定失败 → 不过滤」的纪律。
     */
    data class UrlProbe(
        val appUrlSchema: String?,
        val hasExtra: Boolean,
        val goodsCmControl: Long,
        val goodsItemId: Long,
        val goodsPrefetchedCacheEmpty: Boolean,
    )

    /** 上游 `ReplyListBase.kt:61` 的常量，逐字照抄。 */
    const val GOODS_URL_PREFIX = "https://gaoneng.bilibili.com/tetris"

    /**
     * 单条评论是否带货（上游判据逐字翻译，`ReplyListBase.kt:62-67`）：
     * ```
     * message.contains(goodsUrlPrefix)
     *   || urls.any { (url.hasExtra() && (extra.goodsCmControl == 1L
     *                                    || extra.goodsItemId != 0L
     *                                    || extra.goodsPrefetchedCache.isNotEmpty()))
     *                 || url.appUrlSchema.startsWith(goodsUrlPrefix) }
     * ```
     * 空 message + 空 probes → false（不过滤，fail-open）。
     */
    fun isGoodsComment(message: String?, probes: List<UrlProbe>): Boolean {
        if (!message.isNullOrEmpty() && message.contains(GOODS_URL_PREFIX)) return true
        for (p in probes) {
            if (p.hasExtra &&
                (p.goodsCmControl == 1L || p.goodsItemId != 0L || !p.goodsPrefetchedCacheEmpty)
            ) return true
            if (!p.appUrlSchema.isNullOrEmpty() && p.appUrlSchema.startsWith(GOODS_URL_PREFIX)) return true
        }
        return false
    }

    /** 单条评论是否过滤（关键词 ∪ 只含@ ∪ 等级 ∪ 带货）。 */
    fun shouldDrop(
        message: String?,
        keywords: Set<String>,
        regexMode: Boolean,
        onlyAt: Boolean,
        authorLevel: Long = -1L,
        levelThreshold: Int = 0,
        goods: Boolean = false,
        probes: List<UrlProbe> = emptyList(),
    ): Boolean {
        if (matchesKeyword(message, keywords, regexMode)) return true
        if (onlyAt && isOnlyAtMessage(message)) return true
        if (isBelowLevel(authorLevel, levelThreshold)) return true
        if (goods && isGoodsComment(message, probes)) return true
        return false
    }

    // ---- 评论氛围反馈（上游 `ReplyMainList.kt:50`，2026-10-16） --------------------------

    /**
     * 上游 `if (Settings.BlockCommentFeedback() && reply.qoe.type == 3) reply.clearQoe()`
     * 里的魔法值：`QoeType` 3 = 氛围反馈弹层。
     */
    const val QOE_TYPE_FEEDBACK = 3

    /**
     * 是否属于要清掉的氛围反馈 qoe。
     *
     * [typeValue] 取 `qoe.getTypeValue()`（proto3 原始值）优先，取不到时由调用方传枚举
     * ordinal；两者都拿不到时传 -1 → false（fail-open，不误清）。
     */
    fun isFeedbackQoe(typeValue: Int): Boolean = typeValue == QOE_TYPE_FEEDBACK
}
