package com.bilipnp.app.feature.roam

import kotlin.math.min
import kotlin.math.roundToInt

/** Mirrors the host row's compact weights and the centered 76.8dp / 24dp wide layout. */
internal object HostLiquidDockLayout {
    data class Indicator(val x: Float, val y: Float, val width: Float, val height: Float)
    data class Rail(val width: Int, val height: Int, val lift: Int)

    fun nativeRail(width: Int, dp: Float, tabCount: Int, originalHeight: Int): Rail? {
        if (width <= 0 || !dp.isFinite() || dp <= 0f || tabCount <= 0 || originalHeight <= 0) return null
        val minWidth = ((48f * dp).roundToInt().toLong() * tabCount).coerceAtMost(width.toLong()).toInt()
        val maxWidth = (400f * dp).roundToInt().coerceAtMost(width)
        val ideal = (width * .84f).roundToInt().coerceAtMost(maxWidth)
        return Rail(maxOf(ideal, minWidth), maxOf(originalHeight, (64f * dp).roundToInt()), (12f * dp).roundToInt())
    }

    fun measuredIndicator(width: Int, height: Int, dp: Float, left: Int, top: Int, cellWidth: Int, cellHeight: Int): Indicator? {
        if (!dp.isFinite() || dp <= 0f || width <= 0 || height <= 0 || cellWidth <= 0 || cellHeight <= 0) return null
        val x0 = left.toFloat().coerceIn(0f, width.toFloat())
        val x1 = (left.toFloat() + cellWidth).coerceIn(0f, width.toFloat())
        val y0 = top.toFloat().coerceIn(0f, height.toFloat())
        val y1 = (top.toFloat() + cellHeight).coerceIn(0f, height.toFloat())
        val w = x1 - x0 - 14f * dp
        val h = min(y1 - y0, 64f * dp) - 10f * dp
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
