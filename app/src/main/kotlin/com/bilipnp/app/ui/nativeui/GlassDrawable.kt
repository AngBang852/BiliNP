package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/** Glass material: module-owned, window-aligned wallpaper optics first; film, glints,
 * iridescence and inset rim above it. Fallback needs no GPU, screenshot or host window content. */
internal object GlassDrawable {
    @Volatile var shaderFallback = false
        private set

    fun markFallback() { shaderFallback = true }

    /** 色散滑杆（0-100）→ 药丸色散强度，上限 0.5。 */
    fun aberrationOf(percent: Int): Float = (percent / 100f * 0.5f).coerceIn(0f, 0.5f)

    fun card(ctx: Context, radiusDp: Float, iridescent: Boolean = true): Drawable =
        SurfaceDrawable(ctx, SurfaceDrawable.Kind.CARD, iridescent, radiusDp)

    fun dock(ctx: Context): Drawable = SurfaceDrawable(ctx, SurfaceDrawable.Kind.DOCK, false)

    fun dockPill(ctx: Context): Drawable = SurfaceDrawable(ctx, SurfaceDrawable.Kind.PILL, false)


    fun withA(color: Int, a: Int) = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    /** `.card::after` 六色虹彩的固定色标（原来每帧 new 两个数组）。 */
    private val IRIDESCENT_COLORS = intArrayOf(
        withA(0xFFFFBEBE.toInt(), 18), withA(0xFFBED2FF.toInt(), 18),
        withA(0xFFBEFFD2.toInt(), 13), withA(0xFFFFBEFF.toInt(), 18),
        withA(0xFFBEFFFF.toInt(), 13), withA(0xFFFFE1BE.toInt(), 18),
    )
    private val IRIDESCENT_STOPS = floatArrayOf(0f, .2f, .4f, .6f, .8f, 1f)

    internal class SurfaceDrawable(
        private val ctx: Context,
        val kind: Kind,
        private val iridescent: Boolean,
        private val radiusDp: Float = UiTokens.R_MD,
    ) : Drawable() {
        enum class Kind { CARD, DOCK, PILL }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val rect = RectF()
        private val inner = RectF()
        private val clip = Path()
        private var opacity = 255
        private var optics: NativeCardOptics? = null

        /**
         * ★ 2026-12-16 性能第四轮：反光渐变缓存。
         *
         * 原来每次 `draw()` 都新建 3 个 LinearGradient（顶/左/右反光）和 1 个六色虹彩渐变，
         * 合成前还要 new 两个数组。卡片被 `invalidate()` 时（滚动停止重投影、开关点击、
         * 主题切换）这些全是纯浪费 —— 渐变只跟尺寸有关。现在按 bounds 缓存，尺寸变了才重建。
         */
        private var shaderLeft = Float.NaN
        private var shaderTop = Float.NaN
        private var shaderWidth = Float.NaN
        private var shaderHeight = Float.NaN
        private var glossTop: Shader? = null
        private var glossLeft: Shader? = null
        private var glossRight: Shader? = null
        private var iridescentShader: Shader? = null

        private fun ensureShaders() {
            val w = rect.width()
            val h = rect.height()
            if (glossTop != null && w == shaderWidth && h == shaderHeight &&
                rect.left == shaderLeft && rect.top == shaderTop) return
            shaderLeft = rect.left; shaderTop = rect.top
            shaderWidth = w; shaderHeight = h
            glossTop = LinearGradient(0f, rect.top, 0f, rect.top + h * 0.62f,
                intArrayOf(withA(Color.WHITE, 51), withA(Color.WHITE, 10), Color.TRANSPARENT),
                floatArrayOf(0f, 0.61f, 1f), Shader.TileMode.CLAMP)
            glossLeft = LinearGradient(rect.left, 0f, rect.left + w * 0.28f, 0f,
                intArrayOf(withA(Color.WHITE, 46), Color.TRANSPARENT),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            glossRight = LinearGradient(rect.right, 0f, rect.right - w * 0.22f, 0f,
                intArrayOf(withA(Color.WHITE, 31), Color.TRANSPARENT),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            iridescentShader = if (w > 0f && h > 0f) {
                val span = (w + h) * 2f
                LinearGradient(
                    rect.left - span * 0.25f, rect.bottom + span * 0.25f,
                    rect.left + span * 0.75f, rect.bottom - span * 0.75f,
                    IRIDESCENT_COLORS, IRIDESCENT_STOPS, Shader.TileMode.CLAMP,
                )
            } else null
        }

        private fun radius(): Float = when (kind) {
            Kind.CARD -> min(radiusDp.coerceAtLeast(0f) * density(), min(bounds.width(), bounds.height()) / 2f)
            else -> bounds.height() / 2f
        }

        private fun density() = ctx.resources.displayMetrics.density

        /** 白膜：卡片 3%、底栏 4%、药丸 30%。 */
        private fun film(): Float = when (kind) {
            Kind.CARD -> UiTokens.FILM_CARD
            Kind.DOCK -> UiTokens.FILM_DOCK
            Kind.PILL -> UiTokens.FILM_PILL
        }

        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            rect.set(bounds)
            val r = radius()
            clip.reset(); clip.addRoundRect(rect, r, r, Path.Direction.CW)

            val save = canvas.save()
            canvas.clipPath(clip)
            paint.style = Paint.Style.FILL
            paint.shader = null

            // ① A moving card is a window onto the same scene coordinates, not another cover crop.
            if (kind != Kind.PILL && android.os.Build.VERSION.SDK_INT >= 33 && canvas.isHardwareAccelerated) {
                val owner = callback as? View
                val scene = WallpaperSurface.find(owner)
                val frame = scene?.frame
                if (owner != null && scene != null && frame != null) {
                    val material = optics ?: NativeCardOptics().also { optics = it }
                    material.draw(canvas, owner, scene, frame, rect, r, opacity)
                }
            }
            // ② Theme-matched film is also the readable basic material on older/software canvases.
            val dark = UiTheme.isDark(ctx)
            val wash = if (kind == Kind.PILL) film() else {
                val setting = UiPrefs.values.glass.coerceIn(0, 100) / 100f
                // The slider controls the actual tint film, not a fraction above an opaque floor.
                // 0% leaves wallpaper detail and the rim, 100% draws an opaque film.
                setting * setting
            }
            paint.color = if (dark && kind != Kind.PILL) 0xFF101116.toInt() else Color.WHITE
            paint.alpha = (wash * opacity).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect, paint)

            paint.color = Color.WHITE
            // ③ `.card::before` 三层静态反光（顶 20%→4%→透明；左 18%；右 12%）
            paint.alpha = opacity
            ensureShaders()
            glossTop?.let { paint.shader = it; canvas.drawRect(rect, paint) }
            glossLeft?.let { paint.shader = it; canvas.drawRect(rect, paint) }
            glossRight?.let { paint.shader = it; canvas.drawRect(rect, paint) }
            paint.shader = null

            // ④ `.card::after` 六色虹彩（静态）
            if (iridescent && kind == Kind.CARD) drawIridescent(canvas)

            // ⑤ 四条 inset 内高光 / 内暗边
            drawInsetHairlines(canvas)

            paint.shader = null
            paint.alpha = opacity
            canvas.restoreToCount(save)

            // ⑥ `box-shadow: 0 0 0 1.5px rgba(255,255,255,.42)` 外描边
            val stroke = density() * 1.5f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.color = Color.WHITE
            paint.alpha = (107 * opacity / 255f).roundToInt().coerceIn(0, 255)
            inner.set(rect); inner.inset(stroke / 2f, stroke / 2f)
            canvas.drawRoundRect(inner, (r - stroke / 2f).coerceAtLeast(0f),
                (r - stroke / 2f).coerceAtLeast(0f), paint)
            paint.style = Paint.Style.FILL
            paint.alpha = opacity
        }

        private fun drawInsetHairlines(canvas: Canvas) {
            val one = density() * 1f
            paint.shader = null
            paint.style = Paint.Style.FILL
            // inset 0 1px 0 rgba(255,255,255,.62) —— 最强的一笔，光源在正上方
            paint.color = Color.WHITE
            paint.alpha = (158 * opacity / 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect.left, rect.top, rect.right, rect.top + one, paint)
            // inset 0 -1px 0 rgba(0,0,0,.07)
            paint.color = Color.BLACK
            paint.alpha = (18 * opacity / 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect.left, rect.bottom - one, rect.right, rect.bottom, paint)
            // inset 1px 0 0 rgba(255,255,255,.50) / inset -1px 0 0 rgba(255,255,255,.18)
            paint.color = Color.WHITE
            paint.alpha = (128 * opacity / 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect.left, rect.top, rect.left + one, rect.bottom, paint)
            paint.alpha = (46 * opacity / 255f).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect.right - one, rect.top, rect.right, rect.bottom, paint)
            paint.alpha = opacity
        }

