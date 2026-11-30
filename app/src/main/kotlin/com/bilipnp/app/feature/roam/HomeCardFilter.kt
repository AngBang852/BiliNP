package com.bilipnp.app.feature.roam

/**
 * 首页推荐关键词/阈值过滤 —— **纯判定引擎**，无 Android 依赖。
 *
 * 语义独立重写自 BiliRoamingX `PegasusPatch.java:193-227 / 786-866`：
 * - 类型：`cardGoto` / `cardType` / `goTo` 任一包含配置的类型串即命中
 *   （`"av"` + `cannot_play` 特例本引擎不涉及 —— 那需要宿主播放器状态）；
 * - 低播放：阈值 0 = 关；封面角标文本解析不出播放数（-1）不判；
 * - 时长：上下限都为 0 = 关；上限命中或下限未达即过滤 ——
 *   ★ 与上游一致：**duration 缺失（0）会被"下限"过滤掉**，这是上游既有行为，
 *   本引擎原样保留并在测试中固化，改动需连带上游一起评估；
 * - 关键词：普通模式 = 包含集合任一子串；正则模式 = 任一 Pattern find；
 *   **非法正则跳过**（compile 失败不生效，不抛出）；
 * - UP 名 / 分类 / 分区：集合包含；UID：数值包含。
 *
 * 判定失败的一律不过滤（宁漏勿误杀，与 [AdFilter] 同一纪律）。
 * 宿主卡字段（JSON 键）的映射属锚点审计范围，本引擎只吃中立 [CardFacts]。
 */
object HomeCardFilter {

    /** 一次过滤的全部配置。0 值 = 对应维度关闭。 */
    data class Config(
        val filterTypes: Set<String> = emptySet(),
        /** 时长范围（秒）：null = 不过滤；区间外命中即移除（用户 2026-10-19 定案）。 */
        val durationRange: HomeRangeFilter.Range? = null,
        /** 播放量范围：null = 不过滤。 */
        val playRange: HomeRangeFilter.Range? = null,
        /** 评论数范围：null = 不过滤。 */
        val commentRange: HomeRangeFilter.Range? = null,
        /** 点赞数范围：null = 不过滤（2026-10-22 用户新增）。 */
        val likeRange: HomeRangeFilter.Range? = null,
        val titleKeywords: Set<String> = emptySet(),
        val titleRegex: Boolean = false,
        val reasonKeywords: Set<String> = emptySet(),
        val reasonRegex: Boolean = false,
        val upNames: Set<String> = emptySet(),
        val upRegex: Boolean = false,
        val uids: Set<Long> = emptySet(),
        val categories: Set<String> = emptySet(),
        val channels: Set<String> = emptySet(),
    )

    /** 中立卡片事实 —— 由钩层从宿主卡对象抽取，键名映射不在本引擎。 */
    data class CardFacts(
        val cardGoto: String? = null,
        val cardType: String? = null,
        val goTo: String? = null,
        val title: String? = null,
        val reason: String? = null,
        val upName: String? = null,
        val uid: Long = 0L,
        val coverLeftText: String? = null,
        /** 封面右侧角标（评论/弹幕数），用于「按评论数过滤」。 */
        val coverRightText: String? = null,
        /** 播放参数里的时长（秒）；缺失 = 0（上游 fakeDuration 语义）。 */
        val durationSec: Int = 0,
        /** 点赞数（`three_point_v4.like_button.count`）；缺失 = -1（不参与判定）。 */
        val likeCount: Long = -1L,
        val category: String? = null,
        val channel: String? = null,
    )

    /**
     * 编译关键词集；正则模式跳过非法表达式（不抛出）。普通模式返回空表。
     *
     * ★ 2026-11-08 审核 L-2：编译走 [com.bilipnp.app.core.util.RegexCache]。
     * 首页每来一批卡片就会调一次这里，同一批关键词没必要一遍遍重新解析。
     */
    fun compile(keywords: Set<String>, regexMode: Boolean): List<Regex> {
        if (!regexMode) return emptyList()
        return keywords.mapNotNull { kw ->
            com.bilipnp.app.core.util.RegexCache.compile(kw)
        }
    }

