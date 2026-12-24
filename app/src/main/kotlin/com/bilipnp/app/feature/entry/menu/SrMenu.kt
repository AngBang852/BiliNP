package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.video.SrPolicy

/**
 * 「播放器 → 视频超分」子页（2026-12-09）。
 *
 * 「里面加开关，加下拉菜单可以选择超分到什么分辨率，默认手机实际分辨率，
 * 还有几个默认档 1080 / 2K / 4K」。
 *
 * 结构：
 * ```
 * [视频超分]  视频超分（开关，摘要显示当前档位）
 *             目标分辨率（一行入口 → 圆点子页：跟随屏幕（默认）/ 1080P / 2K / 4K）
 * [状态]      超分状态（只读）
 * [说明]      超分的作用与边界（只读）
 * ```
 *
 * 为什么用圆点子页而不是真下拉框：这套菜单是宿主的 Preference 体系，
 * 没有下拉控件；项目里「清晰度 / 倍速 / 插帧方式」都是同一形态，保持一致。
 */
internal object SrMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "视频超分") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SR_ON, "视频超分", SrPolicy.summary()))
            it(
                MenuKit.radioSubRow(
                    ctx, cl,
                    Prefs.K_ROAM_SR_TARGET,
                    "目标分辨率",
                    SrPolicy.TARGET_LABELS,
                    SrPolicy.TARGET_VALUES,
                    { Prefs.string(Prefs.K_ROAM_SR_TARGET, SrPolicy.DEFAULT_TARGET) },
                    bodyTitle = "",
                ) { picked -> Prefs.putLocal(Prefs.K_ROAM_SR_TARGET, picked) },
            )
        }

        MenuKit.section(screen, ctx, cl, "状态") {
            it(PrefKit.infoRow(ctx, cl, "超分状态", SrPolicy.statusText()))
        }

        MenuKit.section(screen, ctx, cl, "说明") {
            it(
                PrefKit.infoRow(
                    ctx, cl,
                    "先放大再缩回来，换取更干净的边缘",
                    "「跟随屏幕」按屏幕尺寸做一次 Lanczos 重建 + 锐化，抵消双线性放大的软化；" +
                        "「4K」会先在 3840 尺寸上超采样再降回屏幕，锯齿最少但也最耗电。" +
                        "比屏幕低的档位（1080P / 2K）在本机会被夹到屏幕尺寸，等同「跟随屏幕」。",
                ),
            )
        }
    }
}
