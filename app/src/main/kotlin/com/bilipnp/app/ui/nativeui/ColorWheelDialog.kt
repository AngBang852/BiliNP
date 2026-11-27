package com.bilipnp.app.ui.nativeui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.bilipnp.app.feature.roam.SubtitleStylePolicy

/**
 * 色盘（2026-10-31 第二版）。
 *
 * 用户第一版反馈：「色盘选择器也不是真正的色盘呀」「色盘还是不标准吧，不行看看别人开源的项目参考下」。
 *
 * ## 标准形态
 *
 * 参考主流开源取色器（PixiEditor `SquarePicker`、`just_color_picker`、`CuoreUI` 的
 * `cuiColorPickerWheel`）：**外圈色相环 + 内嵌饱和度/明度方块**。
 *
 * - 外环（annulus）：角度 = 色相 H，360° 全彩（`SweepGradient` + 粗描边）
 * - 内方块：横轴 = 饱和度 S（左白 → 右本色），纵轴 = 明度 V（上亮 → 下黑）
 * - 拖动环 → 只改 H；拖动方块 → 只改 S/V
 *
 * 第一版做的是「色相 + 饱和度都压在圆盘半径上」（HSV 圆盘），那是另一种形态，
 * 但和绝大多数人认知里的色盘不一样 —— 所以改成环 + 方块。
 */
internal object ColorWheelDialog {

