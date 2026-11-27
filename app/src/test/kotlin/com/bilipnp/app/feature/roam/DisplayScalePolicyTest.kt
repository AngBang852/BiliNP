package com.bilipnp.app.feature.roam

import android.util.DisplayMetrics
import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「调整显示大小」的纯逻辑单测（批次24）。
 *
 * 上游 `patches/DpiPatch.java#onCronSetDisplayDensity` 是编译期注入；7.4.0 没有宿主密度入口，
 * 本模块改钩框架 `Resources#getDisplayMetrics()`（见 [DisplayScalePolicy] 的 KDoc）。
 */
@Suppress("DEPRECATION") // scaledDensity 在新 SDK 被标 deprecated，测试里仍需断言它
class DisplayScalePolicyTest {

    /** 浮点乘法不是精确的：3.0f*0.85f = 2.5500002f，一律按 1e-3 容差比较。 */
    private fun near(expected: Float, actual: Float) {
        assertTrue("expected $expected but was $actual", kotlin.math.abs(expected - actual) < 1e-3f)
    }

    @Test
    fun `anchors are the framework ones`() {
        assertEquals(114, DisplayScalePolicy.SITE)
        assertEquals("roam.display.scale", Prefs.K_ROAM_DISPLAY_SCALE)
        assertEquals("1.0", DisplayScalePolicy.OFF)
        assertEquals("android.content.res.Resources", DisplayScalePolicy.HOST_RESOURCES)
        assertEquals("getDisplayMetrics", DisplayScalePolicy.METHOD_GET_DISPLAY_METRICS)
        assertTrue(DisplayScalePolicy.SIG, DisplayScalePolicy.SIG.contains("display_scale"))
        // 框架方法确实存在（本机 android.jar 的 Resources 上有它）
        val m = Class.forName(DisplayScalePolicy.HOST_RESOURCES)
            .getDeclaredMethod(DisplayScalePolicy.METHOD_GET_DISPLAY_METRICS)
        assertEquals(DisplayMetrics::class.java, m.returnType)
    }

    @Test
    fun `version note names the host facts`() {
        val note = DisplayScalePolicy.versionNote()
        assertTrue(note, note.contains("DpiPatch"))
        assertTrue(note, note.contains("onCronSetDisplayDensity"))
        assertTrue(note, note.contains("getDisplayMetrics"))
        assertTrue(note, note.contains("densityDpi"))
        assertTrue(note, note.contains("半装"))
    }

    @Test
    fun `choices and labels line up`() {
        assertEquals(DisplayScalePolicy.SCALES.size, DisplayScalePolicy.CHOICE_LABELS.size)
        assertEquals(DisplayScalePolicy.OFF, DisplayScalePolicy.SCALES[0].toString())
        assertTrue(DisplayScalePolicy.CHOICE_LABELS[0].toString().contains("关闭"))
        // 每一档都能解析成非 null（除关闭档）
        for (i in 1 until DisplayScalePolicy.SCALES.size) {
            val v = DisplayScalePolicy.parse(DisplayScalePolicy.SCALES[i].toString())
            assertTrue("档位 ${DisplayScalePolicy.SCALES[i]} 必须可解析", v != null)
        }
        assertNull(DisplayScalePolicy.parse(DisplayScalePolicy.OFF))
    }

    @Test
    fun `parse rejects junk off and out of range`() {
        assertNull(DisplayScalePolicy.parse(null))
        assertNull(DisplayScalePolicy.parse(""))
        assertNull(DisplayScalePolicy.parse("abc"))
        assertNull(DisplayScalePolicy.parse("0"))
        assertNull(DisplayScalePolicy.parse("0.0"))
        assertNull(DisplayScalePolicy.parse("-0.5"))
        assertNull("1.0 就是关闭档", DisplayScalePolicy.parse("1.0"))
        assertNull("1 与 1.0 等价", DisplayScalePolicy.parse("1"))
        assertEquals(0.85f, DisplayScalePolicy.parse("0.85") ?: 0f)
        assertEquals(1.25f, DisplayScalePolicy.parse(" 1.25 ") ?: 0f)
        // 越界会被夹取到上下限；夹取后等于 1.0 才算关闭
        assertEquals(1.5f, DisplayScalePolicy.parse("2.0") ?: 0f)
        assertEquals(0.75f, DisplayScalePolicy.parse("0.1") ?: 0f)
    }

