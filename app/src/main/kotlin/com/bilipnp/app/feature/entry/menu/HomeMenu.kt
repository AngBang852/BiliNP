package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.HomeTabAction
import com.bilipnp.app.feature.roam.HomeTabPolicy
import com.bilipnp.app.feature.roam.TextListAction

/**
 * 「首页」页。
 *
 * 页面条目顺序：
 * ```
 * customize_bottom → home_tab → filter_home_recommend → filter_popular
 * → disable_auto_refresh → block_recommend_guidance → add_bangumi → add_movie → add_korea
 * → purify_game → block_top_activity → drawer → disable_main_page_story
 * → block_home_recent_used → dynamic_no_up_recall → pegasus_cover_ratio
 * ```
 * 底栏入口保留在页面最前；推荐过滤的 13 个 `roam.home.*` 键直接铺开；热门过滤包含
 * top_entrance / topic_list / rcmd_up / live / by_keyword；顶部标签使用固定 7 项多选。
 * 本模块特有的 `roam.also_relate`「过滤规则同时应用于视频下方推荐」紧随「过滤推荐内容」总开关。
 *
 * 交互约定：
 * - 底栏与顶部标签都按「勾选 = 隐藏」处理，默认全部显示；
 * - 底栏只剩一条「需要隐藏的底栏项目」，写入 `roam.hide_bottom_items`；
 * - 旧键 `adblock.home.tabs` 在保存时迁移并清空；
 * - 原「移动我的页面到侧边栏」已移除，键 `roam.drawer` 不再消费。
 */
