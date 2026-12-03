package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

/**
 * 「用户空间页」页：
 * ```
 * 修复UP主空间 / 允许查看拉黑你的UP主空间
 * 移除小店入口 / 移除小店分页 / 移除充电问答入口 / 移除大航海入口 / 移除充电按钮
 * ```
 * 2026-11-30 用户删除了「修复小站图文 / 添加专栏标签 / 复制UID去前缀 / 需要屏蔽的元素 / 净化用户空间」，
 * 同时新增上面 5 个入口移除开关。
 */
internal object SpaceMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "用户空间页") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_FIX_SPACE, "修复UP主空间", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST, "允许查看拉黑你的UP主空间", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_HIDE_SHOP_ENTRY, "移除小店入口", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_HIDE_SHOP_TAB, "移除小店分页", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_HIDE_CHARGE_QA, "移除充电问答入口", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_HIDE_GUARD, "移除大航海入口", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_HIDE_CHARGE_BUTTON, "移除充电按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_HIDE_RESERVATION, "移除视频预约按钮", ""))
        }
    }
}
