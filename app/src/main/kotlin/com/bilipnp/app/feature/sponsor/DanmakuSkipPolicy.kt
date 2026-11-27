package com.bilipnp.app.feature.sponsor

/**
 * **弹幕空降**的纯逻辑（2026-11-01 第二批，对齐上游 `enableDanmakuSkip` /
 * `enableAutoSkipDanmakuSkip` / `danmakuOffsetMatchingRegexPattern`）。
 *
 * ## 为什么这个功能只在 B 站有意义
 *
 * B 站观众习惯在弹幕里刷「空降 03:20」「正片 05:12」「前方高能 12:30」——
 * 这是**社区自发的章节标记**，SponsorBlock 生态里没有对应概念（YouTube 没有弹幕）。
 * 上游客户端把它做成了开关，本模块跟着补。
 *
 * ## 口径（与上游一致的部分 / 刻意偏离的部分）
 *
 * **一致**：只在播放开始时跳**一次**；跳的目标是弹幕里被最多人提到的那个时间点
 * （多人重复说明可信）；已经有人工/服务端片段覆盖的位置不跳（服务端数据优先）。
 *
 * **偏离（如实记录）**：
 * 1. 上游可以用「偏移量」弹幕（`danmakuOffsetMatchingRegexPattern`，匹配「右滑5下」这类）
 *    去修正时间点，本模块**不做** —— 那个正则依赖播放器手势层，7.4.0 侧没有可靠锚点；
 * 2. 上游会持续监听新弹幕（分页加载），本模块只看**首屏**那批（`dmSegMobile` 的前几段），
 *    因为后续分页要等用户拖进度条才会请求，那时再跳会打断观看。
 */
internal object DanmakuSkipPolicy {

    /** 一条弹幕能给出的「跳转目标」。 */
    data class Hint(val toMs: Long, val text: String)

    /**
     * 命中关键词：这些词后面跟时间点才算「空降提示」。
     *
     * 为什么要关键词而不是「文本里含 mm:ss 就认」：
     * 弹幕里出现时间点极多（「这歌 3:45 开始好听」「2:30 那个是谁」），
     * 不加关键词会把整片弹幕当成跳转指令，跳得到处飞。
     *
     * ⚠ **「开始」单独不算**（2026-11-01 单测抓到的误伤）：
     * 「这歌 3:45 开始好听」这种句子会被当成空降指令。只认**成词**的「正片开始」。
     */
    private val KEYWORDS = listOf(
        "空降", "正片开始", "正片在", "前方高能", "直达", "跳到", "开幕",
    )

    /** 单个时间点：`03:20` / `1:02:30` / `03分20秒`。 */
    private val TIME_RE = Regex(
        """(?:(\d{1,2}):)?(\d{1,2}):(\d{2})|(\d{1,3})\s*分\s*(\d{1,2})\s*秒""",
    )

    /**
     * 从一条弹幕里抽出跳转目标；不是「空降提示」返回 null。
     *
     * @param content 弹幕正文（`DanmakuElem.getContent()`）
     */
    fun hintOf(content: String?): Hint? {
        val text = content?.trim().orEmpty()
        if (text.isEmpty() || text.length > 120) return null
        if (KEYWORDS.none { text.contains(it) }) return null
        val m = TIME_RE.find(text) ?: return null
        val ms = toMs(m) ?: return null
        // 0 秒附近没有意义（那是视频开头，跳过去等于没跳）
        if (ms < MIN_TARGET_MS) return null
        return Hint(ms, text)
    }

    private fun toMs(m: MatchResult): Long? {
        val g = m.groupValues
        return when {
            // 冒号形态：g[1] 小时可选，g[2] 分，g[3] 秒
            g[2].isNotEmpty() && g[3].isNotEmpty() -> {
                val h = g[1].toLongOrNull() ?: 0L
                val min = g[2].toLongOrNull() ?: return null
                val sec = g[3].toLongOrNull() ?: return null
                if (sec > 59) return null
                ((h * 60 + min) * 60 + sec) * 1000L
            }
            // 「x分y秒」形态
            g[4].isNotEmpty() && g[5].isNotEmpty() -> {
                val min = g[4].toLongOrNull() ?: return null
                val sec = g[5].toLongOrNull() ?: return null
                if (sec > 59) return null
                (min * 60 + sec) * 1000L
            }
            else -> null
        }
    }

    /**
     * 从整批弹幕里挑出**最可信**的跳转点。
     *
     * 规则：同一目标被提到越多越可信；票数相同时取**更早**的目标
     * （「空降 0:15」比「空降 45:00」更可能是「正片开始」）。
     *
     * @return 没有可用提示返回 null
     */
    fun bestTarget(contents: List<String?>): Hint? {
        val counts = LinkedHashMap<Long, Int>()
        val samples = LinkedHashMap<Long, String>()
        for (c in contents) {
            val h = hintOf(c) ?: continue
            counts[h.toMs] = (counts[h.toMs] ?: 0) + 1
            samples.putIfAbsent(h.toMs, h.text)
        }
        if (counts.isEmpty()) return null
        val best = counts.entries.sortedWith(
            compareByDescending<Map.Entry<Long, Int>> { it.value }.thenBy { it.key },
        ).first()
        return Hint(best.key, samples[best.key].orEmpty())
    }

    /** 低于这个目标就不跳（跳过去等于没跳）。 */
    const val MIN_TARGET_MS = 5_000L

    /** 毫秒 → `mm:ss`（提示文案用）。 */
    fun formatTime(ms: Long): String {
        val total = (ms.coerceAtLeast(0L) / 1000L)
        return "%d:%02d".format(total / 60, total % 60)
    }

    /**
     * 本视频的弹幕空降目标（供 `SponsorFeature` 在播放开始时消费一次）。
     *
     * 只在内存里按 cid 记 —— 弹幕是每 P 独立的，跨 P 复用会跳错位置。
     */
    private val targets = java.util.concurrent.ConcurrentHashMap<Long, Hint>()

    fun remember(cid: Long, contents: List<String?>) {
        if (cid <= 0L) return
        val hint = bestTarget(contents) ?: return
        targets.putIfAbsent(cid, hint)
    }

    /** 取走某 P 的目标（**取走即删**，保证只跳一次）。 */
    fun take(cid: Long): Hint? = targets.remove(cid)

    fun clear() = targets.clear()
}
