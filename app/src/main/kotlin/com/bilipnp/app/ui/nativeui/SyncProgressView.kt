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
 * 拉取装扮索引 / 收藏集索引时的进度条（2026-12-23 改为 Material 3 Expressive 线性波浪）。
 *
 * 原实现是圆角直条 + 扫光，现按 AOSP `LinearWavyProgressModifiers.kt` 的算法在原生 View 上复刻
 * Android 16 的 `LinearWavyProgressIndicator`：
 *  - 确定进度（VERIFY/COMMIT）：波浪随进度增长，官方默认 token：容器高 10dp、线宽 4dp 圆头、
 *    波长 40dp、波速 40dp/s、间距 4dp、末端停止圆点 4dp；进度 ≤10% 或 ≥95% 时波形收平；
 *  - 不确定进度（SCAN/DIFF 扫描阶段）：官方双波浪线扫过动画 —— 1750ms 一个周期，两条波浪段
 *    按 EmphasizedAccelerate 缓动依次从左侧滑到右侧，背后是静态轨道；
 *  - 暂停 / 完成 / 失败：停帧并收平为直线，颜色按 琥珀 / 成功绿 / 主题色 区分；
 *  - 颜色跟随 UiTheme（进度/圆点 = primary 或 progressTint，轨道 = secondaryContainer）。
 *
 * API 与旧版保持一致：`setProgress(progress, active, paused, done, indeterminate)`、`progressTint`、
 * `barHeightDp`（现在是整个 View 的高度，波浪条 10dp 居中绘制）。只有 active 且允许动效时才逐帧重绘。
 */
internal class SyncProgressView(ctx: Context) : View(ctx) {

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

    // 官方 LinearProgressIndicatorTokens 默认值（dp → px 构造时算一次）
    private val containerHeight = UiTheme.dp(ctx, 10f)
    private val strokeWidth = UiTheme.dp(ctx, 4f)
    private val trackStrokeWidth = UiTheme.dp(ctx, 4f)
    private val wavelength = UiTheme.dp(ctx, 40f)
    private val gapSize = UiTheme.dp(ctx, 4f)
    private val stopSize = UiTheme.dp(ctx, 4f)

    private var pathBuiltWidth = -1f
    private var pathScale = 1f

    // ---- 外部状态 ----
    private var targetInt = 0
    private var active = false
    private var paused = false
    private var done = false
    private var indeterminate = false
    private var animate = false

    /** 覆盖色（0 = 用主题色）；状态条用它标暂停/失败。 */
    var progressTint: Int = 0
        set(value) {
            field = value
            refreshTheme()
            invalidate()
        }

    /** 整个 View 的高度（dp）；波浪条 10dp 居中绘制，收起态 14、展开态 24。 */
    var barHeightDp: Int = 24

    // ---- 动画状态 ----
    private var targetProgress = 0f
    private var shownProgress = 0f
    private var animFrom = 0f
    private var animTo = 0f
    private var animStartNs = 0L
    private var amplitude = 0f
    private var waveOffset = 0f
    private var playTimeMs = 0f
    private var lastFrameNs = 0L

    init {
        setWillNotDraw(false)
        refreshTheme()
    }

