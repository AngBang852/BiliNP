package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清单行 225–228（启动 Logo / 启动图 / 强制满屏 / 背景适配深色）的纯逻辑测试（site 54）。
 *
 * 四项在 7.4.0 的锚点全部实证过（见 [SplashPolicy] 类注释的表），这里覆盖的是
 * 「开关 + 取值 → 到底动不动宿主」这一层纯决策，以及 URL 值域。
 */
class SplashPolicyTest {

    // ---- URL 值域 ----

    @Test
    fun `empty input means no replacement`() {
        assertEquals("", SplashPolicy.normalizeUrl(null))
        assertEquals("", SplashPolicy.normalizeUrl(""))
        assertEquals("", SplashPolicy.normalizeUrl("   "))
        assertFalse(SplashPolicy.isValidUrl(null))
        assertFalse(SplashPolicy.isValidUrl("  "))
    }

    @Test
    fun `http and https are accepted and trimmed`() {
        assertEquals("https://i0.hdslb.com/x.png", SplashPolicy.normalizeUrl("  https://i0.hdslb.com/x.png "))
        assertEquals("http://a/b.jpg", SplashPolicy.normalizeUrl("http://a/b.jpg"))
        assertEquals("HTTPS://A/B.JPG", SplashPolicy.normalizeUrl("HTTPS://A/B.JPG"))
        assertTrue(SplashPolicy.isValidUrl("https://a"))
    }

    @Test
    fun `other schemes are rejected`() {
        for (bad in listOf("file:///sdcard/a.png", "content://media/1", "ftp://a/b.png", "data:image/png;base64,AA", "a.png", "//a/b.png")) {
            assertEquals(bad, "", SplashPolicy.normalizeUrl(bad))
            assertFalse(bad, SplashPolicy.isValidUrl(bad))
        }
    }

    @Test
    fun `too long urls are rejected`() {
        val ok = "https://a/" + "x".repeat(SplashPolicy.MAX_URL_LEN - 12)
        assertTrue(SplashPolicy.isValidUrl(ok))
        val tooLong = "https://a/" + "x".repeat(SplashPolicy.MAX_URL_LEN)
        assertEquals("", SplashPolicy.normalizeUrl(tooLong))
    }

    // ---- 四项决策 ----

    @Test
    fun `logo override needs both the url and a valid scheme`() {
        assertNull(SplashPolicy.logoUrlOverride(false, "https://a/b.png"))
        assertNull(SplashPolicy.logoUrlOverride(true, ""))
        assertNull(SplashPolicy.logoUrlOverride(true, "ftp://a/b.png"))
        assertEquals("https://a/b.png", SplashPolicy.logoUrlOverride(true, "https://a/b.png"))
    }

    @Test
    fun `image override mirrors the logo one`() {
        assertNull(SplashPolicy.imageUrlOverride(false, "https://a/b.png"))
        assertNull(SplashPolicy.imageUrlOverride(true, "   "))
        assertEquals("https://a/b.png", SplashPolicy.imageUrlOverride(true, " https://a/b.png "))
    }

    @Test
    fun `force full follows the switch only`() {
        assertTrue(SplashPolicy.forceFullMode(true))
        assertFalse(SplashPolicy.forceFullMode(false))
    }

    @Test
    fun `dark background needs the switch and night mode`() {
        assertTrue(SplashPolicy.darkBackground(true, true))
        assertFalse(SplashPolicy.darkBackground(true, false))
        assertFalse(SplashPolicy.darkBackground(false, true))
        assertFalse(SplashPolicy.darkBackground(false, false))
    }

    // ---- 摘要 ----

    @Test
    fun `describe reports every unset item as not touched`() {
        val text = SplashPolicy.describe(false, "", false, "", false, false, false)
        assertTrue(text.contains("启动 Logo：不改"))
        assertTrue(text.contains("启动图：不改"))
        assertTrue(text.contains("强制满屏：关"))
        assertTrue(text.contains("深色背景：关"))
    }

    @Test
    fun `describe distinguishes switch on from url missing`() {
        val missing = SplashPolicy.describe(true, "", true, "", false, false, false)
        assertTrue(missing.contains("开关已开但没有填 URL"))
        val set = SplashPolicy.describe(true, "https://a/b.png", true, "https://a/c.png", false, false, false)
        assertTrue(set.contains("启动 Logo：已替换"))
        assertTrue(set.contains("启动图：已替换"))
        assertNotEquals(missing, set)
    }

    @Test
    fun `describe tells night mode apart`() {
        val night = SplashPolicy.describe(false, "", false, "", true, true, true)
        val day = SplashPolicy.describe(false, "", false, "", true, true, false)
        assertTrue(night.contains("当前深色模式，生效"))
        assertTrue(day.contains("当前浅色模式，不生效"))
        assertTrue(night.contains("强制满屏：开"))
    }

