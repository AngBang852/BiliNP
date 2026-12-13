package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.ui.nativeui.NativeScreen
import com.bilipnp.app.ui.nativeui.UiNode
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.entry.HostSettingsEntry
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.sponsor.CategoryMode

/**
 * 模块菜单各页共用的东西：子页路由 id、循环行文案、行构建包装、分组 helper、Toast。
 *
 * 拆出来的理由（评审 P1-④/P1-⑤）：原 `ModuleMenu.kt` 单文件 1119 行、11 个 `add*` 函数，
 * 每个函数里都内联了一份同构的「能进分组就进，否则平铺」逻辑。现在
 * - 分组逻辑只剩 [section] 一份；
 * - 行构建只剩 [switchRow] / [cycleRow] 两个包装；
 * - 各页各占一个文件（`RootMenu` / `UnlockMenu` / `PlayerMenu` / `HomeMenu` / `DynamicMenu` /
 *   `MineMenu` / `LiveMenu` / `VideoMenu` / `SpaceMenu` / `SearchMenu` / `MiscMenu` /
 *   `BackupMenu` / `AboutMenu` / `SponsorMenu`），`ModuleMenu.fill` 只留分派。
 */
internal object MenuKit {

    // ---- 子页路由 id（写进 ARG_FEATURE）----------------------------------------
    //
    // ★ 2026-10-16 用户 m00605 定案：菜单结构与条目名**完全照 BiliRoamingX（哔哩漫游X 整合包）**，
    //   所以路由 id 直接采用 BiliRoamingX 那 47 个 Preference XML 里的 `android:key`，
    //   一页对一页、一一可追溯（`_scratch_brx/BiliRoamingX-菜单全清单.txt`）。
    //   例外只有一个：`PAGE_SPONSOR` 是历史 id（不能改，已存在的 Fragment extras 里写的是它）。

    const val PAGE_PLAYER = "customize_player"
    const val PAGE_DEFAULT_QUALITY = "player_default_quality"

    const val PAGE_HOME = "customize_home"
    const val PAGE_DYNAMIC = "customize_dynamic"

    /** 「关注页 → 按关键词过滤」子页（2026-10-22：四个关键词组，对齐上游 `FilterDynamicByKeywordFragment`）。 */
    const val PAGE_DYN_KEYWORD = "filter_dynamic_by_keyword"
    const val PAGE_MINE = "customize_mine"
    const val PAGE_LIVE = "customize_live_room"
    const val PAGE_VIDEO = "customize_video_detail"

    /**
     * 「播放器 → 视频补帧」子页（2026-12-09）。
     *
     * 不复用上游 key：BiliRoamingX 没有这一项，它是本模块自己的功能，
     * 用独立 id 才不会与上游将来新增的同名 key 撞车。
     */
    const val PAGE_FX_MEMC = "fx_memc"

    /**
     * 「播放器 → 视频超分」子页（2026-12-09）。
     *
     * 与 [PAGE_FX_MEMC] 同样用独立 key：上游没有这两项，独立 id 才不会撞车。
     */
    const val PAGE_FX_SR = "fx_sr"
    const val PAGE_SPACE = "space"
    const val PAGE_SEARCH = "search"

    const val PAGE_MISC = "misc"
    const val PAGE_BACKUP = "backup_category"
    const val PAGE_ABOUT = "about"

    /** 空降助手子页（历史 id，保持 `"sponsor"` 不变以兼容已存在的 Fragment extras）。 */
    const val PAGE_SPONSOR = "sponsor"

    /** 「空降助手 → 服务器连接」子页（2026-11-04：主站 / 备用 / 自定义 + 探活）。 */
    const val PAGE_SPONSOR_SERVER = "sponsor_server"

    /**
     * 空降助手的四个分组子页（2026-12-13 用户：「新建跳过行为项目，把对应卡片的项目移进去」）。
     *
     * 用 `sponsor:` 前缀与「美化」页的 `beauty:` 前缀保持同一套命名法；
     * 与 `PAGE_SPONSOR`（历史 id `"sponsor"`）分开，不影响已存在的 Fragment extras。
     */
    const val PAGE_SPONSOR_SKIP = "sponsor:skip"
    const val PAGE_SPONSOR_CATS = "sponsor:cats"
    const val PAGE_SPONSOR_DISPLAY = "sponsor:display"
    const val PAGE_SPONSOR_ACCOUNT = "sponsor:account"

    /**
     * 「美化」页（2026-11-05 用户：「空降助手下面加美化项目，把杂项里的主题和启动图功能移过来」）。
     *
     * 纯外观项集中一页：主题色 + 启动图。与「杂项」（跨页零散开关）分开。
     */
    const val PAGE_BEAUTY = "beauty"

    /** 「美化 → 导入主题」子页（2026-11-09 用户：点击改为进入子页）。 */
    const val PAGE_THEME_IMPORT = "beauty:import"

    /** 「美化 → 自定义主题色」子页（2026-11-09 用户：「自定义颜色也要去主题颜色界面设置」）。 */
    const val PAGE_THEME_COLOR = "beauty:color"

    /** 「美化 → 本地装扮库」子页（原「装扮库（离线）」，2026-11-09 改名并改子页）。 */
    const val PAGE_SKIN_LIB = "beauty:skinlib"

    /** 「本地装扮库 → 装扮详情」子页前缀，后接 item_id（2026-11-10）。 */
    const val PAGE_SKIN_DETAIL_PREFIX = "beauty:skin_detail:"

    /**
     * 「装扮详情 → 某个部件分类」子页前缀，后接 `item_id:分类`（2026-11-10）。
     *
     * 用户：「装扮库里点开皮肤……这些条目多张的不单独一个个显示，应该点进去再显示
     * 有几个并显示缩略图和应用和保存按钮，外面就不要应用和保存按钮了」。
     */
    const val PAGE_SKIN_CAT_PREFIX = "beauty:skin_cat:"

