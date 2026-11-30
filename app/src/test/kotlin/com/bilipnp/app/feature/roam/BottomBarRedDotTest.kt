package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「底栏 → 净化红点」的数据层测试（字段名/清空语义/默认关）。 */
class BottomBarRedDotTest {

    /** 模拟 `MainResourceManager$Tab`：public 字段 redDot / showRedDotOnTab。 */
    private class FakeTab(
        @JvmField var redDot: Any? = Any(),
        @JvmField var showRedDotOnTab: Boolean = false,
    )

    @Test
    fun `clearRedDots nulls the public redDot field`() {
        val a = FakeTab()
        val b = FakeTab(redDot = null)
        assertEquals(1, BottomBarFeature.clearRedDots(listOf(a, b, null)))
        assertNull(a.redDot)
        // 已经是 null 的不会再计数
        assertEquals(0, BottomBarFeature.clearRedDots(listOf(a, b)))
    }

    @Test
    fun `clearRedDots also turns off showRedDotOnTab`() {
        val tab = FakeTab(redDot = null, showRedDotOnTab = true)
        assertEquals(1, BottomBarFeature.clearRedDots(listOf(tab)))
        assertFalse(tab.showRedDotOnTab)
        assertEquals(0, BottomBarFeature.clearRedDots(listOf(tab)))
    }

    @Test
    fun `red dot switch is namespaced whitelisted and defaults to off`() {
        assertEquals("roam.bottom.purify_reddot", Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT))

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue(defaults.containsKey(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT))
        assertFalse(defaults[Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT] == true)
    }

    @Test
    fun `hide live avatar switch is namespaced whitelisted and defaults to off`() {
        assertEquals("roam.bottom.hide_live_avatar", Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR))

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue(defaults.containsKey(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR))
        assertFalse(defaults[Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR] == true)
    }
}
