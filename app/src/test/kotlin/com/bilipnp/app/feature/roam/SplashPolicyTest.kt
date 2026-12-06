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
        // ★ 2026-12-06 校正：`file://` 自 2026-11-08 起是**合法**的（用户要「选本地图片」，
        //   模块把它复制到私有目录后以 file:// 传给宿主图片加载器）。
        //   这里改成：content:// / ftp:// / data: / 裸文件名 / 协议相对地址一律拒。
        for (bad in listOf("content://media/1", "ftp://a/b.png", "data:image/png;base64,AA", "a.png", "//a/b.png")) {
            assertEquals(bad, "", SplashPolicy.normalizeUrl(bad))
            assertFalse(bad, SplashPolicy.isValidUrl(bad))
        }
        assertEquals("file:///sdcard/a.png", SplashPolicy.normalizeUrl("file:///sdcard/a.png"))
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
        // ★ 2026-12-06 校正：实现文案已改成「开关已开但没有图」（启动图/Logo 都走本地图片，
        //   URL 那一套是历史形态）。
        val missing = SplashPolicy.describe(true, "", true, "", false, false, false)
        assertTrue(missing.contains("开关已开但没有图"))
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
        // ★ 2026-12-06 校正：9.21 新增了三个 `roam.splash921(...)` 钩点，
        //   `ALL_SIGS` 现在是 7 条（4 条 7.4 锚点 + 3 条 9.21 锚点）。
        val sigs = SplashPolicy.ALL_SIGS
        assertEquals(7, sigs.size)
        assertEquals(sigs.size, sigs.toSet().size)
        for (sig in sigs) {
            assertTrue(sig, sig.startsWith("roam.splash"))
        }
        assertTrue(sigs.contains(SplashPolicy.SIG_LOGO))
        assertTrue(sigs.contains(SplashPolicy.SIG_IMAGE))
        assertTrue(sigs.contains(SplashPolicy.SIG_MODE))
        assertTrue(sigs.contains(SplashPolicy.SIG_DARK))
        assertTrue(sigs.contains(SplashPolicy.SIG_921_BITMAP))
    }

    @Test
    fun `titles and hints are user facing`() {
        assertEquals("启动图与启动 Logo", SplashPolicy.TITLE)
        assertTrue(SplashPolicy.SUMMARY.contains("启动图"))
        // ★ 2026-12-06 校正：自 2026-11-08 起这两项都是**直接弹系统图库**
        //   （用户：「怎么还能输地址啊？」），标题也从「…URL」改成了「选择…」。
        assertEquals("选择启动页 Logo", SplashAction.TITLE_LOGO)
        assertEquals("选择启动图", SplashAction.TITLE_IMAGE)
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
        // ★ 2026-12-06：清空启动图时会顺手 `SplashFeature.clearMotion()`，那条路径
        //   会碰 `Prefs.appContext`（JVM 里是 null）→ 直接跳过文件删除，仍返回「已清除」。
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
            // 2026-12-06 动图标记：不在白名单会被 putLocal 静默拒写，
            // 表现就是「应用了动图但启动页还是静图」。
            "roam.splash_image_motion",
        )
        for (key in keys) {
            assertTrue(key, com.bilipnp.app.core.config.Prefs.KEY_WHITELIST.contains(key))
            assertTrue(key, com.bilipnp.app.core.config.Prefs.isAllowedKey(key))
        }
    }

    /**
     * 2026-12-06：静图 / 动图两个文件名必须分开。
     *
     * 共用 `image.img` 的话，动图的 mp4 会把静图覆盖掉 —— 首帧兜底、
     * 窗口背景、列表缩略图全部失效。
     */
    @Test
    fun `still and motion splash files are distinct`() {
        assertEquals("image.img", SplashFeature.STILL_FILE)
        assertEquals("image.mp4", SplashFeature.MOTION_FILE)
        assertNotEquals(SplashFeature.STILL_FILE, SplashFeature.MOTION_FILE)
    }
}
