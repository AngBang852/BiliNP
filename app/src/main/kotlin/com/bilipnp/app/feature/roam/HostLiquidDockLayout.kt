package com.bilipnp.app.feature.roam

import kotlin.math.min
import kotlin.math.roundToInt

/** Mirrors the host row's compact weights and the centered 76.8dp / 24dp wide layout. */
internal object HostLiquidDockLayout {
    data class Indicator(val x: Float, val y: Float, val width: Float, val height: Float)
    data class Rail(val width: Int, val height: Int, val lift: Int)
    enum class Placement { KEEP, CLEAR, SNAP, ANIMATE }

    fun placement(previous: Indicator?, next: Indicator?, transient: Boolean = false, motion: Boolean = true): Placement = when {
        transient || next == previous -> Placement.KEEP
        next == null -> Placement.CLEAR
        previous == null || !motion -> Placement.SNAP
        else -> Placement.ANIMATE
    }

    // TabHost.getCurrentItem() indexes actual row children, not a filtered list of visible tabs.
    fun committedChildIndex(currentItem: Int, childCount: Int): Int? = currentItem.takeIf { it in 0 until childCount }

    fun translateX(box: Indicator, formerOrigin: Int, currentOrigin: Int): Indicator =
        box.copy(x = box.x + (formerOrigin - currentOrigin).toFloat())

    // ★ 2026-12-13 用户：「液态底栏的宽度要随着底栏项目的隐藏减少，宽度也要跟着减少」。
    //   v1（比例递减）在只剩 2 项时用户仍觉得宽；v2 贴内容：壳宽 = 格数 × 单格 76.8dp +
    //   两端 16dp，但**不超过满格时的 84% 屏宽**（满格观感与旧版完全一致），
    //   格数越少壳越窄且单调递减，仍以 48dp×格数 与 400dp 为上下限。
    /** 单格固定宽 dp（与 [indicator] 的 fixedCell 同口径）。 */
    private const val RAIL_CELL_DP = 76.8f
    /** 壳两端合计的呼吸边 dp。 */
    private const val RAIL_EDGE_DP = 16f

    fun railContentWidth(tabCount: Int, dp: Float): Int =
        ((tabCount.coerceAtLeast(1) * RAIL_CELL_DP + RAIL_EDGE_DP).roundToInt() * dp).roundToInt()

    fun nativeRail(width: Int, dp: Float, tabCount: Int, originalHeight: Int): Rail? {
        if (width <= 0 || !dp.isFinite() || dp <= 0f || tabCount <= 0 || originalHeight <= 0) return null
        val minWidth = ((48f * dp).roundToInt().toLong() * tabCount).coerceAtMost(width.toLong()).toInt()
        val maxWidth = (400f * dp).roundToInt().coerceAtMost(width)
        val ideal = minOf(railContentWidth(tabCount, dp), (width * .84f).roundToInt())
        return Rail(ideal.coerceIn(minWidth, maxWidth), maxOf(originalHeight, (64f * dp).roundToInt()), (12f * dp).roundToInt())
    }

    fun measuredIndicator(width: Int, height: Int, dp: Float, left: Int, top: Int, cellWidth: Int, cellHeight: Int): Indicator? {
        if (!dp.isFinite() || dp <= 0f || width <= 0 || height <= 0 || cellWidth <= 0 || cellHeight <= 0) return null
        val x0 = left.toFloat().coerceIn(0f, width.toFloat())
        val x1 = (left.toFloat() + cellWidth).coerceIn(0f, width.toFloat())
        val y0 = top.toFloat().coerceIn(0f, height.toFloat())
        val y1 = (top.toFloat() + cellHeight).coerceIn(0f, height.toFloat())
        val h = min(y1 - y0, 64f * dp) - 10f * dp
        // Shell and resting lens both have axis-symmetric insets. Use the actual vertical
        // inset at the two outer ends, including when a taller rail caps the lens height.
        val cy = (y0 + y1) * .5f
        val leftInset = if (x0 == 0f) cy - h * .5f else 7f * dp
        val rightInset = if (x1 == width.toFloat()) height - cy - h * .5f else 7f * dp
        val symmetric = when {
            x0 == 0f && x1 == width.toFloat() -> min(leftInset, rightInset)
            x0 == 0f -> leftInset
            x1 == width.toFloat() -> rightInset
            else -> 7f * dp
        }
        val w = x1 - x0 - 2f * symmetric.coerceAtLeast(0f)
        if (w < 8f || h < 8f) return null
        return Indicator((x0 + x1) * .5f, (y0 + y1) * .5f, w, h)
    }

    fun indicator(width: Int, height: Int, dp: Float, count: Int, index: Int, compact: Boolean, rtl: Boolean): Indicator? {
        if (width <= 0 || height <= 0 || dp <= 0f || count <= 0 || index !in 0 until count) return null
        val fixedCell = (76.8f * dp).roundToInt()
        val gap = (24f * dp).roundToInt()
        val expandedWidth = fixedCell.toLong() * count + gap.toLong() * (count - 1)
        val expanded = !compact && expandedWidth <= width
        val cell = if (expanded) fixedCell.toFloat() else width.toFloat() / count
        val spacing = if (expanded) gap.toFloat() else 0f
        val left = if (expanded) (width - expandedWidth) / 2f else 0f
        val logical = left + cell / 2f + index * (cell + spacing)
        val glassWidth = cell - 12f * dp
        val glassHeight = min(height.toFloat(), 64f * dp) - 12f * dp
        if (glassWidth < 8f || glassHeight < 8f) return null
        return Indicator(if (rtl) width - logical else logical, height / 2f, glassWidth, glassHeight)
    }
}
