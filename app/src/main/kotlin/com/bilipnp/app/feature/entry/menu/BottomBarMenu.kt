package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.BottomBarFeature
import com.bilipnp.app.feature.roam.BottomBarPolicy
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 「页面净化 → 底栏」。
 *
 * 第一行是 **底栏项目管理**（整页），里面做拖动排序、替换、删除、添加；
 * 旧的勾选页（`PAGE_PICK_BOTTOM`）保留为内部路由，但入口已由管理页取代。
 */
internal object BottomBarMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.add(
            screen,
            MenuKit.nav(
                ctx, cl, "bottom:manage", BottomBarPolicy.TITLE_HIDE, hiddenSummary(ctx),
                MenuKit.PAGE_BOTTOM_MANAGE,
            ),
        )
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT, "净化红点"))
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BOTTOM_LIQUID_DOCK, "液态玻璃底栏"))
        // 2026-12-24：底栏样式二选一（glass = 液态玻璃；expressive = 胶囊 + 滑动药丸 + 只在选中项显示文字）
        MenuKit.add(
            screen,
            com.bilipnp.app.ui.nativeui.UiNode.MenuButtons(
                title = "",
                key = "bottom:dock_style",
                items = listOf(
                    com.bilipnp.app.ui.nativeui.UiNode.MenuButtons.Item(
                        label = "底栏样式",
                        current = Prefs.string("roam.bottom.dock.style", "glass"),
                        options = listOf("glass" to "液态玻璃", "expressive" to "Expressive"),
                        onPick = { v ->
                            Prefs.putLocal("roam.bottom.dock.style", v)
                        },
                    ),
                ),
            ),
        )
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR, "隐藏直播头像"))
    }

    /** 底栏项目管理整页：自定义 View（拖动 + 每行多控件），见 `BottomBarManagerPage`。 */
    fun fillManage(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.add(
            screen,
            UiNode.Custom(key = "bottom:manage:page") { c ->
                com.bilipnp.app.feature.roam.BottomBarManagerPage.build(c)
            },
        )
    }

    /** Small text under the row: only the currently hidden item names. */
    private fun hiddenSummary(ctx: Context): String {
        val entries = BottomBarFeature.candidates(ctx)
        if (entries.isEmpty()) return "暂无底栏候选项"
        val hidden = BottomBarPolicy.parseHidden(BottomBarFeature.hiddenRaw()) +
            BottomBarPolicy.parseHidden(
                com.bilipnp.app.core.config.Prefs.string(
                    com.bilipnp.app.core.config.Prefs.K_ADBLOCK_HOME_TABS,
                ),
            )
        val names = entries.filter { BottomBarPolicy.isHidden(it, hidden) }.map { it.name }
        return if (names.isEmpty()) "未隐藏任何底栏项目" else "已隐藏：" + names.joinToString("、")
    }

    /** The actual checkbox page reached from the 底栏 row（历史路由，管理页取代入口）。 */
    fun fillPick(screen: Any, ctx: Context, cl: ClassLoader) {
        val entries = BottomBarFeature.candidates(ctx)
        val hidden = BottomBarPolicy.parseHidden(BottomBarFeature.hiddenRaw()) +
            BottomBarPolicy.parseHidden(
                com.bilipnp.app.core.config.Prefs.string(
                    com.bilipnp.app.core.config.Prefs.K_ADBLOCK_HOME_TABS,
                ),
            )
        MenuKit.add(
            screen,
            MenuKit.checkListBody(
                MenuKit.PAGE_PICK_BOTTOM,
                items = { entries.map { it.name to BottomBarPolicy.isHidden(it, hidden) } },
                emptyText = BottomBarPolicy.MSG_NO_CAPTURE,
                onSave = { picked ->
                    val checked = BooleanArray(entries.size) { entries[it].name in picked }
                    val msg = com.bilipnp.app.feature.roam.BottomBarAction.saveHide(checked, entries)
                    MenuKit.toast(ctx, msg)
                },
            ),
        )
    }
}
