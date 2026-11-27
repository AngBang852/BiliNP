package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「长按播放速度」的纯逻辑单测（批次23）。
 *
 * 上游 `patches/PlaybackSpeedPatch.kt#longPressSpeed(speed)`（编译期注入，
 * `speed == 2.0f || speed == 3.0f` 时返回 `Settings.LongPressPlaybackSpeed()`）。
 * 本模块改为运行期两段式，判据全在 [LongPressSpeedPolicy]。
 */
class LongPressSpeedPolicyTest {

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals(113, LongPressSpeedPolicy.SITE)
        assertEquals("roam.player.long_press_speed", Prefs.K_ROAM_LONG_PRESS_SPEED)
        assertEquals("0", LongPressSpeedPolicy.OFF)
        assertEquals(400L, LongPressSpeedPolicy.MARKER_TTL_MS)
        assertEquals(2.0f, LongPressSpeedPolicy.HOST_LONG_PRESS_SPEEDS[0])
        assertEquals(3.0f, LongPressSpeedPolicy.HOST_LONG_PRESS_SPEEDS[1])
        assertTrue(LongPressSpeedPolicy.SIG, LongPressSpeedPolicy.SIG.contains("long_press_speed"))
        // 改速入口逐字照抄 PlaybackSpeedPolicy（同一个宿主方法，site 7 / site 113 各挂一条钩）
        assertEquals("tv.danmaku.biliplayerimpl.core.r0", PlaybackSpeedPolicy.PLAYER_CLASS)
        assertEquals("b", PlaybackSpeedPolicy.METHOD_UPDATE_SPEED)
        assertEquals(4, LongPressSpeedFeature.GESTURES.size)
        assertEquals("onLongPress", LongPressSpeedFeature.ON_LONG_PRESS)
    }

    @Test
    fun `version note names the host facts`() {
        val note = LongPressSpeedPolicy.versionNote()
        assertTrue(note, note.contains("longPressSpeed"))
        assertTrue(note, note.contains("2.0f/3.0f"))
        assertTrue(note, note.contains("r0#b(F)"))
        assertTrue(note, note.contains("400ms"))
    }

    @Test
    fun `choices and labels line up`() {
        assertEquals(LongPressSpeedPolicy.CHOICES.size, LongPressSpeedPolicy.CHOICE_LABELS.size)
        assertEquals(LongPressSpeedPolicy.OFF, LongPressSpeedPolicy.CHOICES[0])
        // 每一档都必须能解析成数字（"0" 解析为 null 表示关闭，单独判）
        for (i in 1 until LongPressSpeedPolicy.CHOICES.size) {
            val v = LongPressSpeedPolicy.parse(LongPressSpeedPolicy.CHOICES[i].toString())
            assertTrue("档位 ${LongPressSpeedPolicy.CHOICES[i]} 必须可解析", v != null && v > 0f)
        }
        assertNull("关闭档不解析成速度", LongPressSpeedPolicy.parse(LongPressSpeedPolicy.OFF))
    }

    @Test
    fun `parse rejects junk and non-positive values`() {
        assertNull(LongPressSpeedPolicy.parse(null))
        assertNull(LongPressSpeedPolicy.parse(""))
        assertNull(LongPressSpeedPolicy.parse("abc"))
        assertNull(LongPressSpeedPolicy.parse("0"))
        assertNull(LongPressSpeedPolicy.parse("0.0"))
        assertNull(LongPressSpeedPolicy.parse("-2"))
        assertEquals(2.0f, LongPressSpeedPolicy.parse("2") ?: 0f)
        assertEquals(1.5f, LongPressSpeedPolicy.parse("1.5") ?: 0f)
        assertEquals(4.0f, LongPressSpeedPolicy.parse(" 4.0 ") ?: 0f)
    }

    @Test
    fun `only host long-press defaults are candidates`() {
        assertTrue(LongPressSpeedPolicy.isLongPressDefaultSpeed(2.0f))
        assertTrue(LongPressSpeedPolicy.isLongPressDefaultSpeed(3.0f))
        // 反例：别的档位不是长按默认，不能碰
        assertFalse(LongPressSpeedPolicy.isLongPressDefaultSpeed(1.0f))
        assertFalse(LongPressSpeedPolicy.isLongPressDefaultSpeed(1.5f))
        assertFalse(LongPressSpeedPolicy.isLongPressDefaultSpeed(2.5f))
        assertFalse(LongPressSpeedPolicy.isLongPressDefaultSpeed(4.0f))
    }

    @Test
    fun `override needs toggle value freshness and host default`() {
        // 正常命中
        assertTrue(LongPressSpeedPolicy.shouldOverride(true, 1.5f, 2.0f, 10L))
        assertTrue(LongPressSpeedPolicy.shouldOverride(true, 2.5f, 3.0f, 399L))
        // 关掉开关
        assertFalse(LongPressSpeedPolicy.shouldOverride(false, 1.5f, 2.0f, 10L))
        // 没设值
        assertFalse(LongPressSpeedPolicy.shouldOverride(true, null, 2.0f, 10L))
        // 没有长按记录
        assertFalse(LongPressSpeedPolicy.shouldOverride(true, 1.5f, 2.0f, -1L))
        // 时间戳过期
        assertFalse(LongPressSpeedPolicy.shouldOverride(true, 1.5f, 2.0f, 401L))
        // 边界：正好 400ms 仍算新鲜
        assertTrue(LongPressSpeedPolicy.shouldOverride(true, 1.5f, 2.0f, 400L))
        // 不是长按默认档
        assertFalse(LongPressSpeedPolicy.shouldOverride(true, 1.5f, 1.0f, 10L))
        // 设定值与宿主默认档相同：没必要改写
        assertFalse(LongPressSpeedPolicy.shouldOverride(true, 2.0f, 2.0f, 10L))
        assertFalse(LongPressSpeedPolicy.shouldOverride(true, 3.0f, 3.0f, 10L))
    }

    @Test
    fun `describe covers both states`() {
        assertEquals("off", LongPressSpeedPolicy.describe(null))
        assertEquals("long-press -> 1.5x", LongPressSpeedPolicy.describe(1.5f))
        assertEquals("long-press -> 2x", LongPressSpeedPolicy.describe(2.0f))
        assertEquals("2", LongPressSpeedPolicy.trimFloat(2.0f))
        assertEquals("1.5", LongPressSpeedPolicy.trimFloat(1.5f))
    }

    @Test
    fun `the key is whitelisted namespaced and defaults to off`() {
        assertEquals(listOf(Prefs.K_ROAM_LONG_PRESS_SPEED), LongPressSpeedPolicy.KEYS)
        assertTrue("必须在 Prefs.KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_LONG_PRESS_SPEED))
        assertTrue(Prefs.K_ROAM_LONG_PRESS_SPEED.startsWith("roam.player."))

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少该键", defaults.containsKey(Prefs.K_ROAM_LONG_PRESS_SPEED))
        assertEquals("默认必须是关闭档 \"0\"", "0", defaults[Prefs.K_ROAM_LONG_PRESS_SPEED])
    }
}
