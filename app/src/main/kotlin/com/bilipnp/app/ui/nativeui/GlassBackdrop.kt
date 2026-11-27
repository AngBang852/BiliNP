package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import com.bilipnp.app.core.util.Logger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Live scene capture for the glass material: **what is behind the surface right now** — the
 * wallpaper, the cards and the text scrolling underneath it — never a stored impression.
 *
 * One shared snapshot of the whole window is re-rendered and every glass surface samples it in
 * window coordinates, so the material shows the real content behind it and stays pinned to the
 * screen instead of travelling with the surface while the page scrolls.
 *
 * Freshness is one frame: a capture is reused only inside the same frame. The previous 50-200 ms
 * throttle is exactly what made the glass turn into a static picture the moment you scrolled.
 *
 * While the snapshot is being rendered every glass surface skips itself ([capturing]), otherwise
 * the material would sample its own highlight instead of the content behind it.
 */
internal object GlassBackdrop {
    /** True while [snapshot] re-renders the scene: every glass surface must skip drawing. */
    @Volatile var capturing = false
        private set

    private var generation = 0

    /** Scene revision; optical caches re-sample whenever it changes. */
    val revision: Int get() = generation

    /** Scene content moved (scroll, animation, appearance, wallpaper): the next capture is fresh. */
    fun invalidate() { generation++ }

    /** The shared backdrop image of the whole scene. Coordinates are scene pixels * [scale]. */
    class Snapshot(val bitmap: Bitmap, val scale: Float) {
    }

    private var image: Bitmap? = null
    private var canvas: Canvas? = null
    private var snapshotScale = 1f
    private var capturedRevision = -1
    private var capturedAt = 0L
    private var loggedAt = 0L
    private var cost = 0L

    private var prepared: Bitmap? = null
    private var preparedKey = Long.MIN_VALUE
    private var scratch: IntArray = IntArray(0)
    private var scratchOut: IntArray = IntArray(0)


    /**
     * The shared, ready-to-sample backdrop: the live scene, frosted by [blurPx] and saturated to
     * Xmark's `saturate(160%)`.
     *
     * This is the `GlassBackdropGroup` idea from `liquid_glass_widgets` (the Flutter reference in
     * the project memory): **every glass surface reads one backdrop**, so the frost and the
     * saturation are paid for once per frame instead of once per card. Surfaces only build their
     * own mapping into these pixels.
     */
    fun backdrop(scene: View, maxWidth: Float = 360f, blurPx: Int = 0): Snapshot? {
        val live = snapshot(scene, maxWidth) ?: return null
        val radius = blurPx.coerceIn(0, 12)
        val key = capturedRevision.toLong() shl 20 or radius.toLong()
        val current = prepared
        if (current != null && preparedKey == key && current.width == live.bitmap.width) {
            return Snapshot(current, live.scale)
        }
        val width = live.bitmap.width
        val height = live.bitmap.height
        if (width <= 0 || height <= 0) return null
        val target = if (current == null || current.width != width || current.height != height) {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { prepared = it }
        } else current
        val size = width * height
        if (scratch.size != size) { scratch = IntArray(size); scratchOut = IntArray(size) }
        live.bitmap.getPixels(scratch, 0, width, 0, 0, width, height)
        val source = if (radius <= 0) scratch else blurred(scratch, scratchOut, width, height, radius)
        saturate(source, SATURATION)
        target.setPixels(source, 0, width, 0, 0, width, height)
        preparedKey = key
        return Snapshot(target, live.scale)
    }

