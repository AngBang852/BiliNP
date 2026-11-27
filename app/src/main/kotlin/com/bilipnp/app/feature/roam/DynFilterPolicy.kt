package com.bilipnp.app.feature.roam

/**
 * 「关注页 → 按类型过滤 / 按关键词过滤」的值域与判定（纯逻辑，单测守护）。
 *
 * ## 上游依据
 *
 * `_biliNP_rev\repos\BiliRoamingX\integrations\app\src\main\java\app\revanced\bilibili\patches\protobuf\hooks\`
 * - `DynListBase.kt#getToRemoveIdxList()`：
 *   ```kotlin
 *   val typeArray = ArrayUtils.toIntArray(Settings.DynPurifyType())
 *   ...
 *   val cardType = item.cardTypeValue
 *   if (typeArray.isNotEmpty() && typeArray.contains(cardType)) { idxList.add(idx); continue }
 *   ```
 *   ⇒ **类型过滤按 `DynamicItem.cardTypeValue`（int）判定**，命中即从列表移除；
 * - 关键词部分：取 `modulesList` 里 `moduleDesc.text`，以及 `extend.origDescList[].origText`，
 *   两者任一命中即移除（正则模式由 `DynPurifyContentRegexMode` 控制）。
 *
 * 类型清单来自上游 `settings-xml/arrays.xml` 的 `biliroaming_dynamic_type_entries` /
 * `_values`（24 项，编号是宿主 `DynamicType` 枚举的 number，服务端下发时用的就是这组数）。
 *
 * ## 本模块口径
 *
 * - 勾选 = **过滤掉**（与上游一致）；
 * - 值域存 [com.bilipnp.app.core.config.Prefs.K_ROAM_DYN_TYPES]（逗号/换行分隔的数字）；
 * - 判定失败一律不过滤（宁漏勿误杀）。
 */
internal object DynFilterPolicy {

    /** 类型名（与上游 entries 逐字一致）。 */
    val TYPE_LABELS: List<String> = listOf(
        "转发", "投稿视频", "番剧、电影等", "付费内容 1", "付费内容 2", "折叠",
        "文字", "图文", "文章", "音频", "通用 方形", "通用 竖形",
        "直播", "播放列表", "广告", "小程序", "订阅", "新订阅",
        "直播推荐", "横幅", "合集", "故事", "话题推荐", "付费更新",
        "话题集合", "通知",
    )

    /** 类型编号（与上游 values 逐字一致；宿主 `DynamicType` 的 number）。 */
    val TYPE_VALUES: List<Int> = listOf(
        1, 2, 3, 4, 14, 5,
        6, 7, 8, 9, 10, 11,
        12, 13, 15, 16, 17, 21,
        18, 19, 20, 22, 23, 24,
        25, 26,
    )

    /** 「按类型过滤」标题（菜单行文案）。 */
    const val TYPE_TITLE = "按类型过滤"

    /** 「按关键词过滤」标题（菜单行文案）。 */
    const val KEYWORD_TITLE = "按关键词过滤"

    // ---- 键（与「首页 → 过滤推荐内容」同构，2026-10-22 用户要求照搬） --------------------

    /** 键（与「首页 → 过滤推荐内容」同构，2026-10-22 用户要求照搬） -------------------- */

    /** 按类型过滤的**开关**（对应首页 `roam.home.types_enabled`）：关 = 保留勾选但不参与过滤。 */
    const val KEY_TYPES_ENABLED = "roam.dyn.types_enabled"

    /**
     * 「按关键词过滤」子页的四个键（上游 `FilterDynamicByKeywordFragment` 四组逐条对齐）：
     * 内容 / UP主名 / UID / 话题。
     */
    const val KEY_CONTENT = "roam.dyn.keywords"
    const val KEY_UP = "roam.dyn.up"
    const val KEY_UID = "roam.dyn.uid"
    const val KEY_TOPIC = "roam.dyn.topic"

    /** 四个关键词键（菜单摘要与判定共用一份顺序）。 */
    val KEYWORD_KEYS: List<String> = listOf(KEY_CONTENT, KEY_UP, KEY_UID, KEY_TOPIC)

    /** 按时长过滤（秒）：开关 + 区间。 */
    const val KEY_DUR_FILTER = "roam.dyn.dur_filter"
    const val KEY_DUR_RANGE = "roam.dyn.dur_range"

    /** 按播放量过滤：开关 + 区间。 */
    const val KEY_PLAY_FILTER = "roam.dyn.play_filter"
    const val KEY_PLAY_RANGE = "roam.dyn.play_range"

    /** 按评论数过滤：开关 + 区间。 */
    const val KEY_COMMENT_FILTER = "roam.dyn.comment_filter"
    const val KEY_COMMENT_RANGE = "roam.dyn.comment_range"

    /** 按点赞数过滤（2026-10-22 用户新增）：开关 + 区间。 */
    const val KEY_LIKE_FILTER = "roam.dyn.like_filter"
    const val KEY_LIKE_RANGE = "roam.dyn.like_range"

