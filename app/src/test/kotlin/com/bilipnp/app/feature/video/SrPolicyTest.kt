package com.bilipnp.app.feature.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 视频超分的**纯逻辑**单测（不依赖 Android 运行时、不碰 GL）。
 *
 * 覆盖三块：档位解析、目标尺寸计算、单帧闸门。这三块出错的后果分别是
 * 「选了 4K 却按屏幕跑」「选 4K 结果反而变小变糊」「HDR 片源被锐化成怪色」，
 * 都能在没有设备的情况下测出来。
 */
class SrPolicyTest {

    // ---- 档位解析 ------------------------------------------------------------

    @Test
    fun `parseTarget accepts the four documented tiers`() {
        assertEquals("native", SrPolicy.parseTarget("native"))
        assertEquals("1080", SrPolicy.parseTarget("1080"))
        assertEquals("1440", SrPolicy.parseTarget("1440"))
        assertEquals("2160", SrPolicy.parseTarget("2160"))
    }

    @Test
    fun `parseTarget falls back to native on garbage`() {
        assertEquals("native", SrPolicy.parseTarget(""))
        assertEquals("native", SrPolicy.parseTarget(null))
        assertEquals("native", SrPolicy.parseTarget("8k"))
        assertEquals("native", SrPolicy.parseTarget("3840"))
    }

    @Test
    fun `parseTarget is case and whitespace tolerant`() {
        assertEquals("2160", SrPolicy.parseTarget("  2160 "))
        assertEquals("native", SrPolicy.parseTarget(" NATIVE "))
    }

    @Test
    fun `default target is native`() {
    // 「默认手机实际分辨率」
        assertEquals("native", SrPolicy.DEFAULT_TARGET)
    }

    @Test
    fun `target long edge maps to real pixel widths`() {
        assertEquals(1920, SrPolicy.targetLongEdge("1080"))
        assertEquals(2560, SrPolicy.targetLongEdge("1440"))
        assertEquals(3840, SrPolicy.targetLongEdge("2160"))
        // native = 不做中间放大
        assertEquals(0, SrPolicy.targetLongEdge("native"))
        assertEquals(0, SrPolicy.targetLongEdge("garbage"))
    }

    // ---- 目标尺寸计算 --------------------------------------------------------

    @Test
    fun `native produces no intermediate buffer`() {
        // 本机横屏 3088x1440
        assertNull(SrPolicy.resolveTarget("native", 3088, 1440))
    }

    @Test
    fun `tiers below the screen long edge collapse to native`() {
        // 屏幕长边 3088：1080(1920) 与 2K(2560) 都低于它 ⇒ 不放大，等同 native
        assertNull(SrPolicy.resolveTarget("1080", 3088, 1440))
        assertNull(SrPolicy.resolveTarget("1440", 3088, 1440))
    }

    @Test
    fun `4k tier produces a supersampled buffer on this panel`() {
        val t = SrPolicy.resolveTarget("2160", 3088, 1440)
        // 3840 / 3088 ≈ 1.2435
        assertTrue("应产生中间缓冲", t != null)
        assertEquals(3840, t!![0])
        // 1440 * 1.2435 ≈ 1790
        assertTrue("高度应同比放大", t[1] > 1440)
    }

    @Test
    fun `4k tier from the video rect stays 16 by 9`() {
        // 竖屏播放时实际视频矩形是 mDisplayRect=1440x810，不是整窗 1440x2910；
        // 按视频矩形算 4K 档应得到 3840x2160，而不是 1900x3840 的竖屏缓冲。
        val t = SrPolicy.resolveTarget("2160", 1440, 810)
        assertTrue("应产生中间缓冲", t != null)
        assertEquals(3840, t!![0])
        assertEquals(2160, t[1])
    }

    @Test
    fun `on a 1080p surface the 2k tier does supersample`() {
        // 1080p 屏幕长边 1920：2K(2560) 高于它 ⇒ 应产生 2560 宽的中间缓冲
        val t = SrPolicy.resolveTarget("1440", 1920, 1080)
        assertTrue(t != null)
        assertEquals(2560, t!![0])
        assertEquals(1440, t[1])
    }

    @Test
    fun `degenerate surface size yields null instead of crashing`() {
        assertNull(SrPolicy.resolveTarget("2160", 0, 0))
        assertNull(SrPolicy.resolveTarget("2160", -1, 1440))
    }

    // ---- 闸门 ----------------------------------------------------------------

    @Test
    fun `gate off when switch closed`() {
        assertEquals(
            SrPolicy.Gate.OFF,
            SrPolicy.gate(enabled = false, hdr = false, surfaceW = 3088, surfaceH = 1440),
        )
    }

    @Test
    fun `gate skips hdr before size check`() {
        assertEquals(
            SrPolicy.Gate.HDR,
            SrPolicy.gate(enabled = true, hdr = true, surfaceW = 3088, surfaceH = 1440),
        )
    }

    @Test
    fun `gate rejects unknown surface size`() {
        assertEquals(
            SrPolicy.Gate.NO_SIZE,
            SrPolicy.gate(enabled = true, hdr = false, surfaceW = 0, surfaceH = 0),
        )
    }

    @Test
    fun `gate applies on a valid surface`() {
        assertEquals(
            SrPolicy.Gate.APPLY,
            SrPolicy.gate(enabled = true, hdr = false, surfaceW = 3088, surfaceH = 1440),
        )
    }

    @Test
    fun `gate applying flag only true for apply`() {
        assertTrue(SrPolicy.Gate.APPLY.applying)
        for (g in SrPolicy.Gate.values()) {
            if (g != SrPolicy.Gate.APPLY) assertTrue("$g 不该是 applying", !g.applying)
        }
    }

    // ---- 文案 ----------------------------------------------------------------

    @Test
    fun `labelOf resolves every tier and falls back to first`() {
        assertEquals(
            "跟随屏幕（默认）",
            SrPolicy.labelOf(SrPolicy.TARGET_VALUES, SrPolicy.TARGET_LABELS, "native"),
        )
        assertEquals(
            "4K",
            SrPolicy.labelOf(SrPolicy.TARGET_VALUES, SrPolicy.TARGET_LABELS, "2160"),
        )
        assertEquals(
            "跟随屏幕（默认）",
            SrPolicy.labelOf(SrPolicy.TARGET_VALUES, SrPolicy.TARGET_LABELS, "没这个档"),
        )
    }

    @Test
    fun `labels and values have identical length`() {
        // 圆点行的文案与取值必须一一对应，错位会出现「选 2K 实际是 4K」
        assertEquals(SrPolicy.TARGET_LABELS.size, SrPolicy.TARGET_VALUES.size)
    }
}
