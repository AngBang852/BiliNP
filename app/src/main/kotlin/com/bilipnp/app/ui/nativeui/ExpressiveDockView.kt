package com.bilipnp.app.ui.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Expressive 悬浮底栏（原生自绘，2026-12-24）。
 *
 * 为什么不用 Compose：模块作为 Xposed 模块运行在宿主进程，LSPosed 模式下模块资源没有并进宿主的
 * Resources —— 官方 `HorizontalFloatingToolbar` 会读 Material3 字符串资源，在宿主里直接抛
 * `NotFoundException`（实测崩在 `Strings_androidKt.getString`）。自绘没有资源依赖。
 *
 * 视觉（对齐官方 FloatingToolbar token）：
 * - 容器：`secondaryContainer` 底 + 1px 描边，圆角 = 高/2，高 64dp，左右内距 8dp
 * - 药丸：`primary` 色，宽度 = 选中格（图标 + 展开的文字）
 * - 图标 24dp、标签 18sp，**图标与文字都在容器竖直中线上居中**
 *
 * 动效：切换时 progress 0→1（420ms，`UiTokens.SPRING`），药丸矩形从旧格位置**线性插值滑到**
 * 新格位置，同时旧格文字收回、新格文字展开。
 */
internal class ExpressiveDockView(
    ctx: Context,
    private val tabs: List<Tabs.Tab>,
    private val selectedProvider: () -> Tabs.Tab,
    private val onPick: (Tabs.Tab) -> Unit,
) : View(ctx) {

    private val capsulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = UiTheme.dp(ctx, 1f).coerceAtLeast(1f)
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textAlign = Paint.Align.LEFT
        typeface = UiTheme.bodyTypeface()
    }
    private val glyph = DockSymbol()
    private val capsuleRect = RectF()

    private val padH = UiTheme.dp(ctx, 14f)
    private val iconSize = UiTheme.dp(ctx, 24f)
    private val gap = UiTheme.dp(ctx, 4f)
    private val capsulePad = UiTheme.dp(ctx, 8f)
    private val labelGap = UiTheme.dp(ctx, 8f)
    private val barHeight = UiTheme.dp(ctx, 48f)
    private val baseWidth = padH * 2 + iconSize

    private var index = tabs.indexOf(selectedProvider()).coerceAtLeast(0)
    private var from = index
    private var progress = 1f
    private var anim: ValueAnimator? = null
    /** 动画中途改道时的当前药丸矩形（从当前帧位置继续滑，而不是跳回某个格子）。 */
    private var morphFrom: RectF? = null
    private var startPending = false
    private val startRunnable = Runnable { startAnim() }

    private val labels = Array(tabs.size) { label(tabs[it]) }
    private val labelWidth = IntArray(tabs.size)

    private var containerColor = 0
    private var pillColor = 0
    private var onPillColor = 0
    private var idleColor = 0
    private var edgeColor = 0

    init {
        setWillNotDraw(false)
        refresh()
    }

    private fun label(tab: Tabs.Tab) = if (tab == Tabs.Tab.HOME) "首页" else tab.label

    /** 主题色 / 字号 / 深浅色变化后调一次。 */
    fun refresh() {
        containerColor = UiTheme.secondaryContainer(context)
        pillColor = UiTheme.primary(context)
        onPillColor = UiTheme.onPrimary(context)
        idleColor = UiTheme.withAlpha(UiTheme.textDim(context), if (UiTheme.isDark(context)) 0xB4 else 0xA8)
        edgeColor = UiTheme.withAlpha(UiTheme.textDim(context), 0x26)
        textPaint.textSize = UiTheme.sp(context, 18f) * UiTheme.fontScale()
        for (i in tabs.indices) labelWidth[i] = textPaint.measureText(labels[i]).roundToInt()
        requestLayout()
        invalidate()
    }

    fun setSelected(i: Int) {
        if (i < 0 || i == index) return
        transitionTo(i)
    }

    /**
     * 开始一次选中切换。动画不在触摸/回调栈里立刻 start：先记下状态并 post，
     * 等本次消息里的页面构建（设置页 AppearanceScreen 最重）跑完再真正启动 ValueAnimator。
     * 否则主线程被页面构建占住，420ms 的动画等不到第一帧就被时间追到终点 —— 看起来就是「没滑动」。
     */
    private fun transitionTo(i: Int) {
        val h = barHeight + capsulePad * 2
        val inFlight = anim != null || startPending
        val snapshot = if (inFlight) RectF(currentPillRect(h)) else null
        // 先摘引用再 cancel：onAnimationEnd 的归属校验会忽略这次取消，不会把 from/progress 写成终点。
        val old = anim
        anim = null
        old?.cancel()
        removeCallbacks(startRunnable)
        startPending = false
        morphFrom = snapshot
        from = index
        index = i
        progress = 0f
        if (!UiPrefs.motionOn()) {
            morphFrom = null
            progress = 1f
            from = index
            requestLayout()
            invalidate()
            return
        }
        startPending = true
        requestLayout()
        invalidate()
        post(startRunnable)
    }

    private fun startAnim() {
        startPending = false
        if (progress >= 1f) return
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = UiTokens.SPRING
            addUpdateListener { va ->
                if (anim === va) {
                    progress = va.animatedValue as Float
                    requestLayout()
                    invalidate()
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (anim !== animation) return
                    anim = null
                    progress = 1f
                    from = index
                    morphFrom = null
                    requestLayout()
                    invalidate()
                }
            })
        }
        anim = a
        a.start()
    }

    private fun labelFactor(i: Int): Float = when (i) {
        index -> progress
        from -> 1f - progress
        else -> 0f
    }

    /** 某一格当前宽度（图标 + 图标与文字间距 + 按进度展开的标签）。 */
    private fun cellWidth(i: Int): Float = baseWidth + (labelGap + labelWidth[i]) * labelFactor(i)

    /** 内容总宽（不含容器左右内距）。 */
    private fun contentWidth(): Float {
        var total = 0f
        for (i in tabs.indices) total += cellWidth(i)
        return total + gap * (tabs.size - 1)
    }

    /** 第 [sel] 格完全展开时，药丸相对容器左侧的矩形。 */
    private fun pillRectFor(sel: Int, h: Float): RectF {
        // 未选中的格子只显示图标（标签宽度为 0），只有目标格是展开的 —— 之前把前面各格的
        // 标签宽也算进去，药丸整体被推向右侧，导致与图标/文字对不上。
        // 药丸宽度 = 左内距 padH + 图标 + 图文间距 labelGap + 文字 + 右内距 padH：
        // 之前漏了 labelGap，右边只剩 padH - labelGap = 6dp，而左边是 14dp，两边不对称。
        var x = capsulePad
        for (i in 0 until sel) x += baseWidth + gap
        return RectF(x, capsulePad, x + baseWidth + labelGap + labelWidth[sel], h - capsulePad)
    }

    /** 当前帧药丸矩形：起点 → 终点线性插值，这才是「滑过去」。 */
    private fun currentPillRect(h: Float): RectF {
        val end = pillRectFor(index, h)
        if (progress >= 1f) return end
        val start = morphFrom ?: pillRectFor(from, h)
        if (progress <= 0f) return RectF(start)
        return RectF(
            start.left + (end.left - start.left) * progress,
            start.top + (end.top - start.top) * progress,
            start.right + (end.right - start.right) * progress,
            start.bottom + (end.bottom - start.bottom) * progress,
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = barHeight + capsulePad * 2
        val pill = currentPillRect(h)
        val contentW = contentWidth() + capsulePad * 2
        val desiredW = maxOf(contentW, pill.right + capsulePad).roundToInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(h.roundToInt(), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        // 胶囊容器
        capsuleRect.set(0f, 0f, w, h)
        capsulePaint.color = containerColor
        canvas.drawRoundRect(capsuleRect, r, r, capsulePaint)
        edgePaint.color = edgeColor
        canvas.drawRoundRect(capsuleRect, r, r, edgePaint)

        // 药丸
        val pill = currentPillRect(h)
        pillPaint.color = pillColor
        canvas.drawRoundRect(pill, pill.height() / 2f, pill.height() / 2f, pillPaint)

        // 图标 + 文字：两者都按容器中线竖直居中
        var cellX = capsulePad
        val cy = h / 2f
        for (i in tabs.indices) {
            val on = i == index
            val tint = if (on) onPillColor else idleColor
            val iconLeft = cellX + padH
            canvas.save()
            canvas.translate(iconLeft, cy - iconSize / 2f)
            glyph.paint(canvas, tabs[i], iconSize, iconSize, tint)
            canvas.restore()

            val textW = labelWidth[i] * labelFactor(i)
            if (textW > 1f) {
                val textLeft = iconLeft + iconSize + labelGap
                canvas.save()
                canvas.clipRect(textLeft, 0f, textLeft + textW, h)
                textPaint.color = onPillColor
                val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(labels[i], textLeft, baseline, textPaint)
                canvas.restore()
            }
            cellX += cellWidth(i) + gap
        }
    }

    private var downX = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; isPressed = true; return true }
            MotionEvent.ACTION_UP -> {
                isPressed = false
                if (abs(e.x - downX) <= UiTheme.dp(context, 12f)) {
                    val hit = indexAt(e.x)
                    if (hit != index) {
                        transitionTo(hit)
                        onPick(tabs[hit])
                    }
                }
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> { isPressed = false; return true }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun indexAt(x: Float): Int {
        var start = capsulePad
        var best = 0
        var bestDist = Float.MAX_VALUE
        for (i in tabs.indices) {
            val w = cellWidth(i)
            val center = start + w / 2f
            val d = abs(x - center)
            if (d < bestDist) { bestDist = d; best = i }
            start += w + gap
        }
        return best
    }

    fun close() {
        removeCallbacks(startRunnable)
        startPending = false
        val old = anim
        anim = null
        old?.cancel()
        morphFrom = null
    }
}
