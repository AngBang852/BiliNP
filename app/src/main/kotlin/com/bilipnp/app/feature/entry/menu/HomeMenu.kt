package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.BottomBarAction
import com.bilipnp.app.feature.roam.BottomBarFeature
import com.bilipnp.app.feature.roam.BottomBarPolicy
import com.bilipnp.app.feature.roam.CoverRatioPolicy
import com.bilipnp.app.feature.roam.HomeTabAction
import com.bilipnp.app.feature.roam.HomeTabPolicy
import com.bilipnp.app.feature.roam.TextListAction

/**
 * 「首页」页 —— 对应 BiliRoamingX `biliroaming_setting_customize_home.xml`。
 *
 * 上游这一页是**平铺的**（首行 `category_customize_home` 带摘要「部分选项需要重启两次才能生效」，
 * 之后 15 条同层），本模块照抄这个形状，不另加分组标题。
 *
 * 2026-10-17 用户 m03237 三条修正：
 * 1. 上游首行的 `category_customize_home` 是**分组标题**，本模块曾把它渲成一条标题为「首页」的可点行，
 *    等于「首页」页里又出现一个「首页」按钮 → 改成把摘要挂到 `PreferenceScreen#setSummary`，页内不再有同名行。
 * 2. 补上上游的 `showing_bottom_items`「需要展示的底栏项目」（白名单多选），与既有的
 *    「自定义底栏」（黑名单多选）并列，两个入口写同一份配置。
 * 3. 「需要隐藏的顶部标签」原先是自由文本（要用户自己敲 tabId），改成上游那套**固定 7 项多选**
 *    （直播/推荐/热门/番剧/影视/韩综/其它，见 [HomeTabPolicy]）；旧的 `adblock.home.tabs`
 *    改标题为「隐藏首页底栏标签（按 tabId）」，它管的是**底栏**，不再冒充顶部标签。
 *
 * 2026-10-17 行序修正（本文件当前形态）：
 * 页内 37 行的顺序**严格照 `biliroaming_setting_customize_home.xml` 的声明顺序**排：
 * ```
 * customize_bottom → home_tab → filter_home_recommend → filter_popular
 * → disable_auto_refresh → block_recommend_guidance → add_bangumi → add_movie → add_korea
 * → purify_game → block_top_activity → drawer → disable_main_page_story
 * → block_home_recent_used → dynamic_no_up_recall → pegasus_cover_ratio
 * ```
 * 上游是子页、本模块内联的四块，展开在各自入口的位置上（子项顺序同样照上游子页 xml）：
 * - `customize_bottom`（上游 `biliroaming_setting_customize_bottom.xml`，只有 `showing_bottom_items` 一项）
 *   → 本模块**只保留**这一条底栏入口，放在页面**最前**（上游它就是第 1 条）。
 * - `filter_home_recommend`（上游 `FilterHomeRcmdFragment`）→ 13 个 `roam.home.*` 键直接铺在这里
 *   （原先这些键**没有任何 UI 入口**，用户只能导入配置文件才能用）。
 * - `filter_popular`（上游 `biliroaming_setting_filter_popular.xml`：top_entrance / topic_list / rcmd_up / live / by_keyword）
 *   → 四开关内联，且「过滤热门内容」这个关键词行按上游放在这四条**后面**。
 * - `home_tab`（上游 `CustomizeHomeTabFragment`）→ 7 项多选对话框。
 *
 * 上游没有、本模块自带的行，一律挂在**同类项的正下方**（用户要求「漫游x没有的项目放在类似项目下面」）：
 * - `roam.also_relate`「过滤规则同时应用于视频下方推荐」→ 紧随「过滤推荐内容」总开关。
 *
 * ★ 2026-10-19 用户定案（语义统一 + 去重）：
 * 底栏与顶部标签**都按「勾选 = 隐藏」**处理，默认一个都不勾 = 全部显示。
 * 底栏原先并列了四条行 —— 「需要展示的底栏项目」、由它派生的「自定义底栏（本模块额外项）」
 * （黑名单说法）、「隐藏首页底栏标签（按 tabId）」（旧键 `adblock.home.tabs`）以及
 * 「底栏三处开关的关系」说明行。四条讲的是同一条底栏、同一份隐藏集，属于**重复入口**，已删除，
 * 现在只剩一条「需要隐藏的底栏项目」：
 * - 勾中 = 隐藏该项（直接写 `roam.hide_bottom_items`，UI 层不做取反）；
 * - 打开对话框时把旧键 `adblock.home.tabs` 一并折进勾选状态，保存时迁移进新键并清空旧键
 *   （见 [BottomBarAction] 类注释），不留「全勾上却仍少项」的幽灵状态；
 * - （原「移动我的页面到侧边栏」已于 2026-10-20 按用户定案整项删除，键 `roam.drawer` 不再消费。）
 */
