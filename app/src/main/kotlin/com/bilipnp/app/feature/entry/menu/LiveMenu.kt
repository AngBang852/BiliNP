package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.LivePurifyAction
import com.bilipnp.app.feature.roam.LivePurifyPolicy
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 「直播间」页。
 *
 * 条目：禁止滑动切换直播间 / 禁用双击点赞 / 净化直播间浮窗 / 默认原画 /
 * 禁止自动开启小窗播放 / 移除水印 / 屏蔽实名认证弹窗 / 直播间按钮移除等。
 * 7.4.0 没有实现点的项写成只读说明行，不留可点的占位开关。
 * 已接线的「净化直播间浮窗 / 移除水印 / 屏蔽实名认证弹窗」走 fastjson 钩面
 * （`feature/adblock/JsonHookFeature.kt` 的 `LIVE_ROOM_INFO` 分支）。
 * `roam.live_qoe` 未在 7.4.0 定位到锚点，菜单不展示该行（键保留）。
 */
internal object LiveMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "") {
            // ★ 2026-10-31 「直播间项目里各项小字说明去掉，净化直播间浮窗有子页选项
            //   不应有开关，禁止向左滑动弹出抽屉删掉，强制旧版直播间样式删掉」
            //   ⇒ 全部摘要空串；净化直播间浮窗改成「一行入口 + 勾选子页」；删两项。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_NO_SWITCH, "禁止滑动切换直播间", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_DOUBLE_PAUSE, "禁用双击点赞", ""))
            // 净化直播间浮窗：多选集合 ⇒ 一行入口 + 子页勾选（不再挂开关）
            it(
                MenuKit.checkListRow(
                    ctx, cl,
                    LivePurifyPolicy.TITLE,
                    LivePurifyPolicy.summary(Prefs.tokenSet(LivePurifyPolicy.KEY)),
                    MenuKit.PAGE_LIVE_PURIFY,
                ) { LivePurifyAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_MAX_QN, "默认原画", ""))
            // ★ 已删：「禁止向左滑动弹出抽屉」（7.4.0 无实现点）、
            //   「强制旧版直播间样式」（LiveRoomLegacyPolicy）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_FLOAT, "禁止自动开启小窗播放", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_REMOVE_LIVE_WATERMARK, "移除水印", ""))
            // 直播间按钮移除
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_INTERACT, "移除互动指令按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_POPULARITY, "移除人气票按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_GIFT, "移除礼物按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_FANS_CLUB, "移除粉丝团按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_SHOPPING, "移除购物车按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_MORE, "移除更多直播按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_FLOWER, "移除小花花按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_HELP_PLAY, "移除帮我玩按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_LINK_MIC, "移除连麦按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LIVE_HIDE_RANK, "移除排行榜按钮", ""))
        }
    }
}
