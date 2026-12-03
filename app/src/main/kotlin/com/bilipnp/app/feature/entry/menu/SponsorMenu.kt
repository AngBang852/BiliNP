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

/**
 * 子页 ⑤「空降助手」。
 *
 * 结构：片段来源与联网 / 跳过行为 / 分类 / 提示 / 显示 / 账号与统计。
 *
 * 相对 10-13 版的变化：
 * - 删除 `sponsor.submit`「允许提交与投票」行 —— 全仓没有任何实现读取该键，点开只会写一个
 *   没人读的值（僵尸开关）。键与默认值保留，等提交/投票接线后再把行加回；
 * - 三个提示开关与「分类」循环行原样保留；
 * - 账号与统计的四个可点行在回调里刷新自己的 subtitle（行对象先占位再赋值）。
 */
internal object SponsorMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        val masterOn = Prefs.bool(Prefs.K_FEAT_SPONSOR)
        val openCats = SponsorCategory.entries.count {
            Prefs.sponsorMode(it.key, it.defaultMode.name) != CategoryMode.DISABLED.name
        }
        val netOn = Prefs.bool(Prefs.K_SPONSOR_NET)

        MenuKit.section(screen, ctx, cl, "片段来源与联网") {
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_FEAT_SPONSOR, "空降助手总开关",
                    // 关了总开关就得说清下面那些「已打开」的项此刻不生效（对抗审查 F9，
                    // 与 HiddenGatePolicy 的「已打开的 X 项不生效」同一口径）。
                    if (masterOn || openCats == 0) "关闭后跳过功能整体停用"
                    else "关闭后跳过功能整体停用（已打开的 $openCats 个分类不生效）",
                    masterOn,
                ),
            )
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_NET, "允许联网获取片段",
                    if (netOn) "向 bsbsb.top 请求当前视频的社区标注"
                    else "向 bsbsb.top 请求当前视频的社区标注（关闭时：提交与投票、贡献数据都不生效）",
                    netOn,
                ),
            )
        }

