package com.bilipnp.app.ui.nativeui

/**
 * 日志页下拉刷新（2026-12-28）的纯逻辑部分：加载图标的转角 / 透明度 / 触发阈值。
 *
 * - 转角：手指顶部越界（raw，px）线性映射，每下拉 1dp 转 1° —— 拉多少转多少、往回推倒转；
 *   上限 360°（最多一圈），避免普通一拉就转好几圈。松手后的旋转交给 PatchWaveView 自带动画
 *   （与「识别 APK」同一套 M3 Expressive LoadingIndicator：形状扭动 + 4666ms 一圈自转）。
 * - 透明度：图标跟着内容下移，同时从透明慢慢显现：视觉位移 24dp 起淡入、72dp 完全显示。
 * - 触发阈值：手指顶部越界 raw 达到 96dp 才武装「松开刷新」；不到阈值松手只回弹、不刷新。
 *   只认顶部下拉（raw > 0）；底部越界 raw < 0 不触发。
 */
internal object PullRefresh {
    const val DEGREES_PER_DP = 1f
    const val MAX_ROTATION_DEG = 360f
    const val FADE_START_DP = 24f
    const val FADE_FULL_DP = 72f
    const val REFRESH_THRESHOLD_DP = 96f

    /** 菜单「刷新」：列表整体下滑露出刷新栏的目标视觉位移（> FADE_FULL_DP，图标完全显现）。 */
    const val MENU_REVEAL_DP = 84f
    const val REVEAL_DURATION_MS = 240L
    /** 刷新结束回位动画时长：列表越界位移与图标 translationY/alpha 用同一时长和插值器。 */
    const val COLLAPSE_DURATION_MS = 260L

    fun rotationForPull(rawPx: Float, density: Float): Float {
        if (rawPx <= 0f || density <= 0f) return 0f
        return ((rawPx / density) * DEGREES_PER_DP).coerceAtMost(MAX_ROTATION_DEG)
    }

    fun alphaForOffset(offsetPx: Float, density: Float): Float {
        if (offsetPx <= 0f || density <= 0f) return 0f
        val dp = offsetPx / density
        return ((dp - FADE_START_DP) / (FADE_FULL_DP - FADE_START_DP)).coerceIn(0f, 1f)
    }

    /** 手指越界量（px）换算成 dp 是否达到刷新阈值。 */
    fun shouldRefresh(rawPx: Float, density: Float): Boolean {
        if (density <= 0f || rawPx <= 0f) return false
        return rawPx / density >= REFRESH_THRESHOLD_DP
    }
}