internal object HomeMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // 原本这里是 PreferenceCategory 的分组标题
        // （只带摘要「部分选项需要重启两次才能生效」），本模块早先把它渲染成了一条可点行，等于在
        // 「首页」页里又放了一个「首页」按钮。现在改成把摘要挂到页面自身（PreferenceScreen#setSummary），
        // 页内不再出现同名行。
        PrefKit.set(screen, "setSummary", "修改后一般重启一次生效，部分选项即时生效")

        // —— 0. `customize_bottom`（底栏子页）内联，位置保持在最前 ——
        // 该项以**白名单**（`showing_bottom_items`，勾选=展示）为原始语义；现-19 结论
        // 统一成**勾选=隐藏**（与下面「需要隐藏的顶部标签」同一口径），默认不勾 = 全部显示。
        // 原并列的「自定义底栏」「隐藏首页底栏标签（按 tabId）」「底栏三处开关的关系」三行是重复入口，
        // 已删除 —— 见本文件类注释与 [BottomBarAction]。
        //
        // 同一个坑在这一页也有两处：底栏 / 顶部标签原来都是 `PrefKit.infoRowClickable`，
        // 它产出 `UiNode.Action` → 点击跑 `BottomBarAction.promptHide` / `HomeTabAction.prompt`，
        // 也就是**宿主时代的 AlertDialog**。WebUI 里 `pick:bottom` / `pick:top` 子页
        // （`MenuBridge.pickItems`）早就写好了，但真实菜单数据走的是本文件，
        // 所以只有浏览器预览能看到新界面，真机一直是老弹窗。
        //
        // 现在统一改成 `MenuKit.checkListRow`（产出 `UiNode.Nav` → `pick:*` 子页），
        // 与「我的页 → 需要隐藏的项目」同一条链路。
        // 底栏项已按 2026-11-27 需求迁到「功能 → 页面净化 → 底栏项」，
        // 首页页只保留顶部标签和内容净化相关项。

        // —— 1. `home_tab`：需要隐藏的顶部标签（固定 7 项多选）——
        // 固定 7 个复选框（直播/推荐/热门/番剧/影视/韩综/其它），
        // 这里换成同一份 7 项列表的多选对话框（键 `roam.hide_top_tabs`）。
        // 旧键 `adblock.home.tabs`（按 tabId 管底栏）的菜单行已在 2026-10-19 删除，
        // 其值由底栏那一行在保存时迁移并清空 —— 见 [BottomBarAction] 类注释。
        MenuKit.add(
            screen,
            MenuKit.checkListRow(
                ctx, cl, HomeTabPolicy.TITLE,
                HomeTabPolicy.summary(Prefs.string(HomeTabPolicy.KEY)),
                MenuKit.PAGE_PICK_TOP,
            ) { HomeTabAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
        )
        // 2. `filter_home_recommend`：**收进二级页**（2026-10-19 ）
        // 「都说了要你看哔哩X的菜单，你把那些选项都铺开干嘛？都收起来放进过滤推荐内容里啊，
        // 就不能有二级菜单三级菜单四级菜单？也不要什么总开关，过滤推荐内容不需要开关。」
        // ⇒ 首页页只留这一条**导航行**（无开关）：点进去 = `filter_home_recommend` 页，
        //   里面两项：按类型过滤（16 项多选）/ 按关键词过滤（第三级页）。
        // 「总开关」`roam.home_filter` 的 UI 与逻辑门都已取消 —— 生效与否只取决于有没有配置。
        MenuKit.add(
            screen,
            MenuKit.nav(
                ctx, cl,
                "bilipnp_nav_home_filter",
                "过滤推荐内容",
                HomeFilterMenu.summary(),
                MenuKit.PAGE_HOME_FILTER,
            ),
        )

        // 3. 热门页净化四开关 + 「过滤热门内容」：**2026-10-20 整组从菜单删除**
        // 行不再出现；底层键（roam.hot.block.* / roam.hot_items）与消费点仍在，默认关 = 零行为。
        // 需要时可经配置导入或命令文件打开，只是不再占菜单。

        // —— 4. 屏蔽个性化推荐指引 ——
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE, "屏蔽个性化推荐指引", ""))

        // 6~8. 「添加其他地区番剧/影视/韩综」已删除
        //   菜单行与 TabInjectFeature 装钩一并移除，不再提供该入口。

        // —— 9~10. 入口净化 ——
        MenuKit.add(
            screen,
            MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_PURIFY_GAME, "隐藏游戏中心", ""),
        )
        // 「隐藏右上角热门活动图标」已删除（功能下线）。

        // 10.5（2026-11-06 ）：移除搜索框内文字
        // 首页顶部搜索胶囊里的轮播热搜词/占位文本置空，搜索图标与点击跳转保留。
        // hook 点与失败降级见 feature/home/HomeSearchTextFeature.kt 文件头。
        MenuKit.add(
            screen,
            MenuKit.switchRow(ctx, cl, Prefs.K_HOME_RM_SEARCH_TEXT, "移除搜索框内文字", ""),
        )

        // —— 10.6（本模块自带，）：长按封面保存封面 ——
        // 长按首页卡片 → 更多菜单里多一颗「保存封面」，写进系统「下载」目录。
        MenuKit.add(
            screen,
            MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SAVE_COVER, "长按封面保存封面", ""),
        )

        // —— 10.7（2026-12-29）：移除视频满意度调查弹窗 ——
        // 退出视频播放回到首页时，偶尔在刚才那条视频的卡片上出现「您对该视频的内容满意吗？」调查弹窗
        // （满意/一般/不满意）。开启后屏蔽；钩子见 feature/roam/HomeSatisfactionFeature.kt。
        MenuKit.add(
            screen,
            MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HOME_BLOCK_SATISFACTION, "移除视频满意度调查弹窗", ""),
        )

        // —— 11. 「点击头像跳转我的页」已删除（功能下线） ——

        // 13. （最近使用 / 动态角标 / 封面比例）：**2026-10-20 整组删除**
        // 三行不再出现；底层键（roam.block_recent / roam.dyn_no_up_recall / roam.cover_ratio）
        // 与消费点保留，默认关 = 零行为，需要时可经配置导入或命令文件打开。
    }
}
