package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalDownloaderPolicyTest {

    @Test
    fun anchorsAreVerbatim() {
        assertEquals(119, ExternalDownloaderPolicy.SITE_MENU)
        assertEquals(120, ExternalDownloaderPolicy.SITE_URL)
        assertEquals("roam.external_downloader", ExternalDownloaderPolicy.KEY_ON)
        assertEquals("roam.external_downloader.pkg", ExternalDownloaderPolicy.KEY_PKG)
        assertEquals(
            "tv.danmaku.bili.ui.video.videodetail.function.MenuFuncSegment",
            ExternalDownloaderPolicy.MENU_CLASS,
        )
        assertEquals("r1", ExternalDownloaderPolicy.MENU_METHOD)
        assertEquals("com.bapis.bilibili.app.playurl.v1.PlayURLMoss", ExternalDownloaderPolicy.PLAYURL_MOSS)
        assertEquals("playView", ExternalDownloaderPolicy.PLAY_VIEW_METHOD)
        assertEquals("VIDEO_DOWNLOAD", ExternalDownloaderPolicy.ITEM_DOWNLOAD)
        assertEquals("android.intent.action.VIEW", ExternalDownloaderPolicy.ACTION_VIEW)
    }

    @Test
    fun versionNoteAdmitsHalfImplementation() {
        val note = ExternalDownloaderPolicy.versionNote()
        assertTrue(note, note.contains("onMenuClick"))
        assertTrue(note, note.contains("MenuFuncSegment.r1"))
        assertTrue(note, note.contains("baseUrl"))
        assertTrue(note, note.contains("半装"))
    }

    @Test
    fun downloadItemIsMatchedBySubstring() {
        assertTrue(ExternalDownloaderPolicy.isDownloadItem("VIDEO_DOWNLOAD"))
        assertTrue(ExternalDownloaderPolicy.isDownloadItem("menu_download"))
        // 上游是等值判定，本模块只能拿 id 字符串 ⇒ 子串语义
        assertTrue(ExternalDownloaderPolicy.isDownloadItem("MENU_VIDEO_DOWNLOAD_V2"))
        assertFalse(ExternalDownloaderPolicy.isDownloadItem("VIDEO_UPLOAD"))
        assertFalse(ExternalDownloaderPolicy.isDownloadItem(""))
        assertFalse(ExternalDownloaderPolicy.isDownloadItem(null))
    }

    @Test
    fun firstUrlSkipsBlanksAndTrims() {
        assertEquals(
            "https://a.example/v.m4s",
            ExternalDownloaderPolicy.firstUrl(listOf(null, "", "  ", " https://a.example/v.m4s ")),
        )
        assertNull(ExternalDownloaderPolicy.firstUrl(listOf(null, "", " ")))
        assertNull(ExternalDownloaderPolicy.firstUrl(emptyList()))
    }

    @Test
    fun launchSpecRequiresPackageAndHttpUrl() {
        val spec = ExternalDownloaderPolicy.launchSpec(" com.example.dl ", " https://a.example/v.m4s ")
        assertEquals("com.example.dl", spec?.pkg)
        assertEquals("https://a.example/v.m4s", spec?.data)
        assertEquals(true, spec?.newTask)
        // 包名空 / 地址空 / 非 http(s) 一律不接管
        assertNull(ExternalDownloaderPolicy.launchSpec("", "https://a.example/v.m4s"))
        assertNull(ExternalDownloaderPolicy.launchSpec("   ", "https://a.example/v.m4s"))
        assertNull(ExternalDownloaderPolicy.launchSpec("com.example.dl", ""))
        assertNull(ExternalDownloaderPolicy.launchSpec("com.example.dl", "file:///sdcard/v.m4s"))
        assertNull(ExternalDownloaderPolicy.launchSpec(null, null))
    }

    @Test
    fun normalizePackageTrimsOnly() {
        assertEquals("", ExternalDownloaderPolicy.normalizePackage(null))
        assertEquals("", ExternalDownloaderPolicy.normalizePackage("   "))
        assertEquals("a.b.c", ExternalDownloaderPolicy.normalizePackage("  a.b.c  "))
    }

    @Test
    fun describeHasThreeStates() {
        assertEquals("off", ExternalDownloaderPolicy.describe(false, "a.b.c"))
        assertEquals("on (no package)", ExternalDownloaderPolicy.describe(true, ""))
        assertEquals("on -> a.b.c", ExternalDownloaderPolicy.describe(true, "a.b.c"))
    }

    @Test
    fun urlTtlIsBounded() {
        assertTrue(ExternalDownloaderPolicy.URL_TTL_MS > 0)
        assertTrue(ExternalDownloaderPolicy.URL_TTL_MS <= 60 * 60 * 1000L)
    }

    @Test
    fun keysAreWhitelistedWithDefaults() {
        for (key in ExternalDownloaderPolicy.KEYS) {
            assertTrue(key, Prefs.KEY_WHITELIST.contains(key))
            assertTrue(key, Prefs.isAllowedKey(key))
        }
        assertTrue(ExternalDownloaderPolicy.KEY_ON.startsWith("roam."))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals(false, defaults[ExternalDownloaderPolicy.KEY_ON])
        assertEquals("", defaults[ExternalDownloaderPolicy.KEY_PKG])
    }
}
