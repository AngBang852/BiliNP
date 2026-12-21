package com.bilipnp.app.feature.video

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.RoamFeature

/**
 * 视频超分的**纯逻辑**半边：档位解析、目标尺寸计算、闸门。
 *
 * ## 它到底是什么（2026-12-21 起：挂点已前移）
 *
 * 旧实现是在宿主 `drawFrame` 返回后对**已经双线性放大到窗口尺寸的成品**做后处理；
 * 现在 `FxSrFeature` 在 `chain.proceed()` 之前把入参 OES 纹理按源分辨率（`mImageSize`）抓下来，
 * `proceed()` 之后再从**源分辨率帧**重采样到窗口 —— 是真正的源→屏上采样，不再只补救成品。
 * 源/输出宽高比不一致或 OES 抓取失败时仍会退回旧的窗口快照路径。
 *
 * 能拿到的真实收益：
 * 1. 从源分辨率（如 1080p）用 Lanczos2（保留负瓣）+ coring/限幅自适应锐化重建到屏幕；
 * 2. 目标是 4K 档时，先放大到 3840 再降回屏幕，等于超采样（SSAA）；
 * 3. 暗部细节因为局部对比增强，观感更「透」。
 *
 * 拿不到的：源里没有的细节（这不是神经网络超分）。
 *
 * ## 目标分辨率的真实语义
 *
 * [K_TARGET] 是**超分 pass 的工作分辨率**（中间缓冲），不是上屏分辨率。
 * 计算规则见 [resolveTarget]：取「屏幕长边」与「档位长边」的**较大者**，
 * 这样既不会降采样（那会变糊），又能让 4K 档真的产生超采样。
 */
internal object SrPolicy {

    const val SITE = 240
    const val SITE_RESET = 241

    const val SIG = "VideoSr(IJKPlayerExternalRender.drawFrame)"
    const val SIG_RESET = "VideoSr(IJKPlayerExternalRender.onSurfaceDestroyed)"

    const val CLASS_EXTERNAL_RENDER =
        "tv.danmaku.ijk.media.player.render.output.IJKPlayerExternalRender"
    const val FIELD_OES_RETRIEVAL = "mOESRetrieval"
    const val FIELD_IMAGE_SIZE = "mImageSize"

    const val METHOD_DRAW_FRAME = "drawFrame"

    /** 菜单档位（顺序必须与 [TARGET_VALUES] 一一对应）。 */
    val TARGET_LABELS = arrayOf<CharSequence>(
        "跟随屏幕（默认）", "1080P", "2K", "4K",
    )
    val TARGET_VALUES = arrayOf<CharSequence>(
        "native", "1080", "1440", "2160",
    )

    const val K_TARGET = Prefs.K_ROAM_SR_TARGET
    const val DEFAULT_TARGET = "native"

    /** 超分强度的 USM 增益（写死，不做菜单 —— 对普通用户，档位只该有一个维度）。 */
    const val SHARPEN = 1.2f

    /** 未配置时的默认值（必须与 [Prefs.DEFAULTS] 一致）。 */
    fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_SR_ON)

    fun target(): String = parseTarget(Prefs.string(Prefs.K_ROAM_SR_TARGET, DEFAULT_TARGET))

    /** 只认四个档位；脏值回落 `native`（宁可不超分，也不要莫名变糊）。 */
    fun parseTarget(raw: String?): String {
        val v = raw?.trim()?.lowercase() ?: return DEFAULT_TARGET
        return if (v in TARGET_VALUES.map { it.toString() }) v else DEFAULT_TARGET
    }

    /**
     * 档位 → 工作分辨率的**长边**（像素）。
     *
     * `native` 返回 0，表示「不做中间放大，直接按屏幕尺寸跑一趟重建 + 锐化」。
     */
    fun targetLongEdge(tier: String): Int = when (tier) {
        "1080" -> 1920
        "1440" -> 2560
        "2160" -> 3840
        else -> 0
    }

    /**
     * 计算中间缓冲尺寸。
     *
     * @param surfaceW/surfaceH 当前窗口 Surface 尺寸（上屏分辨率）
     * @return `null` = 不需要中间缓冲（直接按屏幕尺寸绘制）；否则返回 (w, h)
     *
     * 规则：中间缓冲的长边 = max(屏幕长边, 档位长边)。
     * - 档位长边 ≤ 屏幕长边 ⇒ 返回 null（同尺寸的「放大再缩小」纯亏，不做）；
     * - 档位长边 > 屏幕长边 ⇒ 按屏幕宽高比放大到该长边，产生真实超采样。
     */
    fun resolveTarget(tier: String, surfaceW: Int, surfaceH: Int): IntArray? {
        if (surfaceW <= 0 || surfaceH <= 0) return null
        val longEdge = targetLongEdge(tier)
        if (longEdge <= 0) return null
        val surfaceLong = maxOf(surfaceW, surfaceH)
        if (longEdge <= surfaceLong) return null
        val k = longEdge.toFloat() / surfaceLong.toFloat()
        val w = (surfaceW * k).toInt().coerceAtLeast(1)
        val h = (surfaceH * k).toInt().coerceAtLeast(1)
        return intArrayOf(w, h)
    }

    /** 单帧闸门。纯函数，单测直接喂参数。 */
    internal enum class Gate(val text: String) {
        APPLY("sr"),
        OFF("off"),
        HDR("hdr/dolby chain"),
        NO_SIZE("surface size unknown"),
        ;

        val applying: Boolean get() = this == APPLY
    }

    fun gate(enabled: Boolean, hdr: Boolean, surfaceW: Int, surfaceH: Int): Gate = when {
        !enabled -> Gate.OFF
        hdr -> Gate.HDR
        surfaceW <= 0 || surfaceH <= 0 -> Gate.NO_SIZE
        else -> Gate.APPLY
    }

    /** 菜单摘要。 */
    fun summary(): String =
        "当前：" + labelOf(TARGET_VALUES, TARGET_LABELS, Prefs.string(K_TARGET, DEFAULT_TARGET))

    /** 圆点行当前值 → 文案（脏值回落首项）。 */
    fun labelOf(values: Array<CharSequence>, labels: Array<CharSequence>, current: String): String {
        val i = values.indexOfFirst { it.toString() == current }
        return if (i in labels.indices) labels[i].toString() else labels.first().toString()
    }

    /** 设置页状态行。 */
    fun statusText(): String = FxSrFeature.statusLine()

    /** 诊断/日志 tag（已进 `Logger.PLAIN_TAGS`）。 */
    const val LOG_TAG = "fx sr"
}
