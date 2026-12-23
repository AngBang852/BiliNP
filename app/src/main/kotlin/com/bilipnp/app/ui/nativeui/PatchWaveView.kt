package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.toPath
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 打包过程的 Material 3 Expressive LoadingIndicator（Android 16 的"波浪/扭动形状"加载动画）。
 *
 * 不引 Compose：用官方 `androidx.graphics:graphics-shapes`（与 material3 1.5.0 同一版本 1.0.1）
 * + [MaterialShapePolygons]（AOSP MaterialShapes 的 7 个形状）在原生 View 上复刻官方
 * `LoadingIndicatorImpl(indeterminate)` 的完整动画逻辑：
 *
 *  - 形状序列：SoftBurst → Cookie9Sided → Pentagon → Pill → Sunny → Cookie4Sided → Oval → 循环；
 *  - 每 650ms 启动一次 Morph：spring(dampingRatio=0.6, stiffness=200, visibilityThreshold=0.1)，
 *    到阈值后切到下一个形状、morph 进度归零、旋转目标 +90°；
 *  - 持续旋转：整体 4666ms 匀速转 360°（LinearEasing），叠加 morphProgress*90° 与目标角；
 *  - 尺寸：48dp 容器内 38dp 形状（ActiveIndicatorScale = 38/48），并按官方 calculateScaleFactor
 *    补偿旋转时的最大外接圆，保证不裁切；
 *  - 颜色：UiTheme.primary（跟随深浅色/强调色）。
 *
 * 只有 [setRunning] 为 true 且 [UiPrefs.motionOn] 时逐帧重绘；关闭动效后退化为静态的
 * SoftBurst 波浪形状，不请求帧。视图 detach 后不再有帧回调，无动画泄漏。
 */
