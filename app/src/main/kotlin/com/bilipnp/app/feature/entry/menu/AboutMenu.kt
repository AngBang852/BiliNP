package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.ModuleInfo
import com.bilipnp.app.core.resolve.HookCache
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 「关于」页 —— 对应 BiliRoamingX `biliroaming_setting_about.xml`。
 *
 * 上游条目名与顺序照抄：
 * ```
 * 检查更新 / 反馈 / 项目地址 / TG更新频道 / 调试模式 / 分享日志
 * ```
 * 上游那几条都指向集成包自己的发行渠道；本模块是独立 LSPosed 模块，改为：
 * - 「检查更新」「反馈」「TG更新频道」按上游列出但**明确标注不移植**（作者渠道类），
 *   不做成占位开关 —— 占位开关会被误当成「未实现的功能」，如实写在行里更清楚；
 * - 「项目地址」显示模块 App 里那份状态页的同样信息；
 * - 「调试模式」落到本模块的「启动时提示运行信息」（`maint.toast_run_info`）；
 * - 「分享日志」落到本模块的日志获取命令 —— 日志由钩子写在**宿主外部私有目录**
 *   （`/sdcard/Android/data/tv.danmaku.bili/files/bilipnp/bilipnp.log`），另一个 UID 读不到，
 *   所以只能给命令、不能给文件。
 *
 * 「运行状态」与「清除 hook 缓存」是本模块额外项，同属诊断面。
 */
internal object AboutMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "关于") {
            it(PrefKit.infoRow(ctx, cl, "版本", "${ModuleInfo.VERSION}（未实现 · 上游的「检查更新」指向集成包自己的发行渠道）"))
            it(
                PrefKit.infoRow(
                    ctx, cl, "反馈（不移植 · 作者渠道类）",
                    "上游把反馈指向集成包的发行渠道；本模块没有自建渠道，问题请提到本模块仓库",
                ),
            )
            it(PrefKit.infoRow(ctx, cl, "项目地址", "本模块为整合重写，仓库地址见随包 README"))
            it(
                PrefKit.infoRow(
                    ctx, cl, "TG更新频道（不移植 · 作者渠道类）",
                    "上游指向作者的 Telegram 更新频道；本模块没有自建频道，版本变化见随包 README 的更新说明",
                ),
            )
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_MAINT_TOAST_RUN_INFO, "调试模式（本模块：启动时提示运行信息）",
                    "宿主启动后弹一条提示，说明模块是否已加载、当前启用了哪些功能",
                ),
            )
            it(
                PrefKit.infoRowClickable(
                    ctx, cl, "分享日志", "点一下复制日志获取命令（adb logcat -d -s BiliNP）",
                ) { MenuKit.toast(ctx, "adb logcat -d -s BiliNP") },
            )
            it(PrefKit.infoRow(ctx, cl, "运行状态", runInfoSummary()))
            it(
                PrefKit.infoRowClickable(
                    ctx, cl, "清除 hook 缓存",
                    "清理 native 缓存与装钩登记表；重启哔哩哔哩后重新扫描锚点",
                ) { MenuKit.toast(ctx, HookCache.describe(HookCache.clear(ctx))) },
            )
        }
    }

    /** 诊断摘要：模块版本 + 各功能总闸当前状态（不落敏感内容，只有开关名与布尔）。 */
    private fun runInfoSummary(): String = buildString {
        append(ModuleInfo.VERSION)
        append(" · 总开关=").append(if (Prefs.bool(Prefs.K_MASTER)) "开" else "关")
        append(" · 去广告=").append(if (Prefs.bool(Prefs.K_FEAT_ADBLOCK)) "开" else "关")
        // 画质无独立功能闸（2026-10-30 用户：删掉不需要总闸）⇒ 跟随模块总开关`n        append(" · 画质=").append(if (Prefs.bool(Prefs.K_MASTER)) "开" else "关")
        append(" · 漫游=").append(if (Prefs.bool(Prefs.K_FEAT_ROAM)) "开" else "关")
        append(" · 空降=").append(if (Prefs.bool(Prefs.K_FEAT_SPONSOR)) "开" else "关")
        append(" · 兼容=").append(if (Prefs.bool(Prefs.K_FEAT_COMPAT)) "开" else "关")
    }
}
