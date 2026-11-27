package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.feature.roam.BottomBarAction
import com.bilipnp.app.feature.roam.BottomBarFeature
import com.bilipnp.app.feature.roam.BottomBarPolicy

/** 「页面净化 → 底栏项」：只展示首页底部导航的当前候选项，勾选 = 隐藏。 */
internal object BottomBarMenu {
    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        val entries = BottomBarFeature.candidates(ctx)
        val hidden = BottomBarPolicy.parseHidden(BottomBarFeature.hiddenRaw()) +
            BottomBarPolicy.parseHidden(com.bilipnp.app.core.config.Prefs.string(
                com.bilipnp.app.core.config.Prefs.K_ADBLOCK_HOME_TABS,
            ))
        MenuKit.add(
            screen,
            MenuKit.checkListBody(
                MenuKit.PAGE_BOTTOM_ITEMS,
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
