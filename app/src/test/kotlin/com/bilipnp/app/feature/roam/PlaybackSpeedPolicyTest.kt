package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ⚠️10「视频默认播放速度」应用半边（site7）的纯逻辑回归。
 *
 * 重点守三件事：
 * 1. 取值优先级必须与上游 `PlaybackSpeedPatch.defaultSpeed(speed)` 逐字一致
 *    （记住的 > 默认 > 保持原值；记忆关时记住值不参与）；
 * 2. 存储口径（raw-bits Long / 字符串档位 / `"0"` 哨兵）不能漂；
 * 3. `r0.u8` + `r0.b(F)V` 这两个 7.4.0 锚点常量不能被顺手改名（改名 = 钩子静默失效）。
 */
class PlaybackSpeedPolicyTest {

    // ---- resolve：上游取值优先级 -------------------------------------------------

    @Test
    fun `no target when neither remember nor default is configured`() {
        assertNull(PlaybackSpeedPolicy.resolve(false, 0L, PlaybackSpeedPolicy.NONE))
        assertNull(PlaybackSpeedPolicy.resolve(true, 0L, PlaybackSpeedPolicy.NONE))
        assertNull(PlaybackSpeedPolicy.resolve(true, 0L, null))
        assertNull(PlaybackSpeedPolicy.resolve(true, 0L, ""))
    }

    @Test
    fun `remembered speed wins over the default`() {
        val remembered = PlaybackSpeedPolicy.encodeRemembered(2f)
        assertEquals(2f, PlaybackSpeedPolicy.resolve(true, remembered, "1.5") ?: 0f, 1e-6f)
    }

    @Test
    fun `default speed is used when nothing was remembered`() {
        assertEquals(1.5f, PlaybackSpeedPolicy.resolve(true, 0L, "1.5") ?: 0f, 1e-6f)
    }

    @Test
    fun `remember switch off ignores the remembered value but keeps the default`() {
        val remembered = PlaybackSpeedPolicy.encodeRemembered(2f)
        assertEquals(1.5f, PlaybackSpeedPolicy.resolve(false, remembered, "1.5") ?: 0f, 1e-6f)
        assertNull(PlaybackSpeedPolicy.resolve(false, remembered, PlaybackSpeedPolicy.NONE))
    }

    // ---- 存储口径 ---------------------------------------------------------------