    /** 「我的主题 → 某个美化项」子页前缀（2026-11-10）。 */
    const val PAGE_ITEM_PREFIX = "beauty:item:"

    /** 「我的主题」总入口（2026-11-10）：里面按项目分（皮肤 / 启动图 …）。 */
    const val PAGE_MY_THEME = "beauty:my_theme"

    /** 美化 → 皮肤（当前主题 + 本地已保存主题，2026-11-10）。 */
    const val PAGE_SKIN_HOME = "beauty:skin_home"

// ★ 2026-12-09 「本地表情」页随表情功能删除（`PAGE_LOCAL_EMOTES` 常量一并移除）。

    /** 美化 → 收藏集卡面（2026-11-11）：dlc_act 的「典藏卡」列表（只保存，不应用）。 */
    const val PAGE_DCARD_HOME = "beauty:dcards"

    /** 单个收藏集活动前缀，后接 `actId:lotteryId`。 */
    const val PAGE_DCARD_PREFIX = "beauty:dcard:"

    /** 美化 → 启动图（启动图 / Logo / 满屏 / 背景色，2026-11-10）。 */
    const val PAGE_SPLASH_HOME = "beauty:splash_home"

    /** 上游 `filter_home`：过滤推荐内容（子页只有两项：按类型 / 按关键词）。 */
    const val PAGE_HOME_FILTER = "filter_home_recommend"

    /** 「修复分区页」子页（2026-10-20 用户要求：开关 + 两个接口地址收进子页）。 */
    const val PAGE_HOME_FIX_REGION = "fix_region"
    /** 上游 `filter_home_recommend_by_keyword` 对应的本模块第三级页。 */
    const val PAGE_HOME_FILTER_KEYWORD = "filter_home_recommend_by_keyword"


    // ---- 循环行文案（顺序必须与取值数组一一对应）--------------------------------

    /** 分类四态，顺序与 [CategoryMode] 一致。 */
    val MODE_LABELS = arrayOf<CharSequence>(
        "自动跳过", "手动跳过（标注，点击才跳）", "仅标注（不跳转）", "关闭",
    )

    val MODE_VALUES = arrayOf<CharSequence>(
        CategoryMode.AUTO_SKIP.name,
        CategoryMode.MANUAL_SKIP.name,
        CategoryMode.SHOW_OVERLAY.name,
        CategoryMode.DISABLED.name,
    )

    val DECODER_LABELS = arrayOf<CharSequence>("自动（推荐）", "硬解优先", "软解优先")

    val DECODER_VALUES = arrayOf<CharSequence>("auto", "v3_hw", "software")



    // ---- 行构建 ------------------------------------------------------------------

