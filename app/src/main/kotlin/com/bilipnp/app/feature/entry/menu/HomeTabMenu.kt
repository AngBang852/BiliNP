package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.HomeTabAction
import com.bilipnp.app.feature.roam.HomeTabPolicy

/** Native checkbox body for 「首页 → 需要隐藏的顶部标签」. */
internal object HomeTabMenu {
    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        val picked = HomeTabPolicy.parse(Prefs.string(HomeTabPolicy.KEY))
        MenuKit.add(
            screen,
            MenuKit.checkListBody(
                MenuKit.PAGE_PICK_TOP,
                items = {
                    HomeTabPolicy.LABELS.mapIndexed { i, label ->
                        label.toString() to (HomeTabPolicy.VALUES[i].toString() in picked)
                    }
                },
                emptyText = "没有可隐藏的顶部标签",
                onSave = { chosen ->
                    val checked = BooleanArray(HomeTabPolicy.VALUES.size) {
                        HomeTabPolicy.LABELS[it].toString() in chosen
                    }
                    MenuKit.toast(ctx, HomeTabAction.save(checked))
                },
            ),
        )
    }
}
