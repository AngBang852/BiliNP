package com.bilipnp.app.feature.roam

/**
 * 「添加其他地区番剧 / 影视 / 韩综」（上游 `add_bangumi` / `add_movie` / `add_korea`）。
 *
 * ## 上游语义（`biliroaming\C0122fb.java`，逐字）
 * `C0012ab.java` 在 `MainResourceManager$TabResponse` 的 after 钩里取出 `tabData`（字段名 `data`），
 * 先按 `hided_bottom_items`/`drawer` 过滤 `bottom`，再调 `C0122fb.c(...)`；该方法读
 * `XposedHelpers.getObjectField(obj, "tab")`，按开关把 6 个新 tab 实例 `list.add(...)` 进去
 * （tabId 50/60/70/80/803/804，pos 与 tabId 同值，reportId 见下表）。
 *
 * ## 7.4.0 实证（本模块据此换锚，字段级同构）
 * - `D:\bilinp_tmp\smali9\tv\danmaku\bili\ui\main2\resource\MainResourceManager$TabData.smali`
 *   字段：`tab:List` / `bottom:List` / `top:List` / `moreCategory:List` / `topLeftInfo`
 * - `...$Tab.smali` 字段：`tabId/name/uri/icon/iconSelected/reportId:String`、`pos/type/selected:I`、
 *   `extension/redDot/dialogItems/publishBubbles/animateIcon`，且有 `constructor <init>()V`
 * - `...$TabResponse.smali`：`public tabData` 带 `@JSONField(name="data")`、`abTest/config/version` 同款
 * - 响应到达后的第一处静态调用：`MainResourceManager.smali:463`
 *   `invoke-static {v2}, Ltv/danmaku/bili/ui/main2/resource/a;->k(MainResourceManager$TabResponse;)Z`
 *   ⇒ 本模块钩 `tv.danmaku.bili.ui.main2.resource.a#k`（after），直接往 `tabData.tab` 里补实例。
 *
 * ## 风险（与上游一致，非本模块引入）
 * 新 tab 指向的 `bilibili://following/home_activity_tab/<id>` 活动页可用性取决于账号与服务器；
 * 本模块不代理任何网络请求，也不碰区域解锁逻辑。
 */
internal object TabInjectPolicy {
    internal const val HOST_TAB_RESPONSE = "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabResponse"
    internal const val HOST_TAB_DATA = "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabData"
    internal const val HOST_TAB = "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$Tab"

    /** 7.4.0 的钩点：静态校验方法，拿到的就是即将派发的 TabResponse。 */
    internal const val HOST_HOOK_CLASS = "tv.danmaku.bili.ui.main2.resource.a"
    internal const val HOST_HOOK_METHOD = "k"

    /** 字段名（上游与 7.4.0 同名）。 */
    internal const val FIELD_TAB_DATA = "tabData"
    internal const val FIELD_TAB = "tab"

    /** 顶部入口列表（游戏中心在那里面）。 */
    internal const val FIELD_TOP = "top"
    internal const val FIELD_TAB_ID = "tabId"
    internal const val FIELD_NAME = "name"
    internal const val FIELD_URI = "uri"
    internal const val FIELD_REPORT_ID = "reportId"
    internal const val FIELD_POS = "pos"

    /** 一条要补进首页 tab 列表的规格（字段名与宿主 bean 一一对应）。 */
    internal data class TabSpec(
        val tabId: String,
        val name: String,
        val uri: String,
        val reportId: String,
        val pos: Int,
    )

    private val BANGUMI = listOf(
        TabSpec("50", "追番（大陆）", "bilibili://pgc/home", "bangumi", 50),
        TabSpec("60", "追番（港澳台）", "bilibili://following/home_activity_tab/6544", "bangumi", 60),
    )

    private val MOVIE = listOf(
        TabSpec("70", "影视（大陆）", "bilibili://pgc/home?home_flow_type=2", "film", 70),
        TabSpec("80", "戏剧（港澳台）", "bilibili://following/home_activity_tab/168644", "jptv", 80),
    )

    private val KOREA = listOf(
        TabSpec("803", "韩综（港澳）", "bilibili://following/home_activity_tab/163541", "koreavhk", 803),
        TabSpec("804", "韩综（台湾）", "bilibili://following/home_activity_tab/95636", "koreavtw", 804),
    )

    /** 三个开关对应的全部候选，按 pos 升序（与上游 append 顺序一致）。 */
    internal fun desiredTabs(addBangumi: Boolean, addMovie: Boolean, addKorea: Boolean): List<TabSpec> =
        buildList {
            if (addBangumi) addAll(BANGUMI)
            if (addMovie) addAll(MOVIE)
            if (addKorea) addAll(KOREA)
        }.sortedBy { it.pos }

    /**
     * 只补「宿主这次没给」的 tab：以现有 tabId 集合去重，避免用户在两个页面间来回切时重复追加。
     * 上游不做去重（它只在响应到达时追加一次），本模块多做一步是**有意的加固**。
     */
    internal fun missingTabs(existingTabIds: Collection<String>, desired: List<TabSpec>): List<TabSpec> {
        val present = existingTabIds.filterNotNull().toSet()
        return desired.filter { it.tabId !in present }
    }

    internal const val SIG = "roam.add_home_tabs(MainResourceManager\$TabResponse)"

    internal fun describe(desired: Int, added: Int): String = "home tabs desired=$desired added=$added"
}
