package com.bilipnp.app.feature.roam

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * 液态玻璃底栏 · 轨道（rail）的布局适配（2026-12-31 第八轮：从 1002 行的 NativeHostLiquidDock 的
 * private class RailLayout 提成顶层 internal 类，自包含：只做 layoutParams 的读取/改写/还原）。
 *
 * apply(density, dividerHeight)：按 [HostLiquidDockLayout.nativeRail] 的结果改 host 高度 / rail 的
 * width·bottomMargin·gravity / row 高度；restore()：把上面三样原样还原。
 */
internal class DockRailLayout(private val host: ViewGroup, private val row: ViewGroup, private val rail: View) {
    private val holder = rail.layoutParams as FrameLayout.LayoutParams
    private val rowParams = row.layoutParams as LinearLayout.LayoutParams
    private val outer = host.layoutParams
    private val outerHeight = outer.height
    private val minimum = host.minimumHeight
    private val originalWidth = holder.width
    private val originalGravity = holder.gravity
    private val originalBottom = holder.bottomMargin
    private val originalRowHeight = rowParams.height
    private val measuredHeight = row.height

    fun apply(density: Float, dividerHeight: Int) {
        val desired = HostLiquidDockLayout.nativeRail(host.width, density, row.childCount, measuredHeight) ?: return
        val bottom = originalBottom + desired.lift
        val gravity = (originalGravity and Gravity.VERTICAL_GRAVITY_MASK).let {
            (if (it == 0) Gravity.BOTTOM else it) or Gravity.CENTER_HORIZONTAL
        }
        val requiredHeight = desired.height + dividerHeight + bottom + host.paddingTop + host.paddingBottom
        if (host.layoutParams === outer && outerHeight > 0 && outer.height != maxOf(outerHeight, requiredHeight)) {
            outer.height = maxOf(outerHeight, requiredHeight)
            host.layoutParams = outer
        } else if (outerHeight <= 0 && host.minimumHeight != maxOf(minimum, requiredHeight)) {
            host.minimumHeight = maxOf(minimum, requiredHeight)
        }
        if (rail.layoutParams === holder && (holder.width != desired.width || holder.bottomMargin != bottom || holder.gravity != gravity)) {
            holder.width = desired.width
            holder.bottomMargin = bottom
            holder.gravity = gravity
            rail.layoutParams = holder
        }
        if (row.layoutParams === rowParams && rowParams.height != desired.height) {
            rowParams.height = desired.height
            row.layoutParams = rowParams
        }
    }

    fun restore() {
        if (host.layoutParams === outer && outer.height != outerHeight) {
            outer.height = outerHeight
            host.layoutParams = outer
        }
        if (host.minimumHeight != minimum) host.minimumHeight = minimum
        if (rail.layoutParams === holder) {
            holder.width = originalWidth
            holder.gravity = originalGravity
            holder.bottomMargin = originalBottom
            rail.layoutParams = holder
        }
        if (row.layoutParams === rowParams) {
            rowParams.height = originalRowHeight
            row.layoutParams = rowParams
        }
    }
}