    // ---- 锚点常量 ----

    @Test
    fun `anchor constants match the audited 7_4_0 evidence`() {
        assertEquals(54, SplashPolicy.SITE)
        assertEquals("tv.danmaku.bili.ui.splash.brand.model.BrandSplash", SplashPolicy.BRAND_SPLASH_CLASS)
        assertEquals(
            "tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo",
            SplashPolicy.BRAND_SHOW_INFO_CLASS,
        )
        assertEquals("tv.danmaku.bili.ui.splash.brand.BrandSplashHelper", SplashPolicy.HELPER_CLASS)
        assertEquals("getLogoUrl", SplashPolicy.METHOD_GET_LOGO_URL)
        assertEquals("getThumb", SplashPolicy.METHOD_GET_THUMB)
        assertEquals("getMode", SplashPolicy.METHOD_GET_MODE)
        assertEquals("j", SplashPolicy.METHOD_HELPER_BITMAP)
        assertEquals("full", SplashPolicy.MODE_FULL)
        assertEquals(0xFF121212.toInt(), SplashPolicy.DARK_FILL_ARGB)
    }

    @Test
    fun `the four sigs are distinct and namespaced`() {
        val sigs = SplashPolicy.ALL_SIGS
        assertEquals(4, sigs.size)
        assertEquals(sigs.size, sigs.toSet().size)
        for (sig in sigs) {
            assertTrue(sig, sig.startsWith("roam.splash("))
        }
        assertTrue(sigs.contains(SplashPolicy.SIG_LOGO))
        assertTrue(sigs.contains(SplashPolicy.SIG_IMAGE))
        assertTrue(sigs.contains(SplashPolicy.SIG_MODE))
        assertTrue(sigs.contains(SplashPolicy.SIG_DARK))
    }

    @Test
    fun `titles and hints are user facing`() {
        assertEquals("启动图与启动 Logo", SplashPolicy.TITLE)
        assertTrue(SplashPolicy.SUMMARY.contains("启动图"))
        assertEquals("启动 Logo 图片 URL", SplashAction.TITLE_LOGO)
        assertEquals("启动图 URL", SplashAction.TITLE_IMAGE)
    }

    // ---- 动作层的输入判定 ----

    @Test
    fun `url verdict maps empty to clear and garbage to bad`() {
        assertEquals(SplashAction.Verdict.CLEAR, SplashAction.urlVerdict(null))
        assertEquals(SplashAction.Verdict.CLEAR, SplashAction.urlVerdict("   "))
        assertEquals(SplashAction.Verdict.OK, SplashAction.urlVerdict("https://a/b.png"))
        assertEquals(SplashAction.Verdict.BAD, SplashAction.urlVerdict("ftp://a/b.png"))
        assertEquals(SplashAction.Verdict.BAD, SplashAction.urlVerdict("nonsense"))
    }

    @Test
    fun `action messages are distinct and non empty`() {
        val messages = listOf(
            SplashAction.MSG_NO_ACTIVITY,
            SplashAction.MSG_SAVE_FAILED,
            SplashAction.MSG_BAD_URL,
            SplashAction.MSG_SAVED,
            SplashAction.MSG_CLEARED,
        )
        for (message in messages) {
            assertTrue(message, message.isNotBlank())
        }
        assertEquals(messages.size, messages.toSet().size)
    }

    @Test
    fun `submit never writes an invalid url`() {
        // JVM 单测里 sp 为 null，putLocal 返回 false ⇒ 合法输入也会走「保存失败」，
        // 但**非法输入必须先被值域挡住**，不能走到写盘那一步。
        assertEquals(SplashAction.MSG_BAD_URL, SplashAction.submit("k", "ftp://a/b.png"))
        assertEquals(SplashAction.MSG_BAD_URL, SplashAction.submit("k", "nonsense"))
        assertEquals(SplashAction.MSG_SAVE_FAILED, SplashAction.submit("k", "https://a/b.png"))
        assertEquals(SplashAction.MSG_SAVE_FAILED, SplashAction.submit("k", ""))
    }

    @Test
    fun `the splash keys are whitelisted and in range`() {
        val keys = listOf(
            "roam.splash_logo_url",
            "roam.splash_image_url",
            "roam.splash_force_full",
            "roam.splash_dark_background",
        )
        for (key in keys) {
            assertTrue(key, com.bilipnp.app.core.config.Prefs.KEY_WHITELIST.contains(key))
            assertTrue(key, com.bilipnp.app.core.config.Prefs.isAllowedKey(key))
        }
    }
}
