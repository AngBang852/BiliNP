package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.adblock.SearchTypeFilter
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 「按类型净化搜索结果」子页 —— 对应 BiliRoamingX `biliroaming_setting_filter_search_type.xml`。
 *
 * 上游那一页只有一个 `CheckBoxGroupPreference`（`android:key="filter_search_type"`，
 * 取值来自 `biliroaming_search_type_entries` / `_values` 15 组）。本模块的菜单底座没有
 * 多选控件，所以**改成 15 行独立开关**，落到同一个集合键 [Prefs.K_ADBLOCK_SEARCH_TYPES]。
 * 这是菜单形态的刻意偏离，语义与上游一致（勾选哪些就把哪些从搜索结果里删掉）。
 *
 * 行 key 用 `bilipnp.search.type.<token>` 且 `setPersistent(false)`：真正的存储是集合键本体，
 * 这些 key 只是一行的身份标识（跟 `bilipnp_nav_*` 同一个用法）。
 */
internal object SearchTypeMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.add(
            screen,
            PrefKit.infoRow(
                ctx, cl, "按类型净化搜索结果",
                "选择要屏蔽的搜索结果类型；全不选 = 不干预（不会删任何结果）",
            ),
        )
        SearchTypeFilter.TYPES.forEach { (label, token) ->
            MenuKit.add(screen, typeRow(ctx, cl, label, token))
        }
    }

    private fun typeRow(ctx: Context, cl: ClassLoader, label: String, token: String): Any? {
        val on = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES).contains(token)
        return PrefKit.switchRow(ctx, cl, "bilipnp.search.type.$token", label, "", on) { checked ->
            val next = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES).toMutableSet()
            if (checked) next.add(token) else next.remove(token)
            Prefs.putTokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES, next)
        }
    }
}
