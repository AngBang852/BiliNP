package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import java.util.WeakHashMap
import android.widget.FrameLayout
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Module-owned images, opened from the module APK even while drawing in the host process. */
internal object WallpaperAssets {
    private val decoded = object : android.util.LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val thumbs = android.util.LruCache<Int, Bitmap>(8)
    private val thumbWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "BiliNP-thumbnails").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun decode(ctx: Context, index: Int, maxEdge: Int): Bitmap? {
        if (index !in 1..8) return null
        val limit = maxEdge.coerceIn(160, 2400)
        val cacheKey = "$index:$limit"
        decoded.get(cacheKey)?.let { if (!it.isRecycled) return it }
        val path = "backgrounds/2233_$index.jpg"
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ModuleAssets.open(ctx, path).use { BitmapFactory.decodeStream(it, null, info) }
        require(info.outWidth > 0 && info.outHeight > 0) { "Invalid background image $index" }
        var sample = 1
        while (max(info.outWidth, info.outHeight) / sample > limit) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = ModuleAssets.open(ctx, path).use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw java.io.IOException("Background $index decode returned no image")
        decoded.put(cacheKey, bitmap)
        return bitmap
    }
    /** Only the existing module wallpaper picked by the user, never an arbitrary URI/path. */
    fun decodeSelected(ctx: Context, maxEdge: Int, timestamp: Long, length: Long): Bitmap? {
        if (length <= 0L) return null
        val file = LocalImagePicker.backgroundFile(ctx)
        val key = "chosen:$timestamp:$length:$maxEdge"
        decoded.get(key)?.let { if (!it.isRecycled) return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        file.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Invalid selected wallpaper" }
        val side = max(bounds.outWidth, bounds.outHeight).toLong()
        var sample = 1
        while ((side + sample - 1) / sample > maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bitmap = file.inputStream().use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw java.io.IOException("Selected wallpaper could not be decoded")
        if (file.lastModified() == timestamp && file.length() == length) decoded.put(key, bitmap)
        return bitmap
    }

    fun thumbnail(ctx: Context, index: Int, result: (Bitmap?) -> Unit) {
        thumbs.get(index)?.let { result(it); return }
        val app = ctx.applicationContext
        thumbWorker.execute {
            val bitmap = runCatching { decode(app, index, 320) }.getOrNull()
            if (bitmap != null) thumbs.put(index, bitmap)
            main.post { result(bitmap) }
        }
    }
}

/**
 * One bounded wallpaper + one shared blurred snapshot per window, not one bitmap per card.
 * Cards sample this scene in window coordinates. No screenshots of the host, no continuous loop.
 */
internal class WallpaperSurface(ctx: Context, val themeOnly: Boolean = false) : FrameLayout(ctx) {
    data class Frame(val wallpaper: Bitmap, val glass: Bitmap, val generation: Int, val error: String?)
    private data class Key(
        val width: Int, val height: Int, val dark: Boolean, val image: Int, val dim: Int,
        val bgBlur: Int, val zoom: Int, val x: Int, val y: Int, val saturation: Int, val blur: Int,
        val density: Float, val brightness: Int, val chosenTime: Long, val chosenLength: Long,
    )
    var frame: Frame? = null
        private set
    var onFrameReady: (() -> Unit)? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val destination = RectF()
    private val main = Handler(Looper.getMainLooper())
    private var worker: ExecutorService? = null
    private var future: Future<*>? = null
    private var pending: Runnable? = null
    private var requested: Key? = null
    private var generation = 0
    // Only the cards that were actually drawn by this scene. Avoid walking every row on each scroll.
    private val opticalOwners = WeakHashMap<View, Boolean>()
    private val visible = Rect()
    private var redrawing = false

    /**
     * ★ 2026-12-16 性能第四轮：滚动期间**不再逐帧**把所有卡片重投影。
     *
     * 旧实现是 `sceneScrolled → postOnAnimation(reproject)`：每个滚动帧给所有可见卡
     * `invalidate()`，于是每张卡每帧都要重跑 `GlassDrawable.draw`（重建 4~5 个
     * LinearGradient）和 `NativeCardOptics`（RuntimeShader 采样两次壁纸）。
     * 一屏 6 张卡乘以 60 帧，就是模块菜单滚动的掉帧主因。
     *
     * 现在：滚动中卡片玻璃停在上一帧（视觉上卡内壁纸不跟手），停手
     * [SCROLL_SETTLE_MS] 后统一重投影一次恢复实时折射。手指不停就一直省，帧率优先。
     */
    @Volatile private var scrolling = false
    val isScrolling: Boolean get() = scrolling
    private val settle = Runnable {
        if (!scrolling) return@Runnable
        scrolling = false
        if (opticalOwners.isNotEmpty() && !redrawing) { redrawing = true; post(reproject) }
    }
    private val reproject = Runnable {
        redrawing = false
        val it = opticalOwners.keys.iterator()
        while (it.hasNext()) {
            val v = it.next()
            if (!v.isAttachedToWindow || v.rootView !== rootView) it.remove()
            else if (v.isShown && v.getLocalVisibleRect(visible)) v.invalidate()
        }
    }
    private val sceneScrolled = ViewTreeObserver.OnScrollChangedListener {
        if (opticalOwners.isNotEmpty()) {
            scrolling = true
            removeCallbacks(settle)
            postDelayed(settle, SCROLL_SETTLE_MS)
        }
    }
    fun trackCard(view: View) { opticalOwners[view] = true }


    init { setWillNotDraw(false); clipChildren = false; clipToPadding = false }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (themeOnly) { invalidate(); return } // No image decode, worker or wallpaper textures in the native settings theme.
        worker = Executors.newSingleThreadExecutor { task -> Thread(task, "BiliNP-backdrop").apply { isDaemon = true } }
        requested = null
        viewTreeObserver.addOnScrollChangedListener(sceneScrolled)
        refresh()
    }
    override fun onDetachedFromWindow() {
        generation++
        if (viewTreeObserver.isAlive) viewTreeObserver.removeOnScrollChangedListener(sceneScrolled)
        removeCallbacks(reproject); removeCallbacks(settle); redrawing = false; scrolling = false
        opticalOwners.clear()
        pending?.let(main::removeCallbacks)
        future?.cancel(true)
        worker?.shutdownNow(); worker = null
        frame = null; requested = null
        super.onDetachedFromWindow()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        refresh()
    }
    /**
     * 系统跨窗模糊生效时（Android 12+），这一层**不画任何东西** ——
     * 背景由 SurfaceFlinger 实时模糊后透上来，这才叫「直接透明显示背景」。
     */
    var crossWindowBlur = false

    override fun onDraw(canvas: Canvas) {
        if (themeOnly) { canvas.drawColor(UiTheme.sheet(context)); return }
        if (crossWindowBlur) return
        canvas.drawColor(UiTheme.base(context))
        frame?.let {
            destination.set(0f, 0f, width.toFloat(), height.toFloat())
            // Outside the panes use the original background blur setting, not the glass slider.
            canvas.drawBitmap(it.wallpaper, null, destination, paint)
        }
    }

    /**
     * 壁纸参数变了：只需重出那张静态图。
     *
     * 界面采用**伪液态玻璃**之后，卡片与底栏壳都只切这张预磨砂壁纸，不再有全窗口快照，
     * 所以这里不再需要让 `GlassBackdrop` 失效 —— 唯一还做实时光学的是底栏水滴，
     * 它自己持有 lens 缓存（`LiquidDockPillView`）。
     */
    fun refresh() {
        invalidateTree(this)
        if (themeOnly) return
        if (width <= 0 || height <= 0 || worker == null) return
        val v = UiPrefs.values
        // Refreshes follow explicit setting changes, not draw/scroll. Version the *same* picked filename.
        val chosen = if (v.background == 0) LocalImagePicker.backgroundFile(context) else null
        val key = Key(width, height, UiTheme.isDark(context), v.background, v.backgroundDim,
            v.backgroundBlur, v.backgroundZoom, v.backgroundX, v.backgroundY, v.saturation, v.blur,
            context.resources.displayMetrics.density, v.brightness, chosen?.lastModified() ?: 0L, chosen?.length() ?: 0L)
        if (key == requested) return
        requested = key
        val serial = ++generation
        pending?.let(main::removeCallbacks)
        future?.cancel(true)
        pending = Runnable {
            future = worker?.submit {
                val rendered = runCatching { renderFrame(key, serial) }.getOrElse { error ->
                    if (error is InterruptedException || Thread.currentThread().isInterrupted) return@submit
                    // A bounded plain fallback keeps the window usable even after a decoder failure.
                    val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(if (key.dark) 0xFF141C27.toInt() else 0xFFF0F5FA.toInt())
                    Frame(bitmap, bitmap, serial, "背景加载失败，已使用纯色背景")
                }
                main.post {
                    if (serial == generation && isAttachedToWindow) {
                        frame = rendered
                        if (rendered.error != null) requested = null
                        invalidateTree(this)
                        onFrameReady?.invoke()
                    }
                }
            }
        }.also { main.postDelayed(it, if (frame == null) 0L else 70L) }
    }

    private fun renderFrame(k: Key, serial: Int): Frame {
        // A 1440p/4K device does not turn a settings window into a 60MB bitmap pipeline.
        val area = k.width.toDouble() * k.height.toDouble()
        val scale = minOf(1f, 960f / max(k.width, k.height), kotlin.math.sqrt(400_000.0 / area).toFloat())
        val w = max(1, (k.width * scale).toInt())
        val h = max(1, (k.height * scale).toInt())
        var imageError: String? = null
        val limit = (max(w, h) * 2).coerceIn(160, 1600)
        val source = runCatching {
            if (k.image == 0) WallpaperAssets.decodeSelected(context.applicationContext, limit, k.chosenTime, k.chosenLength)
            else WallpaperAssets.decode(context.applicationContext, k.image, limit)
        }.getOrElse { imageError = "背景加载失败，已使用纯色背景"; null }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val base = if (k.dark) 0xFF141C27.toInt() else 0xFFF0F5FA.toInt()
        c.drawColor(base)
        // ★ 「背景淡化」= 透明度，不是压暗。语义与 WebUI 的 `#bg-layer { opacity }` 一致：
        //   壁纸按 (100 - dim)% 的不透明度叠在底色上，减下去的部分露出底色。
        //   旧实现是画一层 alpha 蒙版（越淡化越灰），与滑杆名字对不上。
        val wallpaperAlpha = (255 * (100 - k.dim) / 100f).roundToInt().coerceIn(0, 255)
        if (source != null) {
            val ratio = max(w.toFloat() / source.width, h.toFloat() / source.height) * k.zoom / 100f
            val dw = source.width * ratio
            val dh = source.height * ratio
            val left = (w - dw) * k.x / 100f
            val top = (h - dh) * k.y / 100f
            val bright = k.brightness.coerceIn(40, 180) / 100f
            val colour = ColorMatrix().apply {
                setSaturation(k.saturation / 100f)
                postConcat(ColorMatrix().apply { setScale(bright, bright, bright, 1f) })
            }
            p.colorFilter = ColorMatrixColorFilter(colour)
            p.alpha = wallpaperAlpha
            c.drawBitmap(source, null, RectF(left, top, left + dw, top + dh), p)
            p.colorFilter = null
            p.alpha = 255
        } else {
            p.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
                if (k.dark) 0xFF233349.toInt() else 0xFFDAEBF7.toInt(), base, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.shader = null
        }
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val wallpaper = if (k.bgBlur == 0) bitmap else frosted(bitmap, k.bgBlur * k.density * scale, 1f)
        // One low-pass sibling for every pane; independently map each bitmap back to the same window.
        val glass = if (k.blur == 0) wallpaper else {
            val ratio = min(1f, 384f / max(w, h))
            val tiny = Bitmap.createScaledBitmap(wallpaper, (w * ratio).roundToInt().coerceAtLeast(1),
                (h * ratio).roundToInt().coerceAtLeast(1), true)
            try { frosted(tiny, k.blur * k.density * scale * ratio, UiTokens.SATURATE) }
            finally { if (tiny !== wallpaper) tiny.recycle() }
        }
        return Frame(wallpaper, glass, serial, imageError)
    }

    /** Frost + saturation in one pass; the glass layer keeps the wallpaper's own resolution. */
    private fun frosted(source: Bitmap, radiusPx: Float, saturation: Float): Bitmap {
        val copy = source.copy(Bitmap.Config.ARGB_8888, true)
        val out = if (radiusPx <= 0.5f) copy else {
            val pixels = IntArray(copy.width * copy.height)
            copy.getPixels(pixels, 0, copy.width, 0, 0, copy.width, copy.height)
            // 直接按屏幕像素给半径：`blur = N dp` 就该是 N×density 个物理像素的箱式模糊。
            // 上一版除 1.7 是错的 —— 4dp 被压成 2.4dp，肉眼几乎看不出磨砂，于是每张卡看起来
            // 只是"贴了一张清晰背景图"。模糊滑杆默认是 18px，不是 4px。
            val radius = max(1, radiusPx.roundToInt())
            val blurred = WallpaperPixels.blur(pixels, copy.width, copy.height, radius)
            Bitmap.createBitmap(blurred, copy.width, copy.height, Bitmap.Config.ARGB_8888)
        }
        val result = Bitmap.createBitmap(out.width, out.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(saturation) })
        }
        Canvas(result).drawBitmap(out, 0f, 0f, paint)
        if (out !== copy) out.recycle()
        copy.recycle()
        return result
    }

    companion object {
        /** 滚动停止后多久补一次实时折射（毫秒）。太短会重新掉帧，太长折射明显滞后。 */
        private const val SCROLL_SETTLE_MS = 96L

        fun find(view: View?): WallpaperSurface? {
            var v = view
            while (v != null) { if (v is WallpaperSurface) return v; v = v.parent as? View }
            return null
        }
        fun invalidateTree(view: View) {
            view.invalidate()
            if (view is ViewGroup) for (i in 0 until view.childCount) invalidateTree(view.getChildAt(i))
        }
    }
}

