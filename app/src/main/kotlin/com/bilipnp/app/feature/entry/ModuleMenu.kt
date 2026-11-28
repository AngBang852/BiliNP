package com.bilipnp.app.feature.entry

import android.content.Context
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.DynFilterPolicy
import com.bilipnp.app.feature.roam.HomeFilterConfig
import com.bilipnp.app.feature.roam.HomeRecommendTypePolicy
import com.bilipnp.app.feature.entry.menu.AboutMenu
import com.bilipnp.app.feature.entry.menu.BackupMenu
import com.bilipnp.app.feature.entry.menu.BeautyMenu
import com.bilipnp.app.feature.entry.menu.BeautySubMenus
import com.bilipnp.app.feature.entry.menu.BottomBarMenu
import com.bilipnp.app.feature.entry.menu.DynamicMenu
import com.bilipnp.app.feature.entry.menu.DynKeywordMenu
import com.bilipnp.app.feature.entry.menu.HomeFilterKeywordMenu
import com.bilipnp.app.feature.entry.menu.HomeFilterMenu
import com.bilipnp.app.feature.entry.menu.HomeMenu
import com.bilipnp.app.feature.entry.menu.HomeTabMenu
import com.bilipnp.app.feature.entry.menu.LiveMenu
import com.bilipnp.app.feature.entry.menu.MineHideMenu
import com.bilipnp.app.feature.entry.menu.MenuKit
import com.bilipnp.app.feature.entry.menu.MineMenu
import com.bilipnp.app.feature.entry.menu.MiscMenu
import com.bilipnp.app.feature.entry.menu.OtherMenu
import com.bilipnp.app.feature.entry.menu.PlayerMenu
import com.bilipnp.app.feature.entry.menu.RootMenu
import com.bilipnp.app.feature.entry.menu.SearchMenu
import com.bilipnp.app.feature.entry.menu.SearchPurifyMenu
import com.bilipnp.app.feature.entry.menu.SearchTypeMenu
import com.bilipnp.app.feature.entry.menu.SpaceMenu
import com.bilipnp.app.feature.entry.menu.SponsorMenu
import com.bilipnp.app.feature.entry.menu.SponsorServerMenu
import com.bilipnp.app.feature.entry.menu.SubtitleStyleMenu
import com.bilipnp.app.feature.entry.menu.ToolMenu
import com.bilipnp.app.feature.entry.menu.UnlockLinesMenu
import com.bilipnp.app.feature.entry.menu.UnlockMenu
import com.bilipnp.app.feature.entry.menu.UposServerMenu
import com.bilipnp.app.feature.entry.menu.VideoMenu

