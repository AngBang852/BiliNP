package com.bilipnp.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * 播放器内联提示（亮度 / 音量）。取代系统 Toast：常驻在画面里、不闪、不打断播放。
 *
 * 视觉：圆角深底 + 一行「亮度 45%」+ 一条细进度线。
 */
class NpHudView(ctx: Context) : View(ctx) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9000000.toInt() }
    private val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = dp(13f)
    }
    private val rect = RectF()

    private var label = ""
    private var fraction = 0f

    init {
        isClickable = false
        visibility = View.GONE
    }

    fun show(text: String, value: Float) {
        label = text
        fraction = value.coerceIn(0f, 1f)
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        invalidate()
    }

    fun hide() {
        visibility = View.GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(168f).toInt(), dp(52f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, dp(12f), dp(12f), bgPaint)

        val baseline = h * 0.42f
        canvas.drawText(label, w / 2f, baseline, textPaint)

        val barLeft = dp(16f)
        val barRight = w - dp(16f)
        val barY = h - dp(14f)
        rect.set(barLeft, barY - dp(1.5f), barRight, barY + dp(1.5f))
        canvas.drawRoundRect(rect, dp(1.5f), dp(1.5f), barBgPaint)
        if (fraction > 0f) {
            rect.set(barLeft, barY - dp(1.5f), barLeft + (barRight - barLeft) * fraction, barY + dp(1.5f))
            canvas.drawRoundRect(rect, dp(1.5f), dp(1.5f), barPaint)
        }
    }
}

/**
 * 双击快退/快进的画面提示：左右箭头 + 秒数。
 */
class NpSeekHint(ctx: Context) : View(ctx) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC000000.toInt() }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = dp(12f)
    }
    private val rect = RectF()

    private var forward = true
    private var seconds = 10

    init {
        isClickable = false
        visibility = View.GONE
    }

    fun show(isForward: Boolean, sec: Int) {
        forward = isForward
        seconds = sec
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        invalidate()
    }

    fun hide() {
        visibility = View.GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(150f).toInt(), dp(64f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, dp(14f), dp(14f), bgPaint)

        val cy = h * 0.38f
        val cx = w / 2f
        val arm = dp(6f)
        // 三个 V 形箭头：前进 >, 后退 <
        for (i in 0..2) {
            val baseX = cx + (i - 1) * dp(13f)
            val x0 = baseX - arm
            val x1 = baseX + arm
            if (forward) {
                canvas.drawLine(x0, cy - arm, x1, cy, iconPaint)
                canvas.drawLine(x1, cy, x0, cy + arm, iconPaint)
            } else {
                canvas.drawLine(x1, cy - arm, x0, cy, iconPaint)
                canvas.drawLine(x0, cy, x1, cy + arm, iconPaint)
            }
        }
        canvas.drawText(seconds.toString() + " 秒", w / 2f, h - dp(14f), textPaint)
    }
}

/**
 * 长按倍速时顶部常驻横幅：「倍数播放中 2x」。
 */
class NpBoostBanner(ctx: Context) : View(ctx) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC1E1E1E.toInt() }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF6699.toInt()
        textAlign = Paint.Align.CENTER
        textSize = dp(13f)
    }
    private val rect = RectF()
    private var label = "倍数播放中 2x"

    init {
        isClickable = false
        visibility = View.GONE
    }

    fun show(text: String) {
        label = text
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        invalidate()
    }

    fun hide() {
        visibility = View.GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dp(150f).toInt(), dp(34f).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, dp(17f), dp(17f), bgPaint)
        canvas.drawText(label, width / 2f, height / 2f - textPaint.ascent() / 2f - textPaint.descent() / 2f, textPaint)
    }
}

class NpPauseIndicator(ctx: Context) : View(ctx) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x73000000 }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2FFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private val tri = Path()
    private var paused = true

    init {
        isClickable = false
        visibility = View.GONE
    }

    fun setPaused(value: Boolean) {
        paused = value
        visibility = if (paused) View.VISIBLE else View.GONE
        if (paused) invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = dp(64f).toInt()
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!paused) return
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawCircle(cx, cy, width / 2f, bgPaint)
        tri.reset()
        tri.moveTo(cx - dp(7f), cy - dp(11f))
        tri.lineTo(cx - dp(7f), cy + dp(11f))
        tri.lineTo(cx + dp(12f), cy)
        tri.close()
        canvas.drawPath(tri, iconPaint)
        rect.setEmpty()
    }
}