    @Test
    fun `remembered value round trips through raw bits`() {
        for (speed in listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f)) {
            assertEquals(speed, PlaybackSpeedPolicy.decodeRemembered(PlaybackSpeedPolicy.encodeRemembered(speed)), 1e-6f)
        }
    }

    @Test
    fun `zero is the sentinel for nothing remembered`() {
        assertEquals(0L, PlaybackSpeedPolicy.encodeRemembered(0f))
        assertEquals(0f, PlaybackSpeedPolicy.decodeRemembered(0L), 0f)
    }

    @Test
    fun `encode refuses negative and non finite speeds`() {
        assertEquals(0L, PlaybackSpeedPolicy.encodeRemembered(-2f))
        assertEquals(0L, PlaybackSpeedPolicy.encodeRemembered(Float.NaN))
        assertEquals(0L, PlaybackSpeedPolicy.encodeRemembered(Float.POSITIVE_INFINITY))
        assertEquals(0L, PlaybackSpeedPolicy.encodeRemembered(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun `decode refuses negative and non finite bit patterns`() {
        assertEquals(0f, PlaybackSpeedPolicy.decodeRemembered(raw(-2f)), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.decodeRemembered(raw(Float.NaN)), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.decodeRemembered(raw(Float.POSITIVE_INFINITY)), 0f)
    }

    private fun raw(speed: Float): Long = java.lang.Float.floatToRawIntBits(speed).toLong()

    @Test
    fun `persisted key strings must not drift`() {
        // 改这两个字面量 = 老用户的配置静默失效（记忆半边也写同一个键）
        assertEquals("roam.playback_speed.value", Prefs.K_ROAM_PLAYBACK_SPEED_VALUE)
        assertEquals("roam.playback_speed_default", Prefs.K_ROAM_PLAYBACK_SPEED_DEFAULT)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_PLAYBACK_SPEED_VALUE))
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_PLAYBACK_SPEED_DEFAULT))
        assertTrue(Prefs.isAllowedKey(Prefs.K_ROAM_PLAYBACK_SPEED_VALUE))
        assertTrue(Prefs.isAllowedKey(Prefs.K_ROAM_PLAYBACK_SPEED_DEFAULT))
    }

    @Test
    fun `stored value types stay inside the prefs domain`() {
        assertTrue(Prefs.withinDomain(PlaybackSpeedPolicy.encodeRemembered(2f)))
        assertTrue(Prefs.withinDomain("1.5"))
        assertFalse(Prefs.withinDomain(2f)) // 浮点不在值域里 ⇒ 必须存字符串
    }

    // ---- 档位解析 ---------------------------------------------------------------

    @Test
    fun `parse speed handles sentinel empty and garbage`() {
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed(PlaybackSpeedPolicy.NONE), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed(""), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed(null), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed("abc"), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed("NaN"), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed("Infinity"), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed("-Infinity"), 0f)
        assertEquals(0f, PlaybackSpeedPolicy.parseSpeed("0.0"), 0f)
    }

    @Test
    fun `parse speed normalises separators and clamps to the supported window`() {
        assertEquals(1.5f, PlaybackSpeedPolicy.parseSpeed("1,5"), 1e-6f)
        assertEquals(2f, PlaybackSpeedPolicy.parseSpeed(" 2 "), 1e-6f)
        assertEquals(PlaybackSpeedPolicy.MAX_SPEED, PlaybackSpeedPolicy.parseSpeed("99"), 1e-6f)
        assertEquals(PlaybackSpeedPolicy.MIN_SPEED, PlaybackSpeedPolicy.parseSpeed("0.1"), 1e-6f)
    }

    @Test
    fun `clamp speed bounds`() {
        assertEquals(PlaybackSpeedPolicy.MIN_SPEED, PlaybackSpeedPolicy.clampSpeed(0.1f), 1e-6f)
        assertEquals(PlaybackSpeedPolicy.MAX_SPEED, PlaybackSpeedPolicy.clampSpeed(9f), 1e-6f)
        assertEquals(0f, PlaybackSpeedPolicy.clampSpeed(Float.NaN), 0f)
        assertEquals(1.25f, PlaybackSpeedPolicy.clampSpeed(1.25f), 1e-6f)
    }

    @Test
    fun `every speed label maps to a value that parses back`() {
        assertEquals(PlaybackSpeedPolicy.SPEED_VALUES.size, PlaybackSpeedPolicy.SPEED_LABELS.size)
        assertEquals(PlaybackSpeedPolicy.NONE, PlaybackSpeedPolicy.SPEED_VALUES[0])
        assertEquals("不覆盖", PlaybackSpeedPolicy.SPEED_LABELS[0])
        assertTrue(PlaybackSpeedPolicy.SPEED_LABELS.toSet().size == PlaybackSpeedPolicy.SPEED_LABELS.size)
        for (i in PlaybackSpeedPolicy.SPEED_VALUES.indices) {
            val value = PlaybackSpeedPolicy.SPEED_VALUES[i]
            val label = PlaybackSpeedPolicy.SPEED_LABELS[i]
            assertTrue("label $i empty", label.isNotEmpty())
            if (i == 0) {
                assertEquals(0f, PlaybackSpeedPolicy.parseSpeed(value), 0f)
            } else {
                assertTrue("value $value did not parse", PlaybackSpeedPolicy.parseSpeed(value) > 0f)
            }
        }
    }

    @Test
    fun `choice arrays are defensive copies typed for cycleRow`() {
        val labels: Array<CharSequence> = PlaybackSpeedPolicy.speedLabels()
        val values: Array<CharSequence> = PlaybackSpeedPolicy.speedValues()
        assertEquals(PlaybackSpeedPolicy.SPEED_LABELS.size, labels.size)
        assertEquals(PlaybackSpeedPolicy.SPEED_VALUES.size, values.size)
        assertEquals(PlaybackSpeedPolicy.SPEED_LABELS[2], labels[2].toString())
        assertEquals(PlaybackSpeedPolicy.SPEED_VALUES[2], values[2].toString())
        labels[0] = "mutated"
        assertEquals("不覆盖", PlaybackSpeedPolicy.speedLabels()[0].toString())
    }

    // ---- 改写判定 ---------------------------------------------------------------

    @Test
    fun `should apply only for a real difference`() {
        assertTrue(PlaybackSpeedPolicy.shouldApply(1f, 2f))
        assertFalse(PlaybackSpeedPolicy.shouldApply(2f, 2f))
        assertFalse(PlaybackSpeedPolicy.shouldApply(2f, 2.0005f))
        assertFalse(PlaybackSpeedPolicy.shouldApply(1f, null))
        assertFalse(PlaybackSpeedPolicy.shouldApply(1f, 0f))
        assertFalse(PlaybackSpeedPolicy.shouldApply(1f, Float.NaN))
        assertTrue(PlaybackSpeedPolicy.shouldApply(Float.NaN, 2f))
    }

    @Test
    fun `audio only detection follows the upstream videoSarNum guard`() {
        assertTrue(PlaybackSpeedPolicy.isAudioOnly(0))
        assertTrue(PlaybackSpeedPolicy.isAudioOnly(-1))
        assertFalse(PlaybackSpeedPolicy.isAudioOnly(1))
        assertFalse(PlaybackSpeedPolicy.isAudioOnly(null))
    }

    // ---- 摘要与常量稳定性 -------------------------------------------------------

    @Test
    fun `describe reports the gate states`() {
        assertTrue(PlaybackSpeedPolicy.describe(false, 0L, PlaybackSpeedPolicy.NONE).contains("未启用"))
        assertTrue(PlaybackSpeedPolicy.describe(true, raw(2f), PlaybackSpeedPolicy.NONE).contains("记住 2x"))
        assertTrue(PlaybackSpeedPolicy.describe(false, 0L, "1.5").contains("默认 1.5x"))
        assertTrue(PlaybackSpeedPolicy.describe(true, 0L, PlaybackSpeedPolicy.NONE).contains("尚未记住"))
    }

    @Test
    fun `site and anchor constants must not drift`() {
        assertEquals(7, PlaybackSpeedPolicy.SITE)
        assertEquals("tv.danmaku.biliplayerimpl.core.r0", PlaybackSpeedPolicy.PLAYER_CLASS)
        assertEquals("u8", PlaybackSpeedPolicy.METHOD_ON_PREPARED)
        assertEquals("b", PlaybackSpeedPolicy.METHOD_UPDATE_SPEED)
        assertEquals("getVideoSarNum", PlaybackSpeedPolicy.METHOD_VIDEO_SAR_NUM)
        assertEquals("roam.playback_speed.apply(onPrepared)", PlaybackSpeedPolicy.SIG_ON_PREPARED)
        assertEquals("roam.playback_speed.apply(updateSpeed)", PlaybackSpeedPolicy.SIG_UPDATE_SPEED)
        assertEquals("视频默认播放速度", PlaybackSpeedPolicy.TITLE)
        assertNotEquals(PlaybackSpeedPolicy.SIG_ON_PREPARED, PlaybackSpeedPolicy.SIG_UPDATE_SPEED)
        assertNotNull(PlaybackSpeedPolicy.SUMMARY)
        assertTrue(PlaybackSpeedPolicy.SUMMARY.contains("onPrepared"))
    }

    // ---- 实例去重与接线（第七段对抗审查 D6/D9） --------------------------------

    @Test
    fun `same instance is only true for the very same object`() {
        val a = Any()
        assertTrue(PlaybackSpeedPolicy.sameInstance(a, a))
        assertFalse(PlaybackSpeedPolicy.sameInstance(a, Any()))
        // 读不到实例时宁可多应用一次，也不要把用户设置吞掉。
        assertFalse(PlaybackSpeedPolicy.sameInstance(null, a))
        assertFalse(PlaybackSpeedPolicy.sameInstance(a, null))
        assertFalse(PlaybackSpeedPolicy.sameInstance(null, null))
    }

    @Test
    fun `every speed choice is applied through the live target getter`() {
        // D9：把"记忆 / 默认档"两条路径都真的跑一遍，而不是只断言常量。
        assertEquals(2f, PlaybackSpeedPolicy.resolve(true, raw(2f), "1.5"))
        assertEquals(1.5f, PlaybackSpeedPolicy.resolve(true, 0L, "1.5"))
        assertEquals(2f, PlaybackSpeedPolicy.resolve(false, raw(2f), "2"))
        assertNull(PlaybackSpeedPolicy.resolve(false, raw(2f), PlaybackSpeedPolicy.NONE))
        assertTrue(PlaybackSpeedPolicy.shouldApply(1f, 2f))
        assertFalse(PlaybackSpeedPolicy.shouldApply(2f, 2f))
    }

    @Test
    fun `feature summary reflects the live gate state`() {
        val summary = PlaybackSpeedFeature.summary()
        assertTrue(summary.isNotBlank())
        assertTrue(summary.contains("未启用"))
        assertFalse(PlaybackSpeedFeature.willApplyNow())
    }
}
