package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.adblock.JsonHookFeature
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.MineHideAction

/**
 * 「我的页」页 —— 对应 BiliRoamingX `biliroaming_setting_customize_mine.xml`。
 *
 * 上游条目名与顺序照抄：
 * ```
 * 页面样式 / 净化红点 / 移除我的大会员横幅 / 屏蔽活动条 / 需要展示的项目 /
 * 添加频道中心 / 添加听视频 / 切换深色模式时弹框确认
 * ```
 * 「需要展示的项目」在上游是 `CustomizeDrawerFragment` 图形化勾选；本模块用同一行的
 * [TextListAction] 多行输入框，摘要里把最近一次从宿主捕获到的**真实条目名**列出来供照着填。
 *
 * 「修复稍后再看」是宿主兼容兜底项，按用户 m01185 归「视频详情页」页，不放本页。
 */
internal object MineMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★ 2026-11-06 用户：「我的页的页面样式卡片的页面样式三档互斥，选一个立刻生效，这个删掉」。
        //   原来的「页面样式」分组（默认 / 按钮样式 / 列表样式 三档单选，写 roam.drawer_style）
        //   整组移除，菜单里不再出现。`styleSwitches` 函数保留未删，避免动到其它引用与历史配置读取。
        MenuKit.section(screen, ctx, cl, "我的页") {
            // ★ 2026-10-21 用户定案：本页条目的说明小字一律去掉（与漫游X 一致），
            //   说明只留在源码 KDoc 里。上游这三个开关本来也没有 android:summary。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_PURIFY_REDDOT, "净化红点", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_RM_MY_VIP_BANNER, "移除我的大会员横幅", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BLOCK_TIPS, "屏蔽活动条", ""))
            // ★ 2026-10-29 用户：「点我的页需要隐藏的项目怎么还是老的选择弹窗？老的菜单没删？」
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
            // ★ 2026-10-21 用户定案：菜单结构与漫游X 的 `biliroaming_setting_customize_mine.xml` 一致，
            //   只保留真正可用、上游真正有的条目。
            //   已按用户要求删除：「需要展示的项目」（改名为「需要隐藏的项目」并一行到底）、
            //   「添加频道中心」（宿主 7.4.0 的频道页 `ChannelAllActivity` 加载失败，功能无意义）、
            //   「添加听视频」（CN 版自带）、「切换深色模式时弹框确认」（7.4.0 无实现点）。
        }
    }

}