        /**
         * `.card::after`：`linear-gradient(118deg, 粉/蓝/绿/紫/青/橙，各 5–7%)`。
         *
         * 循环流动周期 11 秒；Android 上要它动就得每帧
         * `invalidateSelf()` 所有卡片 —— 纯浪费。保留渐变本身，去掉循环。
         */
        private fun drawIridescent(canvas: Canvas) {
            val w = rect.width()
            val h = rect.height()
            if (w <= 0f || h <= 0f) return
            ensureShaders()
            val shader = iridescentShader ?: return
            paint.shader = shader
            paint.alpha = (0.46f * opacity).roundToInt().coerceIn(0, 255)
            canvas.drawRect(rect, paint)
            paint.shader = null
            paint.alpha = opacity
        }

        override fun getOutline(outline: Outline) {
            // 交给系统画外投影（`0 6px 24px 12%` + `0 2px 6px 7%`）
            outline.setRoundRect(bounds, radius())
            outline.alpha = if (kind == Kind.PILL) 0.30f else 0.55f
        }

        override fun setAlpha(alpha: Int) { opacity = alpha.coerceIn(0, 255); invalidateSelf() }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter; invalidateSelf()
        }
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /**
     * 卡片入场：弹簧曲线。
     *
     * ```
     * @keyframes cardSpring {
     *   0%   { opacity:0; transform:scale(.76) translateY(12px); }
     *   60%  { opacity:1; transform:scale(1.015) translateY(-2px); }
     *   80%  { transform:scale(.996) translateY(.5px); }
     *   100% { opacity:1; transform:scale(1) translateY(0); }
     * }
     * ```
     *
     * 用 `cubic-bezier(0.34,1.52,0.64,1)`（12% 过冲）跑一次 420ms 的 ViewPropertyAnimator。
     */
    fun springIn(v: View, delayMs: Long = 0) {
        if (!UiPrefs.motionOn()) {
            v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f; v.translationY = 0f
            return
        }
        v.alpha = 0f
        v.scaleX = 0.76f
        v.scaleY = 0.76f
        v.translationY = v.resources.displayMetrics.density * 12f
        v.animate()
            .alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
            .setStartDelay(delayMs)
            .setDuration(420L)
            .setInterpolator(UiTokens.SPRING)
            .start()
    }


}