    /** 播放数解析：支持 `12345` / `1.2万` / `3亿` 等常见角标格式；解析不出返回 -1。 */
    fun toPlayCount(text: String?): Long {
        if (text.isNullOrEmpty()) return -1L
        val clean = text.trim().removeSuffix("播放").trim()
        val multiplier = when {
            clean.endsWith("万") -> 10_000L
            clean.endsWith("亿") -> 100_000_000L
            else -> 1L
        }
        val number = if (multiplier == 1L) clean else clean.dropLast(1)
        val v = number.toDoubleOrNull() ?: return -1L
        if (v < 0) return -1L
        return (v * multiplier).toLong()
    }

    /** 文本关键词/正则命中；null 文本不命中。 */
    fun matchesAny(text: String?, keywords: Set<String>, regexes: List<Regex>): Boolean {
        if (text.isNullOrEmpty()) return false
        if (regexes.isNotEmpty()) return regexes.any { it.containsMatchIn(text) }
        return keywords.any { it.isNotEmpty() && text.contains(it, ignoreCase = false) }
    }

    /**
     * 类型 token 的边界匹配：`ad` 命中 `ad_web_s`，但 `mall` **不命中** `small_cover_v2`。
     * 先整体相等，再按分隔符分词逐段相等；不做任意子串匹配。
     */
    fun typeTokenMatch(field: String?, token: String): Boolean {
        if (field.isNullOrEmpty() || token.isEmpty()) return false
        if (field == token) return true
        val parts = field.split('_', '-', '/', ':', '.', ' ')
        return parts.any { it == token }
    }

    /** 主判定：true = 该卡片应被过滤。 */
    fun shouldFilter(facts: CardFacts, config: Config, regexes: CompiledRegexes): Boolean {
        // 类型匹配（cardGoto / cardType / goTo 任一命中配置串）。
        // 2026-11-30 修正：不能裸 contains —— `mall` 会命中 `small_cover_v2`（sMALL），
        // 导致整页普通视频被误删。改为按 `_ / - : .` 分词后的整段相等。
        val typeMatched = config.filterTypes.any { type ->
            typeTokenMatch(facts.cardGoto, type) ||
                typeTokenMatch(facts.cardType, type) ||
                typeTokenMatch(facts.goTo, type)
        }
        if (typeMatched) return true

        // 区间三道（用户 2026-10-19 定案：开关 + 上限/下限，范围外命中即移除）
        // 时长 0/缺失属于「读不出来」，不参与判定（见类注释的改判说明）。
        if (facts.durationSec > 0 && !HomeRangeFilter.keep(facts.durationSec.toLong(), config.durationRange)) {
            return true
        }
        if (!HomeRangeFilter.keep(toPlayCount(facts.coverLeftText), config.playRange)) return true
        if (!HomeRangeFilter.keep(toPlayCount(facts.coverRightText), config.commentRange)) return true
        if (config.likeRange != null && !HomeRangeFilter.keep(facts.likeCount, config.likeRange)) return true

        // 标题 / 推荐理由 / UP 名
        if (matchesAny(facts.title, config.titleKeywords, regexes.title)) return true
        if (matchesAny(facts.reason, config.reasonKeywords, regexes.reason)) return true
        if (matchesAny(facts.upName, config.upNames, regexes.up)) return true

        // UID / 分类 / 分区
        if (facts.uid != 0L && facts.uid in config.uids) return true
        if (facts.category != null && facts.category in config.categories) return true
        if (facts.channel != null && facts.channel in config.channels) return true

        return false
    }

    /** 预编译的正则缓存（配置变更时重建）。 */
    class CompiledRegexes(
        title: List<Regex> = emptyList(),
        reason: List<Regex> = emptyList(),
        up: List<Regex> = emptyList(),
    ) {
        val title: List<Regex> = title
        val reason: List<Regex> = reason
        val up: List<Regex> = up

        companion object {
            val NONE = CompiledRegexes()
        }
    }

    /**
     * 视频下方推荐列表（`Relate`）的关键词过滤 ——
     * 「同时应用于视频下方推荐」开关（`roam.home.also_relate`，上游 checkbox 语义）。
     *
     * relate 域只应用**标题关键词/正则**这一个维度（保守）：
     * relate proto 没有 pegasus 卡的封面角标/推荐理由，低播放/时长/UID 维度
     * 需要另做字段核验（`Relate.getStat()` 未验），不验不上。
     * null/空标题不命中（宁漏勿误杀）。
     */
    fun shouldFilterRelate(title: String?, config: Config, regexes: CompiledRegexes): Boolean =
        matchesAny(title, config.titleKeywords, regexes.title)
}