internal object HomeMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // 用户 m03237：「首页页面里怎么还有个首页按钮？」——上游这一行是 PreferenceCategory 的分组标题
        // （只带摘要「部分选项需要重启两次才能生效」），本模块早先把它渲染成了一条可点行，等于在
        // 「首页」页里又放了一个「首页」按钮。现在改成把摘要挂到页面自身（PreferenceScreen#setSummary），
        // 页内不再出现同名行。
        PrefKit.set(screen, "setSummary", "部分选项需要重启两次才能生效")

        // —— 0. 上游第 1 条 `customize_bottom`（底栏子页）在本模块内联，位置保持在最前 ——
        // 上游这一项是**白名单**（`showing_bottom_items`，勾选=展示）；本模块按用户 2026-10-19 定案
        // 统一成**勾选=隐藏**（与下面「需要隐藏的顶部标签」同一口径），默认不勾 = 全部显示。
        // 原并列的「自定义底栏」「隐藏首页底栏标签（按 tabId）」「底栏三处开关的关系」三行是重复入口，
        // 已删除 —— 见本文件类注释与 [BottomBarAction]。
        // ★ 2026-10-29 用户：「点我的页需要隐藏的项目怎么还是老的选择弹窗？老的菜单没删？」
        //
        // 同一个坑在这一页也有两处：底栏 / 顶部标签原来都是 `PrefKit.infoRowClickable`，
        // 它产出 `UiNode.Action` → 点击跑 `BottomBarAction.promptHide` / `HomeTabAction.prompt`，
        // 也就是**宿主时代的 AlertDialog**。WebUI 里 `pick:bottom` / `pick:top` 子页
        // （`MenuBridge.pickItems`）早就写好了，但真实菜单数据走的是本文件，
        // 所以只有浏览器预览能看到新界面，真机一直是老弹窗。
        //
        // 现在统一改成 `MenuKit.checkListRow`（产出 `UiNode.Nav` → `pick:*` 子页），
        // 与「我的页 → 需要隐藏的项目」同一条链路。
        MenuKit.add(
            screen,
            MenuKit.checkListRow(
                ctx, cl, BottomBarPolicy.TITLE_HIDE, BottomBarFeature.summary(ctx),
                MenuKit.PAGE_PICK_BOTTOM,
            ) { BottomBarAction.promptHide(ctx) { msg -> MenuKit.toast(ctx, msg) } },
        )

        // —— 1. 上游第 2 条 `home_tab`：需要隐藏的顶部标签（固定 7 项多选）——
        // 用户 m03237：「需要隐藏的顶部标签你让我自己填？列出条目勾选啊」
        // 上游 `customize_home_tab` 就是 7 个复选框（直播/推荐/热门/番剧/影视/韩综/其它），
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
        // —— 2. 上游第 3 条 `filter_home_recommend`：**收进二级页**（2026-10-19 用户定案）——
        // 用户原话：「都说了要你看哔哩X的菜单，你把那些选项都铺开干嘛？都收起来放进过滤推荐内容里啊，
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

        // —— 3. 热门页净化四开关 + 「过滤热门内容」：**2026-10-20 用户要求整组从菜单删除** ——
        // 行不再出现；底层键（roam.hot.block.* / roam.hot_items）与消费点仍在，默认关 = 零行为。
        // 需要时可经配置导入或命令文件打开，只是不再占菜单。

        // —— 4. 上游第 5 条：屏蔽个性化推荐指引（「禁止自动刷新」同日要求删除）——
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE, "屏蔽个性化推荐指引", "当关闭个性化推荐时，屏蔽开启指引弹窗"))

        // —— 6~8. 上游第 7~9 条：其它地区分页 ——
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_ADD_BANGUMI, "添加其他地区番剧", "在顶部标签添加大陆/港澳台番剧分页"))
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_ADD_MOVIE, "添加其他地区影视", "在顶部标签添加大陆/港澳台影视分页"))
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_ADD_KOREA, "添加其他地区韩综", "在顶部标签添加港澳台韩综分页"))

        // —— 9~10. 上游第 10~11 条：入口净化 ——
        MenuKit.add(
            screen,
            MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_PURIFY_GAME, "隐藏游戏中心", "移除游戏中心入口的在线数据；首页标签里的游戏入口同样需开启「启用隐藏功能」"),
        )
        MenuKit.add(screen, MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BLOCK_TOP_ACTIVITY, "隐藏右上角热门活动图标", ""))

        // —— 10.5（本模块自带，无上游对应项，2026-11-06 用户提出）：移除搜索框内文字 ——
        // 首页顶部搜索胶囊里的轮播热搜词/占位文本置空，搜索图标与点击跳转保留。
        // hook 点与失败降级见 feature/home/HomeSearchTextFeature.kt 文件头。
        MenuKit.add(
            screen,
            MenuKit.switchRow(
                ctx, cl, Prefs.K_HOME_RM_SEARCH_TEXT, "移除搜索框内文字",
                "去掉首页顶部搜索框里的轮播热搜文字，保留搜索图标与点击跳转",
            ),
        )

        // —— 11. 上游第 13 条：头像跳转（上游键 `disable_main_page_story`）——
        // 「移动我的页面到侧边栏」（上游 `drawer`）**已于 2026-10-20 按用户定案整项删除**：
        // 7.4.0 主框架没有左侧抽屉可弹（见 docs 阶段记录 §3n），菜单行不出现、
        // 底层键也不再被消费（`BottomBarFeature.drawerOn()` 恒 false）。
        MenuKit.add(
            screen,
            MenuKit.switchRow(
                ctx, cl, Prefs.K_ROAM_AVATAR_TO_MINE, "点击头像跳转“我的”页面",
                "点击头像跳转至「我的」页面而不是快捷刷短视频",
            ),
        )

        // —— 13. 上游第 14~16 条（最近使用 / 动态角标 / 封面比例）：**2026-10-20 用户要求整组删除** ——
        // 三行不再出现；底层键（roam.block_recent / roam.dyn_no_up_recall / roam.cover_ratio）
        // 与消费点保留，默认关 = 零行为，需要时可经配置导入或命令文件打开。
    }
}
