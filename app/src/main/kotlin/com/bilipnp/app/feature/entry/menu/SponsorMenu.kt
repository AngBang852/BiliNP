package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.sponsor.CategoryMode
import com.bilipnp.app.feature.sponsor.SponsorAccountAction
import com.bilipnp.app.feature.sponsor.SponsorCategory
import com.bilipnp.app.feature.sponsor.SponsorFeature
import com.bilipnp.app.feature.sponsor.SponsorServerAction
import com.bilipnp.app.feature.sponsor.SponsorWhitelist
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 子页 ⑤「空降助手」（2026-12-13 按用户要求重新规划成「主页 + 四个分组子页」）。
 *
 * ## 结构
 *
 * ```
 * 空降助手（一张卡片，全部行）
 * ├── 空降助手总开关
 * ├── 跳过行为      → sponsor:skip      （跳中途进入 / 最短时长 / 静音 / 上报 / 弹幕空降 / UP 主白名单）
 * ├── 片段分类      → sponsor:cats      （十二个分类的圆点子页入口）
 * ├── 显示与提示    → sponsor:display   （进度条标记 / 封面标签 / 按钮时长 + 三条提示）
 * ├── 账号与统计    → sponsor:account   （私有 ID / 用户名 / 公开 ID / 统计 / 贡献 / 资料）
 * └── 服务器连接    → sponsor_server
 * ```
 *
 * ## 2026-12-13 用户定案
 *
 * 1. **删除「允许联网获取片段」开关** —— 不联网本来就取不到片段，开关多余。
 *    `Prefs.K_SPONSOR_NET` 键保留（老配置导入不炸），但**不再被任何代码读取**，
 *    所有原门控点已改成「恒允许」。见 `docs/2026-12-13_空降助手菜单重组.md`。
 * 2. 「跳过行为 / 分类 / 提示与显示 / 账号与统计」四组从**平铺卡片**改成**独立子页**，
 *    主页只留一行入口 —— 原来一屏塞 20+ 行，找一项要滚半天。
 * 3. 「UP 主白名单」从主页移进**跳过行为**子页（它本就是跳过行为的约束条件）。
 * 4. **每页只留一张卡片**（用户：「几个卡片不要分开了，合成一个卡片」）：
 *    主页四张 → 一张；「显示与提示」两张 → 一张；「跳过行为」并入白名单后仍是一张。
 *
 * 子页渲染由 [ModuleMenu] 的 `when (page)` 分派，路由 id 见 `MenuKit.PAGE_SPONSOR_*`。
 */
internal object SponsorMenu {

