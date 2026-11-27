package com.bilipnp.app.feature.adblock

/**
 * 搜索结果**类型维度**过滤的纯逻辑（上游 `SearchAll.filterSearchResult` 的类型部分，逐字对齐）。
 *
 * 上游出处（可再读）：
 * - `_scratch_brx\brx_src\integrations\...\patches\protobuf\hooks\SearchAll.kt:52-81`
 * - 取值表 `_scratch_brx\biliroaming_setting_filter_search_type.xml` +
 *   `_scratch_brx\host_arrays.xml` 的 `biliroaming_search_type_entries` / `_values`（15 组）
 *
 * 上游原文的两条**类型展开**规则（`SearchAll.kt:53-63`）：
 * ```
 * if (types.contains("bangumi")) { types.remove("bangumi"); types.add("ogv_pgc"); types.add("bgm_media"); types.add("pgc_media") }
 * if (types.contains("ad"))      { types.add("product"); types.add("special_s") }
 * ```
 * 判定方式是**子串包含**：`types.any { linkType.contains(it) }`（`SearchAll.kt:78`）。
 *
 * 本对象只做纯计算，不碰 Prefs / 反射，便于单测（见 `SearchTypeFilterTest`）。
 */
internal object SearchTypeFilter {

    /**
     * 15 组「中文名 → `linktype` 取值」，顺序与上游数组一致（菜单按此顺序出开关行）。
     *
     * ★ 「话题」的取值是 `subject`、「动态」是 `twitter` —— 这两个名字与中文对不上，
     * 但那是上游取的，**不要凭感觉改**（改了就会静默失效）。
     */
    val TYPES: List<Pair<String, String>> = listOf(
        "热搜横幅" to "hot_banner",
        "投稿视频" to "video",
        "相关搜索" to "related_search",
        "游戏" to "game",
        "UP主" to "user",
        "广告" to "ad",
        "漫画" to "comic",
        "频道" to "channel",
        "番剧" to "bangumi",
        "话题" to "subject",
        "合集" to "collection",
        "专栏" to "article",
        "动态" to "twitter",
        "直播" to "live",
        "课堂" to "ketang",
    )

    /**
     * 应用上游的两条展开规则。
     *
     * `bangumi` 是**替换**（先移除再补三个）；`ad` 是**追加**（保留 `ad` 本身）。
     * 空集直接返回空集 —— 调用方据此判断「不干预」。
     */
    fun expand(types: Set<String>): Set<String> {
        if (types.isEmpty()) return emptySet()
        val out = types.toMutableSet()
        if (out.remove("bangumi")) {
            out.add("ogv_pgc")
            out.add("bgm_media")
            out.add("pgc_media")
        }
        if (out.contains("ad")) {
            out.add("product")
            out.add("special_s")
        }
        return out
    }

    /**
     * 这一条搜索结果要不要删。
     *
     * @param linkType 宿主 `SearchAllResponse.Item.getLinktype()`（取不到传 null ⇒ 不删）
     * @param types    用户勾选的类型集合（原值，不是展开后的）
     */
    fun shouldRemove(linkType: String?, types: Set<String>): Boolean {
        if (linkType.isNullOrEmpty() || types.isEmpty()) return false
        return expand(types).any { linkType.contains(it) }
    }

    /** 取值 → 中文名（菜单摘要 / 日志用）。 */
    fun labelOf(token: String): String =
        TYPES.firstOrNull { it.second == token }?.first ?: token

    /** 人类可读的当前配置摘要。 */
    fun summary(types: Set<String>): String =
        if (types.isEmpty()) "未选择（不干预搜索结果）"
        else types.joinToString("、") { labelOf(it) }
}