/**
 * 宿主内「哔哩NP」模块菜单 —— **只负责分派**，各页内容见 `feature.entry.menu` 包。
 *
 * ## 结构（用户 2026-10-16 第二次定案：以 BiliRoamingX 的菜单为准）
 *
 * 用户指令原话（m00605）：「完全按照哔哩漫游x的菜单结构包括菜单项目名称都按他的来，功能不能少只能多。
 * 另外空降助手哔哩漫游x是通过搜索硬长字出来的，我们直接放在解锁番剧限制下面就行，
 * 其他没有对应的项目放搜索页项目下面。」＋「没有实现的项目也放上去，后面再实现。」
 *
 * 因此本模块的**一级入口 = BiliRoamingX 根菜单的 `PreferenceScreen` 项，一页对一页**，
 * 路由 id 直接用上游 XML 的 `android:key`（见 [MenuKit] 的 `PAGE_*`），可逐条追溯
 * 到 `_scratch_brx/BiliRoamingX-菜单全清单.txt`：
 *
 * | 一级入口（上游标题） | 上游 XML | 实现 |
 * |---|---|---|
 * | 解锁番剧限制 | `unlock_area_limit` | [UnlockMenu] |
 * | 播放器 | `customize_player` | [PlayerMenu] |
 * | 首页 | `customize_home` | [HomeMenu] |
 * | 动态页 | `customize_dynamic` | [DynamicMenu] |
 * | 我的页 | `customize_mine` | [MineMenu] |
 * | 直播间 | `customize_live_room` | [LiveMenu] |
 * | 视频详情页 | `customize_video_detail` | [VideoMenu] |
 * | 用户空间页 | `space` | [SpaceMenu] |
 * | 搜索页 | `search` | [SearchMenu] |
 * | 杂项 | `misc` | [MiscMenu] |
 * | 工具 | `tool` | [ToolMenu] |
 * | 备份与恢复 | `backup_category` | [BackupMenu] |
 * | 关于 | `about` | [AboutMenu] |
 *
 * 上游没有、而本模块必须有的两类**额外项**（用户 m00605 的「只能多」）：
 * 1. `roam.skip_reward_ad`（跳过激励视频广告）留在 [OtherMenu]；
 *    功能总闸（`feat.*` / `master`）与 `compat.*` 宿主异常兜底**已按用户 m01185 取消 UI 入口**：
 *    总闸组整组从 [OtherMenu] 删除（键仍在 [com.bilipnp.app.core.config.Prefs] 里，
 *    默认一律为开），`compat.*` 四个开关分别搬到视频详情页（[VideoMenu]）与播放器页（[PlayerMenu]）；
 * 2. 与上游某条目同主题的本模块条目（如字幕字号/颜色、弹幕屏蔽等级、线路与 UPOS 细节）
 *    —— 就地紧跟同主题的上游条目，不甩进 [OtherMenu]。
 *
 * 上游有、本模块未实现的条目一律用 [MenuKit.todo] 占位：灰掉 + 摘要前缀「未实现 ·」，
 * **不做成可点开关** —— 那正是评审 2.2 记录过的「僵尸开关」形态（点完只写一个没人读的键）。
 *
 * 「空降助手」的位置：上游是搜索「空降」硬长出来的，本模块按用户指令挂在「解锁番剧限制」下面，
 * 见 [RootMenu.addRootNav]。历史路由 id `PAGE_SPONSOR = "sponsor"` 保留不变，
 * [FEATURE_SPONSOR] 仍指向它，旧调用点不受影响。
 *
 * 仍然遵守 2026-10-13 定案里**没有被推翻**的三条：
 * 1. 不显示版本 / 激活状态 / 宿主 / 装钩点 / 日志 —— 诊断放模块 App；
 * 2. **来源模块不能作为菜单项**（「哔哩漫游」「兼容修复」这类名字不许出现在任何一级）；
 * 3. 每个子页的分组都 ≥2 项，没有子项的功能不单独开页。
 *
 * 所有写入都走 [com.bilipnp.app.core.config.Prefs.putLocal] —— 写的是**宿主进程内的**
 * SharedPreferences，它同时是冷启动权威源，所以改完即生效，无需任何回推通道。
 */
internal object ModuleMenu {

    /** 空降助手子页的路由 id（保留在 `ModuleMenu` 上，历史调用点不受影响）。 */
    internal const val FEATURE_SPONSOR = MenuKit.PAGE_SPONSOR

