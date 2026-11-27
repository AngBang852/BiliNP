package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「启用隐藏功能」（上游键 `hidden`）：**总闸**，不是批量写配置。
 *
 * ## 上游语义（逐行核对，纠正了此前的猜测）
 *
 * 1. **设置页**：`biliroaming\Mg.java:775` —— `hidden` 为 false 时直接
 *    `getPreferenceScreen().removePreference(findPreference("hidden_group"))`，
 *    即「隐藏功能」分组**只在总闸打开时可见**（分组标题
 *    `res\values\strings.xml` → `_0_resource_name_obfuscated_res_0x230700c8` = 「隐藏功能」，
 *    开关文案 `…0x230700ca` = 「启用隐藏功能」，摘要 `…0x230700c9` = 「打开后可以使用隐藏功能」；
 *    分组定义见 `resources\res\xml\_0_resource_name_obfuscated_res_0x23090001.xml:257-329`，
 *    组内每一项都带 `android:dependency="hidden"`）。
 *    ⇒ 上游的 `hidden` **不写任何配置键**（此前清单行里「批量写一串布尔配置键」的描述是错的）。
 * 2. **运行期**：`hidden` 被当作**一堆功能的 AND 条件**：`hidden && 该项开关` 才生效。逐站点：
 *    - `C0012ab.java:115` → 抽屉项：`drawer && !hidden`（**反向**）；
 *    - `C0012ab.java:119-125` → 首页 `tabData.top` 里的游戏入口（`purify_game && hidden`）；
 *    - `C0012ab.java:277/406` → `purify_search && hidden`（搜索页运营位）；
 *    - `C0012ab.java:416` → `purify_splash && hidden`（启动图）；
 *    - `C0122fb.java:166` / `C0260li.java:46` / `Pd.java:50` / `C0468v7.java:2030` / `R0.java:461,2492,2706` /
 *      `He.java:379` → 动态过滤、空间净化、搜索地区注入、视频区各「移除」项等；
 *    - `C0161h6.java:1541` → `remove_vip_section && hidden`；
 *    - `He.java:379-384` → `remove_video_honor` / `remove_video_UgcSeason` / `remove_video_cmd_dms` /
 *      `remove_up_vip_label` 四项**全部** `z2 && 该项`。
 *
 * ## 本模块落法
 *
 * - 键 `roam.hidden`（bool，默认 **false**）：关 = 上游语义的「分组不可见」，
 *   即与上游一致地**让被 `hidden` 门控的那几项不生效**；开 = 群组解锁。
 * - 只对**本模块已移植且上游确实用 `hidden` 门控**的开关做联动（见 [GATED]）；
 *   上游门控但本模块没有对应实现的（启动图、搜索页运营位、动态过滤、`remove_vip_section`、
 *   `remove_video_honor`）如实记在 [NOT_PORTED]，不做假装联动。
 * - 上游 `drawer` 与 `hidden` 是**反向**关系，本模块照做（[isDrawerAllowed]）。
 *
 * 代价与取舍（写在明处）：本模块的这几个开关此前是「独立生效」的，接入总闸后
 * **总闸关时它们不生效**——这是向上游语义靠拢，也是清单里该项的验收口径；
 * 因此菜单里这几行的摘要都补了「需同时开启「启用隐藏功能」」。
 */
internal object HiddenGatePolicy {
    /** 上游键名，仅作审计取证。 */
    internal const val UPSTREAM_KEY = "hidden"
    internal const val UPSTREAM_GROUP_KEY = "hidden_group"
    internal const val UPSTREAM_GROUP_TITLE = "隐藏功能"
    internal const val UPSTREAM_SUMMARY = "打开后可以使用隐藏功能"

    internal const val TITLE = "启用隐藏功能"
    internal const val SUMMARY =
        "实验组总闸：上游把一组功能写成「总闸 && 该项开关」才生效；关时本模块对应开关同样不生效（与上游一致）"

    internal const val SITE_PURIFY_GAME = "C0012ab.java:119-125"
    internal const val SITE_SEARCH_AREA = "R0.java:461/2492/2706"
    internal const val SITE_VIDEO_FLAGS = "He.java:379-384"

    /** 一项被总闸门控的功能：本模块开关键 + 上游键 + 上游站点 + 人话说明。 */
    internal data class Gated(
        val ourKey: String,
        val upstreamKey: String,
        val site: String,
        val label: String,
        /** 运行期是否已落地：false = 本模块只有配置与菜单入口（如搜索区那两项需中转服务器，未移植）。 */
        val runtime: Boolean = true,
    )

