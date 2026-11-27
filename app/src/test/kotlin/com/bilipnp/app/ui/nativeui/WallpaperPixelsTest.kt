package com.bilipnp.app.ui.nativeui

import org.junit.Assert.*
import org.junit.Test

class WallpaperPixelsTest {
    @Test fun zeroBlurPreservesPixelsAndDoesNotAlias() {
        val a = intArrayOf(0xff123456.toInt(), 0xffabcdef.toInt())
        val b = WallpaperPixels.blur(a, 2, 1, 0)
        assertArrayEquals(a, b); assertNotSame(a, b)
    }
    @Test fun solidImageStaysSolidAtLargeRadius() {
        val a = IntArray(20) { 0xff4287cd.toInt() }
        assertArrayEquals(a, WallpaperPixels.blur(a, 5, 4, 40))
    }
    @Test fun checkerboardIsActuallyBlurred() {
        val a = IntArray(25) { if (it % 2 == 0) -1 else 0xff000000.toInt() }
        val result = WallpaperPixels.blur(a, 5, 5, 2)
        assertTrue((result[12] and 255) in 50..205)
        assertTrue(result.all { it ushr 24 == 255 })
    }
    @Test fun blurIsSymmetric() {
        val a = IntArray(25) { if (it == 12) -1 else 0xff000000.toInt() }
        val b = WallpaperPixels.blur(a, 5, 5, 1)
        assertEquals(b[1], b[3]); assertEquals(b[5], b[9]); assertEquals(b[0], b[24])
    }
    @Test fun singlePixelNeverOverruns() {
        assertArrayEquals(intArrayOf(-1), WallpaperPixels.blur(intArrayOf(-1), 1, 1, 100))
    }
    @Test(expected = IllegalArgumentException::class) fun invalidShapeIsRejected() {
        WallpaperPixels.blur(intArrayOf(1), 2, 3, 2)
    }
    @Test fun zeroRefractionAndZeroEdgeAreIdentity() {
        assertEquals(0f, WallpaperPixels.lensOffset(0f, 22f, 0f), 0f)
        assertEquals(0f, WallpaperPixels.lensOffset(0f, 0f, 32f), 0f)
    }
    @Test fun lensChangesOnlyTheEdgeBand() {
        assertEquals(32f, WallpaperPixels.lensOffset(0f, 22f, 32f), 0.001f)
        assertEquals(16f, WallpaperPixels.lensOffset(11f, 22f, 32f), 0.001f)
        assertEquals(0f, WallpaperPixels.lensOffset(30f, 22f, 32f), 0f)
    }
}
