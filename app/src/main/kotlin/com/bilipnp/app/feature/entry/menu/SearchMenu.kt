package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

/**
 * 「搜索页」页 —— 2026-12-02 第三轮：所有项目小字留空。
 */
internal object SearchMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "搜索页") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT, "移除搜索框内文字", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_SEARCH_HIDE_TRENDING, "移除bilibili热搜榜单", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_SEARCH_HIDE_DISCOVER, "移除搜索发现", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_SEARCH_CLEAN, "净化搜索结果", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_SEARCH_HIDE_FEEDBACK, "移除反馈按钮", ""))
        }
    }
}
