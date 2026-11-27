package com.bilipnp.app.ui.nativeui

import kotlin.math.max
import kotlin.math.min

/** Bounded, separable blur for opaque wallpaper snapshots; no platform or RenderScript dependency. */
internal object WallpaperPixels {
    fun blur(source: IntArray, width: Int, height: Int, radius: Int): IntArray {
        require(width > 0 && height > 0 && source.size == width * height)
        if (radius <= 0) return source.copyOf()
        val r = radius.coerceAtMost(48)
        var src = source.copyOf()
        var dst = IntArray(src.size)
        repeat(3) {
            pass(src, dst, width, height, r, true)
            val swap = src; src = dst; dst = swap
            pass(src, dst, width, height, r, false)
            val swap2 = src; src = dst; dst = swap2
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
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

    /** Smooth, zero-centre edge displacement used by the pre-Android-13 lens renderer. */
    fun lensOffset(distance: Float, edge: Float, strength: Float): Float {
        if (edge <= 0f || strength <= 0f) return 0f
        val t = (1f - distance.coerceAtLeast(0f) / edge).coerceIn(0f, 1f)
        return strength * t * t * (3f - 2f * t)
    }
}