    // ---- 主页 ----------------------------------------------------------------

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // 2026-12-13 用户：「空降助手这个小标题删掉，…五行的小字说明删掉」。
        // 渲染侧对空标题的 Section 有明确分支（`UiRenderer`：`title.isNotBlank()` 才切卡，
        // 否则 flatGroup = true），所以传 "" 就是「不出现小标题、行仍在一张卡里」。
        MenuKit.section(screen, ctx, cl, "") {
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_FEAT_SPONSOR, "空降助手总开关", "",
                    Prefs.bool(Prefs.K_FEAT_SPONSOR),
                ),
            )
            it(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_sponsor_skip", "跳过行为",
                    "", MenuKit.PAGE_SPONSOR_SKIP,
                ),
            )
            it(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_sponsor_cats", "片段分类",
                    "", MenuKit.PAGE_SPONSOR_CATS,
                ),
            )
            it(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_sponsor_display", "显示与提示",
                    "", MenuKit.PAGE_SPONSOR_DISPLAY,
                ),
            )
            it(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_sponsor_account", "账号与统计",
                    "", MenuKit.PAGE_SPONSOR_ACCOUNT,
                ),
            )
            // ---- 服务器连接（2026-11-04 用户：「服务器卡片放到最后面去」）----
            // 这一行保留副标题：它是**只读状态**（当前主站 + 候选节点数），不是说明文字。
            it(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_sponsor_server", "服务器连接",
                    SponsorServerAction.currentText(), MenuKit.PAGE_SPONSOR_SERVER,
                ),
            )
        }
    }

    // ---- 子页 ①：跳过行为 ------------------------------------------------------

    fun fillSkip(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★ 2026-12-13 用户：「跳过行为/片段分类/显示与提示/账号与统计/服务器连接子页里
        //   的页面小标题删掉，和大标题重复了」—— 子页顶部已有页面大标题（header），
        //   卡片小标题与它逐字重复；传 "" 走 UiRenderer 的空标题分支（行连成一张卡）。
        MenuKit.section(screen, ctx, cl, "") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_SKIP_ON_SEEK, "跳过中途进入的片段", "关闭后，用进度条直接拖进片段不再自动跳过"))
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_SPONSOR_MIN_SECONDS, "最短跳过时长",
                    arrayOf<CharSequence>("不限", "1 秒", "2 秒", "5 秒", "10 秒"),
                    arrayOf<CharSequence>("0", "1", "2", "5", "10"),
                    read = { Prefs.int(Prefs.K_SPONSOR_MIN_SECONDS, 1).toString() },
                    // 2026-12-13 用户：「最短跳过时长里的卡片里的『最短跳过时长』几个字删掉」——
                    // 子页顶部已有页面标题，卡片里再写一遍是重复（bodyTitle="" = 不显示）。
                    bodyTitle = "",
                ) { choice -> choice.toIntOrNull()?.let { Prefs.putLocal(Prefs.K_SPONSOR_MIN_SECONDS, it) } },
            )
            // ★ 2026-10-31 补：静音片段（上游 `muteSegments`）与跳过上报（上游 `trackViewCount`）。
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_MUTE, "静音片段",
                    "画面照看、声音压掉（服务端标了 mute 的片段不跳，只静音）",
                ),
            )
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_TRACK_VIEW, "跳过时上报",
                    "每次成功跳过向服务器记一次（匿名计数，只带片段 UUID）",
                ),
            )
            // ★ 2026-11-01 第二批：弹幕空降（上游 enableDanmakuSkip）。B 站特有。
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_DANMAKU_SKIP, "弹幕空降",
                    "播放开始时跳到弹幕里被提到最多的「空降 03:20」那类时间点（只跳一次）",
                ),
            )
            // ★★ 2026-11-01 第二批：白名单。
            // 2026-12-13 用户：「把 up 主白名单项目移入到跳过行为里去」—— 从主页移到这里。
            // 2026-12-13 用户：「up 主白名单的输入框做成可上下拉动改变输入框大小的样式」——
            // 改用 textAreaRowPlain（UiNode.TextArea → ResizableTextArea，底部带拖拽角标）。
            it(
                MenuKit.textAreaRowPlain(
                    ctx, cl,
                    Prefs.K_SPONSOR_WHITELIST,
                    "UP 主白名单",
                    hint = "每行一个 mid（纯数字）；名单里的 UP 主不做空降",
                    // 提示行：当前已保存几条（`SponsorWhitelist.summary()` = 「N 个 UP 主」/「未设置」）。
                    summary = SponsorWhitelist.summary(),
                    write = { raw ->
                        // 2026-12-13 用户要求：存完要有可见反馈 —— 非数字会被 `parseMid` 过滤，
                        // 光看框里的内容看不出「到底存进去几条」，所以这里落地后再报一次。
                        val ok = SponsorWhitelist.replace(raw)
                        val n = SponsorWhitelist.current().size
                        MenuKit.toast(
                            ctx,
                            if (!ok) "保存失败：配置被拒（键或长度不合规）"
                            else if (n == 0) "已清空白名单" else "已保存 $n 条",
                        )
                    },
                ),
            )
        }
    }

    // ---- 子页 ②：片段分类 ------------------------------------------------------

    fun fillCats(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "") {
            for (cat in SponsorCategory.entries) {
                val key = Prefs.K_SPONSOR_MODE_PREFIX + cat.key
                // ★ 2026-11-01 用户：「分类卡片哪些选择项选择状态改为圆点不要勾」。
                //   四个模式是**互斥取值**（自动跳过 / 手动跳过 / 仅标注 / 关闭），
                //   用勾选框表达会被误读成「可以同时勾」。圆点 = 单选语义。
                it(
                    MenuKit.radioSubRow(
                        ctx, cl, key, cat.label,
                        MenuKit.MODE_LABELS, MenuKit.MODE_VALUES,
                        read = { Prefs.sponsorMode(cat.key, cat.defaultMode.name) },
                    ) { Prefs.putLocal(key, it) },
                )
            }
        }
    }

    // ---- 子页 ③：显示与提示 ----------------------------------------------------

    fun fillDisplay(screen: Any, ctx: Context, cl: ClassLoader) {
        // 2026-12-13 用户：「几个卡片不要分开了，合成一个卡片」——
        // 原来「显示」「提示」是两张卡，合并成一张（顺序：显示在前、提示在后）。
        MenuKit.section(screen, ctx, cl, "") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_PROGRESS_MARKERS, "进度条标记", "在播放器进度条上画分类色块（颜色与浏览器插件一致）"))
            // ★ 2026-11-01：首页缩略图标签（对齐上游 fullVideoLabelsOnThumbnails 的最小版本）
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_THUMB_LABEL, "首页封面标签",
                    "首页推荐流的卡片封面上标出分类角标（走轻量接口，按哈希前缀缓存 1 小时）",
                ),
            )
            // ★ 2026-11-02 用户：「放到显示卡片」—— 只影响「跳过」按钮停留多久，不影响跳转本身。
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_SPONSOR_SKIP_BTN_DURATION,
                    "跳过按钮显示时长",
                    arrayOf<CharSequence>("片段时长（一直显示）", "5 秒", "3 秒"),
                    arrayOf<CharSequence>("segment", "5s", "3s"),
                    read = { Prefs.string(Prefs.K_SPONSOR_SKIP_BTN_DURATION, "segment") },
                    // 2026-12-13 用户：「跳过按钮显示时长页里的『跳过按钮显示时长』几个字去掉」——
                    // 子页顶部已有页面标题，卡片里再写一遍是重复。
                    bodyTitle = "",
                ) { Prefs.putLocal(Prefs.K_SPONSOR_SKIP_BTN_DURATION, it) },
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_NOTIFY_SKIPPED, "跳过后提示", "自动跳过成功时弹出「已跳过：…」"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_NOTIFY_FOUND, "发现片段提示", "进入视频检测到片段时弹一次汇总"))
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_NOTIFY_ERROR, "请求失败提示",
                    "片段服务器不可达或异常时提示（默认关）", Prefs.bool(Prefs.K_SPONSOR_NOTIFY_ERROR),
                ),
            )
        }
    }

    // ---- 子页 ④：账号与统计 ----------------------------------------------------

    fun fillAccount(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★★ 2026-10-31 用户三条定案：
        //   ①「私有用户 ID 应该输入框直接在下面显示不要弹窗，而且应该是自动生成的 id」
        //   ②「私有用户 ID、公开用户名、公开 ID（派生）这三个是一个东西吧？」—— 不是，见下方注释
        //   ③「本地统计、贡献数据不要弹窗直接显示出来」
        MenuKit.section(screen, ctx, cl, "") { sink ->
            // ① 私有用户 ID：内联输入框 + 首次自动生成。
            //    ⚠ 它与另外两个**不是同一个东西**：
            //      · 私有 ID：36 位随机串，等同密码，服务端不存明文 → 丢了找不回；
            //      · 公开 ID：私有 ID 做 5000 轮 SHA-256 的**派生值**，可公开；
            //      · 公开用户名：服务端上的**昵称**，随便改，与上面两个无推导关系。
            SponsorAccountAction.ensurePrivateId()
            sink(
                PrefKit.infoRow(
                    ctx, cl, SponsorAccountAction.TITLE_PRIVATE_ID,
                    SponsorAccountAction.privateIdReadOnlySummary(),
                ),
            )

            // ② 公开用户名：内联输入框（能改）。失焦即写本地 + 异步 setUsername。
            sink(
                MenuKit.textRowPlain(
                    ctx, cl,
                    Prefs.K_SPONSOR_USERNAME,
                    SponsorAccountAction.TITLE_USERNAME,
                    hint = SponsorAccountAction.HINT_USERNAME,
                    summary = "",
                    write = { raw -> SponsorAccountAction.saveUsernameInline(raw) },
                ),
            )

            // ③ 公开 ID（派生）：内联显示前 16 位；算不出来时先显示「计算中…」。
            val cachedPublic = SponsorAccountAction.publicIdShortCached()
            sink(
                PrefKit.infoRow(
                    ctx, cl, SponsorAccountAction.TITLE_PUBLIC_ID,
                    SponsorAccountAction.publicIdSummaryInline(),
                ),
            )
            if (cachedPublic.isEmpty()) {
                SponsorAccountAction.warmPublicId { SponsorServerMenuRefresh.hook?.invoke() }
            }

            // ③ 本地统计：**直接铺在页面上**，不再点开对话框。
            sink(
                PrefKit.infoRow(
                    ctx, cl, SponsorAccountAction.TITLE_STATS,
                    SponsorAccountAction.statsText(),
                ),
            )
            // 2026-12-13 用户：「按钮…放一起么」—— 用 ActionRow：标题/正文在左、按钮在同一行右侧。
            sink(
                UiNode.ActionRow(
                    title = SponsorAccountAction.TITLE_STATS,
                    key = "sponsor:stats",
                    summary = SponsorAccountAction.statsText(),
                    actionLabel = "清空",
                    danger = true,
                ) {
                    // 清空不可逆 → 二次确认（2026-12-13 用户要求）。
                    val theme = com.bilipnp.app.core.util.dialogThemeOf(ctx)
                    runCatching {
                        android.app.AlertDialog.Builder(ctx, theme)
                            .setTitle("清空本地统计")
                            .setMessage("只清本机的跳过次数与节省时长，不影响服务端数据。确定清空？")
                            .setPositiveButton("清空") { _, _ ->
                                SponsorFeature.resetLocalStats()
                                MenuKit.toast(ctx, "本地统计已清空")
                            }
                            .setNegativeButton("取消", null)
                            .show()
                    }.onFailure { MenuKit.toast(ctx, "打开确认框失败，请重进设置页再试") }
                },
            )

            // ③ 贡献数据：同样内联显示缓存值；「刷新」是它下面的一颗按钮（要联网）。
            sink(
                UiNode.ActionRow(
                    title = SponsorAccountAction.TITLE_CONTRIBUTION,
                    key = "sponsor:contribution",
                    summary = SponsorAccountAction.contributionSummary(),
                    actionLabel = "刷新",
                ) {
                    // 门控失败走 Toast，别把门控文案当对话框正文弹出来（对抗审查 F5）。
                    val gate = SponsorFeature.contributionGate()
                    if (gate != null) {
                        MenuKit.toast(ctx, gate)
                    } else {
                        MenuKit.toast(ctx, SponsorAccountAction.MSG_FETCHING_CONTRIBUTION)
                        SponsorFeature.fetchContribution { text -> MenuKit.toast(ctx, text) }
                    }
                },
            )

            sink(
                UiNode.ActionRow(
                    title = SponsorAccountAction.TITLE_USER_INFO,
                    key = "sponsor:user_info",
                    summary = SponsorAccountAction.userInfoSummary(),
                    actionLabel = "刷新",
                ) {
                    val gate = SponsorFeature.contributionGate()
                    if (gate != null) {
                        MenuKit.toast(ctx, gate)
                    } else {
                        MenuKit.toast(ctx, "正在拉取用户资料…")
                        SponsorFeature.fetchUserInfo { text -> MenuKit.toast(ctx, text.take(60)) }
                    }
                },
            )
        }
}
}
