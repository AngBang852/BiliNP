package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义主题色的纯逻辑层测试。
 *
 * 与 `CopyGuardPolicyTest` 同一套约定：每个用例一行理由注释；断言只打公开契约
 * （常量、判定真值表、不泄正文），不依赖 Android 运行时。
 */
class ThemeColorPolicyTest {

    @Test
    fun `six digit color is treated as opaque`() {
        // 与 Color.parseColor("#RRGGBB") 同语义：缺 alpha 补 FF。
        assertEquals(0xFFFB7299.toInt(), ThemeColorPolicy.argbOf("#FB7299"))
    }

    @Test
    fun `hash prefix is optional and case does not matter`() {
        // 用户写不写 # 都收；大小写等价，避免把合法颜色判成非法。
        assertEquals(0xFFFB7299.toInt(), ThemeColorPolicy.argbOf("FB7299"))
        assertEquals(0xFFFB7299.toInt(), ThemeColorPolicy.argbOf("#fb7299"))
        assertEquals(ThemeColorPolicy.argbOf("#FB7299"), ThemeColorPolicy.argbOf("fb7299"))
    }

    @Test
    fun `eight digit color keeps its alpha`() {
        // #AARRGGBB 原样保留 alpha，供高级用户做半透明主题。
        assertEquals(0x80FB7299.toInt(), ThemeColorPolicy.argbOf("#80FB7299"))
    }

    @Test
    fun `garbage is rejected instead of being guessed`() {
        // 长度不对/含非法字符一律 null，绝不猜一个颜色改宿主主题。
        assertNull(ThemeColorPolicy.argbOf(null))
        assertNull(ThemeColorPolicy.argbOf(""))
        assertNull(ThemeColorPolicy.argbOf("   "))
        assertNull(ThemeColorPolicy.argbOf("#12345"))
        assertNull(ThemeColorPolicy.argbOf("#1234567"))
        assertNull(ThemeColorPolicy.argbOf("#GGGGGG"))
        assertNull(ThemeColorPolicy.argbOf("red"))
    }

    @Test
    fun `parse separates unset from malformed`() {
        // 空 = 未设置（OPT_OUT），写错 = 明确报错；两者不能混为一谈。
        assertEquals(ThemeColorPolicy.ColorVerdict.OFF, ThemeColorPolicy.parse(null))
        assertEquals(ThemeColorPolicy.ColorVerdict.OFF, ThemeColorPolicy.parse("  "))
        assertEquals(ThemeColorPolicy.ColorVerdict.OK, ThemeColorPolicy.parse("#FB7299"))
        assertEquals(ThemeColorPolicy.ColorVerdict.BAD, ThemeColorPolicy.parse("nope"))
        assertEquals(ThemeColorPolicy.ColorVerdict.BAD, ThemeColorPolicy.parse("#1234567"))
    }

    @Test
    fun `override only happens when the switch is on and the color is legal`() {
        // 关时永不改宿主返回值；开了但颜色非法/未填也不改（宁可不变色）。
        assertNull(ThemeColorPolicy.overrideTo(enabled = false, raw = "#FB7299"))
        assertNull(ThemeColorPolicy.overrideTo(enabled = true, raw = ""))
        assertNull(ThemeColorPolicy.overrideTo(enabled = true, raw = "bogus"))
        assertEquals(0xFFFB7299.toInt(), ThemeColorPolicy.overrideTo(enabled = true, raw = "#FB7299"))
    }

    @Test
    fun `describe reports state and slot count without leaking the color`() {
        // 日志里只有状态机与槽位数；颜色本身不进日志（可能被用户拿去做指纹）。
        assertEquals("theme_color state=off slots=4", ThemeColorPolicy.describe(false, "#FB7299", true))
        assertEquals("theme_color state=unset slots=4", ThemeColorPolicy.describe(true, "", true))
        assertEquals("theme_color state=bad-color slots=4", ThemeColorPolicy.describe(true, "x", true))
        assertEquals("theme_color state=armed slots=4", ThemeColorPolicy.describe(true, "#FB7299", true))
        assertEquals("theme_color state=host-missing slots=4", ThemeColorPolicy.describe(true, "#FB7299", false))
        assertFalse(ThemeColorPolicy.describe(true, "#FB7299", true).contains("FB7299"))
    }

    @Test
    fun `anchors are pinned to the 740 evidence`() {
        // 锚点常量必须逐字稳定：它们同时被 Feature 的找方法与审计文档引用。
        assertEquals("custom_theme", ThemeColorPolicy.UPSTREAM_KEY)
        assertEquals("activity://navigation/theme/", ThemeColorPolicy.UPSTREAM_ROUTE)
        assertEquals("tv.danmaku.bili.ui.theme.a", ThemeColorPolicy.HOST_CLASS)
        assertEquals(listOf("d", "e", "f", "g"), ThemeColorPolicy.GETTERS)
        assertEquals("", ThemeColorPolicy.OFF_VALUE)
        assertEquals("roam.custom_theme(theme.a color getters)", ThemeColorPolicy.SIG)
        assertEquals(44, ThemeColorFeature.SITE)
    }

    @Test
    fun `both config keys are whitelisted`() {
        // 没进白名单的话设置页写不进去（批次7 抓过同类缺陷）。
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_CUSTOM_THEME_ENABLED))
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_CUSTOM_THEME))
        assertEquals("roam.custom_theme_enabled", Prefs.K_ROAM_CUSTOM_THEME_ENABLED)
        assertEquals("roam.custom_theme", Prefs.K_ROAM_CUSTOM_THEME)
    }

    @Test
    fun `messages are actionable`() {
        // 报错必须告诉用户正确写法，否则等于没说。
        assertTrue(ThemeColorPolicy.MSG_BAD_COLOR.contains("#RRGGBB"))
        assertTrue(ThemeColorPolicy.MSG_BAD_COLOR.contains("#AARRGGBB"))
        assertTrue(ThemeColorPolicy.MSG_CLEARED.isNotEmpty())
        assertTrue(ThemeColorPolicy.MSG_SAVED.isNotEmpty())
    }
}