internal class PatchWaveView(ctx: Context) : View(ctx) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()
    private val scaleMatrix = Matrix()
    private val bounds = RectF()

    // 与官方 LoadingIndicatorDefaults.morphSequence(circularSequence = true) 一致。
    // 首次绘制时才构建（7 个 Morph 的构造有成本，不放在页面进入时）。
    private val morphSequence: List<Morph> by lazy(LazyThreadSafetyMode.NONE) {
        buildMorphSequence(MaterialShapePolygons.indeterminate)
    }
    private val scaleFactor: Float by lazy(LazyThreadSafetyMode.NONE) {
        calculateScaleFactor(MaterialShapePolygons.indeterminate) * ACTIVE_INDICATOR_SCALE
    }

    private var running = false
    private var animate = false

    private var currentMorphIndex = 0
    private var morphProgress = 0f
    private var morphActive = false
    private var morphStartNs = 0L
    private var nextMorphStartNs = 0L
    private var morphRotationTargetAngle = QUARTER_ROTATION
    private var globalRotation = 0f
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
            val now = System.nanoTime()
            currentMorphIndex = 0
            morphProgress = 0f
            morphActive = true
            morphStartNs = now
            nextMorphStartNs = now
            morphRotationTargetAngle = QUARTER_ROTATION
            globalRotation = 0f
            lastFrameNs = 0L
        } else {
            lastFrameNs = 0L
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrameNs = 0L
        animate = running && UiPrefs.motionOn()
        refreshTheme()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        lastFrameNs = 0L
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(NativeUi.px(context, HEIGHT_DP), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val side = min(w, h)
        val cx = w / 2f
        val cy = h / 2f

        if (running && animate) advanceClock()

        val rotation =
            morphProgress * QUARTER_ROTATION + morphRotationTargetAngle + globalRotation

        // 官方：morphSequence[i].toPath(progress) → 缩放 size*scaleFactor → 平移到中心
        morphSequence[currentMorphIndex].toPath(morphProgress, path)
        scaleMatrix.reset()
        scaleMatrix.setScale(side * scaleFactor, side * scaleFactor)
        path.transform(scaleMatrix)
        path.computeBounds(bounds, true)
        path.offset(cx - bounds.centerX(), cy - bounds.centerY())

        canvas.save()
        canvas.rotate(rotation, cx, cy)
        canvas.drawPath(path, paint)
        canvas.restore()

        if (running && animate) postInvalidateOnAnimation()
    }

    /** 官方 indeterminate 动画的状态机：650ms 一次的 spring morph + 4666ms 一圈的匀速旋转。 */
    private fun advanceClock() {
        val now = System.nanoTime()
        val dtMs = if (lastFrameNs == 0L) 0f
        else ((now - lastFrameNs) / 1_000_000L).coerceIn(0L, 48L).toFloat()
        lastFrameNs = now

        globalRotation += dtMs * FULL_ROTATION / GLOBAL_ROTATION_DURATION_MS
        if (globalRotation >= FULL_ROTATION) {
            globalRotation -= FULL_ROTATION * floor(globalRotation / FULL_ROTATION)
        }

        if (!morphActive && now >= nextMorphStartNs) {
            morphActive = true
            morphStartNs = nextMorphStartNs
        }
        if (!morphActive) return

        val t = (now - morphStartNs) / 1_000_000_000f
        morphProgress = springValue(t)
        if (morphProgress < SPRING_DONE) return

        // 到达可见阈值：切下一个形状、进度归零、旋转目标 +90°（与官方一致）
        currentMorphIndex = (currentMorphIndex + 1) % morphSequence.size
        morphProgress = 0f
        morphRotationTargetAngle += QUARTER_ROTATION
        if (morphRotationTargetAngle >= FULL_ROTATION) morphRotationTargetAngle -= FULL_ROTATION

        val scheduled = morphStartNs + MORPH_INTERVAL_NS
        if (scheduled <= now) {
            // 弹簧本身超过 650ms：官方 await 完成后立刻进入下一轮
            morphActive = true
            morphStartNs = now
            nextMorphStartNs = now
        } else {
            morphActive = false
            nextMorphStartNs = scheduled
        }
    }

    /**
     * 官方 spring(dampingRatio = 0.6f, stiffness = 200f, visibilityThreshold = 0.1f) 的解析解：
     * 质量 1、初速度 0、目标 1 的欠阻尼阶跃响应。
     * ζ=0.6 → ω0=√200，ωd=ω0·0.8，ζω0/ωd=0.75。
     */
    private fun springValue(t: Float): Float {
        if (t <= 0f) return 0f
        return 1f - exp(-SPRING_DECAY * t) * (cos(SPRING_OMEGA_D * t) + SPRING_RATIO * sin(SPRING_OMEGA_D * t))
    }

    private fun refreshTheme() {
        paint.color = UiTheme.primary(context)
    }

    private companion object {
        const val HEIGHT_DP = 48
        const val ACTIVE_INDICATOR_SCALE = 38f / 48f

        const val FULL_ROTATION = 360f
        const val QUARTER_ROTATION = 90f
        const val GLOBAL_ROTATION_DURATION_MS = 4666f
        const val MORPH_INTERVAL_NS = 650L * 1_000_000L

        /** visibilityThreshold=0.1：|progress-1| 首次 ≤ 0.1 即结束本次 morph。 */
        const val SPRING_DONE = 0.9f
        val SPRING_DECAY = (0.6f * sqrt(200f))
        val SPRING_OMEGA_D = (sqrt(200f) * 0.8f)
        const val SPRING_RATIO = 0.75f
    }
}

/** 官方 buildMorphSequence(polygons, circularSequence = true) 的移植。 */
private fun buildMorphSequence(polygons: List<RoundedPolygon>): List<Morph> =
    polygons.indices.map { i ->
        Morph(polygons[i].normalized(), polygons[(i + 1) % polygons.size].normalized())
    }

/** 官方 calculateScaleFactor 的移植：补偿形状旋转时的最大外接圆，避免被容器裁切。 */
private fun calculateScaleFactor(polygons: List<RoundedPolygon>): Float {
    var scaleFactor = 1f
    val bounds = FloatArray(4)
    val maxBounds = FloatArray(4)
    for (polygon in polygons) {
        polygon.calculateBounds(bounds)
        polygon.calculateMaxBounds(maxBounds)
        val scaleX = (bounds[2] - bounds[0]) / (maxBounds[2] - maxBounds[0])
        val scaleY = (bounds[3] - bounds[1]) / (maxBounds[3] - maxBounds[1])
        scaleFactor = min(scaleFactor, max(scaleX, scaleY))
    }
    return scaleFactor
}