MenuKit.section(screen, ctx, cl, "跳过行为") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_SKIP_ON_SEEK, "跳过中途进入的片段", "关闭后，用进度条直接拖进片段不再自动跳过"))
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_SPONSOR_MIN_SECONDS, "最短跳过时长",
                    arrayOf<CharSequence>("不限", "1 秒", "2 秒", "5 秒", "10 秒"),
                    arrayOf<CharSequence>("0", "1", "2", "5", "10"),
                    read = { Prefs.int(Prefs.K_SPONSOR_MIN_SECONDS, 1).toString() },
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
        }

        MenuKit.section(screen, ctx, cl, "分类") {
            for (cat in SponsorCategory.entries) {
                val key = Prefs.K_SPONSOR_MODE_PREFIX + cat.key
                val current = Prefs.sponsorMode(cat.key, cat.defaultMode.name)
                // ★ 2026-11-01 用户：「分类卡片哪些选择项选择状态改为圆点不要勾」。
                //   四个模式是**互斥取值**（自动跳过 / 手动跳过 / 仅标注 / 关闭），
                //   用勾选框表达会被误读成「可以同时勾」。圆点 = 单选语义。
                //   ⇒ 一行入口（摘要显示当前档）→ 点进去是圆点子页，
                //   与「我的页 → 页面样式」「播放器 → 清晰度」同一套控件。
                it(
                    MenuKit.radioSubRow(
                        ctx, cl, key, cat.label,
                        MenuKit.MODE_LABELS, MenuKit.MODE_VALUES,
                        read = { Prefs.sponsorMode(cat.key, cat.defaultMode.name) },
                    ) { Prefs.putLocal(key, it) },
                )
            }
        }

        MenuKit.section(screen, ctx, cl, "提示") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_NOTIFY_SKIPPED, "跳过后提示", "自动跳过成功时弹出「已跳过：…」"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_NOTIFY_FOUND, "发现片段提示", "进入视频检测到片段时弹一次汇总"))
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_NOTIFY_ERROR, "请求失败提示",
                    "片段服务器不可达或异常时提示（默认关）", Prefs.bool(Prefs.K_SPONSOR_NOTIFY_ERROR),
                ),
            )
        }

        MenuKit.section(screen, ctx, cl, "显示") {
            // ★ 2026-11-01 用户：「标题标签是什么，在详情页标题后面加空降助手？是这种的话，
            //   那这个项目就不要了删掉」—— 确认是那种，**整项删除**。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_SPONSOR_PROGRESS_MARKERS, "进度条标记", "在播放器进度条上画分类色块（颜色与浏览器插件一致）"))
            // ★ 2026-11-01：首页缩略图标签（对齐上游 fullVideoLabelsOnThumbnails 的最小版本）
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_SPONSOR_THUMB_LABEL, "首页封面标签",
                    "首页推荐流的卡片封面上标出分类角标（走轻量接口，按哈希前缀缓存 1 小时）",
                ),
            )
            // ★ 2026-11-02 用户：「放到显示卡片」—— 从「提示」组移到这里。
            //   只影响「跳过」按钮在屏幕上停留多久，不影响跳转本身。
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_SPONSOR_SKIP_BTN_DURATION,
                    "跳过按钮显示时长",
                    arrayOf<CharSequence>("片段时长（一直显示）", "5 秒", "3 秒"),
                    arrayOf<CharSequence>("segment", "5s", "3s"),
                    read = { Prefs.string(Prefs.K_SPONSOR_SKIP_BTN_DURATION, "segment") },
                ) { Prefs.putLocal(Prefs.K_SPONSOR_SKIP_BTN_DURATION, it) },
            )
        }

        // ★★ 2026-11-01 第二批：白名单 + 锁定分类。
        MenuKit.section(screen, ctx, cl, "白名单与锁定") {
            it(
                MenuKit.textRowPlain(
                    ctx, cl,
                    Prefs.K_SPONSOR_WHITELIST,
                    "UP 主白名单",
                    hint = "每行一个 mid（纯数字）；名单里的 UP 主不做空降",
                    summary = "",
                    write = { raw -> SponsorWhitelist.replace(raw) },
                ),
            )
            // ★ 2026-11-01 用户：「服务端锁定的分类又是什么？点不了」
            //   —— 这一行原本是只读展示（服务端锁了某分类就不下发片段，客户端绕不过去），
            //   目的是解释「明明有标注却不跳」。但用户看不懂它、也点不了，实际是噪音。
            //   ⇒ 删除该行。逻辑保留：`SponsorFeature.noteLockCategories` 仍会查一次，
            //     结果只进日志（`locked categories: N`），不再占菜单位置。
        }

        // ---- 账号与统计 ----
        // ★★ 2026-10-31 用户三条定案：
        //   ①「私有用户 ID 应该输入框直接在下面显示不要弹窗，而且应该是自动生成的 id」
        //   ②「私有用户 ID、公开用户名、公开 ID（派生）这三个是一个东西吧？」—— 不是，见下方注释
        //   ③「本地统计、贡献数据不要弹窗直接显示出来」
        MenuKit.section(screen, ctx, cl, "账号与统计") { sink ->
            // ① 私有用户 ID：内联输入框 + 首次自动生成。
            //    ⚠ 它与另外两个**不是同一个东西**：
            //      · 私有 ID：36 位随机串，等同密码，服务端不存明文 → 丢了找不回；
            //      · 公开 ID：私有 ID 做 5000 轮 SHA-256 的**派生值**，可公开（排行榜显示的就是它）；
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

            // ③ 公开 ID（派生）：内联显示前 16 位。
            //    算不出来时先显示「计算中…」，后台预热完让页面重取一次。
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
            sink(
                PrefKit.infoRowClickable(
                    ctx, cl, "清空本地统计", "只清本机的跳过次数与节省时长，不影响服务端数据",
                ) {
                    SponsorFeature.resetLocalStats()
                    MenuKit.toast(ctx, "本地统计已清空")
                },
            )

            // ③ 贡献数据：同样内联显示缓存值；「刷新」单独一行（它要联网）。
            sink(
                PrefKit.infoRow(
                    ctx, cl, SponsorAccountAction.TITLE_CONTRIBUTION,
                    SponsorAccountAction.contributionSummary(),
                ),
            )
            sink(
                PrefKit.infoRowClickable(ctx, cl, "刷新贡献数据", "重新向服务器拉取一次") {
                    // 门控失败走 Toast，别把「空降网络未开启」当对话框正文弹出来（对抗审查 F5）。
                    val gate = SponsorFeature.contributionGate()
                    if (gate != null) {
                        MenuKit.toast(ctx, gate)
                        return@infoRowClickable
                    }
                    MenuKit.toast(ctx, SponsorAccountAction.MSG_FETCHING_CONTRIBUTION)
                    SponsorFeature.fetchContribution { text -> MenuKit.toast(ctx, text) }
                },
            )

            // ★ 2026-10-31 补（审计批 1）：`GET /api/userInfo` —— 声誉/VIP/警告/片段数。
            //   原来的两个接口（views / savedTime）只有两个数字，这一条信息量大得多。
            sink(
                PrefKit.infoRow(
                    ctx, cl, SponsorAccountAction.TITLE_USER_INFO,
                    SponsorAccountAction.userInfoSummary(),
                ),
            )
            sink(
                PrefKit.infoRowClickable(ctx, cl, "刷新用户资料", "拉取声誉、VIP、警告数与片段统计") {
                    val gate = SponsorFeature.contributionGate()
                    if (gate != null) {
                        MenuKit.toast(ctx, gate)
                        return@infoRowClickable
                    }
                    MenuKit.toast(ctx, "正在拉取用户资料…")
                    SponsorFeature.fetchUserInfo { text -> MenuKit.toast(ctx, text.take(60)) }
                },
            )
        }

        // ---- 服务器连接（2026-11-04 用户：「服务器卡片放到最后面去」）----
        MenuKit.section(screen, ctx, cl, "服务器") { sink ->
            sink(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_sponsor_server", "服务器连接",
                    SponsorServerAction.currentText(), MenuKit.PAGE_SPONSOR_SERVER,
                ),
            )
        }
    }

    /**
     * 可变行引用单元。
     *
     * 「行对象要先建出来、回调里才能刷新它的 subtitle」这件事在 Kotlin 里有个坑：局部
     * `var row: Any? = null` 会被报「initializer is redundant」，而局部 `val` 又不允许在
     * 自己的初始化式里被引用。一个只有 `var` 字段的小类同时绕开这两点，语义也直白。
     */
    private class RowRef {
        var row: Any? = null
    }
}
