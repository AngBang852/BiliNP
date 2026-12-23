package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.view.View
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 打包过程的 Material 3 Expressive 线性波浪进度条（Android 16 `LinearWavyProgressIndicator`
 * 的确定进度形态，AndroidX material3 1.5.0 起稳定）。
 *
 * 不引 Compose：按 AOSP `LinearWavyProgressModifiers.kt` 的绘制算法在原生 View 上复刻：
 *  - 形状：宽度方向按半波长步进的二次贝塞尔波（锚点在中心线，控制点 ±(高度-线宽)）；
 *  - 进度：用 PathMeasure 从整条波上截取 [tail, head] 段，再按 waveOffset 平移模拟流动；
 *  - 设计 token（与官方默认一致）：容器高 10dp、线宽 4dp 圆头、波长 40dp、波速 40dp/s
 *    （每秒移动一个波长，向左流动）、进度/轨道间距 4dp、末端停止圆点 4dp；
 *  - 振幅：官方 indicatorAmplitude —— 进度 ≤10% 或 ≥95% 时收平为直线，其余为满振幅，
 *    变化过程平滑过渡；
 *  - 进度：官方 ProgressAnimationSpec（500ms 线性补间）平滑追赶目标值；
 *  - 颜色：进度/停止点用 UiTheme.primary，轨道用 UiTheme.secondaryContainer。
 *
 * 只有 [setRunning] 为 true 且 [UiPrefs.motionOn] 时逐帧重绘；关闭动效时退化为静态波浪，
 * 进度更新仍会重绘。视图 detach 后不再有帧回调，无动画泄漏。
 */
internal class PatchWavyLineView(ctx: Context) : View(ctx) {

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val stopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val fullPath = Path()
    private val segmentPath = Path()
    private val measure = PathMeasure()
    private val matrix = Matrix()
    private val bounds = RectF()

    // dp → px（构造时算一次，绘制热路径不再做 TypedValue 转换）
    private val containerHeight = UiTheme.dp(ctx, 10f)
    private val strokeWidth = UiTheme.dp(ctx, 4f)
    private val trackStrokeWidth = UiTheme.dp(ctx, 4f)
    private val wavelength = UiTheme.dp(ctx, 40f)
    private val gapSize = UiTheme.dp(ctx, 4f)
    private val stopSize = UiTheme.dp(ctx, 4f)

    private var pathBuiltWidth = -1f
    private var pathScale = 1f

    private var running = false
    private var animate = false

    private var targetProgress = 0f
    private var shownProgress = 0f
    private var animFrom = 0f
    private var animTo = 0f
    private var animStartNs = 0L

    private var amplitude = 0f
    private var waveOffset = 0f
    private var lastFrameNs = 0L

    init {
        setWillNotDraw(false)
        refreshTheme()
    }

    /** 打包进行中传 true 启动/继续动画；结束后传 false 停帧。重复调用幂等。 */
    fun setRunning(running: Boolean) {
        if (running == this.running) return
        this.running = running
        animate = running && UiPrefs.motionOn()
        refreshTheme()
        if (running) {
            // 新一轮打包：从 0% 平线起步
            targetProgress = 0f
            shownProgress = 0f
            animFrom = 0f
            animTo = 0f
            animStartNs = 0L
            amplitude = 0f
            waveOffset = 0f
            lastFrameNs = 0L
        } else {
            lastFrameNs = 0L
        }
        invalidate()
    }