    /** 三道区间开关的「键 → 区间键」映射（菜单与判定共用一份）。 */
    val RANGE_KEYS: List<Triple<String, String, String>> = listOf(
        Triple(KEY_DUR_FILTER, KEY_DUR_RANGE, "时长（秒）"),
        Triple(KEY_PLAY_FILTER, KEY_PLAY_RANGE, "播放量"),
        Triple(KEY_COMMENT_FILTER, KEY_COMMENT_RANGE, "评论数"),
        Triple(KEY_LIKE_FILTER, KEY_LIKE_RANGE, "点赞数"),
    )

    /** 编号 → 名称（菜单摘要用；未知编号返回 null）。 */
    fun labelOf(value: Int): String? {
        val i = TYPE_VALUES.indexOf(value)
        return if (i >= 0) TYPE_LABELS.getOrNull(i) else null
    }

    /** 解析类型集合：逗号 / 换行 / 顿号分隔的数字，非法项丢弃，上限 64。 */
    fun parseTypes(raw: String?): Set<Int> =
        raw.orEmpty().split(',', '，', '\n', '、')
            .mapNotNull { it.trim().toIntOrNull() }
            .take(64)
            .toSet()

    /** 序列化类型集合（按 [TYPE_VALUES] 的固定顺序写，稳定可 diff）。 */
    fun serializeTypes(picked: Set<Int>): String =
        TYPE_VALUES.filter { it in picked }.joinToString(",")

    /** 该卡片类型是否该被过滤（勾选集为空 = 不过滤）。 */
    fun shouldFilterByType(cardType: Int, picked: Set<Int>): Boolean =
        picked.isNotEmpty() && cardType in picked

    /** 解析关键词集：换行分隔，去空，上限 64（与其它文本列表键同口径）。 */
    fun parseKeywords(raw: String?): Set<String> =
        raw.orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }.take(64).toSet()

    /**
     * 文本是否命中关键词集。
     *
     * 复用 [com.bilipnp.app.feature.adblock.CommentFilter.matchesKeyword]，
     * 于是「按正则解释」开关与其它关键词过滤（评论/首页/动态）行为一致；
     * 正则模式写错时那边会回落成子串匹配（不会因一条坏正则整块失效）。
     */
    fun shouldFilterByKeyword(text: String?, keywords: Set<String>, regexMode: Boolean): Boolean {
        if (text.isNullOrEmpty() || keywords.isEmpty()) return false
        return com.bilipnp.app.feature.adblock.CommentFilter.matchesKeyword(
            text, keywords, regexMode,
        )
    }

    /**
     * 「按关键词过滤」四组规则（上游 `FilterDynamicByKeywordFragment` 的四组，2026-10-22）。
     *
     * @param content 内容关键词（正文 / 转发说明，可正则）
     * @param up UP 主名（**全等**，上游 `ups.any { origName == it }`）
     * @param uid UID 集合（数值全等）
     * @param topic 话题关键词（**包含**，上游 `topics.any { topic.contains(it) }`）
     */
    data class KeywordRules(
        val content: Set<String> = emptySet(),
        val up: Set<String> = emptySet(),
        val uid: Set<String> = emptySet(),
        val topic: Set<String> = emptySet(),
        val contentRegex: Boolean = false,
    ) {
        val isEmpty: Boolean
            get() = content.isEmpty() && up.isEmpty() && uid.isEmpty() && topic.isEmpty()
    }

    /**
     * 四组里任一命中即过滤（顺序与上游一致：内容 → UP → UID → 话题）。
     *
     * 取不到对应字段（null / 空）的组一律跳过 —— 宁漏勿误杀。
     */
    fun shouldFilterByKeywords(
        rules: KeywordRules,
        contentText: String?,
        upName: String?,
        uid: Long?,
        topicName: String?,
    ): Boolean {
        if (rules.isEmpty) return false
        if (shouldFilterByKeyword(contentText, rules.content, rules.contentRegex)) return true
        if (!upName.isNullOrEmpty() && rules.up.any { it == upName }) return true
        if (uid != null && uid > 0 && rules.uid.any { it == uid.toString() }) return true
        if (!topicName.isNullOrEmpty() && rules.topic.any { it.isNotBlank() && topicName.contains(it) }) {
            return true
        }
        return false
    }

    /**
     * 三道区间判定（时长 / 播放量 / 评论数）。
     *
     * 与首页过滤同一套口径（[HomeRangeFilter.keep]）：
     * - 区间未配置（null）⇒ 不过滤；
     * - 数值读不出来（null / <0）⇒ 不过滤（宁漏勿误杀）；
     * - 落在区间外 ⇒ 过滤。
     *
     * @param values 三个数值（秒 / 播放 / 评论），读不到的传 null
     * @param ranges 与 [RANGE_KEYS] 同序的三个区间
     */
    fun shouldFilterByRange(values: List<Long?>, ranges: List<HomeRangeFilter.Range?>): Boolean =
        values.indices.any { i ->
            val range = ranges.getOrNull(i) ?: return@any false
            val v = values[i]
            v != null && v >= 0 && !range.contains(v)
        }
}
