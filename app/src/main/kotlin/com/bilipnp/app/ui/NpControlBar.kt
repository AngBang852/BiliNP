package com.bilipnp.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * 宿主内播放器底部控制栏（纯 Canvas 绘制，不读取宿主 R.layout）。
 *
 * 单行布局，从左到右：播放/暂停 → 时间 → 进度条 → 倍速 → 全屏。
 * 进度条只占暂停键与倍速键之间那一段，不再压在上方另起一行。
 * 半屏高 48dp，横屏全屏高 44dp。
 */
class NpControlBar @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
) : View(ctx, attrs) {

    var onPlayPause: (() -> Unit)? = null
    var onSeek: ((Float) -> Unit)? = null
    var onRate: (() -> Unit)? = null
    var onFullscreen: (() -> Unit)? = null

    private var progress = 0f
    private var playing = false
    private var positionText = "00:00"
    private var durationText = "--:--"
    private var rateText = "1x"
    private var fullscreen = false
    private var dragging = false
    private var dragProgress = 0f

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val gradPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x59FFFFFF }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        textAlign = Paint.Align.LEFT
    }
    private val ratePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2FFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val triPath = Path()
    private val rect = RectF()

    private var barTop = 0f
    private var centerY = 0f
    private var playCx = 0f
    private var timeX = 0f
    private var seekLeft = 0f
    private var seekRight = 0f
    private var rateCx = 0f
    private var fullCx = 0f
    private var downHit = HIT_NONE

    private companion object {
        const val HIT_NONE = 0
        const val HIT_PLAY = 1
        const val HIT_RATE = 2
        const val HIT_FULL = 3
        const val HIT_SEEK = 4
    }

    init {
        isClickable = true
    }

    fun setState(
        progress: Float,
        playing: Boolean,
        pos: String,
        dur: String,
        rate: String,
        full: Boolean,
    ) {
        val oldFull = fullscreen
        val oldLen = positionText.length + durationText.length
        this.progress = progress.coerceIn(0f, 1f)
        this.playing = playing
        this.positionText = pos
        this.durationText = dur
        this.rateText = rate
        this.fullscreen = full
        // 时间文本变长（比如进入小时级）要重排，否则会和进度条重叠。
        if (oldFull != full || oldLen != pos.length + dur.length) {
            recompute()
            requestLayout()
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wanted = dp(if (width > height) 44f else 48f).toInt()
        val h = resolveSize(wanted, heightMeasureSpec)
        setMeasuredDimension(getDefaultSize(suggestedMinimumWidth, widthMeasureSpec), h)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 渐变从控制栏上沿淡入，不额外占高度。
        barTop = 0f
        gradPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0x00000000, 0x8C000000.toInt(), 0xE6000000.toInt()),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
        recompute()
    }

    /**
     * 按当前时间文本宽度重排：进度条起点永远在时间文本之后，避免两者重叠。
     *
     * 2026-11-08 用户：「时间和进度条会有重叠」——之前进度条起点用的是固定样例宽度，
     * 时间变成 `1:02:03 / 10:20:30` 这种长文本就会压上去。
     */
    private fun recompute() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        centerY = h / 2f
        val side = dp(14f)
        val iconR = dp(13f)
        playCx = side + iconR
        fullCx = w - side - iconR
        rateCx = fullCx - iconR - dp(14f) - dp(12f)

        timePaint.textSize = dp(10.5f)
        ratePaint.textSize = dp(11f)
        timeX = playCx + iconR + dp(10f)

        // 用**实际**文本测宽，并留 8dp 间隔；进度条左端不早于这一处。
        val timeText = "$positionText / $durationText"
        val timeWidth = timePaint.measureText(timeText)
        seekLeft = timeX + timeWidth + dp(8f)
        seekRight = rateCx - dp(20f)
        // 极端窄屏兜底：至少留 60dp 给进度条，且不越过右侧按钮。
        if (seekRight - seekLeft < dp(60f)) {
            seekLeft = (rateCx - dp(20f) - dp(60f)).coerceAtLeast(timeX + dp(4f))
            seekRight = rateCx - dp(20f)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, barTop, width.toFloat(), height.toFloat(), gradPaint)

        // 进度条（单行居中）
        val p = if (dragging) dragProgress else progress
        val trackH = dp(if (dragging) 3f else 2f)
        rect.set(seekLeft, centerY - trackH / 2f, seekRight, centerY + trackH / 2f)
        canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, trackPaint)
        val progressRight = seekLeft + (seekRight - seekLeft) * p
        if (progressRight > seekLeft) {
            rect.set(seekLeft, centerY - trackH / 2f, progressRight, centerY + trackH / 2f)
            canvas.drawRoundRect(rect, trackH / 2f, trackH / 2f, progressPaint)
        }
        canvas.drawCircle(progressRight, centerY, dp(if (dragging) 4.5f else 3.5f), thumbPaint)

        // 暂停/播放：实心小图标，不带大白圆
        iconPaint.style = Paint.Style.FILL
        if (playing) {
            val bw = dp(2.6f)
            val bh = dp(12f)
            rect.set(playCx - dp(3.6f) - bw / 2f, centerY - bh / 2f, playCx - dp(3.6f) + bw / 2f, centerY + bh / 2f)
            canvas.drawRoundRect(rect, dp(1f), dp(1f), iconPaint)
            rect.set(playCx + dp(3.6f) - bw / 2f, centerY - bh / 2f, playCx + dp(3.6f) + bw / 2f, centerY + bh / 2f)
            canvas.drawRoundRect(rect, dp(1f), dp(1f), iconPaint)
        } else {
            triPath.reset()
            triPath.moveTo(playCx - dp(3.2f), centerY - dp(6f))
            triPath.lineTo(playCx - dp(3.2f), centerY + dp(6f))
            triPath.lineTo(playCx + dp(6.4f), centerY)
            triPath.close()
            canvas.drawPath(triPath, iconPaint)
        }

        // 时间：与播放键同一中线
        val baseline = centerY - timePaint.ascent() / 2f - timePaint.descent() / 2f
        canvas.drawText("$positionText / $durationText", timeX, baseline, timePaint)
        canvas.drawText(rateText, rateCx, baseline, ratePaint)

        // 全屏四角折线（视觉 16dp，热区 44dp）
        val s = dp(7f)
        val arm = dp(3.5f)
        val cx = fullCx
        val cy = centerY
        canvas.drawLine(cx - s, cy - s + arm, cx - s, cy - s, linePaint)
        canvas.drawLine(cx - s, cy - s, cx - s + arm, cy - s, linePaint)
        canvas.drawLine(cx + s - arm, cy - s, cx + s, cy - s, linePaint)
        canvas.drawLine(cx + s, cy - s, cx + s, cy - s + arm, linePaint)
        canvas.drawLine(cx - s, cy + s - arm, cx - s, cy + s, linePaint)
        canvas.drawLine(cx - s, cy + s, cx - s + arm, cy + s, linePaint)
        canvas.drawLine(cx + s - arm, cy + s, cx + s, cy + s, linePaint)
        canvas.drawLine(cx + s, cy + s, cx + s, cy + s - arm, linePaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downHit = hitOf(e.x, e.y)
                if (downHit == HIT_SEEK) {
                    dragging = true
                    updateDrag(e.x)
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) updateDrag(e.x)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val upHit = hitOf(e.x, e.y)
                if (dragging) {
                    updateDrag(e.x)
                    dragging = false
                    onSeek?.invoke(dragProgress)
                    invalidate()
                } else if (downHit != HIT_NONE && upHit == downHit) {
                    // 只在 UP 触发：旋转/重建期间重放的 DOWN 不会造成二次切换。
                    when (downHit) {
                        HIT_PLAY -> onPlayPause?.invoke()
                        HIT_RATE -> onRate?.invoke()
                        HIT_FULL -> onFullscreen?.invoke()
                    }
                }
                downHit = HIT_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                downHit = HIT_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    private fun hitOf(x: Float, y: Float): Int = when {
        inCircle(x, y, playCx, centerY, dp(20f)) -> HIT_PLAY
        inCircle(x, y, rateCx, centerY, dp(20f)) -> HIT_RATE
        inCircle(x, y, fullCx, centerY, dp(20f)) -> HIT_FULL
        abs(y - centerY) <= dp(16f) && x in seekLeft..seekRight -> HIT_SEEK
        else -> HIT_NONE
    }

    private fun inCircle(x: Float, y: Float, cx: Float, cy: Float, r: Float): Boolean =
        abs(x - cx) <= r && abs(y - cy) <= r && (x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r

    private fun updateDrag(x: Float) {
        dragProgress = ((x - seekLeft) / (seekRight - seekLeft)).coerceIn(0f, 1f)
        invalidate()
    }
}