    /** 更新目标进度（0..100）；实际进度以 500ms 线性补间追赶，与官方 ProgressAnimationSpec 一致。 */
    fun setProgress(progress: Int) {
        val p = progress.coerceIn(0, 100) / 100f
        if (p == targetProgress && p == animTo) return
        targetProgress = p
        if (!running || !animate) {
            // 动效关闭 / 未运行：直接吸附到目标，保证静态画面也正确
            animFrom = p
            animTo = p
            animStartNs = 0L
            shownProgress = p
            // 运行中（仅关闭动效）保持波浪形态，停帧即可；未运行则收平
            amplitude = if (running) 1f else 0f
        } else {
            val now = System.nanoTime()
            advanceProgress(now)
            animFrom = shownProgress
            animTo = p
            animStartNs = now
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameNs = 0L
        animate = running && UiPrefs.motionOn()
        if (!animate) {
            shownProgress = animTo
            amplitude = if (running) 1f else 0f
        }
        refreshTheme()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        lastFrameNs = 0L
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val desired = NativeUi.px(context, HEIGHT_DP)
        setMeasuredDimension(w, resolveSize(desired, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = System.nanoTime()
        if (running && animate) {
            val dtMs = if (lastFrameNs == 0L) 0f
            else ((now - lastFrameNs) / 1_000_000L).coerceIn(0L, 48L).toFloat()
            lastFrameNs = now

            advanceProgress(now)

            // 波速 = 波长/秒（官方 waveSpeed 默认等于 wavelength）：每秒前进一个波长
            waveOffset += dtMs / 1000f
            if (waveOffset >= 1f) waveOffset -= floor(waveOffset)

            // 打包期间始终保持满振幅波浪（不在低/高进度收平），避免看起来像直线进度条
            if (amplitude != 1f) {
                amplitude += (1f - amplitude) * min(1f, dtMs / 180f)
            }
        }

        ensureWavePath(w)
        val stripTop = (h - containerHeight) / 2f
        canvas.save()
        canvas.translate(0f, stripTop)
        drawIndicator(canvas, w)
        canvas.restore()

        if (running && animate) postInvalidateOnAnimation()
    }

    /** 官方 ProgressAnimationSpec：500ms 线性补间（EasingLinearCubicBezier 即线性）。 */
    private fun advanceProgress(now: Long) {
        if (animStartNs == 0L) {
            shownProgress = animTo
            return
        }
        val t = ((now - animStartNs) / 1_000_000f / PROGRESS_ANIM_MS).coerceIn(0f, 1f)
        shownProgress = animFrom + (animTo - animFrom) * t
        if (t >= 1f) {
            shownProgress = animTo
            animFrom = animTo
            animStartNs = 0L
        }
    }

    /**
     * 构建整条最大振幅波形：从 (0,0) 起每半个波长一个二次贝塞尔拱，
     * 控制点 Y 交替 ±(容器高-线宽)，再整体下移到容器中心。
     * 额外多画两个波长供 waveOffset 平移取段。
     */
    private fun ensureWavePath(w: Float) {
        if (w == pathBuiltWidth) return
        pathBuiltWidth = w
        fullPath.rewind()
        fullPath.moveTo(0f, 0f)
        val halfWavelength = wavelength / 2f
        if (halfWavelength <= 0f) {
            fullPath.lineTo(w, 0f)
        } else {
            var anchorX = halfWavelength
            var controlX = halfWavelength / 2f
            var controlY = containerHeight - strokeWidth
            val widthWithExtraPhase = w + wavelength * 2f
            while (anchorX <= widthWithExtraPhase) {
                fullPath.quadTo(controlX, controlY, anchorX, 0f)
                anchorX += halfWavelength
                controlX += halfWavelength
                controlY = -controlY
            }
        }
        fullPath.offset(0f, containerHeight / 2f)
        measure.setPath(fullPath, false)
        fullPath.computeBounds(bounds, true)
        // 波形路径实际长度比屏幕横向宽度长（斜着走），取段时要按长度比例放大
        pathScale = measure.length / (bounds.width() + 0.00000001f)
    }

    /** 官方 LinearProgressDrawingCache.updateDrawPaths 的绘制部分移植（单个进度段）。 */
    private fun drawIndicator(canvas: Canvas, w: Float) {
        val halfHeight = containerHeight / 2f
        val capWidth = max(strokeWidth, trackStrokeWidth) / 2f

        val barTail = 0f
        val barHead = shownProgress * w

        // 进度头部离起点太近时先不留 gap，出现后再按官方规则留出 cap + gap
        val adjustedGap =
            if (barHead < capWidth) 0f
            else min(barHead - capWidth, gapSize)
        val activeIndicatorVisible = barHead >= capWidth

        val adjustedBarHead = barHead.coerceIn(capWidth, w - capWidth)
        val adjustedBarTail = barTail.coerceIn(capWidth, w - capWidth)

        val waveShift = if (amplitude != 0f) waveOffset * wavelength else 0f

        // ── 进度波浪段 ──
        if (adjustedBarHead > adjustedBarTail) {
            drawWavySegment(canvas, adjustedBarTail, adjustedBarHead, waveShift, progressPaint)
        }

        // ── 轨道：进度未覆盖的右侧部分也画成同相位波浪，与进度段衔接协调；中间留 gap ──
        val trackStartX = w - capWidth
        val adaptiveTrackSpacing =
            if (activeIndicatorVisible) adjustedGap + capWidth * 2f else adjustedGap
        if (trackStartX > adjustedBarHead + adaptiveTrackSpacing) {
            val trackLeft = max(capWidth, adjustedBarHead + adaptiveTrackSpacing)
            if (trackStartX > trackLeft) {
                drawWavySegment(canvas, trackLeft, trackStartX, waveShift, trackPaint)
            }
        }

        // ── 末端停止圆点（贴在波浪轨道末端，随波形起伏；接近终点时逐渐缩小消失） ──
        var stop = min(trackStrokeWidth, stopSize)
        val indicatorXOffset = if (stop == trackStrokeWidth) 0f else trackStrokeWidth / 4f
        var indicatorX = w - stop - indicatorXOffset
        val progressX = w * shownProgress + capWidth
        if (indicatorX <= progressX) {
            stop = max(0f, stop - (progressX - indicatorX))
            indicatorX = progressX
        }
        if (stop > 0f) {
            val dotX = indicatorX + stop / 2f
            canvas.drawCircle(dotX, waveYAt(dotX, waveShift, halfHeight), stop / 2f, stopPaint)
        }
    }

    /** 从最大振幅波形上截取 [x0, x1] 段，按 waveShift 平移并按 amplitude 压扁。 */
    private fun drawWavySegment(canvas: Canvas, x0: Float, x1: Float, waveShift: Float, paint: Paint) {
        val halfHeight = containerHeight / 2f
        segmentPath.rewind()
        measure.getSegment(
            (x0 + waveShift) * pathScale,
            (x1 + waveShift) * pathScale,
            segmentPath,
            true,
        )
        matrix.reset()
        matrix.setScale(1f, amplitude)
        matrix.postTranslate(-waveShift, (1f - amplitude) * halfHeight)
        segmentPath.transform(matrix)
        canvas.drawPath(segmentPath, paint)
    }

    /**
     * 求波浪在屏幕横坐标 [screenX] 处的 Y（与 fullPath 的二次贝塞尔拱一致）：
     * 每个半波长为一拱，y(t) = 2(1-t)t·±(容器高-线宽)，再按 amplitude 绕中心线缩放。
     */
    private fun waveYAt(screenX: Float, waveShift: Float, halfHeight: Float): Float {
        if (amplitude <= 0f) return halfHeight
        val halfWavelength = wavelength / 2f
        if (halfWavelength <= 0f) return halfHeight
        val fullX = (screenX + waveShift).coerceAtLeast(0f)
        val k = floor(fullX / halfWavelength).toInt()
        val t = ((fullX - k * halfWavelength) / halfWavelength).coerceIn(0f, 1f)
        val controlY = containerHeight - strokeWidth
        val sign = if (k % 2 == 0) 1f else -1f
        val yLocal = 2f * (1f - t) * t * sign * controlY
        return halfHeight + amplitude * yLocal
    }

    private fun refreshTheme() {
        val c = context
        val primary = UiTheme.primary(c)
        progressPaint.color = primary
        progressPaint.strokeWidth = strokeWidth
        trackPaint.color = UiTheme.secondaryContainer(c)
        trackPaint.strokeWidth = trackStrokeWidth
        stopPaint.color = primary
    }

    private companion object {
        const val HEIGHT_DP = 24
        const val PROGRESS_ANIM_MS = 500f
    }
}
