package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义字幕样式的纯逻辑测试。
 *
 * 2026-10-31 改版：字号 / 描边宽度 / 偏移 / 颜色改成「开关 + 拖动条（或色盘）」，
 * 并新增阴影 —— 本文件的档位相关断言随之一并重写。
 */
class SubtitleStylePolicyTest {

    // ---- 颜色解析 --------------------------------------------------------------

    @Test
    fun `parseColor accepts the documented forms`() {
        assertEquals(0xFFFFD700.toInt(), SubtitleStylePolicy.parseColor("#FFFFD700"))
        assertEquals(0xFFFFD700.toInt(), SubtitleStylePolicy.parseColor("FFFFD700"))
        assertEquals(0xFFFFD700.toInt(), SubtitleStylePolicy.parseColor("0xFFFFD700"))
        assertEquals(0xFFFFD700.toInt(), SubtitleStylePolicy.parseColor("#ffd700"))
        assertEquals(0x80FF0000.toInt(), SubtitleStylePolicy.parseColor("#80FF0000"))
        // 6 位一律补 FF 不透明前缀
        assertEquals(0xFF12AB34.toInt(), SubtitleStylePolicy.parseColor("#12AB34"))
    }

    @Test
    fun `parseColor rejects junk`() {
        assertNull(SubtitleStylePolicy.parseColor(null))
        assertNull(SubtitleStylePolicy.parseColor(""))
        assertNull(SubtitleStylePolicy.parseColor("   "))
        assertNull(SubtitleStylePolicy.parseColor("#FFF"))
        assertNull(SubtitleStylePolicy.parseColor("#GGGGGG"))
        assertNull(SubtitleStylePolicy.parseColor("#FFFFD70000"))
        assertNull(SubtitleStylePolicy.parseColor("red"))
    }

    @Test
    fun `formatColor round trips`() {
        assertEquals("#FFFFD700", SubtitleStylePolicy.formatColor(0xFFFFD700.toInt()))
        assertEquals("#80FF0000", SubtitleStylePolicy.formatColor(0x80FF0000.toInt()))
        assertEquals("#00000000", SubtitleStylePolicy.formatColor(0))
        assertEquals("", SubtitleStylePolicy.colorText(null))
        assertEquals("#FFFFD700", SubtitleStylePolicy.colorText(0xFFFFD700.toInt()))
    }

    // ---- 夹紧与解析 ------------------------------------------------------------

    @Test
    fun `clamps keep values inside their ranges`() {
        assertEquals(0, SubtitleStylePolicy.clampFontSize(-5))
        assertEquals(SubtitleStylePolicy.MAX_FONT_SIZE_SP, SubtitleStylePolicy.clampFontSize(9999))
        assertEquals(20, SubtitleStylePolicy.clampFontSize(20))

        assertEquals(0f, SubtitleStylePolicy.clampStrokeWidth(-1f), 0f)
        assertEquals(SubtitleStylePolicy.MAX_STROKE_WIDTH, SubtitleStylePolicy.clampStrokeWidth(99f), 0f)
        assertEquals(1.5f, SubtitleStylePolicy.clampStrokeWidth(1.5f), 0f)

        assertEquals(-SubtitleStylePolicy.MAX_OFFSET_DP, SubtitleStylePolicy.clampOffset(-9999))
        assertEquals(SubtitleStylePolicy.MAX_OFFSET_DP, SubtitleStylePolicy.clampOffset(9999))
    }

    @Test
    fun `parseFloat treats NaN and Inf as no override`() {
        // NaN 必须被挡：一路进到 paint.setStrokeWidth 会让描边整个消失
        assertEquals(0f, SubtitleStylePolicy.parseFloat("NaN"), 0f)
        assertEquals(0f, SubtitleStylePolicy.parseFloat("Infinity"), 0f)
        assertEquals(0f, SubtitleStylePolicy.parseFloat(""), 0f)
        assertEquals(0f, SubtitleStylePolicy.parseFloat(null), 0f)
        assertEquals(1.5f, SubtitleStylePolicy.parseFloat("1,5"), 0f)
        assertEquals(2f, SubtitleStylePolicy.parseFloat(" 2 "), 0f)
    }