    /**
     * 由状态条每 800ms（或状态变化时）调用；[progress] 0..100。
     * 确定进度用 500ms 线性补间追赶（官方 ProgressAnimationSpec）；不确定进度走官方双线扫描关键帧。
     */
    fun setProgress(
        progress: Int,
        active: Boolean,
        paused: Boolean,
        done: Boolean = false,
        indeterminate: Boolean = false,
    ) {
        val p = progress.coerceIn(0, 100)
        val pFraction = p / 100f
        this.active = active
        this.paused = paused
        this.done = done
        this.indeterminate = indeterminate
        animate = active && UiPrefs.motionOn()

        if (!active || !animate || indeterminate) {
            // 停帧 / 不确定进度：确定进度直接吸附，避免残留追赶动画
            targetInt = p
            targetProgress = pFraction
            shownProgress = pFraction
            animFrom = pFraction
            animTo = pFraction
            animStartNs = 0L
            if (!active || !animate) {
                // 动效关闭但仍在拉取：保留静态波浪（确定/不确定进度都是波浪形态）；停任务则收平
                amplitude = if (active) 1f else 0f
                lastFrameNs = 0L
            }
        } else if (p != targetInt) {
            targetInt = p
            targetProgress = pFraction
            val now = System.nanoTime()
            advanceProgress(now)
            animFrom = shownProgress
            animTo = pFraction
            animStartNs = now
        } else {
            targetInt = p
            targetProgress = pFraction
        }
        refreshTheme()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameNs = 0L
        animate = active && UiPrefs.motionOn()
        if (!animate) {
            shownProgress = animTo
            amplitude = if (active) 1f else 0f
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
        val desired = NativeUi.px(context, barHeightDp.coerceAtLeast(10))
        setMeasuredDimension(w, resolveSize(desired, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = System.nanoTime()
        if (active && animate) {
            val dtMs = if (lastFrameNs == 0L) 0f
            else ((now - lastFrameNs) / 1_000_000L).coerceIn(0L, 48L).toFloat()
            lastFrameNs = now

            advanceProgress(now)

            // 每秒前进一个波长（官方 waveSpeed 默认等于 wavelength）
            waveOffset += dtMs / 1000f
            if (waveOffset >= 1f) waveOffset -= floor(waveOffset)

            if (indeterminate) {
                playTimeMs += dtMs
                if (playTimeMs >= CYCLE_MS) playTimeMs -= CYCLE_MS * floor(playTimeMs / CYCLE_MS)
            }

            // 拉取期间始终保持满振幅波浪（不在低/高进度收平），避免进度在动时看起来是直线条
            if (amplitude != 1f) {
                amplitude += (1f - amplitude) * min(1f, dtMs / 180f)
            }
        }

        ensureWavePath(w)
        val stripTop = (h - containerHeight) / 2f
        canvas.save()
        canvas.translate(0f, stripTop)
        if (indeterminate) drawIndeterminate(canvas, w) else drawDeterminate(canvas, w)
        canvas.restore()

        if (active && animate) postInvalidateOnAnimation()
    }

    /** 官方 ProgressAnimationSpec：500ms 线性补间。 */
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

    /** 与 PatchWavyLineView 相同的最大振幅波形：每半波长一个二次贝塞尔拱，额外多画两个波长。 */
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
        pathScale = measure.length / (bounds.width() + 0.00000001f)
    }

    // ---- 确定进度（与 PatchWavyLineView 同一套官方 updateDrawPaths 绘制） ----

    private fun drawDeterminate(canvas: Canvas, w: Float) {
        val halfHeight = containerHeight / 2f
        val capWidth = max(strokeWidth, trackStrokeWidth) / 2f

        val barTail = 0f
        val barHead = shownProgress * w
        val adjustedGap = if (barHead < capWidth) 0f else min(barHead - capWidth, gapSize)
        val activeIndicatorVisible = barHead >= capWidth
        val adjustedBarHead = barHead.coerceIn(capWidth, w - capWidth)
        val adjustedBarTail = barTail.coerceIn(capWidth, w - capWidth)

        val waveShift = currentWaveShift()

        // 进度波浪段
        if (adjustedBarHead > adjustedBarTail) {
            drawWavySegment(canvas, adjustedBarTail, adjustedBarHead, waveShift, progressPaint)
        }

        // 轨道：进度右侧未覆盖部分也画成同相位波浪，和进度段衔接协调；与进度头之间留 gap
        val trackStartX = w - capWidth
        val adaptiveTrackSpacing =
            if (activeIndicatorVisible) adjustedGap + capWidth * 2f else adjustedGap
        if (trackStartX > adjustedBarHead + adaptiveTrackSpacing) {
            val trackLeft = max(capWidth, adjustedBarHead + adaptiveTrackSpacing)
            if (trackStartX > trackLeft) {
                drawWavySegment(canvas, trackLeft, trackStartX, waveShift, trackPaint)
            }
        }

        // 末端停止圆点：贴在波浪轨道末端随波形起伏，接近终点时缩小消失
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

    // ---- 不确定进度：官方双波浪线扫描（1750ms 周期） ----

    private fun drawIndeterminate(canvas: Canvas, w: Float) {
        val capWidth = max(strokeWidth, trackStrokeWidth) / 2f
        val waveShift = currentWaveShift()

        // 轨道也是同相位波浪（与动态进度段同形），不再用直线轨道叠在波浪下面
        if (w - capWidth > capWidth) {
            drawWavySegment(canvas, capWidth, w - capWidth, waveShift, trackPaint)
        }

        if (!animate) {
            // 关闭动效：静态满宽波浪，表示仍在拉取
            drawWavySegment(canvas, capWidth, w - capWidth, waveShift, progressPaint)
            return
        }

        // 官方关键帧：两条线依次从左侧滑入、右侧滑出，缓动为 EmphasizedAccelerate
        val head1 = keyframe(playTimeMs, FIRST_HEAD_DELAY, FIRST_HEAD_DURATION)
        val tail1 = keyframe(playTimeMs, FIRST_TAIL_DELAY, FIRST_TAIL_DURATION)
        val head2 = keyframe(playTimeMs, SECOND_HEAD_DELAY, SECOND_HEAD_DURATION)
        val tail2 = keyframe(playTimeMs, SECOND_TAIL_DELAY, SECOND_TAIL_DURATION)

        drawIndeterminateSegment(canvas, w, tail1, head1, waveShift)
        drawIndeterminateSegment(canvas, w, tail2, head2, waveShift)
    }

    private fun drawIndeterminateSegment(
        canvas: Canvas, w: Float, tailFraction: Float, headFraction: Float, waveShift: Float,
    ) {
        if (headFraction <= tailFraction) return
        val capWidth = max(strokeWidth, trackStrokeWidth) / 2f
        val barTail = tailFraction * w
        val barHead = headFraction * w
        val adjustedBarHead = barHead.coerceIn(capWidth, w - capWidth)
        val adjustedBarTail = barTail.coerceIn(capWidth, w - capWidth)
        if (adjustedBarHead <= adjustedBarTail) return
        drawWavySegment(canvas, adjustedBarTail, adjustedBarHead, waveShift, progressPaint)
    }

    private fun currentWaveShift(): Float = if (amplitude != 0f) waveOffset * wavelength else 0f

    /** 从最大振幅波形上截取 [x0, x1] 段，按 waveShift 平移并按 amplitude 压扁。 */
    private fun drawWavySegment(
        canvas: Canvas, x0: Float, x1: Float, waveShift: Float, paint: Paint,
    ) {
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

    /** 求波浪在屏幕横坐标 [screenX] 处的 Y（与 fullPath 的二次贝塞尔拱一致）。 */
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

    /** 官方 linearIndeterminate*AnimationSpec：startMs 前为 0，之后按缓动在 durationMs 内 0→1。 */
    private fun keyframe(valueMs: Float, startMs: Float, durationMs: Float): Float {
        if (valueMs <= startMs) return 0f
        if (valueMs >= startMs + durationMs) return 1f
        val x = (valueMs - startMs) / durationMs
        return cubicBezierEase(x, 0.3f, 0f, 0.8f, 0.15f)
    }

    /** cubic-bezier(x1,y1,x2,y2)：对 x 做二分求 t，再算 y（官方 EasingEmphasizedAccelerate）。 */
    private fun cubicBezierEase(x: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        if (x <= 0f) return 0f
        if (x >= 1f) return 1f
        var lo = 0f
        var hi = 1f
        var t = x
        repeat(18) {
            val cx = bezier(t, x1, x2)
            if (cx < x) lo = t else hi = t
            t = (lo + hi) / 2f
        }
        return bezier(t, y1, y2)
    }

    private fun bezier(t: Float, p1: Float, p2: Float): Float {
        val u = 1f - t
        return 3f * u * u * t * p1 + 3f * u * t * t * p2 + t * t * t
    }

    private fun refreshTheme() {
        val c = context
        val tint = when {
            progressTint != 0 -> progressTint
            done -> UiTokens.ok(c)
            paused -> AMBER
            else -> UiTheme.primary(c)
        }
        progressPaint.color = tint
        progressPaint.strokeWidth = strokeWidth
        trackPaint.color = UiTheme.secondaryContainer(c)
        trackPaint.strokeWidth = trackStrokeWidth
        stopPaint.color = tint
    }

    private companion object {
        const val AMBER = 0xFFFFB300.toInt()
        const val PROGRESS_ANIM_MS = 500f

        // 官方 LinearAnimationDuration 与四条线的起止时间（ms）
        const val CYCLE_MS = 1750f
        const val FIRST_HEAD_DELAY = 0f
        const val FIRST_HEAD_DURATION = 1000f
        const val FIRST_TAIL_DELAY = 250f
        const val FIRST_TAIL_DURATION = 1000f
        const val SECOND_HEAD_DELAY = 650f
        const val SECOND_HEAD_DURATION = 850f
        const val SECOND_TAIL_DELAY = 900f
        const val SECOND_TAIL_DURATION = 850f
    }
}
