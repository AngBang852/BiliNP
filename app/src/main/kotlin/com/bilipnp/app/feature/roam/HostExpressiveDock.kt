package com.bilipnp.app.feature.roam

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * B站 宿主底栏的 Expressive 样式（2026-12-24，实验性）。
 *
 * 目标：把「胶囊容器 + 药丸指示器 + 未选中只留图标、选中才显示文字」这套观感搬到宿主的
 * `TabHost` 底部 tab 上。
 *
 * 实现边界（为什么不是完整形变）：
 * - 宿主 tab 是它自己的控件（含 SVG/SVGA 动画图标、等宽分布），**不修改它们的宽度**，
 *   否则每帧要改宿主 LinearLayout 的子 LayoutParams 并强制重排，掉帧和角标错位风险太大；
 * - 因此这里做的是「**文字只显示在选中项**」+「胶囊容器 + 滑动药丸 + 反色」：
 *   文字用 alpha 淡入淡出，药丸位置/宽度按选中 tab 的实测 bounds 做 spring 插值。
 *
 * 挂载方式：作为 `row`(tab 容器) 的 foreground drawable，不改宿主任何背景与控件树。
 * 关闭时 [detach] 会把所有被改过的 alpha / foreground 还原。
 */
internal class HostExpressiveDock(
    private val row: ViewGroup,
    private val divider: View?,
) {
    private val capsulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = Kit.dp(row.context, 1f).coerceAtLeast(1f)
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    private var index = -1
    private var progress = 1f
    private var anim: ValueAnimator? = null
    private var originalBackground: Drawable? = null
    private var attached = false

    private var containerColor = Color.argb(38, 255, 255, 255)
    private var pillColor = 0xFF3B7BFF.toInt()
    private var edgeColor = Color.argb(26, 255, 255, 255)
    private var dividerAlpha = 1f

    private val overlay = object : Drawable() {
        override fun draw(canvas: Canvas) = drawOverlay(canvas)
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun attach() {
        if (attached) return
        attached = true
        originalBackground = row.background
        // 必须挂在 background：胶囊与药丸是**不透明**的，若放 foreground 会盖住宿主图标文字。
        row.background = overlay
        divider?.let { dividerAlpha = it.alpha; it.alpha = 0f }
        index = currentIndex()
        applyTextAlpha(1f)
        row.postInvalidateOnAnimation()
    }

    fun detach() {
        if (!attached) return
        attached = false
        anim?.cancel(); anim = null
        row.background = originalBackground
        divider?.alpha = dividerAlpha
        for (i in 0 until row.childCount) textOf(row.getChildAt(i))?.alpha = 1f
    }

    /** 主题色 / 选中项变化后由宿主 hook 调一次。 */
    fun refresh() {
        if (!attached) return
        val now = currentIndex()
        if (now != index) {
            val from = index
            previousIndex = from
            index = now
            animate(from, now)
        }
        row.postInvalidateOnAnimation()
    }

    fun setColors(container: Int, pill: Int, edge: Int) {
        containerColor = container
        pillColor = pill
        edgeColor = edge
        row.postInvalidateOnAnimation()
    }

    private fun animate(from: Int, to: Int) {
        anim?.cancel()
        if (from < 0 || !UiMotion.on()) {
            progress = 1f
            applyTextAlpha(1f)
            row.requestLayout()
            return
        }
        progress = 0f
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            addUpdateListener { a ->
                progress = a.animatedValue as Float
                applyTextAlpha(1f)
                row.postInvalidateOnAnimation()
            }
            start()
        }
    }

    /** 未选中项文字透明，选中项文字显示（alpha 跟随同一 progress）。 */
    private fun applyTextAlpha(base: Float) {
        for (i in 0 until row.childCount) {
            val tv = textOf(row.getChildAt(i)) ?: continue
            val target = when {
                i == index -> progress
                else -> 1f - progress
            }
            tv.alpha = (target.coerceIn(0f, 1f)) * base
        }
    }

    private fun currentIndex(): Int {
        for (i in 0 until row.childCount) {
            if (row.getChildAt(i).isSelected) return i
        }
        return -1
    }

    /** tab 里的文字 View：优先按 id `tab_text`，其次取最后一个 TextView。 */
    private fun textOf(child: View): android.widget.TextView? {
        if (child is android.widget.TextView) return child
        if (child !is ViewGroup) return null
        val byId = child.findViewById<android.widget.TextView>(TEXT_ID)
        if (byId != null) return byId
        for (i in child.childCount - 1 downTo 0) {
            val v = child.getChildAt(i)
            if (v is android.widget.TextView && v.visibility == View.VISIBLE) return v
        }
        return null
    }

    private fun drawOverlay(canvas: Canvas) {
        val w = row.width.toFloat()
        val h = row.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        rect.set(0f, 0f, w, h)
        capsulePaint.color = containerColor
        canvas.drawRoundRect(rect, r, r, capsulePaint)
        edgePaint.color = edgeColor
        canvas.drawRoundRect(rect, r, r, edgePaint)

        val target = boundsOf(index)
        val previous = boundsOf(previousIndex)
        if (target != null) {
            val fromX = previous?.first ?: target.first
            val fromW = previous?.second ?: target.second
            val x = fromX + (target.first - fromX) * progress
            val width = fromW + (target.second - fromW) * progress
            val pillRect = RectF(x, Kit.dp(row.context, 6f), x + width, h - Kit.dp(row.context, 6f))
            pillPaint.color = pillColor
            canvas.drawRoundRect(pillRect, pillRect.height() / 2f, pillRect.height() / 2f, pillPaint)
        }
    }

    private var previousIndex = -1

    private fun boundsOf(i: Int): Pair<Float, Float>? {
        if (i < 0) return null
        val child = row.getChildAt(i) ?: return null
        if (child.width <= 0) return null
        // tab 之间有间距：药丸比格子窄一点，读起来更像「圆角药丸」而不是整格铺满。
        val inset = Kit.dp(row.context, 6f)
        val left = child.left + inset
        val right = child.right - inset
        if (right <= left) return null
        return left to (right - left)
    }

    companion object {
        /** 由宿主 hook 注入：宿主的 `tab_text` 资源 id。 */
        @JvmStatic
        var TEXT_ID: Int = 0
    }

    private object Kit {
        fun dp(ctx: android.content.Context, v: Float): Float =
            v * ctx.resources.displayMetrics.density
    }

    private object UiMotion {
        fun on(): Boolean = com.bilipnp.app.ui.nativeui.UiPrefs.motionOn()
    }
}
