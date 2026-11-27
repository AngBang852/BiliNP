package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「数量精确展示」的纯逻辑单测（批次18）。
 *
 * 上游落点：`patches/NumberFormatPatch.kt` 的 `@Keep` 回调
 * `onMineBindAccountState` / `onSpaceBindAccountState`（宿主侧无该调用点）。
 *
 * 宿主锚点（dxq.py）：`Lcom/bilibili/base/util/NumberFormat;`（classes16.dex），
 * `format(I)` / `format(J)` / `formatStr(I)` / `formatLong(J,String)` 等均为 static。
 */
class NumberFormatPolicyTest {

    private fun defaults(): Map<String, Any> {
        val f = Prefs::class.java.getDeclaredField("DEFAULTS").also { it.isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return f.get(Prefs) as Map<String, Any>
    }

    // ---------------- 锚点 ----------------

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals(106, NumberFormatPolicy.SITE)
        assertEquals("com.bilibili.base.util.NumberFormat", NumberFormatPolicy.HOST_CLASS)
        assertTrue(NumberFormatPolicy.SIG, NumberFormatPolicy.SIG.contains("number_exact"))
        assertEquals(Prefs.K_ROAM_NUMBER_EXACT, NumberFormatPolicy.KEY)
    }

    @Test
    fun `version note names the upstream callback difference`() {
        val note = NumberFormatPolicy.versionNote()
        assertTrue(note, note.contains("onMineBindAccountState"))
        assertTrue(note, note.contains("NumberFormat"))
        assertTrue(note, note.contains("半装"))
    }

    // ---------------- 方法筛选 ----------------

    @Test
    fun `only int or long returning string count methods are targeted`() {
        val s = String::class.java
        assertTrue(NumberFormatPolicy.isCountTarget("format", java.lang.Integer.TYPE, s))
        assertTrue(NumberFormatPolicy.isCountTarget("format", java.lang.Long.TYPE, s))
        assertTrue(NumberFormatPolicy.isCountTarget("formatStr", java.lang.Integer.TYPE, s))
        assertTrue(NumberFormatPolicy.isCountTarget("formatLong", java.lang.Long.TYPE, s))
        // 非数量口径的方法不碰（时间/标题/单点小数）
        assertFalse(NumberFormatPolicy.isCountTarget("formatPlayTime", java.lang.Long.TYPE, s))
        assertFalse(NumberFormatPolicy.isCountTarget("formatTitle", java.lang.Long.TYPE, s))
        assertFalse(NumberFormatPolicy.isCountTarget("formatOnePoint", java.lang.Double.TYPE, s))
        assertFalse(NumberFormatPolicy.isCountTarget("arabic2Chinese", java.lang.Integer.TYPE, s))
        // 首参不是数字（format(String)）不碰
        assertFalse(NumberFormatPolicy.isCountTarget("format", s, s))
        // 返回不是 String 不碰
        assertFalse(NumberFormatPolicy.isCountTarget("format", java.lang.Long.TYPE, java.lang.Long.TYPE))
    }

    // ---------------- 精确数字 ----------------

    @Test
    fun `exact prints raw digits`() {
        assertEquals("12345", NumberFormatPolicy.exact(12345))
        assertEquals("12345", NumberFormatPolicy.exact(12345L))
        assertEquals("0", NumberFormatPolicy.exact(0L))
        assertNull(NumberFormatPolicy.exact("12345"))
        assertNull(NumberFormatPolicy.exact(null))
        assertNull(NumberFormatPolicy.exact(1.5))
    }

    @Test
    fun `describe reflects the switch`() {
        assertTrue(NumberFormatPolicy.describe(true).contains("on"))
        assertTrue(NumberFormatPolicy.describe(false).contains("off"))
    }

    // ---------------- 配置面结构性守卫 ----------------

    @Test
    fun `key is whitelisted and defaults to off`() {
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_NUMBER_EXACT))
        assertEquals(false, defaults()[Prefs.K_ROAM_NUMBER_EXACT])
    }
}
