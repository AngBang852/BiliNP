package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「自定义主题色」派生公式的单测（2026-11-05）。
 *
 * 公式来自上游 `CustomThemePatch#generateColorArray`（`_upstream/brx_src/integrations/.../patches/CustomThemePatch.kt`）：
 * ```
 * colors[0] = primary
 * colors[1] = HSV 亮度 -20%
 * colors[2] = HSV 亮度 +10%
 * colors[3] = 0xFFFFFF and colors[1] or 0xB4000000
 * ```
 * 这里锁「相对关系」，不锁具体色值（HSVToColor 的实现由平台决定）。
 */
class ThemeColorDeriveTest {

    private val pink = 0xFFFB7299.toInt()   // 哔哩粉

    @Test
    fun `slot zero is the primary colour itself`() {
        assertEquals(pink, ThemeColorFeature.deriveColors(pink)[0])
    }

    @Test
    fun `slot one is darker than primary`() {
        val out = ThemeColorFeature.deriveColors(pink)
        val l0 = luminance(out[0])
        val l1 = luminance(out[1])
        assertTrue("slot1 应更暗：$l1 < $l0", l1 < l0)
    }

    @Test
    fun `slot two is brighter than primary`() {
        val out = ThemeColorFeature.deriveColors(pink)
        val l0 = luminance(out[0])
        val l2 = luminance(out[2])
        assertTrue("slot2 应更亮：$l2 > $l0", l2 > l0)
    }

    @Test
    fun `slot three is translucent version of slot one`() {
        val out = ThemeColorFeature.deriveColors(pink)
        val alpha = (out[3] ushr 24) and 0xFF
        val rgb3 = out[3] and 0xFFFFFF
        val rgb1 = out[1] and 0xFFFFFF
        assertEquals(0xB4, alpha)
        assertEquals(rgb1, rgb3)
    }

    @Test
    fun `slot mapping matches getter order`() {
        assertEquals(0, ThemeColorFeature.slotOf("d"))
        assertEquals(1, ThemeColorFeature.slotOf("e"))
        assertEquals(2, ThemeColorFeature.slotOf("f"))
        assertEquals(3, ThemeColorFeature.slotOf("g"))
    }

    @Test
    fun `pure kotlin hsv round trip`() {
        val (h, s, v) = ThemeColorFeature.rgbToHsv(pink)
        val back = ThemeColorFeature.hsvToRgb(h, s, v)
        assertEquals(pink and 0xFFFFFF, back and 0xFFFFFF)
    }

    /** 用被测代码自己的 HSV 换算读亮度（JVM 单测里 android.graphics.Color 是桩）。 */
    private fun luminance(color: Int): Float = ThemeColorFeature.rgbToHsv(color).third
}
