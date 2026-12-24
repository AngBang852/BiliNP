package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.video.FxMemcPolicy

/**
 * 「播放器 → 视频补帧」子页（2026-12-09）。
 *
 * 结构（三组）：
 * ```
 * [视频补帧]  视频补帧（开关，摘要显示当前三档）
 *             插帧方式（一行入口 → 圆点子页：光流（画质最好）/ 帧混合（最省电））
 *             混合强度（一行入口 → 圆点子页：关闭混合 / 轻微 25% / 标准 35% / 强力 50%）
 *             源帧率下限（一行入口 → 圆点子页：不限制 / ≥20 / ≥24 / ≥30）
 * [状态]      补帧状态（只读，装钩结论 + 已混合帧数 + 最近一次停用的原因）
 * [说明]      两种插帧方式（只读）
 * ```
 *
 * 为什么圆点档位走 [MenuKit.radioSubRow] 而不是平铺：播放器页已有的
 * 「清晰度 / 翻译服务商 / 播放速度」都是「一行入口 + 圆点子页」形态，
 * 平铺会把这个子页撑得又长又乱。
 *
 * 为什么把口径说明留在页里：帧混合在快速横摇时会有轻微拖影，
 * 用户得先知道这件事，才不会被"怎么有点糊"困惑。整页只有这一行长文案，
 * 不违反「根菜单/一级页不要说明小字」的口径（那是根菜单的规矩）。
 */
internal object FxMemcMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "视频补帧") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_MEMC_ON, "视频补帧", FxMemcPolicy.summary()))
            it(
                MenuKit.radioSubRow(
                    ctx, cl,
                    Prefs.K_ROAM_MEMC_MODE,
                    "插帧方式",
                    FxMemcPolicy.MODE_LABELS,
                    FxMemcPolicy.MODE_VALUES,
                    { Prefs.string(Prefs.K_ROAM_MEMC_MODE, FxMemcPolicy.DEFAULT_MODE) },
                    bodyTitle = "",
                ) { picked -> Prefs.putLocal(Prefs.K_ROAM_MEMC_MODE, picked) },
            )
            it(
                MenuKit.radioSubRow(
                    ctx, cl,
                    Prefs.K_ROAM_MEMC_ALPHA,
                    "混合强度",
                    FxMemcPolicy.ALPHA_LABELS,
                    FxMemcPolicy.ALPHA_VALUES,
                    { Prefs.string(Prefs.K_ROAM_MEMC_ALPHA, FxMemcPolicy.DEFAULT_ALPHA) },
                    bodyTitle = "",
                ) { picked -> Prefs.putLocal(Prefs.K_ROAM_MEMC_ALPHA, picked) },
            )
            it(
                MenuKit.radioSubRow(
                    ctx, cl,
                    Prefs.K_ROAM_MEMC_FPS,
                    "源帧率下限",
                    FxMemcPolicy.FPS_LABELS,
                    FxMemcPolicy.FPS_VALUES,
                    { Prefs.string(Prefs.K_ROAM_MEMC_FPS, FxMemcPolicy.DEFAULT_FPS) },
                    bodyTitle = "",
                ) { picked -> Prefs.putLocal(Prefs.K_ROAM_MEMC_FPS, picked) },
            )
        }

        MenuKit.section(screen, ctx, cl, "状态") {
            it(PrefKit.infoRow(ctx, cl, "补帧状态", FxMemcPolicy.statusText()))
        }

        MenuKit.section(screen, ctx, cl, "说明") {
            it(
                PrefKit.infoRow(
                    ctx, cl,
                    "两种插帧方式",
                    "光流：1/4 分辨率块匹配估运动再双向对齐合成，拖影最小；" +
                        "帧混合：直接把相邻两帧按强度叠起来，最省电但快速运动有重影。" +
                        "HDR/杜比片源自动跳过；只对走 IJK 外部渲染的片源有效。",
                ),
            )
        }
    }
}