    /**
     * 填充某一页。
     *
     * @param featureId null = 模块主菜单；其余见 [MenuKit] 的 `PAGE_*` 常量。
     * @return true = 全部区块都填充成功。
     */
    fun fill(screen: Any, ctx: Context, cl: ClassLoader, featureId: String?): Boolean {
        // ★ 2026-10-23 原生模式（[NativeScreen] 正在收集）：`screen` 是哑对象，
        //   既不是宿主 PreferenceScreen 也不是 Context —— 一切宿主侧的收尾动作
        //   （setTitle / setOrderingAsAdded / alignToUpstream / dumpOrders）必须跳过，
        //   否则会对哑对象做反射调用（历史上这里把 Context 当 screen 传进来，
        //   触发 `Context.setTitle` 之类的失败并拖慢主线程）。
        val native = com.bilipnp.app.ui.nativeui.NativeScreen.active()
        if (!native) {
            RootMenu.setTitle(screen)
            // ★ 每页开始前重置全局 order 计数（见 MenuKit.orderSeq：四组共用 0,1,2… 会让行互相穿插）。
            MenuKit.beginPage()
            // ★ 根屏也按「插入顺序」排序：宿主默认按 order 属性排，与宿主自带条目共用数值空间，
            //   页面重建后顺序会变（用户反馈「上下滑动排序就会变」）。
            runCatching { MenuKit.setOrderingAsAdded(screen) }
        }
        var allOk = true
        fun block(name: String, body: () -> Unit) {
            runCatching(body).onFailure {
                allOk = false
                Logger.w("entry", "menu/$name: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
        when (featureId) {
            null -> block("root") { RootMenu.addRootNav(screen, ctx, cl) }
            MenuKit.PAGE_UNLOCK -> block(MenuKit.PAGE_UNLOCK) { UnlockMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_PLAYER -> block(MenuKit.PAGE_PLAYER) { PlayerMenu.fill(screen, ctx, cl) }
            // 「播放器 → 字幕样式」子页（上游 customize_subtitle_style；2026-10-30 用户 m00001）
            MenuKit.PAGE_SUBTITLE_STYLE ->
                block(MenuKit.PAGE_SUBTITLE_STYLE) { SubtitleStyleMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_HOME -> block(MenuKit.PAGE_HOME) { HomeMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_BOTTOM_ITEMS -> block(MenuKit.PAGE_BOTTOM_ITEMS) {
                BottomBarMenu.fill(screen, ctx, cl)
            }
            MenuKit.PAGE_PICK_BOTTOM -> block(MenuKit.PAGE_PICK_BOTTOM) {
                BottomBarMenu.fillPick(screen, ctx, cl)
            }
            MenuKit.PAGE_PICK_TOP -> block(MenuKit.PAGE_PICK_TOP) {
                HomeTabMenu.fill(screen, ctx, cl)
            }
            MenuKit.PAGE_PICK_MINE -> block(MenuKit.PAGE_PICK_MINE) {
                MineHideMenu.fill(screen, ctx, cl)
            }
            MenuKit.PAGE_HOME_FILTER ->
                block(MenuKit.PAGE_HOME_FILTER) { HomeFilterMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_HOME_FILTER_KEYWORD ->
                block(MenuKit.PAGE_HOME_FILTER_KEYWORD) { HomeFilterKeywordMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_DYNAMIC -> block(MenuKit.PAGE_DYNAMIC) { DynamicMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_DYN_KEYWORD ->
                block(MenuKit.PAGE_DYN_KEYWORD) { DynKeywordMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_MINE -> block(MenuKit.PAGE_MINE) { MineMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_LIVE -> block(MenuKit.PAGE_LIVE) { LiveMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_VIDEO -> block(MenuKit.PAGE_VIDEO) { VideoMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_SPACE -> block(MenuKit.PAGE_SPACE) { SpaceMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_SEARCH -> block(MenuKit.PAGE_SEARCH) { SearchMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_SEARCH_TYPE -> block(MenuKit.PAGE_SEARCH_TYPE) { SearchTypeMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_SEARCH_PURIFY -> block(MenuKit.PAGE_SEARCH_PURIFY) { SearchPurifyMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_MISC -> block(MenuKit.PAGE_MISC) { MiscMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_TOOL -> block(MenuKit.PAGE_TOOL) { ToolMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_BACKUP -> block(MenuKit.PAGE_BACKUP) { BackupMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_ABOUT -> block(MenuKit.PAGE_ABOUT) { AboutMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_OTHER -> block(MenuKit.PAGE_OTHER) { OtherMenu.fill(screen, ctx, cl) }
            MenuKit.PAGE_SPONSOR -> block(MenuKit.PAGE_SPONSOR) { SponsorMenu.fill(screen, ctx, cl) }
            // 「空降助手 → 服务器连接」子页（2026-11-04：主站/备用/自定义 + 探活）
            MenuKit.PAGE_SPONSOR_SERVER ->
                block(MenuKit.PAGE_SPONSOR_SERVER) { SponsorServerMenu.fill(screen, ctx, cl) }
            // 「美化」页（2026-11-05：主题 + 启动图，从「杂项」迁入）
            MenuKit.PAGE_BEAUTY -> block(MenuKit.PAGE_BEAUTY) { BeautyMenu.fill(screen, ctx, cl) }
            // 「美化 → 导入主题 / 历史主题仓库 / 本地装扮库」子页（2026-11-09 用户：点击进子页）
            MenuKit.PAGE_THEME_IMPORT -> block(MenuKit.PAGE_THEME_IMPORT) {
                BeautySubMenus.importTheme(ctx, cl).forEach { node -> MenuKit.add(screen, node) }
            }
            MenuKit.PAGE_THEME_REPO -> block(MenuKit.PAGE_THEME_REPO) {
                BeautySubMenus.themeRepo(ctx, cl).forEach { node -> MenuKit.add(screen, node) }
            }
            MenuKit.PAGE_MY_THEME -> block(MenuKit.PAGE_MY_THEME) {
                BeautySubMenus.myTheme(ctx, cl).forEach { node -> MenuKit.add(screen, node) }
            }
            MenuKit.PAGE_SKIN_HOME -> block(MenuKit.PAGE_SKIN_HOME) {
                BeautySubMenus.skinHome(ctx, cl).forEach { node -> MenuKit.add(screen, node) }
            }
            MenuKit.PAGE_SPLASH_HOME -> block(MenuKit.PAGE_SPLASH_HOME) {
                BeautySubMenus.splashHome(ctx, cl).forEach { node -> MenuKit.add(screen, node) }
            }
            MenuKit.PAGE_SKIN_LIB -> block(MenuKit.PAGE_SKIN_LIB) {
                BeautySubMenus.skinLib(ctx, cl).forEach { node -> MenuKit.add(screen, node) }
            }
            // 本地表情（2026-11-11）：装扮表情存成图片，用发图按钮当表情发
            MenuKit.PAGE_LOCAL_EMOTES -> block(MenuKit.PAGE_LOCAL_EMOTES) {
                BeautySubMenus.localEmotes(ctx).forEach { node -> MenuKit.add(screen, node) }
            }
            // 收藏集卡面（典藏卡，2026-11-11）
            MenuKit.PAGE_DCARD_HOME -> block(MenuKit.PAGE_DCARD_HOME) {
                BeautySubMenus.digitalCardHome(ctx).forEach { node -> MenuKit.add(screen, node) }
            }
            // 勾选列表子页（2026-10-28：按类型过滤 / 屏蔽分区都改成「点开才是勾选项」）
            MenuKit.PAGE_HOME_TYPES -> block(MenuKit.PAGE_HOME_TYPES) {
                MenuKit.add(
                    screen,
                    MenuKit.checkListBody(
                        MenuKit.PAGE_HOME_TYPES,
                        items = {
                            val picked = HomeRecommendTypePolicy.parse(
                                Prefs.string(HomeRecommendTypePolicy.KEY),
                            )
                            HomeRecommendTypePolicy.LABELS.mapIndexed { i, label ->
                                label.toString() to (HomeRecommendTypePolicy.VALUES[i].toString() in picked)
                            }
                        },
                        emptyText = "没有可选类型",
                        onSave = { picked ->
                            val values = HomeRecommendTypePolicy.LABELS.indices
                                .filter { HomeRecommendTypePolicy.LABELS[it].toString() in picked }
                                .map { HomeRecommendTypePolicy.VALUES[it].toString() }
                            Prefs.putLocal(HomeRecommendTypePolicy.KEY, values.joinToString("\n"))
                            // 勾了任一项就自动打开过滤；全不勾 = 关闭（等价旧开关）
                            Prefs.putLocal(HomeFilterConfig.KEY_TYPES_ENABLED, values.isNotEmpty())
                        },
                    ),
                )
            }
            MenuKit.PAGE_HOME_CATEGORIES -> block(MenuKit.PAGE_HOME_CATEGORIES) {
                MenuKit.add(
                    screen,
                    MenuKit.checkListBody(
                        MenuKit.PAGE_HOME_CATEGORIES,
                        items = {
                            val picked = com.bilipnp.app.feature.roam.HomeTaxonomy.selected()
                            com.bilipnp.app.feature.roam.HomeTaxonomy.candidates()
                                .map { it to (it in picked) }
                        },
                        emptyText = com.bilipnp.app.feature.roam.HomeTaxonomyAction.MSG_EMPTY,
                        onSave = { picked ->
                            com.bilipnp.app.feature.roam.HomeTaxonomy.saveSelected(picked)
                        },
                    ),
                )
            }
            MenuKit.PAGE_DYN_TYPES -> block(MenuKit.PAGE_DYN_TYPES) {
                MenuKit.add(
                    screen,
                    MenuKit.checkListBody(
                        MenuKit.PAGE_DYN_TYPES,
                        items = {
                            val picked = DynFilterPolicy.parseTypes(Prefs.string(Prefs.K_ROAM_DYN_TYPES))
                            DynFilterPolicy.TYPE_LABELS.mapIndexed { i, label ->
                                label to (DynFilterPolicy.TYPE_VALUES[i] in picked)
                            }
                        },
                        emptyText = "没有可选类型",
                        onSave = { picked ->
                            val values = DynFilterPolicy.TYPE_LABELS.indices
                                .filter { DynFilterPolicy.TYPE_LABELS[it] in picked }
                                .map { DynFilterPolicy.TYPE_VALUES[it] }
                                .toSet()
                            Prefs.putLocal(Prefs.K_ROAM_DYN_TYPES, DynFilterPolicy.serializeTypes(values))
                            Prefs.putLocal(DynFilterPolicy.KEY_TYPES_ENABLED, values.isNotEmpty())
                        },
                    ),
                )
            }
            // 直播间「净化直播间浮窗」勾选子页（2026-10-31：上游是多选集合）
            MenuKit.PAGE_LIVE_PURIFY -> block(MenuKit.PAGE_LIVE_PURIFY) {
                MenuKit.add(
                    screen,
                    MenuKit.checkListBody(
                        MenuKit.PAGE_LIVE_PURIFY,
                        items = {
                            val picked = com.bilipnp.app.feature.roam.LivePurifyPolicy.current()
                            com.bilipnp.app.feature.roam.LivePurifyPolicy.TYPES
                                .map { (label, token) -> label to (token in picked) }
                        },
                        emptyText = "没有可选浮窗项",
                        onSave = { picked ->
                            val tokens = com.bilipnp.app.feature.roam.LivePurifyPolicy.TYPES
                                .filter { it.first in picked }
                                .map { it.second }
                            Prefs.putLocal(
                                com.bilipnp.app.feature.roam.LivePurifyPolicy.KEY,
                                tokens.joinToString("\n"),
                            )
                            // 勾过就关掉旧的总闸键，避免「新键空 + 旧键 true = 全选」的歧义
                            Prefs.putLocal(Prefs.K_ROAM_PURIFY_LIVE_POPUPS, false)
                        },
                    ),
                )
            }
            // 搜索页「净化搜索页面」勾选子页（2026-10-31：从 N 个开关改成勾选）
            MenuKit.PAGE_SEARCH_PURIFY_MULTI -> block(MenuKit.PAGE_SEARCH_PURIFY_MULTI) {
                MenuKit.add(
                    screen,
                    MenuKit.checkListBody(
                        MenuKit.PAGE_SEARCH_PURIFY_MULTI,
                        items = {
                            val picked = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES)
                            com.bilipnp.app.feature.adblock.SearchPurifyPage.TYPES
                                .map { (label, token) -> label to (token in picked) }
                        },
                        emptyText = "没有可净化区块",
                        onSave = { picked ->
                            val tokens = com.bilipnp.app.feature.adblock.SearchPurifyPage.TYPES
                                .filter { it.first in picked }
                                .map { it.second }
                                .toSet()
                            Prefs.putTokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES, tokens)
                        },
                    ),
                )
            }
            // 搜索页「按类型净化搜索结果」勾选子页（2026-10-31：从 15 个开关改成勾选）
            MenuKit.PAGE_SEARCH_TYPES -> block(MenuKit.PAGE_SEARCH_TYPES) {
                MenuKit.add(
                    screen,
                    MenuKit.checkListBody(
                        MenuKit.PAGE_SEARCH_TYPES,
                        items = {
                            val picked = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES)
                            com.bilipnp.app.feature.adblock.SearchTypeFilter.TYPES
                                .map { (label, token) -> label to (token in picked) }
                        },
                        emptyText = "没有可屏蔽类型",
                        onSave = { picked ->
                            val tokens = com.bilipnp.app.feature.adblock.SearchTypeFilter.TYPES
                                .filter { it.first in picked }
                                .map { it.second }
                                .toSet()
                            Prefs.putTokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES, tokens)
                        },
                    ),
                )
            }
            // 用户空间页「需要屏蔽的元素」勾选子页（2026-10-31：从文本输入改成勾选 25 项）
            MenuKit.PAGE_SPACE_ELEMENTS -> block(MenuKit.PAGE_SPACE_ELEMENTS) {
                MenuKit.add(
                    screen,
                    MenuKit.checkListBody(
                        MenuKit.PAGE_SPACE_ELEMENTS,
                        items = {
                            val picked = com.bilipnp.app.feature.roam.SpaceHidePolicy.current()
                            com.bilipnp.app.feature.roam.SpaceHidePolicy.TYPES
                                .map { (label, token) -> label to (token in picked) }
                        },
                        emptyText = "没有可屏蔽元素",
                        onSave = { picked ->
                            val tokens = com.bilipnp.app.feature.roam.SpaceHidePolicy.TYPES
                                .filter { it.first in picked }
                                .map { it.second }
                            com.bilipnp.app.feature.roam.SpaceHidePolicy.save(tokens)
                        },
                    ),
                )
            }
            // 解锁番剧限制「设置解析服务器」子页（2026-10-31：四项合成一行，点进去是四区输入框）
            MenuKit.PAGE_UNLOCK_UPOS -> block(MenuKit.PAGE_UNLOCK_UPOS) {
                UposServerMenu.body(ctx).forEach { node -> MenuKit.add(screen, node) }
            }
            // 解锁番剧限制「解析线路」子页（2026-11-06：一条线路 = 名称 + 接口地址，可增删改）
            MenuKit.PAGE_UNLOCK_LINES -> block(MenuKit.PAGE_UNLOCK_LINES) {
                UnlockLinesMenu.body(ctx).forEach { node -> MenuKit.add(screen, node) }
            }
            else -> {
                // 单个美化项子页（2026-11-10）：pageId = 前缀 + 分类
                if (featureId != null && featureId.startsWith(MenuKit.PAGE_ITEM_PREFIX)) {
                    val cat = featureId.removePrefix(MenuKit.PAGE_ITEM_PREFIX)
                    block(featureId) {
                        BeautySubMenus.itemHome(ctx, cat).forEach { node ->
                            MenuKit.add(screen, node)
                        }
                    }
                } else if (featureId != null &&
                    featureId.startsWith(MenuKit.PAGE_DCARD_PREFIX)
                ) {
                    // 收藏集活动（2026-11-11）：pageId = 前缀 + `actId:lotteryId`
                    val rest = featureId.removePrefix(MenuKit.PAGE_DCARD_PREFIX)
                    val actId = rest.substringBefore(':').toLongOrNull() ?: 0L
                    val lotteryId = rest.substringAfter(':', "0").toLongOrNull() ?: 0L
                    block(featureId) {
                        BeautySubMenus.digitalCardAct(ctx, actId, lotteryId).forEach { node ->
                            MenuKit.add(screen, node)
                        }
                    }
                } else if (featureId != null &&
                    featureId.startsWith(MenuKit.PAGE_SKIN_CAT_PREFIX)
                ) {
                    // 装扮详情 → 某个部件分类（2026-11-10）：pageId = 前缀 + `id:分类`
                    val rest = featureId.removePrefix(MenuKit.PAGE_SKIN_CAT_PREFIX)
                    val id = rest.substringBefore(':').toLongOrNull() ?: 0L
                    val cat = rest.substringAfter(':', "")
                    block(featureId) {
                        BeautySubMenus.skinCat(ctx, cl, id, cat).forEach { node ->
                            MenuKit.add(screen, node)
                        }
                    }
                } else if (featureId != null &&
                    featureId.startsWith(MenuKit.PAGE_SKIN_DETAIL_PREFIX)
                ) {
                    val id = featureId.removePrefix(MenuKit.PAGE_SKIN_DETAIL_PREFIX)
                        .toLongOrNull() ?: 0L
                    block(featureId) {
                        BeautySubMenus.skinDetail(ctx, cl, id).forEach { node ->
                            MenuKit.add(screen, node)
                        }
                    }
                } else if (featureId != null && featureId.startsWith(MenuKit.PAGE_RADIO_PREFIX)) {
                    // 圆点单选子页（2026-10-31：清晰度 / 翻译服务商 / 播放速度 = 一行入口 + 子页圆点）
                    val key = featureId.removePrefix(MenuKit.PAGE_RADIO_PREFIX)
                    block(featureId) {
                        MenuKit.radioSubBody(key).forEach { node -> MenuKit.add(screen, node) }
                    }
                } else {
                    // 兜底：宿主把 ARG_FEATURE 传成了一个本版本不认识的 id（升级/降级混用）。
                    // 绝不能静默留一页空白 —— 用户会以为模块坏了。给一条能看懂的说明行。
                    allOk = false
                    Logger.w("entry", "menu: unknown feature id=$featureId")
                    MenuKit.add(
                        screen,
                        PrefKit.infoRow(
                            ctx, cl, "页面不可用",
                            "本版本的菜单里没有「$featureId」这一页，请重启哔哩哔哩后重进；" +
                                "仍不行则说明模块与宿主版本不匹配",
                        ),
                    )
                }
            }
        }
        if (!native) {
            // 全页渲染完后统一把摘要对齐到上游 BiliRoamingX（用户 m01075-1：小字按漫游X来）。
            block("align") { MenuKit.alignToUpstream(screen) }
            block("orders") { MenuKit.dumpOrders(screen, cl) }
        }
        return allOk
    }
}
