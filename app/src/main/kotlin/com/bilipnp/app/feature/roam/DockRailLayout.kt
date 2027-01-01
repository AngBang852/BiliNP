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

    fun apply(density: Float, dividerHeight: Int, keepHostHeight: Boolean = false) {
        val desired = HostLiquidDockLayout.nativeRail(host.width, density, row.childCount, measuredHeight) ?: return
        val bottom = originalBottom + desired.lift
        val gravity = (originalGravity and Gravity.VERTICAL_GRAVITY_MASK).let {
            (if (it == 0) Gravity.BOTTOM else it) or Gravity.CENTER_HORIZONTAL
        }
        // ★ 2026-12-31 9.26：宿主 TabHost 的高度由它自己按子 View 算（9.25=266，9.26=373）。
        //   9.26 上再按 requiredHeight 撑高它，内部布局整体下移、内容区不跟着缩 ⇒ 底栏漏底/画面被压。
        //   keepHostHeight=true 时不动 host 高度，改为「让 tab 行填满 rail 高度」，玻璃照样铺满底栏。
        if (!keepHostHeight) {
            val requiredHeight = desired.height + dividerHeight + bottom + host.paddingTop + host.paddingBottom
            if (host.layoutParams === outer && outerHeight > 0 && outer.height != maxOf(outerHeight, requiredHeight)) {
                outer.height = maxOf(outerHeight, requiredHeight)
                host.layoutParams = outer
            } else if (outerHeight <= 0 && host.minimumHeight != maxOf(minimum, requiredHeight)) {
                host.minimumHeight = maxOf(minimum, requiredHeight)
            }
        } else {
            // 9.26：宿主把底栏做高了（9.26=373px vs 9.25=266px，同一台机 density=3.5）。
            // 9.25 实测：TabHost = 行高 224px(64dp) + lift 42px(12dp) = 266px(76dp)；
            // 直接写回 host.layoutParams.height = 76dp，把底栏位置/高度压回 9.25 基线。
            // （之前按 88.67dp 算，是把 266px 当成 density=3 的 dp，本机 3.5 下变成 310px、底栏高了 44px。）
            val target = (desired.height + desired.lift).coerceAtLeast(desired.height)
            // 注意：宿主这里多是 `wrap_content`（-2），所以**不能**要求 outerHeight > 0，否则永远改不动。
            if (host.layoutParams === outer && outer.height != target) {
                outer.height = target
                host.layoutParams = outer
            }
            if (host.minimumHeight != target) host.minimumHeight = target
        }
        if (rail.layoutParams === holder && (holder.width != desired.width || holder.bottomMargin != bottom || holder.gravity != gravity)) {
            holder.width = desired.width
            holder.bottomMargin = bottom
            holder.gravity = gravity
            rail.layoutParams = holder
        }
        // 行高保持 nativeRail 的 64dp（与 9.25 实测的 224px 一致），玻璃就画在这条上
        val targetRowHeight = desired.height
        if (row.layoutParams === rowParams && rowParams.height != targetRowHeight) {
            rowParams.height = targetRowHeight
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
