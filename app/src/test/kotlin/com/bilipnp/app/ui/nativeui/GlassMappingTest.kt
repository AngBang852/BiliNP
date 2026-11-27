package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A glass surface is a window onto the screen, not an image pasted on the view. These tests pin the
 * window-space mapping so a card can never again drag its backdrop along while the page scrolls.
 */
class GlassMappingTest {
    private val sceneW = 1440
    private val sceneH = 3088
    private val bitmapW = 900
    private val bitmapH = 1930

    /** Bitmap row sampled by a surface at [windowY] showing its own pixel [local]. */
    private fun sample(windowY: Int, local: Int) =
        GlassMapping.toBitmap(windowY, 0, sceneH, bitmapH) +
            local * GlassMapping.factor(sceneH, bitmapH)

    @Test
    fun `backdrop bitmap per scene pixel`() {
        assertEquals(0.625f, GlassMapping.factor(sceneW, bitmapW), 0.0001f)
        assertEquals(1f, GlassMapping.factor(0, bitmapW), 0.0001f)
        assertEquals(0f, GlassMapping.toBitmap(500, 0, 0, bitmapH), 0.0001f)
    }

    @Test
    fun `scene coordinate maps into the bitmap`() {
        assertEquals(1000f * bitmapH / sceneH, GlassMapping.toBitmap(1000, 0, sceneH, bitmapH), 0.01f)
    }

    @Test
    fun `what a surface shows depends on the window position and not on the surface`() {
        // Two different cards over the same screen row must show the same backdrop pixel.
        assertEquals(sample(700, 240), sample(500, 440), 0.01f)
        assertTrue(sample(900, 0) > sample(700, 0))
    }

    @Test
    fun `scrolling reveals further down a fixed backdrop`() {
        val shift = GlassMapping.toBitmap(1400, 0, sceneH, bitmapH) -
            GlassMapping.toBitmap(1200, 0, sceneH, bitmapH)
        // A 200 px scroll reveals exactly 200 px further down the image; a pasted image would
        // instead drag its own pixels along with the view.
        assertEquals(200f * bitmapH / sceneH, shift, 0.01f)
        assertTrue(shift > 0f)
    }
}