    @Test
    fun `trimFloat drops the trailing dot zero`() {
        assertEquals("2", SubtitleStylePolicy.trimFloat(2.0f))
        assertEquals("1.5", SubtitleStylePolicy.trimFloat(1.5f))
        assertEquals("0.5", SubtitleStylePolicy.trimFloat(0.5f))
    }

    // ---- 字体路径收敛 ----------------------------------------------------------

    @Test
    fun `fontPathAllowed keeps the value domain tight`() {
        assertTrue(SubtitleStylePolicy.fontPathAllowed("/sdcard/fonts/a.ttf"))
        assertTrue(SubtitleStylePolicy.fontPathAllowed("/storage/emulated/0/Android/data/x/fonts/f.otf"))
        assertTrue(SubtitleStylePolicy.fontPathAllowed("/storage/self/primary/f.ttc"))
        // 非字体扩展名 / 越界目录 / 目录遍历 一律拒绝
        assertFalse(SubtitleStylePolicy.fontPathAllowed("/sdcard/fonts/a.txt"))
        assertFalse(SubtitleStylePolicy.fontPathAllowed("/data/data/tv.danmaku.bili/a.ttf"))
        assertFalse(SubtitleStylePolicy.fontPathAllowed("/sdcard/../data/a.ttf"))
        assertFalse(SubtitleStylePolicy.fontPathAllowed(""))
        assertFalse(SubtitleStylePolicy.fontPathAllowed(null))
        assertFalse(SubtitleStylePolicy.fontPathAllowed("/sdcard/" + "x".repeat(400) + ".ttf"))
    }

    @Test
    fun `normalizeFontPath returns empty for nonexistent files`() {
        // 单测跑在桌面 JVM 上，/sdcard 不存在 ⇒ 一律降级成「不覆盖」
        assertEquals("", SubtitleStylePolicy.normalizeFontPath("/sdcard/fonts/nope.ttf"))
        assertEquals("", SubtitleStylePolicy.normalizeFontPath(""))
    }

    // ---- 拖动条 / 调色板（2026-10-31 改版） -------------------------------------

    @Test
    fun `every fallback tier survives the parser`() {
        for (v in SubtitleStylePolicy.fontValues()) {
            assertEquals("字号档 $v 不该被夹", v.toString().toInt(),
                SubtitleStylePolicy.clampFontSize(v.toString().toInt()))
        }
        for (v in SubtitleStylePolicy.strokeValues()) {
            assertEquals("描边档 $v 不该被夹", v.toString().toFloat(),
                SubtitleStylePolicy.clampStrokeWidth(v.toString().toFloat()), 0.0001f)
        }
        for (v in SubtitleStylePolicy.offsetValues()) {
            assertEquals("偏移档 $v 不该被夹", v.toString().toInt(),
                SubtitleStylePolicy.clampOffset(v.toString().toInt()))
        }
        for (hex in SubtitleStylePolicy.PALETTE) {
            val argb = SubtitleStylePolicy.parseColor(hex)
            assertNotNull("调色板 $hex 必须能解析", argb)
            assertEquals("调色板 $hex 必须是不透明色", 0xFF, (argb!! ushr 24) and 0xFF)
        }
    }

    @Test
    fun `fallback labels mirror values`() {
        val pairs = listOf(
            SubtitleStylePolicy.fontValues() to SubtitleStylePolicy.fontLabels(),
            SubtitleStylePolicy.strokeValues() to SubtitleStylePolicy.strokeLabels(),
            SubtitleStylePolicy.offsetValues() to SubtitleStylePolicy.offsetLabels(),
        )
        for ((values, labels) in pairs) {
            assertEquals("档位与标签必须一一对应", values.size, labels.size)
            val texts = labels.map { it.toString() }
            for (t in texts) assertTrue("档位标签不能为空", t.isNotEmpty())
            assertEquals("档位标签不许重复", texts.size, texts.toSet().size)
        }
    }

