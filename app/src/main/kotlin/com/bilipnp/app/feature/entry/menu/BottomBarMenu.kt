package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.BottomBarAction
import com.bilipnp.app.feature.roam.BottomBarFeature
import com.bilipnp.app.feature.roam.BottomBarPolicy

/** 「页面净化 → 底栏」：先给一个「需要隐藏的底栏项目」入口，点进去才是勾选项。 */
internal object BottomBarMenu {
    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.add(
            screen,
            MenuKit.checkListRow(
                ctx, cl, BottomBarPolicy.TITLE_HIDE, hiddenSummary(ctx),
                MenuKit.PAGE_PICK_BOTTOM,
            ) { BottomBarAction.promptHide(ctx) { msg -> MenuKit.toast(ctx, msg) } },
        )
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT, "净化红点"))
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BOTTOM_LIQUID_DOCK, "液态玻璃底栏"))
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR, "隐藏直播头像"))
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

    /** The actual checkbox page reached from the 底栏 row. */
    fun fillPick(screen: Any, ctx: Context, cl: ClassLoader) {
        val entries = BottomBarFeature.candidates(ctx)
        val hidden = BottomBarPolicy.parseHidden(BottomBarFeature.hiddenRaw()) +
            BottomBarPolicy.parseHidden(com.bilipnp.app.core.config.Prefs.string(
                com.bilipnp.app.core.config.Prefs.K_ADBLOCK_HOME_TABS,
            ))
        MenuKit.add(
            screen,
            MenuKit.checkListBody(
                MenuKit.PAGE_PICK_BOTTOM,
                items = { entries.map { it.name to BottomBarPolicy.isHidden(it, hidden) } },
                emptyText = BottomBarPolicy.MSG_NO_CAPTURE,
                onSave = { picked ->
                    val checked = BooleanArray(entries.size) { entries[it].name in picked }
                    val msg = BottomBarAction.saveHide(checked, entries)
                    MenuKit.toast(ctx, msg)
                },
            ),
        )
    }
}
