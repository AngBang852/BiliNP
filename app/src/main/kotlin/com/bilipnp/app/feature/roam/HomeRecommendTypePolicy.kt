package com.bilipnp.app.feature.roam

/**
 * 「按类型过滤」—— 首页推荐卡的类型清单与展开规则（对应上游 `customize_home_recommend`）。
 *
 * ## 上游逐字取证
 *
 * - 设置项：`biliroaming_setting_filter_home_by_type.xml` 的 `CheckBoxGroupPreference`
 *   （key = `customize_home_recommend`），entries/values 见 `_upstream/settings-xml/arrays.xml`：
 *   `biliroaming_home_recommend_entries` / `biliroaming_home_recommend_values`（16 项）；
 * - 展开表：`PegasusPatch.java` 的 `filterTypesMap`（逐字抄在本文件 [TOKENS]）；
 * - 判定：`getFilterTypes()` 把勾选项展开成宿主卡上的 token 列表，再用
 *   「`card_goto` / `card_type` / `goto` 任一 **contains** token」判定（见 [HomeCardFilter.shouldFilter]）。
 *
 * ## 语义（与底栏/顶部标签统一）
 *
 * **勾选 = 隐藏**，默认一个都不勾 = 不过滤。存储键 `roam.home.types`（换行分隔，
 * 存上游那 16 个 **value**，不是展开后的 token —— 这样菜单回显与上游设置一致）。
 *
 * 兼容：老配置里若直接写了 token（例如 `live` / `article`），解析时**原样保留**参与匹配，
 * 不会因为这次改造失效。
 */
internal object HomeRecommendTypePolicy {

    /** 上游键名，仅作审计取证。 */
    internal const val UPSTREAM_KEY = "customize_home_recommend"

    /** 本模块存储键（[HomeFilterConfig.KEY_TYPES]）。 */
    internal const val KEY = HomeFilterConfig.KEY_TYPES

    internal const val TITLE = "按类型过滤"

    /** 16 项标签，顺序照抄上游 `arrays.xml`。 */
    internal val LABELS: Array<CharSequence> = arrayOf(
        "广告", "游戏", "会员购", "创作推广", "推广", "轮播图", "图文", "竖屏视频", "直播",
        "番剧", "电影", "电视剧", "纪录片", "综艺", "课堂", "漫画", "无权查看视频",
    )

    /** 17 项 value，与 [LABELS] 一一对应。 */
    internal val VALUES: Array<CharSequence> = arrayOf(
        "advertisement", "game", "mall", "creation_promo", "promo", "banner", "article", "vertical", "live",
        "bangumi", "movie", "tv", "documentary", "variety", "course", "comic", "cannot_play",
    )

    /**
     * 每项的行内说明（上游 `biliroaming_home_recommend_summaries`，空项照抄为空）。
     *
     * ★★ 2026-12-04 修（审核 P1-41，单测 `seventeen curated entries are pinned` 一直在红）：
     *   原来只有 **16** 项，并且从第 9 项（`live`）起**整体错位一位** ——
     *   「番剧内容」被挂到了「直播」、「电影内容」被挂到「番剧」…最后一项 `cannot_play`
     *   干脆没有。菜单里用户看到的就是一排错一位的说明。
     *   现在补齐 17 项并按 [LABELS] 语义对齐；「例如充电专属」归到 `cannot_play`
     *   （充电专属视频对未充电用户就是"无权查看"）。
     */
    internal val SUMMARIES: Array<String> = arrayOf(
        "包含轮播图的广告", "", "会员购商品卡", "视频下方创作推广卡", "推广内容", "追番更新、活动提示",
        "图文动态与专栏（文章类卡片）", "", "",
        "番剧内容", "电影内容", "电视剧内容", "纪录片内容", "综艺内容",
        "", "", "例如充电专属",
    )