    @Test
    fun `clamp keeps the scale inside the allowed window`() {
        assertEquals(DisplayScalePolicy.MIN_SCALE, DisplayScalePolicy.clamp(0.1f))
        assertEquals(DisplayScalePolicy.MAX_SCALE, DisplayScalePolicy.clamp(9f))
        assertEquals(1.15f, DisplayScalePolicy.clamp(1.15f))
    }

    @Test
    fun `scaled recomputes from the originals`() {
        val t = DisplayScalePolicy.scaled(3.0f, 3.0f, 480, 1.25f)
        near(3.75f, t[0])
        near(3.75f, t[1])
        assertEquals(600f, t[2])
        // 缩小
        val s = DisplayScalePolicy.scaled(3.0f, 3.0f, 480, 0.85f)
        near(2.55f, s[0])
        assertEquals(408f, s[2])
        // densityDpi 有下限保护
        val tiny = DisplayScalePolicy.scaled(1.0f, 1.0f, 80, 0.75f)
        assertEquals(DisplayScalePolicy.MIN_DENSITY_DPI.toFloat(), tiny[2])
    }

    @Test
    fun `apply is idempotent and restores on off`() {
        val metrics = DisplayMetrics()
        metrics.density = 3.0f
        metrics.scaledDensity = 3.0f
        metrics.densityDpi = 480

        DisplayScaleFeature.apply(metrics, 1.25f)
        near(3.75f, metrics.density)
        assertEquals(600, metrics.densityDpi)
        assertEquals(1, DisplayScaleFeature.trackedCount())

        // 再施加同一个比例：不叠加
        DisplayScaleFeature.apply(metrics, 1.25f)
        near(3.75f, metrics.density)

        // 换档：从原始值重算，而不是在 3.75 上再乘
        DisplayScaleFeature.apply(metrics, 1.15f)
        near(3.45f, metrics.density)
        assertEquals(552, metrics.densityDpi)

        // 关闭：原值写回
        DisplayScaleFeature.apply(metrics, null)
        near(3.0f, metrics.density)
        assertEquals(480, metrics.densityDpi)
        assertEquals(0, DisplayScaleFeature.trackedCount())
    }

    @Test
    fun `describe and trim`() {
        assertEquals("off", DisplayScalePolicy.describe(null))
        assertEquals("display x1.25", DisplayScalePolicy.describe(1.25f))
        assertEquals("0.85", DisplayScalePolicy.trim(0.85f))
        assertEquals("1.1", DisplayScalePolicy.trim(1.10f))
        assertEquals("1", DisplayScalePolicy.trim(1.0f))
    }

    @Test
    fun `the key is whitelisted namespaced and defaults to off`() {
        assertEquals(listOf(Prefs.K_ROAM_DISPLAY_SCALE), DisplayScalePolicy.KEYS)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_DISPLAY_SCALE))
        assertTrue(Prefs.K_ROAM_DISPLAY_SCALE.startsWith("roam.display."))

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少该键", defaults.containsKey(Prefs.K_ROAM_DISPLAY_SCALE))
        assertEquals("默认必须是关闭档 \"1.0\"", "1.0", defaults[Prefs.K_ROAM_DISPLAY_SCALE])
    }

    @Test
    fun `shouldScale only for real scales`() {
        assertFalse(DisplayScalePolicy.shouldScale(null))
        assertFalse(DisplayScalePolicy.shouldScale(1.0f))
        assertTrue(DisplayScalePolicy.shouldScale(0.85f))
    }
}
