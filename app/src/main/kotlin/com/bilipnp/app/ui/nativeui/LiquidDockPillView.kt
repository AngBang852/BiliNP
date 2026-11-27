package com.bilipnp.app.ui.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.Choreographer
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * **底栏选中药丸 = 全界面唯一的真液态玻璃。**
 *
 * 外观与 Xmark 的 `#dockPill` 一致（30% 白胶囊 + 内高光 + 弹簧滑动），但内部不是纯色：
 * 它真的做 `circleMap` 折射 + 四角色散，公式见 [XmarkDockOptics] / [LensShader]
 * （与 WeKit 药丸的 `depthEffect + chromaticAberration = 0.5` 同源）。
 *
 * **取样源是预磨砂壁纸纹理**，不是全窗口快照。这与 Xmark 的 `LensFX` 完全一致：
 * 它的 `uBg` 就是壁纸纹理，`texture2D(uBg, sampleFrag/uRes)` 逐像素位移取样。好处有三：
 *
 * 1. 与旁边那些伪玻璃卡片看到的是**同一张图**，视觉统一；
 * 2. **零捕获成本** —— 不需要每帧 `scene.draw(canvas)` 重渲染整棵树，因此不会有
 *    「点开菜单黑屏闪退」（那是取样引发的无限递归）也不再掉帧；
 * 3. 滚动时水滴不会出现卡片残影。
 *
 * 三种绘制路径：
 *
 * | 条件 | 路径 |
 * | --- | --- |
 * | Android 13+ 且 AGSL 可用 | [LensShader]：GPU 逐像素折射 + 四角色散 |
 * | 更早系统 / 着色器编译失败 | [XmarkDockOptics.shade]：同公式 CPU 版，低分辨率上采样 |
 * | 折射开关关闭 | 30% 白胶囊（退化为 Xmark 的伪玻璃） |
 */
internal class LiquidDockPillView(ctx: Context) : View(ctx), Choreographer.FrameCallback {
    private val motion = LiquidDockMotion()
    private val shape = Path()
    private val boundsRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val normalOut = FloatArray(2)
    private var lens: RuntimeShader? = null
    private var lensFailed = false
    private var cpuTile: Bitmap? = null

    private var centers = floatArrayOf()
    private var centerY = 0f
    private var diameter = 0f
    private var queued = false
    private var lastFrame = 0L
    private var appearanceKey = ""
    private var glaze: Shader? = null
    private var rim: Shader? = null
    private var fresnel: Shader? = null
    private val shadow = RadialGradient(0f, 0f, 1f,
        intArrayOf(0x280B2433, 0x200B2433, 0x000B2433), floatArrayOf(0f, 0.68f, 1f), Shader.TileMode.CLAMP)
    private val caustic = LinearGradient(-1f, 0f, 1f, 0f,
        intArrayOf(Color.TRANSPARENT, 0xA8FFFFFF.toInt(), Color.TRANSPARENT),
        floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)

