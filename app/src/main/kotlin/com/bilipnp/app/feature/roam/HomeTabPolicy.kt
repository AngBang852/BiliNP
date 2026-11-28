package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「需要隐藏的顶部标签」（上游键 `customize_home_tab` / 属性 `HidedHomeTab`）。
 *
 * ## 上游语义（逐行核对 `integrations/.../patches/json/JSONPatch.java`）
 *
 * - 设置项是**固定 7 项多选**，不是自由文本：
 *   `_scratch_brx/arrays.xml` 的 `biliroaming_home_tab_entries` =
 *   直播 / 推荐 / 热门 / 番剧 / 影视 / 韩综 / 其它；
 *   `biliroaming_home_tab_values` = `live / promo / hottopic / bangumi / movie / korea / other_tabs`。
 * - 运行期在 `customizeHomeTab`（`JSONPatch.java:466-484`）里对**顶部标签列表**做
 *   `tabs.removeIf { tabSet.contains(keyOf(tab.uri)) }`，`keyOf` 逐字对应：
 *   - `bilibili://live/home` → `live`
 *   - `bilibili://pegasus/promo` → `promo`
 *   - `bilibili://pegasus/hottopic` → `hottopic`
 *   - `bilibili://pgc/home`、`bilibili://following/home_activity_tab/6544` → `bangumi`
 *   - `bilibili://pgc/home?home_flow_type=2`、`bilibili://pgc/cinema-tab`、
 *     `bilibili://pgc/cinema_v2`、`bilibili://following/home_activity_tab/168644` → `movie`
 *   - `bilibili://following/home_activity_tab/95636`、`bilibili://following/home_activity_tab/163541` → `korea`
 *   - 其余（`default` 分支）→ `other_tabs`
 *
 * ## 本模块的偏离（如实写明）
 *
 * 1. 上游把这 7 项写进宿主设置页的多选；本模块没有宿主设置页可挂，改成在模块菜单里
 *    弹一个 7 项多选对话框（[HomeTabAction]），落键 [Prefs.K_ROAM_HIDE_TOP_TABS]
 *    （换行分隔的 value 串，与 `roam.mine.hide` 等既有列表键同口径）。
 * 2. 与之无关的旧键 [Prefs.K_ADBLOCK_HOME_TABS] 仍按 `tabId` 处理**底栏**（漫游老版的
 *    `purify_home` 语义），两键互不影响；菜单里两者标题已区分开。
 * 3. 一次都不勾 = 全部显示（上游「请勿全部选择」的约束本模块也照抄：7 项全勾时直接拒绝保存）。
 */
internal object HomeTabPolicy {

    /** 上游键名，仅作审计取证。 */
    internal const val UPSTREAM_KEY = "customize_home_tab"
    internal const val UPSTREAM_PROP = "HidedHomeTab"

    /** 本模块存储键（`Prefs.K_ROAM_HIDE_TOP_TABS`）。 */
    internal const val KEY = Prefs.K_ROAM_HIDE_TOP_TABS

    internal const val TITLE = "需要隐藏的顶部标签"
    internal const val MSG_KEEP_ONE = "请勿全部选择：至少保留一个顶部标签（本次未保存）"
    internal const val MSG_SAVED = "已保存，重启一次或下拉刷新首页后生效"
    internal const val MSG_SAVE_FAILED = "保存失败：该键未开放或配置过长"
    internal const val MSG_DIALOG_FAILED = "打开配置框失败："

    /** 上游 7 项（labels 与 values 一一对应，顺序照抄 `arrays.xml`）。 */
    internal val LABELS: Array<CharSequence> = arrayOf("直播", "推荐", "热门", "番剧", "影视", "韩综", "新征程", "其它")
    internal val VALUES: Array<CharSequence> = arrayOf(
        "live", "promo", "hottopic", "bangumi", "movie", "korea", "新征程", "other_tabs",
    )

    /** 其余标签一律归到这一类（上游 `default` 分支）。 */
    internal const val OTHER = "other_tabs"

    /** uri 精确映射表（逐字照抄上游 `switch`，顺序即优先级）。 */
    private val URI_KEYS: List<Pair<String, String>> = listOf(
        "bilibili://live/home" to "live",
        "bilibili://pegasus/promo" to "promo",
        "bilibili://pegasus/hottopic" to "hottopic",
        "bilibili://pgc/home" to "bangumi",
        "bilibili://following/home_activity_tab/6544" to "bangumi",
        "bilibili://pgc/home?home_flow_type=2" to "movie",
        "bilibili://pgc/cinema-tab" to "movie",
        "bilibili://pgc/cinema_v2" to "movie",
        "bilibili://following/home_activity_tab/168644" to "movie",
        "bilibili://following/home_activity_tab/95636" to "korea",
        "bilibili://following/home_activity_tab/163541" to "korea",
    )