    @Test
    fun `slider ranges are consistent with the clamps`() {
        assertTrue(SubtitleStylePolicy.FONT_SIZE_MIN in 1..SubtitleStylePolicy.MAX_FONT_SIZE_SP)
        assertTrue(SubtitleStylePolicy.FONT_SIZE_MAX <= SubtitleStylePolicy.MAX_FONT_SIZE_SP)
        assertEquals(SubtitleStylePolicy.FONT_SIZE_MAX,
            SubtitleStylePolicy.clampFontSize(SubtitleStylePolicy.FONT_SIZE_MAX))
        val minW = SubtitleStylePolicy.tenthsToWidth(SubtitleStylePolicy.STROKE_TENTHS_MIN).toFloat()
        val maxW = SubtitleStylePolicy.tenthsToWidth(SubtitleStylePolicy.STROKE_TENTHS_MAX).toFloat()
        assertEquals(minW, SubtitleStylePolicy.clampStrokeWidth(minW), 0.0001f)
        assertEquals(maxW, SubtitleStylePolicy.clampStrokeWidth(maxW), 0.0001f)
        assertTrue(maxW <= SubtitleStylePolicy.MAX_STROKE_WIDTH)
        assertEquals(SubtitleStylePolicy.OFFSET_MIN, SubtitleStylePolicy.clampOffset(SubtitleStylePolicy.OFFSET_MIN))
        assertEquals(SubtitleStylePolicy.OFFSET_MAX, SubtitleStylePolicy.clampOffset(SubtitleStylePolicy.OFFSET_MAX))
    }

    @Test
    fun `tenths and halves round trip`() {
        assertEquals("0.5", SubtitleStylePolicy.tenthsToWidth(5))
        assertEquals("2", SubtitleStylePolicy.tenthsToWidth(20))
        assertEquals(5, SubtitleStylePolicy.widthToTenths("0.5"))
        assertEquals(20, SubtitleStylePolicy.widthToTenths("2"))
        // 越界一律夹到区间内（拖到底不能写出非法值）
        assertEquals(SubtitleStylePolicy.STROKE_TENTHS_MIN, SubtitleStylePolicy.widthToTenths("0"))
        assertEquals(SubtitleStylePolicy.STROKE_TENTHS_MAX, SubtitleStylePolicy.widthToTenths("99"))
        assertEquals("2", SubtitleStylePolicy.tenthsToRadius(20))
        assertEquals(20, SubtitleStylePolicy.radiusToTenths("2"))
        assertEquals(SubtitleStylePolicy.SHADOW_TENTHS_MIN, SubtitleStylePolicy.radiusToTenths("0"))
        assertEquals(SubtitleStylePolicy.SHADOW_TENTHS_MAX, SubtitleStylePolicy.radiusToTenths("99"))
    }

    @Test
    fun `hsv conversion produces opaque hex`() {
        assertEquals("#FFFF0000", SubtitleStylePolicy.hsvToHex(0f, 1f, 1f))
        assertEquals("#FF00FF00", SubtitleStylePolicy.hsvToHex(120f, 1f, 1f))
        assertEquals("#FF0000FF", SubtitleStylePolicy.hsvToHex(240f, 1f, 1f))
        assertEquals("#FF000000", SubtitleStylePolicy.hsvToHex(0f, 0f, 0f))
        assertEquals("#FFFFFFFF", SubtitleStylePolicy.hsvToHex(0f, 0f, 1f))
        // 色盘回写的值必须能被 parseColor 解析
        for (h in 0 until 360 step 17) {
            val hex = SubtitleStylePolicy.hsvToHex(h.toFloat(), 0.6f, 0.8f)
            assertNotNull("h=$h 的色盘结果必须可解析：$hex", SubtitleStylePolicy.parseColor(hex))
        }
    }

    @Test
    fun `isCustomColor only flags values outside the palette`() {
        assertFalse(SubtitleStylePolicy.isCustomColor(""))
        assertFalse(SubtitleStylePolicy.isCustomColor(null))
        for (p in SubtitleStylePolicy.PALETTE) {
            assertFalse("调色板内的值不算自定义：$p", SubtitleStylePolicy.isCustomColor(p))
        }
        assertTrue(SubtitleStylePolicy.isCustomColor("#FF123456"))
    }