    /** 覆盖度只影响前景对比度，标签不淡出、不拉伸。 */
    var onLiquidLevel: ((Int, Float) -> Unit)? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        setWillNotDraw(false)
    }

    private fun animationsEnabled() = UiPrefs.motionOn() && ValueAnimator.areAnimatorsEnabled()

    fun refreshMaterial() {
        if (!animationsEnabled()) finish()
        appearanceKey = ""
        invalidate()
    }


    fun geometry(tabCenters: FloatArray, rowHeight: Int, minimumItemWidth: Float) {
        centers = tabCenters
        diameter = min(rowHeight - UiTheme.dp(context, 14f), minimumItemWidth - UiTheme.dp(context, 6f))
            .coerceAtLeast(UiTheme.dp(context, 30f))
        centerY = rowHeight / 2f
        invalidate()
    }

    fun select(index: Int, animated: Boolean) {
        motion.retarget(index.coerceIn(0, (centers.size - 1).coerceAtLeast(0)) + 0.5)
        if (!animated || !animationsEnabled() || !isAttachedToWindow) finish()
        else if (!queued && motion.moving) {
            queued = true
            lastFrame = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }
        invalidate()
    }

    private fun finish() {
        if (queued) Choreographer.getInstance().removeFrameCallback(this)
        queued = false
        lastFrame = 0L
        motion.snap()
        invalidate()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!queued) return
        if (!isAttachedToWindow || !animationsEnabled()) { finish(); return }
        val seconds = if (lastFrame == 0L) 1.0 / 60.0
            else ((frameTimeNanos - lastFrame) / 1_000_000_000.0).coerceAtMost(0.1)
        lastFrame = frameTimeNanos
        motion.advance(seconds)
        invalidate()
        if (motion.moving) Choreographer.getInstance().postFrameCallback(this)
        else { queued = false; lastFrame = 0L }
    }

    override fun onDetachedFromWindow() {
        finish()
        super.onDetachedFromWindow()
    }

    /** Xmark `#dockPill` 的 30% 白 + 内高光；折射关闭时这就是全部。 */
    private fun updateShaders() {
        val v = UiPrefs.values
        val dark = UiTheme.isDark(context)
        val next = "$dark:${v.glass}:${v.rimBrightness}"
        if (appearanceKey == next) return
        appearanceKey = next
        val opacity = if (v.glass >= 80) v.glass / 100f else XmarkTheme.FILM_PILL
        val tint = if (dark) 0xFF263B4A.toInt() else Color.WHITE
        glaze = LinearGradient(0f, -1f, 0f, 1f, intArrayOf(
            UiTheme.withAlpha(tint, (255 * (opacity + 0.11f).coerceAtMost(1f)).roundToInt()),
            UiTheme.withAlpha(tint, (255 * opacity * 0.55f).roundToInt()),
            UiTheme.withAlpha(tint, (255 * opacity).roundToInt())),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        val brightness = (v.rimBrightness / 10f).coerceIn(0f, 1.6f)
        rim = LinearGradient(-1f, -1f, 0.7f, 1f, intArrayOf(
            UiTheme.withAlpha(Color.WHITE, (235 * brightness).roundToInt()),
            UiTheme.withAlpha(Color.WHITE, (74 * brightness).roundToInt()),
            UiTheme.withAlpha(if (dark) 0xFFD8F4FF.toInt() else 0xFF8FACB8.toInt(), (90 * brightness).roundToInt()),
            UiTheme.withAlpha(Color.WHITE, (194 * brightness).roundToInt())),
            floatArrayOf(0f, 0.42f, 0.76f, 1f), Shader.TileMode.CLAMP)
        fresnel = RadialGradient(0f, 0f, 1f, intArrayOf(Color.TRANSPARENT,
            Color.TRANSPARENT, UiTheme.withAlpha(Color.WHITE, (13 * brightness).roundToInt()),
            UiTheme.withAlpha(Color.WHITE, (94 * brightness).roundToInt())),
            floatArrayOf(0f, 0.68f, 0.87f, 1f), Shader.TileMode.CLAMP)
    }

    private fun position(): Float {
        val at = (motion.position.toFloat() - 0.5f).coerceIn(0f, (centers.size - 1).toFloat())
        val left = at.toInt()
        val right = min(left + 1, centers.lastIndex)
        return centers[left] + (centers[right] - centers[left]) * (at - left)
    }

    /** 水珠轮廓：带速度倾斜的椭圆（cubic 逼近）。 */
    private fun waterPath(cx: Float, cy: Float, rx: Float, ry: Float, skew: Float) {
        val k = 0.5522848f
        shape.reset()
        shape.moveTo(cx + skew, cy - ry)
        shape.cubicTo(cx + skew + rx * k, cy - ry, cx + rx, cy - ry * k, cx + rx, cy)
        shape.cubicTo(cx + rx, cy + ry * k, cx + skew + rx * k, cy + ry, cx + skew, cy + ry)
        shape.cubicTo(cx + skew - rx * k, cy + ry, cx - rx, cy + ry * k, cx - rx, cy)
        shape.cubicTo(cx - rx, cy - ry * k, cx + skew - rx * k, cy - ry, cx + skew, cy - ry)
        shape.close()
    }

    private fun shader(shader: Shader?, cx: Float, cy: Float, rx: Float, ry: Float) {
        val m = Matrix()
        m.setScale(rx, ry)
        m.postTranslate(cx, cy)
        shader?.setLocalMatrix(m)
        paint.shader = shader
    }

    override fun onDraw(canvas: Canvas) {
        if (centers.isEmpty() || diameter <= 0f) return
        updateShaders()
        val radius = diameter / 2f
        val stretch = motion.stretch.toFloat()
        val elongation = 1f + stretch * 0.82f
        val rx = radius * elongation
        val ry = radius / elongation
        val rtl = if (centers.size > 1 && centers.last() < centers.first()) -1f else 1f
        val skew = sign(motion.velocity).toFloat() * rtl * stretch * radius * 0.24f
        val cx = position().coerceIn(rx + UiTheme.dp(context, 5f),
            (width - rx - UiTheme.dp(context, 5f)).coerceAtLeast(rx + UiTheme.dp(context, 5f)))
        val cy = centerY
        waterPath(cx, cy, rx, ry, skew)
        for (i in centers.indices) {
            val distance = (abs(centers[i] - cx) / (rx + UiTheme.dp(context, 6f))).coerceIn(0f, 1f)
            val coverage = 1f - distance * distance * (3f - 2f * distance)
            onLiquidLevel?.invoke(i, coverage)
        }

        // 投影（在水滴下方，先画）
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        shader(shadow, cx, cy + UiTheme.dp(context, 3f), rx * 1.24f, ry * 1.24f)
        boundsRect.set(cx - rx * 1.24f, cy + UiTheme.dp(context, 3f) - ry * 1.24f,
            cx + rx * 1.24f, cy + UiTheme.dp(context, 3f) + ry * 1.24f)
        canvas.drawOval(boundsRect, paint)
        paint.shader = null

        val save = canvas.save()
        canvas.clipPath(shape)

        // ★ 真液态玻璃：壁纸纹理 + circleMap 折射 + 四角色散
        drawLiveLens(canvas, cx, cy, rx, ry)

        // 30% 白 glaze + Fresnel 边缘
        shader(glaze, cx, cy, rx, ry)
        canvas.drawPath(shape, paint)
        shader(fresnel, cx, cy, rx, ry)
        canvas.drawPath(shape, paint)
        canvas.restoreToCount(save)

        // 边缘高光 + 下沿 caustic
        val values = UiPrefs.values
        if (values.rimBrightness > 0 && values.rimWidth > 0) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = UiTheme.dp(context, (values.rimWidth * 0.55f).coerceIn(0.65f, 2.2f))
            shader(rim, cx, cy, rx, ry)
            canvas.drawPath(shape, paint)
            paint.strokeWidth = UiTheme.dp(context, 0.8f)
            shader(caustic, cx, cy, rx * 0.70f, ry)
            boundsRect.set(cx - rx * 0.82f, cy - ry * 0.90f, cx + rx * 0.82f, cy + ry * 0.90f)
            canvas.drawArc(boundsRect, 43f, 94f, false, paint)
        }
        paint.shader = null
        paint.style = Paint.Style.FILL
        paint.alpha = 255
    }

    /**
     * 水滴的折射本体。
     *
     * 药丸是圆形/椭圆，所以传给 [LensShader] 的矩形取外接方形、半径取短边一半 —— 等价于
     * `sdRoundedRect` 在 `radius = min(halfW, halfH)` 时退化成圆。
     *
     * 参考参数（WeKit 药丸按压态）：`refractionHeight = 10dp`、`refractionAmount = 14dp`、
     * `depthEffect = true`、`chromaticAberration = 0.5`。
     *
     * 取样源 = 预磨砂壁纸（与卡片同一张），因此**不需要任何沿途捕获**，
     * 也就不会出现「取样 → 重绘 → 再取样」的递归。
     */
    private fun drawLiveLens(canvas: Canvas, cx: Float, cy: Float, rx: Float, ry: Float) {
        val v = UiPrefs.values
        if (!v.refractionOn) return
        val scene = WallpaperSurface.find(parent as? View) ?: return
        val frame = scene.frame ?: return
        val bitmap = frame.wallpaper
        if (bitmap.isRecycled || bitmap.width <= 0 || scene.width <= 0) return

        val density = context.resources.displayMetrics.density
        val stretch = motion.stretch.toFloat()
        val press = (0.55f + stretch * 1.6f).coerceIn(0.55f, 1f)
        val height = v.edge * density * press
        val amount = v.refraction * density * press
        val aberration = GlassDrawable.aberrationOf(v.aberration) * 0.4f
        val box = RectF(cx - rx, cy - ry, cx + rx, cy + ry)
        val radius = min(rx, ry)

        // 窗口坐标 → 壁纸位图像素
        val origin = IntArray(2)
        getLocationInWindow(origin)
        val sceneOrigin = IntArray(2)
        scene.getLocationInWindow(sceneOrigin)
        val scale = bitmap.width.toFloat() / scene.width
        val offsetX = (origin[0] - sceneOrigin[0]) * scale
        val offsetY = (origin[1] - sceneOrigin[1]) * scale

        val hardware = Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated && !lensFailed
        if (hardware) {
            try {
                val program = lens ?: LensShader.create().also { lens = it }
                val backdrop = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                LensShader.configure(program, backdrop, box, radius,
                    height, amount, true, aberration,
                    UiTheme.dp(context, v.rimWidth * 0.5f), 0f, 0f,
                    scale, offsetX, offsetY)
                paint.shader = program
                paint.alpha = 255
                canvas.drawRect(box, paint)
                paint.shader = null
                return
            } catch (t: Throwable) {
                lensFailed = true
                com.bilipnp.app.core.util.Logger.i(
                    "ui", "pill lens shader unavailable (${t.javaClass.simpleName}), CPU path")
            }
        }
        drawCpuLens(canvas, bitmap, box, radius, height, amount, aberration, scale, offsetX, offsetY)
    }

    /** 同公式的 CPU 版（低分辨率上采样），与着色器曲线、方向一致。 */
    @Suppress("LongParameterList")
    private fun drawCpuLens(
        canvas: Canvas, bitmap: Bitmap, box: RectF, radius: Float,
        height: Float, amount: Float, aberration: Float,
        scale: Float, offsetX: Float, offsetY: Float,
    ) {
        val w = box.width()
        val h = box.height()
        if (w <= 0f || h <= 0f) return
        // 取药丸外接方形在壁纸上的那一片
        val bx = (offsetX - radius * scale).toInt().coerceIn(0, bitmap.width - 1)
        val by = (offsetY + box.top * scale - radius * scale).toInt().coerceIn(0, bitmap.height - 1)
        val bw = (radius * 2 * scale).toInt().coerceIn(1, bitmap.width - bx)
        val bh = (radius * 2 * scale).toInt().coerceIn(1, bitmap.height - by)
        val pixels = IntArray(bw * bh)
        bitmap.getPixels(pixels, 0, bw, bx, by, bw, bh)

        val outWidth = bw.coerceIn(16, 96)
        val step = bw.toFloat() / outWidth
        val outHeight = maxOf(1, (bh / step).roundToInt())
        val out = IntArray(outWidth * outHeight)
        val originXInCut = radius * scale
        val originYInCut = radius * scale
        for (j in 0 until outHeight) {
            val cutY = j * step
            for (i in 0 until outWidth) {
                val cutX = i * step
                out[j * outWidth + i] = XmarkDockOptics.shade(
                    pixels, bw, bh, originXInCut, originYInCut,
                    cutX - originXInCut, cutY - originYInCut,
                    w * scale, h * scale, radius * scale,
                    height * scale, amount * scale, true, aberration,
                    0f, 0f, 0f, normalOut,
                )
            }
        }
        var image = cpuTile
        if (image == null || image.width != outWidth || image.height != outHeight) {
            image = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
            cpuTile = image
        }
        image.setPixels(out, 0, outWidth, 0, 0, outWidth, outHeight)
        val bs = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val m = Matrix()
        m.setScale(scale / step, scale / step)
        m.postTranslate(-box.left * scale / step, -box.top * scale / step)
        bs.setLocalMatrix(m)
        paint.shader = bs
        paint.alpha = 255
        canvas.drawRect(box, paint)
        paint.shader = null
    }
}