    /** 已移植且上游确实用 `hidden` 门控的项（联动生效）。 */
    internal val GATED: List<Gated> = listOf(
        Gated(
            Prefs.K_ADBLOCK_RM_UP_VIP_LABEL, "remove_up_vip_label", SITE_VIDEO_FLAGS,
            "移除UP主大会员标识",
        ),
        Gated(
            Prefs.K_ADBLOCK_RM_UGC_SEASON, "remove_video_UgcSeason", SITE_VIDEO_FLAGS,
            "移除视频下方的分集列表",
        ),
        Gated(
            Prefs.K_ADBLOCK_RM_CMD_DMS, "remove_video_cmd_dms", "$SITE_VIDEO_FLAGS + C0260li.java:46-47",
            "移除视频浮窗",
        ),
        Gated(
            Prefs.K_ADBLOCK_PURIFY_GAME, "purify_game", SITE_PURIFY_GAME,
            "首页标签里的游戏入口（净化游戏的门控部分）",
        ),
        Gated(
            Prefs.K_ROAM_SEARCH_AREA_BANGUMI, "search_area_bangumi", SITE_SEARCH_AREA,
            "其它地区番剧搜索", runtime = false,
        ),
        Gated(
            Prefs.K_ROAM_SEARCH_AREA_MOVIE, "search_area_movie", SITE_SEARCH_AREA,
            "其它地区影剧搜索", runtime = false,
        ),
    )

    /** 上游门控但本模块没有对应实现（或语义不对应）的项：如实记录，不假装联动。 */
    internal val NOT_PORTED: List<Gated> = listOf(
        Gated("", "purify_splash", "C0012ab.java:416", "启动图净化：7.4.0 协议级 MISSED（启动图族 4 项）"),
        Gated("", "purify_search", "C0012ab.java:277/406 + C0034bb.java:32", "搜索页运营位：本模块的搜索屏蔽是关键词过滤，语义不同，不做联动"),
        Gated("", "remove_vip_section", "C0161h6.java:1541", "详情页大会员区块：7.4.0 未移植"),
        Gated("", "remove_video_honor", SITE_VIDEO_FLAGS, "视频荣誉：7.4.0 未移植"),
        Gated("", "purify_live_popups/动态过滤", "C0122fb.java:166 + C0468v7.java:2030", "动态/直播弹窗过滤：本模块无对应实现"),
    )

    /** 总闸是否打开。 */
    internal fun on(hidden: Boolean): Boolean = hidden

    /** 门控判定：上游写法就是 `hidden && 该项开关`。 */
    internal fun isActive(hidden: Boolean, switchOn: Boolean): Boolean = hidden && switchOn

    /** 抽屉项是**反向**关系（`drawer && !hidden`）：总闸打开时上游不再移除底栏「我的」项。 */
    internal fun isDrawerAllowed(drawerOn: Boolean, hidden: Boolean): Boolean = drawerOn && !hidden

    /** 常量化的「反向」标记，供审计与单测断言（不参与逻辑）。 */
    internal const val DRAWER_INVERTED = true

    /** 当前被门控而**未生效**的项数（含只有配置入口的项）。 */
    internal fun activeCount(hidden: Boolean, switchOn: (String) -> Boolean): Int =
        GATED.count { isActive(hidden, switchOn(it.ourKey)) }

    /** 其中运行期真正落地过的项数（[Gated.runtime] = true）。 */
    internal fun activeRuntimeCount(hidden: Boolean, switchOn: (String) -> Boolean): Int =
        GATED.count { it.runtime && isActive(hidden, switchOn(it.ourKey)) }


    /** 设置页摘要：状态 + 哪几项正被门控 + 未移植项数量。 */
    internal fun summary(hidden: Boolean, switchOn: (String) -> Boolean): String {
        val runtimeOn = GATED.filter { it.runtime && switchOn(it.ourKey) }
        val configOnlyOn = GATED.filter { !it.runtime && switchOn(it.ourKey) }
        val suffix = if (configOnlyOn.isEmpty()) {
            ""
        } else {
            "；另有 ${configOnlyOn.size} 项本模块只有配置与入口（${configOnlyOn.joinToString("、") { it.label }}），运行期未移植"
        }
        if (!hidden) {
            return if (runtimeOn.isEmpty()) {
                "键 roam.hidden：已关闭；被它门控的运行期项（${GATED.count { it.runtime }} 项）当前均未开启，行为与开启总闸无差异$suffix"
            } else {
                "键 roam.hidden：已关闭，因此已打开的 ${runtimeOn.joinToString("、") { it.label }} **不生效**（上游语义：总闸 && 该项）$suffix"
            }
        }
        return if (runtimeOn.isEmpty()) {
            "键 roam.hidden：已开启；被门控的开关一个都没开，暂无差异$suffix"
        } else {
            "键 roam.hidden：已开启，门控生效中：${runtimeOn.joinToString("、") { it.label }}$suffix"
        }
    }

    /** 只记数量，不记开关明细。 */
    internal fun describe(hidden: Boolean, active: Int): String =
        "hidden=${if (hidden) "on" else "off"} gatedActive=$active/${GATED.size} notPorted=${NOT_PORTED.size}"
}