    // ---- resolve 的接线 --------------------------------------------------------

    @Test
    fun `resolve wires every raw value through the clamps`() {
        val s = SubtitleStylePolicy.resolve(
            enabled = true,
            fontSizeSp = 9999,
            fontSizeLandscapeSp = -3,
            strokeWidthRaw = "99",
            bold = true,
            fillColorRaw = "#00FF00",
            strokeColorRaw = "junk",
            removeBackground = true,
            offsetDp = -9999,
            fontPathRaw = "/definitely/not/here/x.ttf",
        )
        assertEquals(SubtitleStylePolicy.MAX_FONT_SIZE_SP, s.fontSizeSp)
        assertEquals(0, s.fontSizeLandscapeSp)
        assertEquals(SubtitleStylePolicy.MAX_STROKE_WIDTH, s.strokeWidth, 0.0f)
        assertEquals(0xFF00FF00.toInt(), s.fillColorArgb)
        assertNull("非法描边色 = 不覆盖", s.strokeColorArgb)
        assertEquals(-SubtitleStylePolicy.MAX_OFFSET_DP, s.offsetDp)
        assertEquals("不存在的字体路径必须降级成空", "", s.fontPath)
        assertTrue(s.touchesCanvas)
        assertTrue(s.skipsBackground)
        assertTrue(s.touchesOffset)
    }

    @Test
    fun `per item switches fold into no-override`() {
        val off = SubtitleStylePolicy.resolve(
            enabled = true,
            fontSizeSp = 40, fontSizeLandscapeSp = 40,
            strokeWidthRaw = "2", bold = true,
            fillColorRaw = "#FFFFD700", strokeColorRaw = "#FF000000",
            removeBackground = true, offsetDp = 30, fontPathRaw = "",
            fontOn = false, fontLandOn = false, strokeOn = false,
            fillOn = false, strokeColorOn = false, offsetOn = false,
        )
        assertEquals(0, off.fontSizeSp)
        assertEquals(0, off.fontSizeLandscapeSp)
        assertEquals(0f, off.strokeWidth, 0.0f)
        assertNull(off.fillColorArgb)
        assertNull(off.strokeColorArgb)
        assertEquals(0, off.offsetDp)
        assertTrue("开关不管的两项照旧生效", off.bold)
        assertTrue(off.removeBackground)

        val on = SubtitleStylePolicy.resolve(
            enabled = true,
            fontSizeSp = 40, fontSizeLandscapeSp = 40,
            strokeWidthRaw = "2", bold = false,
            fillColorRaw = "#FFFFD700", strokeColorRaw = "#FF000000",
            removeBackground = false, offsetDp = 30, fontPathRaw = "",
            fontOn = true, fontLandOn = true, strokeOn = true,
            fillOn = true, strokeColorOn = true, offsetOn = true,
        )
        assertEquals(40, on.fontSizeSp)
        assertEquals(2.0f, on.strokeWidth, 0.0001f)
        assertEquals(0xFFFFD700.toInt(), on.fillColorArgb)
        assertEquals(30, on.offsetDp)
    }

    @Test
    fun `shadow only applies when enabled and radius positive`() {
        val on = SubtitleStylePolicy.resolve(
            enabled = true, fontSizeSp = 0, fontSizeLandscapeSp = 0, strokeWidthRaw = "0",
            bold = false, fillColorRaw = "", strokeColorRaw = "", removeBackground = false,
            offsetDp = 0, fontPathRaw = "", shadow = true, shadowRadiusRaw = "3",
        )
        assertTrue(on.shadow)
        assertEquals(3f, on.shadowRadius, 0.0001f)
        assertTrue("开了阴影就得装画笔钩子", on.touchesCanvas)

        val off = SubtitleStylePolicy.resolve(
            enabled = true, fontSizeSp = 0, fontSizeLandscapeSp = 0, strokeWidthRaw = "0",
            bold = false, fillColorRaw = "", strokeColorRaw = "", removeBackground = false,
            offsetDp = 0, fontPathRaw = "", shadow = false, shadowRadiusRaw = "3",
        )
        assertFalse(off.shadow)
        assertEquals(0f, off.shadowRadius, 0.0f)

        val clamped = SubtitleStylePolicy.resolve(
            enabled = true, fontSizeSp = 0, fontSizeLandscapeSp = 0, strokeWidthRaw = "0",
            bold = false, fillColorRaw = "", strokeColorRaw = "", removeBackground = false,
            offsetDp = 0, fontPathRaw = "", shadow = true, shadowRadiusRaw = "99",
        )
        assertEquals(SubtitleStylePolicy.MAX_SHADOW_RADIUS, clamped.shadowRadius, 0.0001f)
    }