    fun show(
    ctx: Context,
    current: String?,
    title: String = "选择颜色",
    onReset: (() -> Unit)? = null,
    onPicked: (String) -> Unit,
) {
        val start = SubtitleStylePolicy.parseColor(current) ?: Color.WHITE
        val hsv = FloatArray(3)
        Color.colorToHSV(start, hsv)

        val wheel = WheelView(ctx).apply { setHsv(hsv[0], hsv[1], hsv[2]) }
        val preview = View(ctx).apply {
            background = GradientDrawable().apply {
                cornerRadius = NativeUi.px(ctx, 8).toFloat()
                setStroke(NativeUi.px(ctx, 1), ThemeTokens.hairline(ctx))
                setColor(start)
            }
            layoutParams = LinearLayout.LayoutParams(NativeUi.px(ctx, 40), NativeUi.px(ctx, 40))
        }
        val hexText = NativeUi.text(ctx, SubtitleStylePolicy.formatColor(start),
            ThemeTokens.FS_XS, NativeUi.Tone.MUTED)

        fun refresh() {
            val hex = SubtitleStylePolicy.hsvToHex(wheel.hue, wheel.sat, wheel.value)
            (preview.background as? GradientDrawable)?.setColor(
                SubtitleStylePolicy.parseColor(hex) ?: 0x00000000,
            )
            preview.tag = hex
            hexText.text = hex
        }
        wheel.onChanged = { refresh() }
        refresh()

        val bottom = NativeUi.row(ctx).apply {
            addView(preview, LinearLayout.LayoutParams(NativeUi.px(ctx, 40), NativeUi.px(ctx, 40)))
            addView(hexText, LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = NativeUi.px(ctx, 12) })
        }
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = NativeUi.px(ctx, 20)
            setPadding(pad, pad, pad, pad)
            addView(wheel, LinearLayout.LayoutParams(NativeUi.px(ctx, 220), NativeUi.px(ctx, 220)))
            addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = NativeUi.px(ctx, 14) })
        }

        runCatching {
            val builder = AlertDialog.Builder(ctx)
                .setTitle(title)
                .setView(column)
                .setPositiveButton("确定") { _, _ ->
                    val hex = preview.tag as? String
                        ?: SubtitleStylePolicy.hsvToHex(wheel.hue, wheel.sat, wheel.value)
                    onPicked(hex)
                }
                .setNegativeButton("取消", null)
            // 2026-11-10：可选「恢复默认」按钮（少女粉恢复原色用）
            if (onReset != null) {
                builder.setNeutralButton("恢复默认") { _, _ -> onReset.invoke() }
            }
            builder.show()
        }
    }

    /**
     * 色相环 + 饱和度/明度方块。
     *
     * 布局：控件是正方形，边长 `size`。
     * - 环外半径 `outer = size/2 - 2dp`，环宽 `ring = size * 0.13`
     * - 方块内切于环内圆，边长 `side = inner * 1.18`（略小于内切正方形的 1.414 倍半径，
     *   留出视觉留白），居中
     */
    private class WheelView(ctx: Context) : View(ctx) {

        var hue = 0f
            private set
        var sat = 1f
            private set
        var value = 1f
            private set

        var onChanged: (() -> Unit)? = null

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val squareBasePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val squareBlackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val squareRect = RectF()

        fun setHsv(h: Float, s: Float, v: Float) {
            hue = ((h % 360f) + 360f) % 360f
            sat = s.coerceIn(0f, 1f)
            value = v.coerceIn(0f, 1f)
            invalidate()
        }

        private val outer: Float get() = minOf(width, height) / 2f - UiTheme.dp(context, 2f)
        private val ring: Float get() = minOf(width, height) * 0.13f
        private val inner: Float get() = (outer - ring).coerceAtLeast(1f)

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val cx = w / 2f
            val cy = h / 2f
            ringPaint.strokeWidth = ring
            ringPaint.shader = SweepGradient(cx, cy, rainbow(), null)
            val side = inner * 1.18f
            squareRect.set(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            // 外圈色相环
            val r = outer - ring / 2f
            canvas.drawCircle(cx, cy, r, ringPaint)
            if (squareRect.width() <= 0f) return

            // 内方块：左白 → 右本色的横向渐变，再叠一层上透明 → 下黑的纵向渐变
            val pure = Color.HSVToColor(floatArrayOf(hue, 1f, 1f))
            squareBasePaint.shader = LinearGradient(
                squareRect.left, squareRect.top, squareRect.right, squareRect.top,
                Color.WHITE, pure, Shader.TileMode.CLAMP,
            )
            canvas.drawRect(squareRect, squareBasePaint)
            squareBlackPaint.shader = LinearGradient(
                squareRect.left, squareRect.top, squareRect.left, squareRect.bottom,
                0x00000000, 0xFF000000.toInt(), Shader.TileMode.CLAMP,
            )
            canvas.drawRect(squareRect, squareBlackPaint)

            // 方块里的当前点
            val px = squareRect.left + squareRect.width() * sat
            val py = squareRect.top + squareRect.height() * (1f - value)
            drawCursor(canvas, px, py)

            // 环上的当前点
            val ang = Math.toRadians(hue.toDouble())
            val hx = cx + (r * Math.cos(ang)).toFloat()
            val hy = cy + (r * Math.sin(ang)).toFloat()
            drawCursor(canvas, hx, hy)
        }

        private fun drawCursor(canvas: Canvas, x: Float, y: Float) {
            cursorPaint.strokeWidth = UiTheme.dp(context, 2.4f)
            cursorPaint.color = 0xFFFFFFFF.toInt()
            canvas.drawCircle(x, y, UiTheme.dp(context, 7f), cursorPaint)
            cursorPaint.strokeWidth = UiTheme.dp(context, 1f)
            cursorPaint.color = 0x66000000
            canvas.drawCircle(x, y, UiTheme.dp(context, 8.4f), cursorPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val cx = width / 2f
                    val cy = height / 2f
                    if (squareRect.contains(event.x, event.y)) {
                        sat = ((event.x - squareRect.left) / squareRect.width()).coerceIn(0f, 1f)
                        value = (1f - (event.y - squareRect.top) / squareRect.height()).coerceIn(0f, 1f)
                    } else {
                        val dx = event.x - cx
                        val dy = event.y - cy
                        val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        // 环上/环外都按角度改色相（环外拖动更跟手）
                        if (dist >= inner) {
                            hue = ((Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble()))
                                .toFloat()) + 360f) % 360f
                        }
                    }
                    invalidate()
                    onChanged?.invoke()
                    return true
                }
            }
            return true
        }

        private fun rainbow(): IntArray {
            val n = 13
            return IntArray(n) { i -> Color.HSVToColor(floatArrayOf(i * 360f / (n - 1), 1f, 1f)) }
        }
    }
}
