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
 * Expressive 悬浮底栏（原生自绘，2026-12-24 重做）。
 *
 * 为什么不用 Compose：模块作为 Xposed 模块运行在**宿主进程**里，LSPosed 模式下模块资源没有并进
 * 宿主的 Resources —— 官方 `HorizontalFloatingToolbar` 会去读 Material3 的字符串资源，
 * 在宿主里直接抛 `NotFoundException`（实测崩在 `Strings_androidKt.getString`）。
 *
 * 所以这里用单个自绘 View 复刻同一套视觉与动效，不存在资源依赖，也不会有子 View 被
 * FrameLayout 重新测量导致的裁切/跳位：
 *
 * - 胶囊容器：`secondaryContainer` 底色 + 1px 描边，圆角=高/2，高度 64dp（官方 token）
 * - 药丸：`primary` 色，选中项整格宽度（图标 + 展开的文字），位置与宽度都按下标插值
 * - 切换：`progress` 0→1 用弹性插值跑 420ms，旧格文字收、新格文字展、药丸滑过去
 * - 触控：点按命中最近格；拖动时不跟手（官方 FloatingToolbar 无此行为）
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
    private val rect = RectF()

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
        from = index
        index = i
        animateTo()
    }

    private fun animateTo() {
        anim?.cancel()
        if (!UiPrefs.motionOn()) {
            from = index
            progress = 1f
            requestLayout(); invalidate(); return
        }
        progress = 0f
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 420L
            interpolator = UiTokens.SPRING
            addUpdateListener { a ->
                progress = a.animatedValue as Float
                requestLayout()
                invalidate()
            }
            start()
        }
    }

    /** 各项当前宽度：选中项按 progress 展开文字，上一项同步收回。 */
    private fun widths(): IntArray {
        val w = IntArray(tabs.size)
        for (i in w.indices) {
            val factor = when (i) {
                index -> progress
                from -> 1f - progress
                else -> 0f
            }
            w[i] = baseWidth.roundToInt() + (labelWidth[i] * factor).roundToInt()
        }
        return w
    }

    private fun contentWidth(): Int {
        val w = widths()
        var total = 0
        for (v in w) total += v
        return total + gap.roundToInt() * (tabs.size - 1)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = contentWidth() + capsulePad.roundToInt() * 2
        val desiredH = barHeight.roundToInt() + capsulePad.roundToInt() * 2
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        // 胶囊容器
        rect.set(0f, 0f, w, h)
        capsulePaint.color = containerColor
        canvas.drawRoundRect(rect, r, r, capsulePaint)
        edgePaint.color = edgeColor
        canvas.drawRoundRect(rect, r, r, edgePaint)

        val ws = widths()
        // 药丸
        var x = capsulePad
        for (i in 0 until index) x += ws[i] + gap
        val pillRect = RectF(
            x.toFloat(), capsulePad.toFloat(),
            (x + ws[index]).toFloat(), (h - capsulePad),
        )
        pillPaint.color = pillColor
        canvas.drawRoundRect(pillRect, pillRect.height() / 2f, pillRect.height() / 2f, pillPaint)

        // 图标 + 文字
        var cellX = capsulePad
        val cy = h / 2f
        for (i in tabs.indices) {
            val on = i == index
            val tint = if (on) onPillColor else idleColor
            val iconLeft = (cellX + padH).toFloat()
            canvas.save()
            canvas.translate(iconLeft, cy - iconSize / 2f)
            glyph.paint(canvas, tabs[i], iconSize.toFloat(), iconSize.toFloat(), tint)
            canvas.restore()

            val textW = ws[i] - baseWidth
            if (textW > 0) {
                canvas.save()
                canvas.clipRect(
                    iconLeft + iconSize + labelGap, 0f,
                    iconLeft + iconSize + labelGap + textW, h,
                )
                textPaint.color = onPillColor
                val baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText(labels[i], iconLeft + iconSize + labelGap, baseline, textPaint)
                canvas.restore()
            }
            cellX += ws[i] + gap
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
                        from = index
                        index = hit
                        animateTo()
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
        val ws = widths()
        var start = capsulePad.toFloat()
        var best = 0
        var bestDist = Float.MAX_VALUE
        for (i in tabs.indices) {
            val center = start + ws[i] / 2f
            val d = abs(x - center)
            if (d < bestDist) { bestDist = d; best = i }
            start += ws[i] + gap
        }
        return best
    }

    fun close() {
        anim?.cancel(); anim = null
    }
}
