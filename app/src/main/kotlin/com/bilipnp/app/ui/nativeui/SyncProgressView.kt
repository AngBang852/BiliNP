package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.abs

/**
 * 自绘进度条（2026-12-05）。
 *
 * 三种状态：
 * - **确定进度**：圆角轨道 + 圆角进度 + 平滑追赶 + 柔光扫过；
 * - **不确定进度**（扫描/合并阶段）：一块圆角光条在轨道里来回扫；
 * - **暂停/完成**：琥珀色 / 成功色，动画停下。
 *
 * 颜色每次 [setProgress] 重新读 `UiTheme`，所以切换界面风格 / 深色 / 主题色会跟着变。
 */
internal class SyncProgressView(ctx: Context) : View(ctx) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private var target = 0f
    private var shown = 0f
    private var active = false
    private var paused = false
    private var done = false
    private var indeterminate = false
    private var phase = 0f
    private var lastFrameAt = 0L

    private var barColor = 0
    private var trackColor = 0

    /** 覆盖色（0 = 用主题色）；状态条用它标暂停/失败。 */
    var progressTint: Int = 0
        set(value) {
            field = value
            refreshColors()
            invalidate()
        }

    /** 条高（dp）：状态条里用 3，详细面板里用 8~10。 */
    var barHeightDp: Int = 10

    init {
        trackPaint.style = Paint.Style.FILL
        barPaint.style = Paint.Style.FILL
        shinePaint.style = Paint.Style.FILL
        refreshColors()
    }

    /** 由面板每 800ms 调一次；[progress] 0..100。 */
    fun setProgress(
        progress: Int,
        active: Boolean,
        paused: Boolean,
        done: Boolean = false,
        indeterminate: Boolean = false,
    ) {
        target = progress.coerceIn(0, 100).toFloat()
        this.active = active
        this.paused = paused
        this.done = done
        this.indeterminate = indeterminate
        refreshColors()
        invalidate()
    }

    private fun refreshColors() {
        val c = context
        barColor = when {
            progressTint != 0 -> progressTint
            done -> XmarkTheme.ok(c)
            paused -> AMBER
            else -> UiTheme.primary(c)
        }
        trackColor = withAlpha(UiTheme.textDim(c), 0x26)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, dp(barHeightDp.coerceAtLeast(2)))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = h / 2f

        rect.set(0f, 0f, w, h)
        trackPaint.color = trackColor
        canvas.drawRoundRect(rect, r, r, trackPaint)

        if (indeterminate) {
            drawIndeterminate(canvas, w, h, r)
            return
        }

        val delta = target - shown
        if (abs(delta) < 0.05f) {
            shown = target
        } else {
            shown += delta * 0.18f
        }
        val pw = (w * shown / 100f).coerceIn(0f, w)
        if (pw > 0.5f) {
            rect.set(0f, 0f, pw, h)
            barPaint.color = barColor
            canvas.drawRoundRect(rect, r, r, barPaint)
            if (active && !paused && !done && pw > h * 2f) {
                drawShine(canvas, w, h, pw)
                postInvalidateOnAnimation()
            } else {
                lastFrameAt = 0L
            }
        } else {
            lastFrameAt = 0L
        }
        if (abs(target - shown) > 0.05f) postInvalidateOnAnimation()
    }

    /** 扫描阶段：一块 28% 宽的光条在轨道里来回扫。 */
    private fun drawIndeterminate(canvas: Canvas, w: Float, h: Float, r: Float) {
        val now = System.nanoTime() / 1_000_000L
        if (lastFrameAt != 0L) {
            val dt = (now - lastFrameAt).coerceIn(0L, 40L)
            phase += dt / 1_600f
            if (phase > 2f) phase -= 2f
        }
        lastFrameAt = now
        val t = if (phase <= 1f) phase else 2f - phase
        val bw = (w * 0.28f).coerceAtLeast(h * 2f)
        val x = (w - bw) * t.coerceIn(0f, 1f)
        rect.set(x, 0f, x + bw, h)
        barPaint.color = if (paused) AMBER else barColor
        canvas.drawRoundRect(rect, r, r, barPaint)
        postInvalidateOnAnimation()
    }

    /** 柔光扫过（只在确定进度、运行中）。 */
    private fun drawShine(canvas: Canvas, w: Float, h: Float, pw: Float) {
        val now = System.nanoTime() / 1_000_000L
        if (lastFrameAt != 0L) {
            val dt = (now - lastFrameAt).coerceIn(0L, 40L)
            phase += dt / 1_800f
            if (phase > 1.6f) phase = -0.4f
        }
        lastFrameAt = now
        val band = w * 0.35f
        val cx = phase * w
        shinePaint.shader = LinearGradient(
            cx - band, 0f, cx + band, 0f,
            intArrayOf(0x00FFFFFF, 0x3DFFFFFF, 0x00FFFFFF),
            null, Shader.TileMode.CLAMP,
        )
        canvas.save()
        canvas.clipRect(0f, 0f, pw, h)
        canvas.drawRect(0f, 0f, pw, h, shinePaint)
        canvas.restore()
    }

    private fun dp(v: Int): Int = NativeUi.px(context, v)

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private companion object {
        const val AMBER = 0xFFFFB300.toInt()
    }
}