    /**
     * 一级入口导航行。
     *
     * 用宿主的 `SUBPAGE_FRAGMENT` 承载子页，extras 里打上 [HostSettingsEntry.ARG_MODULE_SUBPAGE]
     * 与 [HostSettingsEntry.ARG_FEATURE]；`HostSettingsEntry` 的 site0 钩子据此把子页内容换成本模块的。
     *
     * ★ **只返回行对象，不自己 add 到 screen**。2026-10-16 真机验收（`root screen entries=21`）暴露的
     * bug：本函数原先内部调 `add(screen, …)` 并返回 `Unit`，于是 `section { it(MenuKit.nav(…)) }`
     * 把 `Unit` 塞进了分组 sink → `PreferenceCategory.addPreference(Unit)` 类型不符失败 → 分组变空；
     * 而行已经被直接加到 screen 上，渲染顺序变成「先 15 条 nav，再 5 个空分组标题」，
     * 分组标题全部滞后到它该管的条目**后面**。现在由调用方用 `it(MenuKit.nav(…))` 决定归属。
     */
    fun nav(
        ctx: Context, cl: ClassLoader,
        key: String, title: String, summary: String, pageId: String,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Nav(title = title, key = key, summary = summary, pageId = pageId)
        }
        return PrefKit.navRow(
        ctx, cl, key, title, summary,
        HostSettingsEntry.SUBPAGE_FRAGMENT,
        mapOf(
            HostSettingsEntry.ARG_MODULE_SUBPAGE to true,
            HostSettingsEntry.ARG_FEATURE to pageId,
        ),
        )
    }

    /**
     * 开关行。checked 走 [Prefs.bool] 的**单参**重载 —— 它会回落到 `DEFAULTS`，
     * 这是必需的：`K_MASTER` / `K_FEAT_*` / `K_ADBLOCK_HONOR` / `K_ADBLOCK_LIVE_ORDER` /
     * `K_ADBLOCK_RELATE_PROMO` 的默认值是 **true**，如果这里写死 `Prefs.bool(key, false)`，
     * 用户没改过的这些开关会在菜单上显示成关闭（实际却是开启的）。
     */
    /**
     * 「开关 + 输入框」行：右侧开关管「这组是否参与过滤」，行内输入框直接编辑值。
     *
     * 2026-10-28 用户反馈「按关键词过滤里项目只有开关没有输入框」的修法。
     * 旧写法 `switchRowAction`（开关 + 点行弹 AlertDialog）在 WebUI 里**没有节点可承载输入框**，
     * 于是整行退化成纯开关，输入入口丢失。现在改产出 [UiNode.Text]，
     * 宿主内原生渲染与 WebUI 都有输入框；点行弹框仍保留（原生模式下不冲突）。
     *
     * @param switchKey 开关键
     * @param dataKey 值键（逗号分隔文本）
     */
    fun textRow(
        ctx: Context, cl: ClassLoader,
        switchKey: String, dataKey: String,
        title: String, hint: String,
        summary: String = "",
        onRowClick: (() -> Unit)? = null,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Text(
                title = title,
                key = dataKey,
                summary = summary,
                hint = hint,
                enabledKey = switchKey,
                read = { Prefs.string(dataKey) },
                readEnabled = { Prefs.bool(switchKey) },
                write = { Prefs.putLocal(dataKey, it) },
                writeEnabled = { Prefs.putLocal(switchKey, it) },
            )
        }
        return if (onRowClick != null) {
            switchRowAction(ctx, cl, switchKey, title, summary, onRowClick)
        } else {
            switchRow(ctx, cl, switchKey, title, summary)
        }
    }

    /**
     * **纯输入框行**（没有开关）——2026-10-31 用户：「设置解析服务器应该为一项点进去有
     * 大陆、香港、台湾、东南亚的输入框」。
     *
     * 与 [textRow] 的区别：不产出开关键（`enabledKey = null`），输入框就是这一行的全部。
     *
     * @param write 写回方式；默认直接 `Prefs.putLocal`。需要校验的行（如私有用户 ID
     *              要求 ≥32 位）在这里做收敛 —— 不合法就**不写**（[UiNode.Text.write] 是 Unit）。
     */
    fun textRowPlain(
        ctx: Context, cl: ClassLoader,
        dataKey: String, title: String, hint: String,
        summary: String = "",
        read: () -> String = { Prefs.string(dataKey) },
        write: (String) -> Unit = { Prefs.putLocal(dataKey, it) },
        onRowClick: (() -> Unit)? = null,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Text(
                title = title,
                key = dataKey,
                summary = summary,
                hint = hint,
                enabledKey = null,
                lines = 1,
                read = read,
                write = write,
            )
        }
        return if (onRowClick != null) {
            PrefKit.infoRowClickable(ctx, cl, title, summary, onRowClick)
        } else {
            PrefKit.infoRow(ctx, cl, title, summary)
        }
    }

    /**
     * 同 [textRowPlain]，但输入框是**可拖动高度的多行框**（`UiNode.TextArea` →
     * `ResizableTextArea`，底部带拖拽角标）。
     *
     * 2026-12-13 用户：「up 主白名单的输入框做成可上下拉动改变输入框大小的样式」——
     * 白名单是「每行一个 mid」的多行文本，单行框只能横着看，改起来很难受。
     */
    fun textAreaRowPlain(
        ctx: Context, cl: ClassLoader,
        dataKey: String, title: String, hint: String,
        summary: String = "",
        lines: Int = 4,
        minLines: Int = 2,
        maxLines: Int = 20,
        read: () -> String = { Prefs.string(dataKey) },
        write: (String) -> Unit = { Prefs.putLocal(dataKey, it) },
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.TextArea(
                title = title,
                key = dataKey,
                summary = summary,
                hint = hint,
                enabledKey = null,
                lines = lines,
                minLines = minLines,
                maxLines = maxLines,
                read = read,
                write = write,
            )
        }
        // 宿主 Preference 模式下没有可拖拽框，退回普通行（点开仍是原有输入逻辑）。
        return PrefKit.infoRow(ctx, cl, title, summary)
    }

    /**
     * 「开关 + 下限/上限两个输入框」行（按时长 / 播放量 / 评论数 / 点赞数过滤）。
     *
     * 2026-10-28 用户两轮反馈：
     * ① 「过滤推荐内容里的按时长过滤、按播放量过滤、按评论数过滤、按点赞数过滤的输入框呢？」
     * ② 「这些只有一个输入框？」
     * ⇒ 原生版一直是「下限 ～ 上限」两个框（[com.bilipnp.app.feature.entry.RangeRowDecorator]），
     *   WebUI 之前连一个都没有。现在产出 [UiNode.Range]，两个框、两边都有。
     */
    fun rangeRow(
        ctx: Context, cl: ClassLoader,
        switchKey: String, rangeKey: String,
        title: String, hint: String, unit: String,
        summary: String = "",
    ): Any? {
        if (NativeScreen.active()) {
            val range = com.bilipnp.app.feature.roam.HomeRangeFilter
                .parse(Prefs.string(rangeKey))
            return UiNode.Range(
                title = title,
                key = rangeKey,
                summary = summary,
                hint = hint,
                unit = unit,
                enabledKey = switchKey,
                readMin = { range?.min?.toString().orEmpty() },
                readMax = { range?.max?.toString().orEmpty() },
                readEnabled = { Prefs.bool(switchKey) },
                write = { min, max ->
                    Prefs.putLocal(rangeKey, specOf(min, max))
                    // 填了区间就自动打开该道过滤（等价于旧开关）；两端都空 = 关闭
                    Prefs.putLocal(switchKey, min.isNotBlank() || max.isNotBlank())
                },
                writeEnabled = { Prefs.putLocal(switchKey, it) },
            )
        }
        return switchRow(ctx, cl, switchKey, title, summary)
    }

    /**
     * **字幕预览**行（2026-10-31 用户：「字幕样式里加上字幕预览」）。
     *
     * 原生产出 [UiNode.SubtitlePreview]（自绘一行示例字幕）；WebUI 用同样字段画一段
     * CSS 预览。宿主模式没有可插的预览控件，退化成一行说明。
     */
    fun subtitlePreviewRow(
        ctx: Context, cl: ClassLoader,
        title: String, summary: String, sample: String,
        read: () -> UiNode.PreviewSpec,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.SubtitlePreview(title = title, key = "preview:subtitle", summary = summary,
                sample = sample, read = read)
        }
        return PrefKit.infoRow(ctx, cl, title, summary)
    }

    /**
     * **动作行**（点一下只执行、不带控件）。
     *
     * ★ 为什么需要它：原生模式下 `section { it(...) }` 只收 [UiNode]，
     *   而 `PrefKit.infoRowClickable` 返回的是宿主 Preference 对象 ⇒ 会被直接丢掉
     *   （行根本不显示）。字体文件这类「点一下做事」的行必须产出 [UiNode.Action]。
     *
     * 原生与 WebUI（`MenuBridge.runAction` 的 `UiNode.Action` 兜底分支）都吃同一个节点。
     */
    fun actionRow(
        ctx: Context, cl: ClassLoader,
        key: String, title: String, summary: String,
        run: () -> Unit,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Action(title = title, key = key, summary = summary, run = run)
        }
        return PrefKit.infoRowClickable(ctx, cl, title, summary) { run() }
    }

    /** 下限/上限两个框 → 区间串（口径同 [com.bilipnp.app.feature.entry.RangeRowDecorator.specOf]）。 */
    internal fun specOf(min: String?, max: String?): String {
        val lo = min?.trim().orEmpty()
        val hi = max?.trim().orEmpty()
        return when {
            lo.isEmpty() && hi.isEmpty() -> ""
            lo.isEmpty() -> "-$hi"
            hi.isEmpty() -> "$lo-"
            else -> "$lo-$hi"
        }
    }

    /**
     * **开关 + 拖动条**行（2026-10-31 用户：字幕样式里的字号 / 描边宽度 / 位置偏移）。
     *
     * 原生模式产出 [UiNode.Slider]（标题 + 开关 + `SeekBar`）；WebUI 走 `input[type=range]`。
     * 宿主模式（非原生界面）没有滑块可插，退化成档位轮换行 —— 保证老路径不空。
     */
    fun sliderRow(
        ctx: Context, cl: ClassLoader,
        switchKey: String, valueKey: String,
        title: String, summary: String, unit: String,
        min: Int, max: Int, step: Int = 1, decimals: Int = 0,
        readValue: () -> Int, writeValue: (Int) -> Unit,
        fallbackLabels: Array<CharSequence>, fallbackValues: Array<CharSequence>,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Slider(
                title = title,
                key = valueKey,
                summary = summary,
                unit = unit,
                min = min,
                max = max,
                step = step,
                decimals = decimals,
                enabledKey = switchKey,
                read = readValue,
                readEnabled = { Prefs.bool(switchKey) },
                write = writeValue,
                writeEnabled = { Prefs.putLocal(switchKey, it) },
            )
        }
        return cycleRow(
            ctx, cl, valueKey, title, fallbackLabels, fallbackValues,
            readValue().toString(),
        ) { writeValue(it.toIntOrNull() ?: readValue()) }
    }

    /**
     * **开关 + 颜色**行（2026-10-31 用户：「改成预制几种颜色和色盘选择」）。
     *
     * 原生模式产出 [UiNode.Color]（预置色块 + 色盘对话框）；WebUI 用色块 + `input[type=color]`。
     * 宿主模式退化成「点行弹颜色输入框」。
     */
    fun colorRow(
        ctx: Context, cl: ClassLoader,
        switchKey: String, valueKey: String,
        title: String, summary: String,
        palette: List<String>,
        fallbackLabels: Array<CharSequence>, fallbackValues: Array<CharSequence>,
        onHostPick: (() -> Unit)? = null,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Color(
                title = title,
                key = valueKey,
                summary = summary,
                palette = palette,
                enabledKey = switchKey,
                read = { Prefs.string(valueKey) },
                readEnabled = { Prefs.bool(switchKey) },
                write = { Prefs.putLocal(valueKey, it) },
                writeEnabled = { Prefs.putLocal(switchKey, it) },
            )
        }
        return cycleRow(
            ctx, cl, valueKey, title, fallbackLabels, fallbackValues,
            Prefs.string(valueKey),
        ) { picked -> onHostPick?.invoke() ?: Prefs.putLocal(valueKey, picked) }
    }

    /**
     * **勾选列表子页入口**：页面上只有一行（带勾选数摘要），点进去才是勾选项。
     *
     * 2026-10-28 用户两轮定案：① 勾上即生效、没有开关；② 「点开才是勾选项」。
     *
     * 原生模式产出 [UiNode.Nav]（`pageId` 指向子页）；宿主模式仍走点行弹多选对话框。
     */
    fun checkListRow(
        ctx: Context, cl: ClassLoader,
        title: String, summary: String, pageId: String,
        onRowClick: (() -> Unit)? = null,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Nav(
                title = title,
                key = "nav:$pageId",
                summary = summary,
                pageId = pageId,
            )
        }
        return if (onRowClick != null) {
            PrefKit.infoRowClickable(ctx, cl, title, summary, onRowClick)
        } else {
            PrefKit.infoRow(ctx, cl, title, summary)
        }
    }

    /** 勾选列表子页路由前缀（`checklist:<id>`）。 */
    internal const val PAGE_CHECKLIST_PREFIX = "checklist:"

    /** 首页「按类型过滤」子页。 */
    internal const val PAGE_HOME_TYPES = PAGE_CHECKLIST_PREFIX + "home_types"

    /** 首页「屏蔽分区」子页。 */
    internal const val PAGE_HOME_CATEGORIES = PAGE_CHECKLIST_PREFIX + "home_categories"

    /** 动态页「按类型过滤」子页。 */
    internal const val PAGE_DYN_TYPES = PAGE_CHECKLIST_PREFIX + "dyn_types"

    /** 直播间「净化直播间浮窗」子页（2026-10-31：上游是多选集合，改成一行入口 + 勾选）。 */
    internal const val PAGE_LIVE_PURIFY = PAGE_CHECKLIST_PREFIX + "live_purify"

    /** 用户空间页「需要屏蔽的元素」子页（2026-10-31：从文本输入改成勾选 25 项）。 */
    internal const val PAGE_SPACE_ELEMENTS = PAGE_CHECKLIST_PREFIX + "space_elements"


    /**
     * 「我的页 → 需要隐藏的项目」子页。
     *
     * 2026-10-29：这一行原先走 `PrefKit.infoRowClickable` → `MineHideAction.prompt`（老 AlertDialog），
     * 与底栏/顶部标签的「子页勾选」不一致。现在统一用 `pick:mine` —— WebUI 的
     * `MenuBridge.pickItems("mine")` 与原生对话框吃同一份候选（`MineHideAction.candidates()`）。
     */
    internal const val PAGE_PICK_MINE = "pick:mine"

    /** 「页面净化 → 底栏项」子页（从首页迁出，直接显示底栏候选项）。 */
    internal const val PAGE_BOTTOM_ITEMS = "bottom_items"

    /** 旧「首页 → 需要隐藏的底栏项目」勾选页，保留给历史宿主路由。 */
    internal const val PAGE_PICK_BOTTOM = "pick:bottom"

    /** 底栏项目管理整页（2026-12-12）。 */
    internal const val PAGE_BOTTOM_MANAGE = "manage:bottom"

    /** 「首页 → 需要隐藏的顶部标签」子页。 */
    internal const val PAGE_PICK_TOP = "pick:top"

    /**
     * 子页里的勾选列表本体（渲染成真正的勾选项）。
     *
     * 与 [checkListRow] 的分工：入口行用 [checkListRow]（Nav），子页内容用本函数（CheckList）。
     */
    fun checkListBody(
        pageId: String,
        items: () -> List<Pair<String, Boolean>>,
        emptyText: String,
        onSave: (List<String>) -> Unit,
        disabled: Set<String> = emptySet(),
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.CheckList(
                title = "",
                key = "checklist:$pageId",
                summary = "",
                pageId = pageId,
                emptyText = emptyText,
                disabled = disabled,
                read = items,
                write = onSave,
            )
        }
        return null
    }



    /**
     * **圆点单选子页**（2026-10-31 用户两轮定案）。
     *
     * 第一轮：「清晰度选择、翻译服务提供商、播放速度都要为圆点选择和我的页页面样式要统一」。
     * 第二轮：「清晰度选项怎么都铺开了？？放子页啊」——14 个档位平铺在播放器页太长。
     *
     * ⇒ 最终形态：
     * - **页面上只有一行**：标题 + 当前档位名（摘要），点击进子页；
     * - **子页里是圆点单选**（与「我的页 → 页面样式」同一个 [UiNode.Radio] 渲染）。
     *
     * 档位源登记在 [radioSources]，子页渲染时按 key 取（[radioSubBody]）。
     * 只从播放器页进入，所以父页一定先渲染过、源一定已登记；万一没有则给一条可读提示。
     */
    fun radioSubRow(
        ctx: Context, cl: ClassLoader,
        key: String, title: String,
        labels: Array<CharSequence>, values: Array<CharSequence>,
        read: () -> String,
        bodyTitle: String? = null,
        onPick: (String) -> Unit,
    ): Any? {
        val cur = runCatching { read() }.getOrDefault("")
        radioSources[key] = RadioSource(title, bodyTitle, labels, values, read, onPick)
        val curLabel = values.indexOfFirst { it.toString() == cur }
            .takeIf { it >= 0 }?.let { labels[it].toString() } ?: cur
        if (NativeScreen.active()) {
            return UiNode.Nav(
                title = title,
                key = key,
                summary = curLabel,
                pageId = PAGE_RADIO_PREFIX + key,
            )
        }
        return cycleRow(ctx, cl, key, title, labels, values, cur, onPick)
    }

    /** 圆点单选的子页路由前缀（`radio:<key>`）。 */
    internal const val PAGE_RADIO_PREFIX = "radio:"

    /** 一个单选组的档位源。 */
    private class RadioSource(
        val title: String,
        /** 子页正文里的分组标题；null = 沿用 [title]，空串 = 不显示（页面标题已说明）。 */
        val bodyTitle: String?,
        val labels: Array<CharSequence>,
        val values: Array<CharSequence>,
        val read: () -> String,
        val write: (String) -> Unit,
    )

    private val radioSources = HashMap<String, RadioSource>()

    /** 子页 `radio:<key>` 的节点（一个圆点单选组）。 */
    internal fun radioSubBody(key: String): List<UiNode> {
        val src = radioSources[key] ?: return listOf(
            UiNode.Note("档位数据已失效，请返回上一页重进"),
        )
        return listOf(
            UiNode.Radio(
                title = src.bodyTitle ?: src.title,
                key = key,
                summary = "",
                options = src.values.mapIndexed { i, v ->
                    v.toString() to src.labels.getOrElse(i) { v }.toString()
                },
                read = src.read,
                write = src.write,
            ),
        )
    }

    fun switchRow(
        ctx: Context, cl: ClassLoader, key: String, title: String, summary: String = "",
        after: ((Boolean) -> Unit)? = null,
    ): Any? = PrefKit.switchRow(ctx, cl, key, title, summary, Prefs.bool(key)) {
        Prefs.putLocal(key, it)
        after?.invoke(it)
    }

    /** 开关行（checked 由调用方给定，用于需要按别的键算状态的场景）。 */
    fun switchRow(
        ctx: Context, cl: ClassLoader, key: String, title: String, summary: String, checked: Boolean,
    ): Any? = PrefKit.switchRow(ctx, cl, key, title, summary, checked) { Prefs.putLocal(key, it) }

    /**
     * 开关行 + **行点击动作**：右侧开关照常写配置，点行的其它位置执行 [onRowClick]。
     *
     * 用于「按类型过滤」这类「有一个开关 + 点行打开多选弹窗」的行
     * （用户 2026-10-20：「按类型过滤还有>没有开关」→ 给它补开关、去掉 > 的语义）。
     */
    fun switchRowAction(
        ctx: Context, cl: ClassLoader, key: String, title: String, summary: String,
        onRowClick: () -> Unit,
    ): Any? {
        val pref = PrefKit.switchRow(ctx, cl, key, title, summary, Prefs.bool(key)) {
            Prefs.putLocal(key, it)
        } ?: return null
        PrefKit.rowActionKeys.add(key)
        PrefKit.listen(
            pref,
            "setOnPreferenceClickListener",
            PrefKit.onClick(cl) {
                onRowClick()
                true
            },
        )
        return pref
    }
    /**
     * 「点行只执行动作、不动开关」的行 key 集合。
     *
     * `TwoStatePreference.performClick()` 在监听器之后还会自动取反，所以只要宿主走
     * `performClick()`，开关就一定会被翻。`HostSettingsEntry` 的行点击在调用
     * `selfNavigate` 之前先查这里 —— 命中就直接调监听器，**完全不进 performClick**。
     */
    private val rowActionKeys: MutableSet<String> get() = PrefKit.rowActionKeys


    /** 直接触发该行挂的 `OnPreferenceClickListener`（不经过 performClick，不翻开关）。 */
    fun fireRowAction(pref: Any?): Boolean {
        val listener = PrefKit.call(pref, "getOnPreferenceClickListener") ?: return false
        PrefKit.call(listener, "onPreferenceClick", pref)
        return true
    }
    fun cycleRow(
        ctx: Context, cl: ClassLoader, key: String, title: String,
        labels: Array<CharSequence>, values: Array<CharSequence>, current: String,
        onPick: (String) -> Unit,
    ): Any? = PrefKit.cycleRow(ctx, cl, key, title, labels, values, current, onPick)

    /**
     * 建一个分组，把 [body] 里 `it(...)` 产生的行填进去。
     *
     * ★ 宿主缺 `PreferenceCategory`（升级改名/裁剪）时**不再静默平铺**（评审 P1-③）：
     * 原先 `cat == null` 只记一条 `Logger.w`，用户看到的是「标题全丢、几十行混在一起」，
     * 却以为这就是菜单本来的样子。现在改为在屏首插一条说明行 + 记 `Logger.e`。
     *
     * 行对象为 null（宿主缺对应行类）时照旧跳过 —— 那是单行的可降级情况，不影响分组。
     */
    /**
     * **页级全局递增 order**（2026-10-23 修「视频详情页有很多重复项」）。
     *
     * 原先每组都 `setOrder(r, i)` —— 四组的行 order 都是 `0,1,2…`。宿主的 PreferenceScreen
     * 在**整棵树**上按 order 排序（不是每组内部排），于是四组同 order 的行互相穿插，
     * 屏幕上看起来就是「同一条目出现两次、组的顺序乱跳」。
     *
     * 现在每页开始时清零，`section()` 与 `add()` 共用同一个递增序列 ⇒ order 全页唯一，
     * 组的顺序与组内顺序都稳定。
     */
    private var orderSeq = 0

    /** 行 id 起始值：取一个宿主不会用到的段（宿主 id 来自 XML，通常远小于此）。 */
    private const val BASE_ID = 0x7E000000

    /**
     * **页级唯一 id 发号器**（2026-10-23 根治「上下滑动顺序会变」的真正根因）。
     *
     * 宿主 \PreferenceGroupAdapter\ 构造时调 \setHasStableIds(true)\，\getItemId\ 返回
     * \Preference.getId()\。原实现只给带 key 的行设 id，其余行全是 0 ⇒ 同 id 的行在
     * RecyclerView 里被当成同一个 item，滚动复用后互相顶替，屏幕顺序每次都不同。
     */
    private var idSeq = 0

    /** 给一行发一个页内唯一 id。 */
    /** 本页已用 id（防碰撞）。 */
    private val usedIds = HashSet<Int>()

    /**
     * 给一行发一个**按内容确定性派生**的页内唯一 id。
     *
     * 确定性很重要：`fill()` 可能对同一页跑多次（换页/返回/重建），若每次发号顺序不同，
     * id 就变，RecyclerView 会把整屏当成「全部移动」并播动画 —— 用户看到的就是
     * 「上下滑动排序会变、同一行出现两次」。
     *
     * 派生源优先 `key`，没有 key 用标题；两者都没有才退回序号。碰撞用线性探测解决。
     */
    private fun nextRowId(row: Any?): Int {
        val key = (PrefKit.call(row, "getKey") as? String)?.takeIf { it.isNotEmpty() }
        val title = (PrefKit.call(row, "getTitle") as? CharSequence)?.toString()?.takeIf { it.isNotEmpty() }
        val seed = (key ?: title)?.hashCode() ?: idSeq
        var id = BASE_ID + (seed and 0x3F_FFFF)
        while (!usedIds.add(id)) {
            id++
            if (id < BASE_ID) id = BASE_ID
        }
        idSeq++
        return id
    }

    /** 每页渲染开始时调用（[com.bilipnp.app.feature.entry.ModuleMenu.fill] 首行）。 */
    fun beginPage() {
        orderSeq = 0
        idSeq = 0
        usedIds.clear()
    }

    /**
     * 让某个 `PreferenceGroup` 按**插入顺序**排列子项（忽略 order 属性）。
     *
     * 见 [section] 里的说明：这是「上下滑动顺序会变」的根治手段。
     */
    fun setOrderingAsAdded(group: Any?) {
        PrefKit.call(group, "setOrderingAsAdded", true)
    }


    fun dumpOrders(screen: Any, cl: ClassLoader) {
        // 每次都打（诊断「顺序每次都变」，一次性会漏掉子页）。
        runCatching {
            val sb = StringBuilder("orders:")
            fun walk(node: Any?, depth: Int) {
                if (node == null || depth > 3) return
                val key = PrefKit.call(node, "getKey") as? String
                val ord = PrefKit.call(node, "getOrder") as? Int
                val title = (PrefKit.call(node, "getTitle") as? CharSequence)?.toString()
                sb.append("\n  ").append("  ".repeat(depth))
                    .append("order=").append(ord).append(" key=").append(key)
                    .append(" title=").append(title)
                for (i in 0 until PrefKit.childCount(node, cl)) {
                    walk(PrefKit.childAt(node, cl, i), depth + 1)
                }
            }
            walk(screen, 0)
            Logger.i("entry", sb.toString())
        }
    }

    fun section(
        screen: Any,
        ctx: Context,
        cl: ClassLoader,
        title: String,
        body: (sink: (Any?) -> Unit) -> Unit,
    ) {
        // ★ 2026-10-23 原生模式：分组只产出一个 Section 节点，body 里的节点按顺序跟在后面。
        val native = NativeScreen.current.get()
        if (native != null) {
            native.add(UiNode.Section(title))
            body { node -> native.add(node as? UiNode) }
            return
        }
        val cat = PrefKit.category(ctx, cl, title)
        if (cat == null) {
            Logger.e("entry", "menu: PreferenceCategory unavailable on host; section '$title' flattened")
            add(
                screen,
                PrefKit.infoRow(
                    ctx, cl, "分组「$title」",
                    "宿主缺少分组标题控件，本组条目已平铺显示（功能不受影响）",
                ),
            )
            body { add(screen, it) }
            return
        }
        val rows = ArrayList<Any>()
        body { row -> if (row != null) rows.add(row) }
        if (rows.isEmpty()) return
        // ★ 2026-10-23 根治「上下滑动顺序会变」：
        //   宿主 PreferenceGroup 默认**按 order 属性**排序，而我们的 order 与宿主自带条目
        //   共用同一数值空间；页面重建/滚动复用后两边 order 互相穿插 ⇒ 顺序每次都不同。
        //   打开 orderingAsAdded 后，显示顺序 = 我们的 addPreference 调用顺序，order 属性被忽略，
        //   与宿主条目再无冲突。
        PrefKit.call(cat, "setOrderingAsAdded", true)
        // ★ 全局递增 order（见 [orderSeq]）：组与组之间不能再共用 0,1,2…
        //   子项先取号、分类后取号：分类之间按调用顺序单调递增，子项在各自分类内也单调递增。
        for (r in rows) {
            // 子项也必须领唯一 id（见 [stampUniqueId]）：分类内的行原先完全没发号。
            stampUniqueId(r)
            PrefKit.setOrder(r, orderSeq++)
        }
        PrefKit.setOrder(cat, orderSeq++)
        for (r in rows) PrefKit.call(cat, "addPreference", r)
        add(screen, cat)
    }

    /**
     * 把整页的小字统一对齐到上游 BiliRoamingX（用户 m01075-1：「有说明小字的也按照漫游X来」）。
     *
     * 逐行读 `getTitle()`，命中 [UPSTREAM_SUMMARY] 就用上游摘要覆盖 —— 上游没有摘要的条目
     * （表里值为空串）会被清空，本模块自己加的说明小字因此全部消失，与游X 一致。
     * 本模块专有行（标题不在表里）保持原样，不动。
     *
     * 放在**每页渲染完之后**统一跑，各页构建代码就不用逐行抄上游文案；上游文案变更时只改生成表。
     * 递归遍历 `PreferenceGroup`（`PreferenceScreen` / `PreferenceCategory` 都是它的子类）。
     *
     * ★ 2026-10-17 修：**非持久化行（`isPersistent == false`）一律跳过**。
     * 本模块的说明行/动作行（`PrefKit.infoRow` / `infoRowClickable`）都用 `setPersistent(false)`，
     * 它们的小字是**运行时算出来的**（「未隐藏 n/7」「键 roam.hide_bottom_items：未配置」）
     * 或**实测证据**（「7.4.0 无实现点：…」）。此前不区分行类型，一律被上游静态文案覆盖，
     * 真机上表现为：batch32 写好的「7.4.0 无实现点」理由被换回上游的「屏蔽最近页面的…」，
     * 而「需要隐藏的顶部标签」的已选计数被换成上游的「请勿全部选择…」——等于把功能说明改错。
     */
    fun alignToUpstream(screen: Any) {
        // 原生模式下没有 Preference 树，摘要已由各页直接写进 UiNode。
        if (NativeScreen.active()) return
        val cl = screen.javaClass.classLoader ?: ClassLoader.getSystemClassLoader()
        var hits = 0
        var cleared = 0
        var skipped = 0
        fun walk(node: Any?, depth: Int) {
            if (node == null || depth > 4) return
            val title = (PrefKit.call(node, "getTitle") as? CharSequence)?.toString()
            val persistent = PrefKit.call(node, "isPersistent") as? Boolean ?: true
            if (title != null && !persistent) {
                // 说明行/动作行：小字归本模块所有，不参与对齐
                if (UPSTREAM_SUMMARY.containsKey(title)) skipped++
            } else if (title != null) {
                val up = UPSTREAM_SUMMARY[title]
                if (up != null) {
                    // ★ 用 quiet 版本：setSummary 会 notifyChanged()，43 行连发会打乱
                    //   RecyclerView 的 child 复用（见 PrefKit.setSummaryQuiet）。
                    PrefKit.setSummaryQuiet(node, up)
                    if (up.isEmpty()) cleared++ else hits++
                }
            }
            for (i in 0 until PrefKit.childCount(node, cl)) walk(PrefKit.childAt(node, cl, i), depth + 1)
        }
        runCatching { walk(screen, 0) }
            .onFailure { Logger.w("entry", "alignToUpstream: ${it.javaClass.simpleName}: ${it.message}") }
        // matched = 命中上游摘要表的行数（= withSummary + cleared）。
        // ★ 之前只打 "summaries=$hits cleared=$cleared"，看到 summaries=0 会误判成
        //   「一行都没匹配上」—— 实际上根菜单命中的 17 行在上游 XML 里本来就没有
        //   android:summary（BiliRoamingX 的 biliroaming_settings.xml 全部无小字），
        //   所以正确结果就是 cleared=17 / withSummary=0。
        Logger.i(
            "entry",
            "alignToUpstream: matched=${hits + cleared} withSummary=$hits cleared=$cleared own=$skipped",
        )
    }

    fun add(screen: Any, row: Any?) {
        if (row == null) {
            Logger.w("entry", "menu row skipped (class absent on host)")
            return
        }
        NativeScreen.current.get()?.let { native ->
            // 2026-11-08 诊断：确认这一页到底走原生收集还是宿主 Preference。
            runCatching {
                Logger.i(
                    "entry",
                    "add(native): " + (row.javaClass.simpleName) +
                        " key=" + ((row as? UiNode)?.key ?: "-"),
                )
            }
            native.add(row as? UiNode)
            return
        }
        runCatching {
            Logger.i(
                "entry",
                "add(hostPreference): " + row.javaClass.simpleName +
                    " key=" + ((row as? UiNode)?.key ?: "-"),
            )
        }
        stampUniqueId(row)
        // ★ 不在这里设 order：`section()` 已经给 cat 与子项设好了；
        //   在这里再设一次会把 cat 的 order 抬到比它自己所有子项都大（真机 dump 实测
        //   `cat order=20 / 子项 1..19`），分类与子项 order 交叉 ⇒ 顺序不稳。
        PrefKit.call(screen, "addPreference", row)
    }

    /**
     * 给一行打**页内唯一 id**。
     *
     * ★ 2026-10-20 真机崩溃（已修过一次）：
     * ```
     * java.lang.IllegalStateException: Two different ViewHolders have the same stable ID
     *   ViewHolder 1: position=2 id=0
     *   View Holder 2: position=8 id=0
     * ```
     * 宿主 adapter 用 `Preference.getId()` 当 stable id。
     *
     * ★ 2026-10-23 二次修复（「上下滑动顺序会变」的真正根因）：上一版只给**带 key 的行**
     * 派生 id，其余行（分类里的子项、说明行、分类本身）仍旧全是默认 id 0。同 id 的行
     * 在 RecyclerView 里会被当成**同一个 item**，滚动复用后互相顶替 ⇒ 屏幕上顺序每次都不同。
     * 现在每一行都从 [idSeq] 领一个页内唯一 id（[BASE_ID] 起，避开宿主 id 空间）。
     */
    private fun stampUniqueId(row: Any) {
        runCatching {
            val id = nextRowId(row)
            PrefKit.set(row, "setId", id)
            // `setId` 不存在（旧 androidx）时退回 viewId —— 两者都没有就保持原样，不抛。
            if ((PrefKit.call(row, "getId") as? Int) != id) PrefKit.set(row, "setViewId", id)
        }
    }

    /**
     * 弹一句提示。
     *
     * ★ 必须回主线程：本菜单的调用方既有主线程（点开关），也有**网络线程**
     * （空降助手的提交/投票/贡献数据回调）。后台线程上 `Toast.show()` 会抛
     * 「Can't create handler inside thread that has not called Looper.prepare()」，
     * 此前被 runCatching 静默吞掉 = 用户操作完看不到任何反馈。
     */
    fun toast(ctx: Context, msg: String) {
        val post = Runnable {
            runCatching { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
                .onFailure { Logger.w("entry", "toast failed: ${it.javaClass.simpleName}") }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) post.run()
        else Handler(Looper.getMainLooper()).post(post)
    }

    /**
     * 「漫游X 里有、本模块还没做」的占位行。
     *
     * 用户 m00605 定案：菜单完全照 BiliRoamingX 铺，「功能不能少只能多」「没有实现的项目也放上去，
     * 后面再实现」。所以这些条目必须出现在菜单里，但**不能**做成可点的开关 ——
     * 可点却没人读的键就是评审 2.2 抓出来的「僵尸开关」（`roam.subtitle_save` / `roam.live_qoe` /
     * `sponsor.submit`），用户点完既没反馈也没效果，比不显示更糟。
     *
     * 因此：灰掉的开关 + 摘要前缀「未实现」，既能看见规划，也不会骗用户。等真做出来时，
     * 把这一行换成 [switchRow] 即可（键已经在 `Prefs` 白名单里或随实现一起加）。
     *
     * key 用标题哈希占位：`setPersistent(false)`，不会写进任何 SharedPreferences。
     */
    fun todo(ctx: Context, cl: ClassLoader, title: String, summary: String = ""): Any? {
        val pref = PrefKit.new(ctx, cl, "Preference") ?: return null
        PrefKit.set(pref, "setKey", "bilipnp.todo." + title.hashCode())
        PrefKit.set(pref, "setTitle", title)
        PrefKit.set(
            pref, "setSummary",
            if (summary.isBlank()) "未实现 · 后续版本补齐" else "未实现 · $summary",
        )
        PrefKit.set(pref, "setPersistent", false)
        // ★ 2026-10-16 用户反馈「菜单里的项目怎么都点不进去了」的第二个可能面：
        // 原实现 setEnabled(false)，点下去**连水花都没有**，与「坏掉」无法区分。
        // 现在保持可点，点击弹一句「尚未实现」，每一次触碰都有反馈。
        PrefKit.listen(
            pref,
            "setOnPreferenceClickListener",
            PrefKit.onClick(cl) {
                Logger.i("entry", "todo row clicked: $title")
                toast(ctx, "「$title」还没实现（漫游X 有此项，本模块待补）")
                true
            },
        )
        return pref
    }
}