    /** Xmark's `saturate(160%)`, applied in place so the shared backdrop pays for it once. */
    private fun saturate(pixels: IntArray, saturation: Float) {
        if (saturation == 1f) return
        val inverse = 1f - saturation
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 255
            val g = (c ushr 8) and 255
            val b = c and 255
            val luma = r * 0.2126f + g * 0.7152f + b * 0.0722f
            val nr = (luma + (r - luma) * saturation).toInt().coerceIn(0, 255)
            val ng = (luma + (g - luma) * saturation).toInt().coerceIn(0, 255)
            val nb = (luma + (b - luma) * saturation).toInt().coerceIn(0, 255)
            pixels[i] = (c and 0xFF000000.toInt()) or (nr shl 16) or (ng shl 8) or nb
        }
        // `inverse` documents intent: saturation 1 leaves the pixel untouched.
        if (inverse == 0f) return
    }

    /** Separable box blur with reused buffers: no per-frame allocation while scrolling. */
    private fun blurred(source: IntArray, out: IntArray, width: Int, height: Int, radius: Int): IntArray {
        val r = radius.coerceAtMost(48)
        var src = source
        var dst = out
        repeat(2) {
            pass(src, dst, width, height, r, true)
            pass(dst, src, width, height, r, false)
        }
        return src
    }

    private fun pass(src: IntArray, out: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val length = if (horizontal) w else h
        val stride = if (horizontal) 1 else w
        val count = r * 2 + 1
        for (line in 0 until lines) {
            val start = if (horizontal) line * w else line
            var red = 0; var green = 0; var blue = 0
            for (i in -r..r) {
                val c = src[start + i.coerceIn(0, length - 1) * stride]
                red += (c ushr 16) and 255; green += (c ushr 8) and 255; blue += c and 255
            }
            for (i in 0 until length) {
                out[start + i * stride] = (255 shl 24) or ((red / count) shl 16) or
                    ((green / count) shl 8) or (blue / count)
                val leaving = src[start + max(0, i - r) * stride]
                val entering = src[start + min(length - 1, i + r + 1) * stride]
                red += ((entering ushr 16) and 255) - ((leaving ushr 16) and 255)
                green += ((entering ushr 8) and 255) - ((leaving ushr 8) and 255)
                blue += (entering and 255) - (leaving and 255)
            }
        }
    }

    /** Xmark's `saturate(160%)` on the backdrop filter. */
    const val SATURATION = 1.6f

    /**
     * Pixels of the whole scene as currently displayed. Re-rendered on every frame in which the
     * scene changed; identical requests inside one frame reuse the tile.
     */
    fun snapshot(scene: View, maxWidth: Float = 360f): Snapshot? {
        val width = scene.width
        val height = scene.height
        if (width <= 0 || height <= 0) return null
        val scale = (maxWidth / width).coerceIn(0.05f, 1f)
        val bw = (width * scale).roundToInt().coerceAtLeast(1)
        val bh = (height * scale).roundToInt().coerceAtLeast(1)
        val cached = image
        val age = SystemClock.uptimeMillis() - capturedAt
        if (cached != null && cached.width == bw && cached.height == bh) {
            val sameRevision = capturedRevision == revision
            // Same scene inside one frame: serve the tile. Content moved: one capture per frame.
            if (sameRevision && age < 16L) return Snapshot(cached, snapshotScale)
            if (!sameRevision && age < 8L) return Snapshot(cached, snapshotScale)
        }
        var target = cached
        if (target == null || target.width != bw || target.height != bh) {
            target = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            image = target
            canvas = Canvas(target)
        }
        val surface = canvas ?: return null
        val save = surface.save()
        surface.scale(scale, scale)
        val wasCapturing = capturing
        capturing = true
        val started = SystemClock.uptimeMillis()
        try {
            scene.draw(surface)
        } catch (_: Throwable) {
            // Keep the previous snapshot: a partially captured backdrop beats a blank material.
        } finally {
            capturing = wasCapturing
            surface.restoreToCount(save)
        }
        val spent = SystemClock.uptimeMillis() - started
        cost = spent
        snapshotScale = scale
        capturedRevision = revision
        capturedAt = SystemClock.uptimeMillis()
        if (started - loggedAt > 1000L) {
            loggedAt = started
            Logger.i("ui", "glass backdrop ${spent}ms scale=$scale")
        }
        dumpForDiagnostics(scene.context, target)
        return Snapshot(target, scale)
    }

    private var dumps = 0

    /**
     * Every ~120 captures the shared backdrop is written to the module's own folder, so the
     * material can be inspected against a screenshot of the same moment
     * (`…/Android/data/tv.danmaku.bili/files/bilipnp/glass-backdrop.png`). This is what makes
     * "what does the glass actually sample?" a measurement instead of a guess.
     */
    private fun dumpForDiagnostics(context: Context, bitmap: Bitmap) {
        if (dumps++ % 120 != 0) return
        runCatching {
            val dir = java.io.File(context.getExternalFilesDir(null), "bilipnp")
            if (!dir.exists() && !dir.mkdirs()) return
            java.io.FileOutputStream(java.io.File(dir, "glass-backdrop.png")).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 92, out)
            }
            Logger.i("ui", "glass backdrop dump ${bitmap.width}x${bitmap.height} revision=$capturedRevision")
        }
    }
}
