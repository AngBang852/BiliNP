package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.adblock.SearchPurifyPage
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 「净化搜索页面」子页 —— 对应 BiliRoamingX `biliroaming_setting_purify_search_types.xml`。
 *
 * 上游那一页只有一个 `CheckBoxGroupPreference`（`android:key="purify_search_types"`，
 * 3 个取值 `words`/`trending`/`recommend`）。本模块的菜单底座没有多选控件，改成
 * **3 行独立开关**，落同一个集合键 [Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES]——形态偏离、语义一致。
 *
 * 行 key 用 `bilipnp.search.purify.<token>` 且走 `setPersistent(false)`，真正的存储是集合键本体。
 */
internal object SearchPurifyMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.add(
            screen,
            PrefKit.infoRow(
                ctx, cl, "净化搜索页面",
                "「默认关键词」清空搜索框下的默认词；「热搜」清空热搜榜；" +
                    "「发现」清空发现列表。勾任意一项还会顺带去掉推荐理由小字（上游行为）",
            ),
        )
        SearchPurifyPage.TYPES.forEach { (label, token) ->
            MenuKit.add(screen, typeRow(ctx, cl, label, token))
        }
    }

    private fun typeRow(ctx: Context, cl: ClassLoader, label: String, token: String): Any? {
        val on = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES).contains(token)
        return PrefKit.switchRow(ctx, cl, "bilipnp.search.purify.$token", label, "", on) { checked ->
            val next = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES).toMutableSet()
            if (checked) next.add(token) else next.remove(token)
            Prefs.putTokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES, next)
        }
    }
}