    /**
     * uri → 上游分类值。注意 `bilibili://pgc/home?home_flow_type=2` 必须先于
     * `bilibili://pgc/home` 判定，否则前者会被误判成 `bangumi`（本表顺序即上游 switch 顺序，
     * 上游是精确等值比较、不存在前缀问题，这里保持精确等值，不改成 `startsWith`）。
     */
    internal fun keyOf(uri: String?): String {
        val u = uri?.trim().orEmpty()
        if (u.isEmpty()) return OTHER
        for ((exact, key) in URI_KEYS) if (u == exact) return key
        return OTHER
    }

    /** 解析配置串：换行/逗号/顿号分隔，只保留 7 个合法值，去重。 */
    internal fun parse(raw: String?): Set<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptySet()
        val valid = VALUES.map { it.toString() }.toSet()
        return text.split('\n', ',', '，', '、')
            .map { it.trim() }
            .filter { it in valid || it in NAME_MATCH_VALUES }
            .toSet()
    }

    /** 序列化（按 [VALUES] 的固定顺序，便于摘要稳定）。 */
    internal fun serialize(selected: Collection<String>): String =
        VALUES.map { it.toString() }.filter { it in selected }.joinToString("\n")

    /** 只按**标签名**匹配的项（没有稳定 uri 的官方活动标签，例如「新征程」）。 */
    internal val NAME_MATCH_VALUES: Set<String> = setOf("新征程")

    /** 名字命中。9.20 的「番剧」页显示名为「动画」，不能只依赖旧 URI 表。 */
    internal fun shouldHideByName(name: String?, hidden: Set<String>): Boolean {
        if (hidden.isEmpty() || name.isNullOrEmpty()) return false
        val aliases = mapOf(
            "bangumi" to listOf("番剧", "动画"),
            "movie" to listOf("影视", "电影"),
            "korea" to listOf("韩综"),
            "live" to listOf("直播"),
            "promo" to listOf("推荐"),
            "hottopic" to listOf("热门"),
        )
        for (v in hidden) {
            if (v in NAME_MATCH_VALUES && name.contains(v)) return true
            if (aliases[v]?.any { name.contains(it) } == true) return true
        }
        return false
    }

    /** 该 uri 是否在上游的精确映射表里（= 我们能确定它属于哪个分类）。 */
    internal fun isKnown(uri: String?): Boolean {
        val u = uri?.trim().orEmpty()
        if (u.isEmpty()) return false
        return URI_KEYS.any { it.first == u }
    }

    /**
     * 保守判据（2026-10-20 真机事故后新增，**过滤侧一律用它**）：
     * 只有「uri 能被精确识别 + 该分类被勾选」才隐藏。
     *
     * 为什么不用 [shouldHide]：`shouldHide` 把**不认识**的 uri 归进 `other_tabs`，
     * 于是用户勾了「其它」就会把「分区 / 动态 / 频道」这类我们没登记的入口一起删掉 ——
     * 真机上直接表现成「首页分区页面加载失败」（宿主拿到的标签集合不自洽）。
     * 现在未知 uri 一律保留，宁可少隐藏，也不把宿主页面弄坏。
     */
    internal fun shouldHideKnown(uri: String?, name: String?, hidden: Set<String>): Boolean {
        if (hidden.isEmpty()) return false
        // 先按名字（新征程这类没有稳定 uri 的入口）
        if (shouldHideByName(name, hidden)) return true
        if (!isKnown(uri)) return false
        return keyOf(uri) in hidden
    }
    /** 该 uri 对应的标签是否要隐藏。 */
    internal fun shouldHide(uri: String?, hidden: Set<String>): Boolean {
        if (hidden.isEmpty()) return false
        return keyOf(uri) in hidden
    }

    /** 菜单摘要：已选 n/7 + 已选名称。 */
    internal fun summary(raw: String?): String {
        val hidden = parse(raw)
        if (hidden.isEmpty()) return "未隐藏任何顶部标签（点此勾选）"
        val names = VALUES.map { it.toString() }.filter { it in hidden }
            .map { v -> LABELS[VALUES.indexOfFirst { it.toString() == v }].toString() }
        return "已隐藏 ${names.size}/7：${names.joinToString("、")}"
    }

    /** 日志/文档用的一句话（只记数量，不记用户数据）。 */
    internal fun describe(raw: String?): String {
        val hidden = parse(raw)
        return "top_tabs hidden=${hidden.size} ${hidden.sorted()}"
    }
}
