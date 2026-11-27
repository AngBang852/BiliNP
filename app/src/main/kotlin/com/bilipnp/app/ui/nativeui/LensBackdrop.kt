package com.bilipnp.app.ui.nativeui

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * What a glass surface samples: **the live window**, mapped into the surface's own coordinates.
 *
 * The pixels come from [GlassBackdrop.backdrop] — one shared capture per frame, frosted and
 * saturated once for every surface (the `GlassBackdropGroup` idea from `liquid_glass_widgets`, the
 * Flutter reference recorded in the project memory). A surface therefore pays only for its mapping,
 * never for a capture of its own, and what shows through a card is the wallpaper, the other cards
 * and the scrolling text that are behind it *at this moment*.
 *
 * The mapping is in window coordinates ([GlassMapping]'s rule): the backdrop belongs to the screen,
 * so it does not travel with the card while the page scrolls. Inverting that is what makes a card
 * look like a picture is glued to it.
 */
internal object LensBackdrop {
    /** Snapshot width in pixels; the upscale from here is part of the frost. */
    private const val SNAPSHOT_WIDTH = 360f

    data class Key(
        val revision: Int, val windowX: Int, val windowY: Int,
        val width: Int, val height: Int, val blur: Int, val pad: Int, val scaleBits: Int,
    )

    /** One cut of the shared backdrop for the CPU renderer (pre-Android-13). */
    class Cut(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        /** Surface top-left inside the cut, in cut pixels. */
        val originX: Float,
        val originY: Float,
    )

    class Tile(
        /** Identity-mapped: the lens shader does the `canvas * scale + offset` conversion itself. */
        val shader: BitmapShader,
        /** Backdrop pixel of the surface's own top-left corner. */
        val originX: Float,
        val originY: Float,
        /** `backdropPixel = canvas * scale + offset`, in the surface's canvas space. */
        val offsetX: Float,
        val offsetY: Float,
        val scale: Float,
        private val provider: () -> Cut?,
    ) {
        private var prepared: Cut? = null
        fun cut(): Cut? = prepared ?: provider().also { prepared = it }
    }

    class Cache {
        var key: Key? = null
        var tile: Tile? = null
        fun clear() { key = null; tile = null }
    }

    /**
     * Maps the shared backdrop of the window under [rect] (the surface's own bounds).
     *
     * [padLocal] only affects the CPU cut: the outward refraction needs neighbouring pixels to pull
     * in.
     */
    fun prepare(
        owner: View?,
        scene: WallpaperSurface?,
        rect: RectF,
        blur: Int,
        padLocal: Float,
        cache: Cache,
    ): Tile? {
        if (owner == null || scene == null) return null
        val width = rect.width()
        val height = rect.height()
        if (width < 2f || height < 2f || scene.width <= 0 || scene.height <= 0) return null
        // One capture of the whole window per frame, frosted and saturated once for every surface
        // (the `GlassBackdropGroup` idea from `liquid_glass_widgets`). A surface only pays for its
        // own mapping, and the frost is what makes the material read as glass instead of a
        // translucent panel.
        val live = GlassBackdrop.backdrop(scene, SNAPSHOT_WIDTH, blur.coerceIn(2, 6)) ?: return null
        val scale = live.scale
        if (scale <= 0f) return null

        val ownerPosition = IntArray(2)
        owner.getLocationInWindow(ownerPosition)
        val scenePosition = IntArray(2)
        scene.getLocationInWindow(scenePosition)
        val windowX = ownerPosition[0] + rect.left.toInt()
        val windowY = ownerPosition[1] + rect.top.toInt()
        val pad = max(1f, padLocal)
        val key = Key(
            GlassBackdrop.revision, windowX, windowY,
            width.roundToInt(), height.roundToInt(), blur, pad.roundToInt(),
            (scale * 10000f).roundToInt(),
        )
        cache.key?.let { if (it == key) return cache.tile }

        val bitmap = live.bitmap
        val originX = (windowX - scenePosition[0]) * scale
        val originY = (windowY - scenePosition[1]) * scale
        // No local matrix: AGSL ignores an input shader's matrix, so the mapping travels as
        // uniforms instead (see [LensShader]).
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val offsetX = originX - rect.left * scale
        val offsetY = originY - rect.top * scale
        val tile = Tile(shader, originX, originY, offsetX, offsetY, scale) {
            cut(bitmap, originX, originY, width, height, pad, scale)
        }
        cache.key = key
        cache.tile = tile
        return tile
    }

    private fun cut(
        bitmap: Bitmap, originX: Float, originY: Float,
        width: Float, height: Float, pad: Float, scale: Float,
    ): Cut? {
        if (bitmap.isRecycled) return null
        val x0 = (originX - pad * scale).toInt().coerceIn(0, bitmap.width - 1)
        val y0 = (originY - pad * scale).toInt().coerceIn(0, bitmap.height - 1)
        val x1 = (originX + (width + pad) * scale).toInt().coerceIn(x0 + 1, bitmap.width)
        val y1 = (originY + (height + pad) * scale).toInt().coerceIn(y0 + 1, bitmap.height)
        val w = x1 - x0
        val h = y1 - y0
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, x0, y0, w, h)
        return Cut(pixels, w, h, originX - x0, originY - y0)
    }
}
