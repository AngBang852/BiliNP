package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.SpaceHideAction
import com.bilipnp.app.feature.roam.SpaceHidePolicy

/**
 * 「用户空间页」页 —— 对应 BiliRoamingX `biliroaming_setting_space.xml`。
 *
 * 上游条目名与顺序照抄：
 * ```
 * 修复UP主空间 / 添加专栏标签 / 允许查看拉黑你的UP主空间 / 复制UID时去掉“UID:”前缀 /
 * 需要屏蔽的元素
 * ```
 * 「需要屏蔽的元素」在上游是图形化多选（`biliroaming_space_entries`），本模块用文本行编辑，
 * key 是 `adblock.space.keys`（`JsonHookFeature` 读它决定移除哪些区块）。
 */
internal object SpaceMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "用户空间页") {
            // ★ 2026-10-31 用户：「用户空间页的选项小字去掉，需要屏蔽的元素有子页选项」
            //   ⇒ 摘要全部空串；「需要屏蔽的元素」改成一行入口 + 勾选子页。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_FIX_SPACE, "修复UP主空间", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_COMPAT_SMALL_STATION, "修复小站图文", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_ADD_ARTICLE_TAB, "添加专栏标签", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST, "允许查看拉黑你的UP主空间", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_UID_COPY_NO_PREFIX, "复制UID时去掉“UID:”前缀", ""))
            // 需要屏蔽的元素：固定候选 + 勾选（与首页「按类型过滤」同一条链路）
            it(
                MenuKit.checkListRow(
                    ctx, cl,
                    "需要屏蔽的元素",
                    SpaceHidePolicy.summary(Prefs.string(Prefs.K_ADBLOCK_SPACE_KEYS)),
                    MenuKit.PAGE_SPACE_ELEMENTS,
                ) { SpaceHideAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_PURIFY_SPACE, "净化用户空间", ""))
        }
    }
}
