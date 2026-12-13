package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「净化开屏页面」四条路径的常量契约。
 *
 * 这些字符串是 2026-11-06 用 dexsql 在 `_scratch/phone-bili-base-20261026.apk` 上逐个查过的
 * （见 [SplashAdPaths] 的 KDoc 表）。写死成断言的目的：谁改了类名/方法名，测试先红，
 * 而不是等用户反馈「开屏还有广告」再回头翻 dex。
 */
class SplashAdPathsTest {

    @Test
    fun `class names match 9_21 dex`() {
        assertEquals("tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo", SplashAdPaths.SPLASH_CLASS)
        assertEquals(
            "tv.danmaku.bili.splash.ad.model.SplashShowStrategy",
            SplashAdPaths.SHOW_STRATEGY_CLASS,
        )
        assertEquals("tv.danmaku.bili.ui.splash.ad.z", SplashAdPaths.HELPER_CLASS)
        assertEquals(
            "tv.danmaku.bili.splash.ad.page.HotSplashActivity",
            SplashAdPaths.HOT_SPLASH_ACTIVITY,
        )
        assertEquals(
            "tv.danmaku.bili.ui.splash.event.EventSplashStorage",
            SplashAdPaths.EVENT_SPLASH_STORAGE,
        )
    }

    @Test
    fun `method names match dex`() {
        assertEquals("isValid", SplashAdPaths.METHOD_IS_VALID)
        assertEquals("isEmptyAd", SplashAdPaths.METHOD_STRATEGY_VALID)
        assertEquals("k", SplashAdPaths.METHOD_HOT_LAUNCH)
        assertEquals("g", SplashAdPaths.METHOD_EVENT_ATTACH)
    }

    @Test
    fun `switch key is the prefs key`() {
        // 钩子跑在宿主进程里、拿的是字面量副本；两边必须同值，否则菜单开了钩子仍然 pass-through。
        assertEquals(Prefs.K_ROAM_PURIFY_SPLASH, SplashAdPaths.SWITCH_KEY)
    }

    @Test
    fun `sites are unique and outside the used range`() {
        val sites = listOf(
            SplashAdPaths.SITE_SPLASH_VALID,
            SplashAdPaths.SITE_SHOW_STRATEGY,
            SplashAdPaths.SITE_HOT_LAUNCH,
            SplashAdPaths.SITE_EVENT_SPLASH,
        )
        assertEquals(sites.size, sites.toSet().size)
        assertEquals(0, SplashAdPaths.SITE_SPLASH_VALID)
        // site47-54 是 AB 配置面，新站点必须排在它们之后，避免报告里撞号。
        for (s in sites.drop(1)) assertTrue("site=$s", s > 54)
    }

    @Test
    fun `every path has a diagnostic signature`() {
        // 2026-12：第 5 条路径 `SplashManager#a(Z,SplashSource)`（方法名混淆成 `a`，site 172），
        // 对应「启动图选择」入口，与另外四条同属开屏净化。
        assertEquals(5, SplashAdPaths.ALL_SIGS.size)
        assertTrue(SplashAdPaths.ALL_SIGS.contains(SplashAdPaths.SIG_VALID))
        assertTrue(SplashAdPaths.ALL_SIGS.contains(SplashAdPaths.SIG_STRATEGY))
        assertTrue(SplashAdPaths.ALL_SIGS.contains(SplashAdPaths.SIG_HOT_LAUNCH))
        assertTrue(SplashAdPaths.ALL_SIGS.contains(SplashAdPaths.SIG_EVENT_SPLASH))
        assertTrue(SplashAdPaths.ALL_SIGS.contains(SplashAdPaths.SIG_SELECT))
        for (sig in SplashAdPaths.ALL_SIGS) {
            assertTrue(
                sig,
                sig.endsWith("#isValid") || sig.endsWith("#isEmptyAd") ||
                    sig.contains("#onCreate(") || sig.contains("#g(") ||
                    sig.contains("SplashManager#a("),
            )
        }
    }

    @Test
    fun `gate only blocks when switch is on`() {
        assertTrue(SplashAdPaths.shouldBlock(true))
        assertFalse(SplashAdPaths.shouldBlock(false))
    }

    @Test
    fun `describe states switch and armed count`() {
        // 分母是路径总数（现为 5 条），不是写死的 4。
        val total = SplashAdPaths.ALL_SIGS.size
        val on = SplashAdPaths.describe(enabled = true, armed = total)
        assertTrue(on.contains("$total/$total"))
        assertTrue(on.contains("switch=on"))
        val off = SplashAdPaths.describe(enabled = false, armed = total)
        assertTrue(off.contains("switch=off"))
        assertTrue(off.contains("pass-through"))
    }
}
