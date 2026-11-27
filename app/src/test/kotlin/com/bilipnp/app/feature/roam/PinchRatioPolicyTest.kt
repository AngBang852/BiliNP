package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次30 · [PinchRatioPolicy] 的纯函数与锚点守护。
 *
 * 这里只钉「不依赖宿主」的部分：方法名/类名/枚举常量名、阈值决策、累乘钳制、Prefs 登记。
 * 真正的 `setAspectRatio` 调用在装钩层，靠真机才验得了——本模块不做真机验证，
 * 所以策略层必须把「上游语义」写成可断言的形式。
 */
class PinchRatioPolicyTest {

    @Test
    fun anchorsArePinnedVerbatim() {
        assertEquals("tv.danmaku.biliplayerimpl.gesture.GestureService\$e", PinchRatioPolicy.GESTURE_CLASS)
        assertEquals("onScaleBegin", PinchRatioPolicy.M_BEGIN)
        assertEquals("onScale", PinchRatioPolicy.M_SCALE)
        assertEquals("onScaleEnd", PinchRatioPolicy.M_END)
        assertEquals("T0", PinchRatioPolicy.M_READ_RATIO)
        assertEquals("tv.danmaku.videoplayer.core.videoview.AspectRatio", PinchRatioPolicy.ENUM_CLASS)
        assertEquals("RATIO_CENTER_CROP", PinchRatioPolicy.RATIO_FILL)
        assertEquals("RATIO_ADJUST_CONTENT", PinchRatioPolicy.RATIO_FIT)
        assertTrue(PinchRatioPolicy.PLAYER_CLASSES.contains("tv.danmaku.biliplayerv2.service.c0"))
        assertTrue(PinchRatioPolicy.WRITE_METHODS.contains("setAspectRatio"))
        assertTrue(PinchRatioPolicy.WRITE_METHODS.contains("am"))
    }

    @Test
    fun siteNumbersAreDistinctAndInRoamRange() {
        val sites = listOf(
            PinchRatioPolicy.SITE_CAPTURE,
            PinchRatioPolicy.SITE_BEGIN,
            PinchRatioPolicy.SITE_SCALE,
            PinchRatioPolicy.SITE_END,
        )
        assertEquals(sites.size, sites.toSet().size)
        assertEquals(listOf(121, 122, 123, 124), sites)
        val sigs = listOf(
            PinchRatioPolicy.SIG_CAPTURE,
            PinchRatioPolicy.SIG_BEGIN,
            PinchRatioPolicy.SIG_SCALE,
            PinchRatioPolicy.SIG_END,
        )
        assertEquals(sigs.size, sigs.toSet().size)
        assertTrue(PinchRatioPolicy.SIG_BEGIN.startsWith("roam.pinch_ratio("))
    }

    @Test
    fun versionNoteKeepsUpstreamAndHonestGap() {
        val note = PinchRatioPolicy.versionNote()
        assertTrue(note.contains("PlayerGestureDetectorPatch"))
        assertTrue(note.contains("GestureService\$e"))
        assertTrue(note.contains("半装"))
    }

    @Test
    fun accumulateMultipliesAndClamps() {
        assertEquals(2.0f, PinchRatioPolicy.accumulate(1.0f, 2.0f), 1e-4f)
        assertEquals(0.5f, PinchRatioPolicy.accumulate(1.0f, 0.5f), 1e-4f)
        // 极端手势被钳在 [SCALE_MIN, SCALE_MAX]
        assertEquals(PinchRatioPolicy.SCALE_MAX, PinchRatioPolicy.accumulate(9.0f, 9.0f), 1e-4f)
        assertEquals(PinchRatioPolicy.SCALE_MIN, PinchRatioPolicy.accumulate(0.2f, 0.01f), 1e-4f)
    }

    @Test
    fun accumulateIgnoresBadFactors() {
        assertEquals(1.5f, PinchRatioPolicy.accumulate(1.5f, Float.NaN), 1e-4f)
        assertEquals(1.5f, PinchRatioPolicy.accumulate(1.5f, 0f), 1e-4f)
        assertEquals(1.5f, PinchRatioPolicy.accumulate(1.5f, -2f), 1e-4f)
    }

    @Test
    fun decisionHasDeadZone() {
        assertEquals(PinchRatioPolicy.RATIO_FILL, PinchRatioPolicy.decision(1.5f))
        assertEquals(PinchRatioPolicy.RATIO_FILL, PinchRatioPolicy.decision(PinchRatioPolicy.FILL_THRESHOLD))
        assertEquals(PinchRatioPolicy.RATIO_FIT, PinchRatioPolicy.decision(0.8f))
        assertEquals(PinchRatioPolicy.RATIO_FIT, PinchRatioPolicy.decision(PinchRatioPolicy.FIT_THRESHOLD))
        // 死区：手指轻微抖动不换比例
        assertNull(PinchRatioPolicy.decision(1.0f))
        assertNull(PinchRatioPolicy.decision(1.1f))
        assertNull(PinchRatioPolicy.decision(0.9f))
        assertNull(PinchRatioPolicy.decision(Float.NaN))
    }

    @Test
    fun describeAndKeyAreStable() {
        assertEquals("off", PinchRatioPolicy.describe(false))
        assertTrue(PinchRatioPolicy.describe(true).contains(PinchRatioPolicy.RATIO_FILL))
        assertEquals("roam.player.pinch_ratio", PinchRatioPolicy.KEY)
        assertEquals(listOf(PinchRatioPolicy.KEY), PinchRatioPolicy.KEYS)
        assertTrue(PinchRatioPolicy.KEYS.all { it.startsWith("roam.") })
    }

    @Test
    fun prefsRegisterTheKey() {
        assertTrue(Prefs.KEY_WHITELIST.contains(PinchRatioPolicy.KEY))
        assertTrue(Prefs.isAllowedKey(PinchRatioPolicy.KEY))
        val defaults = defaults()
        assertEquals(false, defaults[PinchRatioPolicy.KEY])
        assertTrue(defaults.size > 150)
    }

    @Test
    fun defaultIsOffSoGateStaysClosed() {
        val defaults = defaults()
        assertFalse(defaults[PinchRatioPolicy.KEY] as Boolean)
    }

    private fun defaults(): Map<String, Any> {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(Prefs) as Map<String, Any>
    }
}
