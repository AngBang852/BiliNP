package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.adblock.JsonHookFeature
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.MineHideAction

/**
 * 「我的页」页。
 *
 * 条目：页面样式 / 净化红点 / 移除我的大会员横幅 / 屏蔽活动条 / 需要隐藏的项目。
 * 「需要隐藏的项目」使用 [TextListAction] 多行输入框，摘要列出最近捕获到的真实条目名。
 *
 * 「修复稍后再看」是宿主兼容兜底项，归「视频详情页」页。
 */
internal object MineMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "") {
            // Three mutually exclusive choices; selecting one applies to the Mine page holder style.
            // off = leave the host untouched, list = single-column list, button = icon grid.
            it(
                MenuKit.radioSubRow(
                    ctx, cl,
                    Prefs.K_ROAM_DRAWER_STYLE,
                    "页面样式",
                    arrayOf("默认", "列表", "图标"),
                    arrayOf("off", "list", "button"),
                    read = { Prefs.string(Prefs.K_ROAM_DRAWER_STYLE) },
                    onPick = { value ->
                        if (!Prefs.putLocal(Prefs.K_ROAM_DRAWER_STYLE, value)) {
                            MenuKit.toast(ctx, "保存失败")
                        }
                    },
                    // 页面标题已经是「页面样式」，正文分组不再重复同一行字。
                    bodyTitle = "",
                ),
            )
            // 本页条目的说明小字一律去掉，说明只留在源码 KDoc 里。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_PURIFY_REDDOT, "净化红点", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_RM_MY_VIP_BANNER, "移除我的大会员横幅", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BLOCK_TIPS, "屏蔽活动条", ""))
            //
            // 根因：这一行一直用 `PrefKit.infoRowClickable` —— 它产出 `UiNode.Action`，
            // 点击走 `runAction(key)` → `node.run.invoke()` → `MineHideAction.prompt(ctx)`，
            // 也就是**宿主时代的 AlertDialog 多选弹窗**。底栏/顶部标签早就改成
            // 「nav → `pick:*` 子页 → `MenuBridge.pickItems`」了，只有这一行漏掉。
            //
            // 现在统一走同一条路：产出 `UiNode.Nav(pageId = "pick:mine")`，
            // WebUI 渲染成子页勾选列表（数据来自 `pickItems("mine")`，与原生对话框同一份候选）。
            it(
                MenuKit.checkListRow(
                    ctx, cl,
                    MineHideAction.TITLE,
                    "",
                    MenuKit.PAGE_PICK_MINE,
                ) { MineHideAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )
            // 菜单只保留真正可用、且有实现支撑的条目。
            // 已（改名为「需要隐藏的项目」并一行到底）、
            //   「添加频道中心」（宿主 7.4.0 的频道页 `ChannelAllActivity` 加载失败，功能无意义）、
            //   「添加听视频」（CN 版自带）、「切换深色模式时弹框确认」（7.4.0 无实现点）。
        }
    }

}
