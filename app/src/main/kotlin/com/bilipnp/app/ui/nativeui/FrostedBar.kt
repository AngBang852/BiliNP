package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Only the strip of scrolling content behind this bar is blurred; title and actions draw afterwards. */
internal class FrostedBar(
    ctx: Context,
    private val title: View,
    val scrollEffect: Boolean,
) : FrameLayout(ctx) {
    private val titleMinHeight = title.minimumHeight
    private val titlePaddingTop = title.paddingTop
    private val radius = UiTheme.dp(ctx, 11f)
    private val sheet = UiTheme.sheet(ctx)
    private var underlay: View? = null
    private var progress = 0f
    private var lastRepaint = 0L
    private var settleQueued = false
    private val settleRepaint = Runnable {
        settleQueued = false
        if (scrollEffect) invalidate()
    }
    private val shadePaint = Paint(Paint.DITHER_FLAG)
    private val maskPaint = Paint(Paint.DITHER_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private val gpu = if (scrollEffect && Build.VERSION.SDK_INT >= 31) GpuStrip(radius) else null
    private var cpu: CpuStrip? = null

    init {
        addView(title, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        if (!scrollEffect) setBackgroundColor(sheet)
    }

    fun setStatusInset(inset: Int) {
        val top = titlePaddingTop + inset
        if (title.paddingTop == top) return
        title.minimumHeight = titleMinHeight + inset
        title.setPaddingRelative(title.paddingStart, top, title.paddingEnd, title.paddingBottom)
    }

    fun setUnderlay(view: View) { if (scrollEffect) underlay = view }

    /**
     * ★ 2026-12-16 性能第四轮：滚动节流。
     *
     * 原来 `contentMoved && progress > 0` 每帧无条件 `invalidate()`，而 [dispatchDraw] 每次都要
     * `saveLayer` + 把**整个 underlay（整页 ScrollView）重画一遍** + 高斯模糊。
     * 滚动时等于每帧渲染两遍整页，模块菜单掉帧的第二个源头。
     *
     * 现在：滚动中最多每 [REPAINT_INTERVAL_MS] 重绘一次模糊条（≈30fps 的模糊刷新，肉眼无差），
     * 滚动停下后再补一帧完整精度。
     */
    fun updateScroll(value: Float, contentMoved: Boolean = false) {
        if (!scrollEffect) return
        val changed = progress != value
        progress = value
        if (!changed && !(contentMoved && progress > 0f)) return
        val now = SystemClock.uptimeMillis()
        if (contentMoved && !changed && now - lastRepaint < REPAINT_INTERVAL_MS) {
            // 节流窗口内先跳过；排一次尾部重绘，保证滚动停下时模糊条的内容是最终位置。
            if (!settleQueued) {
                settleQueued = true
                postDelayed(settleRepaint, REPAINT_INTERVAL_MS)
            }
            return
        }
        lastRepaint = now
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h <= 0 || !scrollEffect) return
        maskPaint.shader = fade(h, Color.WHITE, Color.WHITE)
        shadePaint.shader = fade(h, UiTheme.withAlpha(sheet, 126), UiTheme.withAlpha(sheet, 86))
    }

    private fun fade(h: Int, top: Int, center: Int) = LinearGradient(
        0f, 0f, 0f, h.toFloat(),
        intArrayOf(top, center, UiTheme.withAlpha(center, 0)),
        floatArrayOf(0f, .64f, 1f), Shader.TileMode.CLAMP,
    )

    override fun dispatchDraw(canvas: Canvas) {
        val source = underlay
        val opacity = (progress * 255f).roundToInt()
        if (opacity > 0 && source != null && width > 0 && height > 0) {
            val w = width.toFloat()
            val h = height.toFloat()
            // Sample a little below the title so the blur kernel doesn't end at the fade edge.
            val sampleHeight = height + ceil(radius * 2).toInt()
            val clip = canvas.save()
            canvas.clipRect(0f, 0f, w, h)
            val layer = canvas.saveLayer(0f, 0f, w, h, null)
            if (Build.VERSION.SDK_INT >= 31 && gpu != null && canvas.isHardwareAccelerated) {
                gpu.draw(canvas, width, sampleHeight) { drawUnderlay(it, source) }
            } else {
                val fallback = cpu ?: CpuStrip().also { cpu = it }
                fallback.draw(canvas, width, sampleHeight, radius) { drawUnderlay(it, source) }
            }
            maskPaint.alpha = opacity
            canvas.drawRect(0f, 0f, w, h, maskPaint)
            canvas.restoreToCount(layer)
            shadePaint.alpha = opacity
            canvas.drawRect(0f, 0f, w, h, shadePaint)
            canvas.restoreToCount(clip)
        }
        super.dispatchDraw(canvas)
    }

    private fun drawUnderlay(canvas: Canvas, source: View) {
        canvas.drawColor(sheet)
        val save = canvas.save()
        try {
            canvas.clipRect(source.left - left, source.top - top, source.right - left, source.bottom - top)
            // Match ViewGroup.drawChild's scrolled origin. This sibling contains no title, dock,
            // system icons or host UI, so there is no feedback or stale window screenshot.
            canvas.translate((source.left - left - source.scrollX).toFloat(), (source.top - top - source.scrollY).toFloat())
            source.draw(canvas)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(settleRepaint); settleQueued = false
        if (Build.VERSION.SDK_INT >= 31) gpu?.release()
        cpu = null
        super.onDetachedFromWindow()
    }

    @RequiresApi(31)
    private class GpuStrip(radius: Float) {
        /**
         * ★ 2026-12-16 性能第四轮：改为**半分辨率**录制。
         *
         * 模糊成本与像素面积成正比；1/2 分辨率把 GPU 像素量降到 1/4，模糊半径同比减半，
         * 放大回全尺寸后视觉几乎等价（本来就是磨砂模糊的过渡带）。
         */
        private val node = RenderNode("BiliNP header backdrop").apply {
            setRenderEffect(RenderEffect.createBlurEffect(radius * .5f, radius * .5f, Shader.TileMode.CLAMP))
        }

        fun draw(target: Canvas, width: Int, height: Int, record: (Canvas) -> Unit) {
            val sw = ((width + 1) shr 1).coerceAtLeast(1)
            val sh = ((height + 1) shr 1).coerceAtLeast(1)
            node.setPosition(0, 0, sw, sh)
            val canvas = node.beginRecording(sw, sh)
            try {
                canvas.scale(sw.toFloat() / width, sh.toFloat() / height)
                record(canvas)
            } finally {
                node.endRecording()
            }
            val save = target.save()
            target.scale(width.toFloat() / sw, height.toFloat() / sh)
            target.drawRenderNode(node)
            target.restoreToCount(save)
        }

        fun release() { node.discardDisplayList() }
    }

    /** The older API path only rasterizes one small, downsampled strip, at most every 32 ms. */
    private class CpuStrip {
        private var sample: Bitmap? = null
        private var sampledAt = 0L
        private var valid = false
        private var pixels = IntArray(0)
        private val dest = Rect()
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        fun draw(target: Canvas, width: Int, height: Int, radius: Float, record: (Canvas) -> Unit) {
            val scale = minOf(1f, 240f / width, 72f / height)
            val w = (width * scale).roundToInt().coerceAtLeast(1)
            val h = (height * scale).roundToInt().coerceAtLeast(1)
            val now = SystemClock.uptimeMillis()
            if (sample?.width != w || sample?.height != h) {
                sample = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                pixels = IntArray(w * h)
                valid = false
                sampledAt = now - 32L
            }
            val bitmap = checkNotNull(sample)
            if (now - sampledAt >= 32L) {
                sampledAt = now
                try {
                    val canvas = Canvas(bitmap)
                    canvas.scale(w.toFloat() / width, h.toFloat() / height)
                    record(canvas)
                    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
                    val filtered = WallpaperPixels.blur(pixels, w, h, (radius * scale * .6f).roundToInt().coerceAtLeast(1))
                    bitmap.setPixels(filtered, 0, w, 0, 0, w, h)
                    valid = true
                } catch (_: RuntimeException) {
                    // A hardware-only drawable on an older device leaves the gradient tint usable.
                    valid = false
                }
            }
            if (valid) {
                dest.set(0, 0, width, height)
                target.drawBitmap(bitmap, null, dest, paint)
            }
        }
    }

    private companion object {
        /** 滚动中模糊条的最小重绘间隔（≈30fps）；停手后尾部补一帧。 */
        const val REPAINT_INTERVAL_MS = 32L
    }
}