    /**
     * value → 宿主卡 token 列表（**逐字**照抄上游 `PegasusPatch.filterTypesMap`）。
     * `advertisement` 覆盖 `ad` / `cm` / `special_s`；`bangumi` 覆盖 `bangumi` / `special` / `pgc`；
     * `vertical` 覆盖 `vertical` / `story`；`notify` 是 `notify_tunnel`；`course` 是 `ketang`。
     */
    internal val TOKENS: Map<String, List<String>> = mapOf(
        // 2026-11-29 对 9.21 真机 `PegasusResponse#getItems` 采样：
        // holderType 实际出现 `small_cover_v2`、`small_cover_v9`、`cm_v2:3`；
        // 旧 token 仍能 contains 命中，但把新后缀显式列出来，避免以后宿主改成
        // `cm_v3` / `small_cover_v10` 时菜单项“看着有、实际不中”。
        "advertisement" to listOf("ad", "cm", "special_s", "cm_v2", "cm_v3"),
        "article" to listOf("article"),
        "bangumi" to listOf("bangumi", "special", "pgc", "anime"),
        "movie" to listOf("movie", "cinema", "film"),
        "tv" to listOf("tv", "teleplay", "series"),
        "documentary" to listOf("documentary", "doc"),
        "variety" to listOf("variety", "show", "ent"),
        "game" to listOf("game", "game_v2"),
        "mall" to listOf("mall", "mall_v2", "pgc_mall"),
        "creation_promo" to listOf("creation_promo", "creative_promo", "ad_av", "ad_web_s"),
        // 9.21 实测推广卡：cardGoto=ad_web_s / ad_av / ad_live_v2，cardType=cm_v2。
        "promo" to listOf("promo", "promotion", "promo_card", "ad_web_s", "ad_av", "ad_live_v2"),
        "picture" to listOf("picture"),
        "vertical" to listOf("vertical", "story", "vertical_v2"),
        "banner" to listOf("banner", "banner_v2"),
        "live" to listOf("live", "live_v2"),
        "notify" to listOf("notify_tunnel"),
        "course" to listOf("ketang"),
        "comic" to listOf("comic"),
        "cannot_play" to listOf("cannot_play"),
        "large_cover" to listOf("large_cover", "large_cover_v1", "large_cover_v9"),
        "middle_cover" to listOf("middle_cover", "middle_cover_v1", "middle_cover_v9"),
        "small_cover" to listOf("small_cover", "small_cover_v2", "small_cover_v9"),
    )

    /** 解析配置：换行/逗号/顿号分隔；合法 value 与未知 token 都保留（见类注释的兼容段）。 */
    internal fun parse(raw: String?): Set<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptySet()
        return text.split('\n', ',', '，', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /** 序列化：按 [VALUES] 固定顺序输出已勾项，未知 token 追加在末尾（保持回显稳定）。 */
    internal fun serialize(selected: Collection<String>): String {
        val known = VALUES.map { it.toString() }.filter { it in selected }
        val unknown = selected.filter { it !in TOKENS }.sorted()
        return (known + unknown).joinToString("\n")
    }

    /** 展开成宿主卡 token 集合；未知项原样当 token 用（向后兼容）。 */
    internal fun expand(selected: Set<String>): Set<String> {
        if (selected.isEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (key in selected) {
            val tokens = TOKENS[key]
            if (tokens == null) out.add(key) else out.addAll(tokens)
        }
        return out
    }

    /** 菜单摘要：已选 n/16 + 名称。 */
    internal fun summary(raw: String?): String {
        val selected = parse(raw)
        if (selected.isEmpty()) return "未隐藏任何类型（点此勾选）"
        val names = VALUES.map { it.toString() }.filter { it in selected }
            .map { v ->
                val i = VALUES.indexOfFirst { it.toString() == v }
                LABELS.getOrNull(i)?.toString() ?: v
            }
        val unknown = selected.count { it !in TOKENS }
        val tail = if (unknown > 0) "，另有 $unknown 项自定义类型" else ""
        return "已隐藏 ${names.size}/17：${names.joinToString("、")}$tail"
    }

    /** 日志用：只记命中项数量与 value，不记用户关键词。 */
    internal fun describe(raw: String?): String {
        val selected = parse(raw)
        return "home_types hidden=${selected.size} tokens=${expand(selected).size}"
    }
}