    // ---- 摘要与指纹 ------------------------------------------------------------

    @Test
    fun `describe reports every configured field`() {
        assertEquals("未启用", SubtitleStylePolicy.describe(SubtitleStylePolicy.Style()))
        assertEquals(
            "已启用但未设置任何样式",
            SubtitleStylePolicy.describe(SubtitleStylePolicy.Style(enabled = true)),
        )
        val text = SubtitleStylePolicy.describe(
            SubtitleStylePolicy.Style(
                enabled = true, fontSizeSp = 32, strokeWidth = 2f, bold = true,
                fillColorArgb = 0xFFFFD700.toInt(), offsetDp = 20, shadow = true, shadowRadius = 3f,
            ),
        )
        assertTrue(text, text.contains("竖屏 32sp"))
        assertTrue(text, text.contains("描边宽 2"))
        assertTrue(text, text.contains("粗体"))
        assertTrue(text, text.contains("阴影 3"))
    }

    @Test
    fun `token changes when any value changes`() {
        val base = SubtitleStylePolicy.Style(enabled = true, fontSizeSp = 32)
        val same = SubtitleStylePolicy.Style(enabled = true, fontSizeSp = 32)
        assertEquals(base.token, same.token)
        // 阴影参与指纹（否则改了阴影不会重建 StaticLayout）
        assertTrue(base.token != base.copy(shadow = true, shadowRadius = 2f).token)
        assertTrue(base.token != base.copy(strokeWidth = 2f).token)
        assertTrue(base.token != base.copy(offsetDp = 10).token)
    }

    @Test
    fun `fontSizeFor prefers the landscape tier`() {
        val s = SubtitleStylePolicy.Style(enabled = true, fontSizeSp = 32, fontSizeLandscapeSp = 40)
        assertEquals(32, s.fontSizeFor(landscape = false))
        assertEquals(40, s.fontSizeFor(landscape = true))
        // 横屏档缺失时回落竖屏档
        val only = SubtitleStylePolicy.Style(enabled = true, fontSizeSp = 32)
        assertEquals(32, only.fontSizeFor(landscape = true))
    }

    // ---- 站点登记常量 ----------------------------------------------------------

    @Test
    fun `site id and signatures are stable`() {
        assertEquals(48, SubtitleStylePolicy.SITE)
        assertEquals("com.bilibili.cron.Canvas", SubtitleStylePolicy.CANVAS_CLASS)
        assertEquals("measureTextImpl", SubtitleStylePolicy.METHOD_MEASURE_TEXT_IMPL)
        assertEquals("drawText", SubtitleStylePolicy.METHOD_DRAW_TEXT)
        assertEquals("drawPath", SubtitleStylePolicy.METHOD_DRAW_PATH)
        assertEquals("setPaint", SubtitleStylePolicy.METHOD_SET_PAINT)
        assertEquals("setBottomMargin", SubtitleStylePolicy.METHOD_SET_BOTTOM_MARGIN)
        val sigs = listOf(
            SubtitleStylePolicy.SIG_MEASURE, SubtitleStylePolicy.SIG_SET_PAINT,
            SubtitleStylePolicy.SIG_DRAW_TEXT, SubtitleStylePolicy.SIG_DRAW_PATH,
            SubtitleStylePolicy.SIG_OFFSET_RECEIVE, SubtitleStylePolicy.SIG_OFFSET_SEND,
        )
        assertEquals("签名不许重名", sigs.size, sigs.toSet().size)
        for (sig in sigs) assertTrue("签名必须带 site 前缀：$sig", sig.startsWith("roam.subtitle_style("))
    }
}
