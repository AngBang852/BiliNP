package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次8 · A 区纯逻辑层测试。
 *
 * 每条用例都对应 `UnlockPolicy` 的一条判定，重点是**红线**：
 * 不内置服务器（空 ⇒ 不激活）、服务器只认 http/https、访问密钥永不进日志。
 */
class UnlockPolicyTest {

    @Test
    fun `nothing is active when every server is blank`() {
        // 默认状态下（键全空）解锁链路必须完全不激活——这是「不内置第三方服务器」的形式化
        val servers = UnlockPolicy.AREAS.associateWith { "" }
        assertTrue(UnlockPolicy.activeServers(servers).isEmpty())
        assertFalse(UnlockPolicy.unlockActive(mainFunc = true, servers = servers))
        assertEquals(UnlockPolicy.MSG_NO_SERVER, UnlockPolicy.summary(servers, ""))
    }

    @Test
    fun `one valid server plus main switch activates the unlock path`() {
        val servers = mapOf("hk" to "https://example.invalid/api", "th" to "", "tw" to " ", "cn" to null)
        assertEquals(setOf("hk"), UnlockPolicy.activeServers(servers).keys)
        assertTrue(UnlockPolicy.unlockActive(mainFunc = true, servers = servers))
        // 总闸关着时，就算填了服务器也不激活
        assertFalse(UnlockPolicy.unlockActive(mainFunc = false, servers = servers))
    }

    @Test
    fun `only http and https servers are accepted`() {
        // 否则等于把请求目标交给任意 scheme（file:// 读本地、content:// 读别家 provider）
        assertFalse(UnlockPolicy.validateServer("file:///etc/hosts").ok)
        assertFalse(UnlockPolicy.validateServer("content://com.other.provider/x").ok)
        assertFalse(UnlockPolicy.validateServer("javascript:alert(1)").ok)
        assertFalse(UnlockPolicy.validateServer("httpx://example.invalid").ok)
        assertTrue(UnlockPolicy.validateServer("http://example.invalid").ok)
        assertTrue(UnlockPolicy.validateServer("HTTPS://Example.Invalid/api?x=1").ok)
    }

    @Test
    fun `server verdict carries a readable message for every rejection`() {
        assertEquals(UnlockPolicy.MSG_NO_SERVER, UnlockPolicy.validateServer(null).message)
        assertEquals(UnlockPolicy.MSG_NO_SERVER, UnlockPolicy.validateServer("   ").message)
        assertEquals(UnlockPolicy.MSG_BAD_CHARS, UnlockPolicy.validateServer("https://a b.invalid").message)
        assertEquals(UnlockPolicy.MSG_BAD_CHARS, UnlockPolicy.validateServer("https://a\nb.invalid").message)
        assertEquals(UnlockPolicy.MSG_BAD_SCHEME, UnlockPolicy.validateServer("example.invalid").message)
        assertEquals(UnlockPolicy.MSG_TOO_LONG, UnlockPolicy.validateServer("https://" + "a".repeat(UnlockPolicy.MAX_SERVER_LEN)).message)
        assertNull(UnlockPolicy.validateServer("https://example.invalid").message)
    }

    @Test
    fun `server address is trimmed but otherwise preserved`() {
        val verdict = UnlockPolicy.validateServer("  https://example.invalid/api/v2  ")
        assertTrue(verdict.ok)
        assertEquals("https://example.invalid/api/v2", verdict.url)
    }

    @Test
    fun `area usability follows the area server plus the main switch`() {
        val servers = mapOf("th" to "https://th.invalid", "hk" to "")
        assertTrue(UnlockPolicy.areaUsable("th", mainFunc = true, servers = servers))
        assertFalse(UnlockPolicy.areaUsable("th", mainFunc = false, servers = servers))
        assertFalse(UnlockPolicy.areaUsable("hk", mainFunc = true, servers = servers))
        assertFalse(UnlockPolicy.areaUsable("tw", mainFunc = true, servers = servers))
    }

    @Test
    fun `thai area uses the upstream mobi_app and build`() {
        // 上游 C0331p1.java:947 —— 泰区分支固定 mobi_app=bstar_a / build=1080003
        assertEquals("bstar_a", UnlockPolicy.TH_MOBI_APP)
        assertEquals("1080003", UnlockPolicy.TH_BUILD)
        assertEquals("android", UnlockPolicy.DEFAULT_MOBI_APP)
    }

    @Test
    fun `search area additionally requires the hidden switch`() {
        // 上游 R0.java:2055/2108/2684 —— 这两个键命中后还要 hidden 才真正生效
        assertTrue(UnlockPolicy.searchAreaEnabled(bangumi = true, movie = false, hidden = true))
        assertTrue(UnlockPolicy.searchAreaEnabled(bangumi = false, movie = true, hidden = true))
        assertFalse(UnlockPolicy.searchAreaEnabled(bangumi = true, movie = true, hidden = false))
        assertFalse(UnlockPolicy.searchAreaEnabled(bangumi = false, movie = false, hidden = true))
    }

    @Test
    fun `add area requires the main switch`() {
        assertTrue(UnlockPolicy.addAreaEnabled(true, false, false, mainFunc = true))
        assertTrue(UnlockPolicy.addAreaEnabled(false, false, true, mainFunc = true))
        assertFalse(UnlockPolicy.addAreaEnabled(true, true, true, mainFunc = false))
        assertFalse(UnlockPolicy.addAreaEnabled(false, false, false, mainFunc = true))
    }

    @Test
    fun `access key is masked and never revealed in full`() {
        assertEquals("abcd…yz", UnlockPolicy.maskAccessKey("abcdefghijklmnyz"))
        assertEquals("***", UnlockPolicy.maskAccessKey("abc"))
        assertEquals("", UnlockPolicy.maskAccessKey("   "))
        assertEquals("", UnlockPolicy.maskAccessKey(null))
        val masked = UnlockPolicy.maskAccessKey("0123456789abcdef")
        assertFalse(masked.contains("6789"))
        assertFalse(masked.contains("abcdef"))
    }

    @Test
    fun `access key injection skips blank values`() {
        assertTrue(UnlockPolicy.shouldInjectAccessKey("key123"))
        assertFalse(UnlockPolicy.shouldInjectAccessKey(""))
        assertFalse(UnlockPolicy.shouldInjectAccessKey("   "))
        assertFalse(UnlockPolicy.shouldInjectAccessKey(null))
    }

    @Test
    fun `thai comment override is gated by the main switch`() {
        assertTrue(UnlockPolicy.forceThComment(enabled = true, mainFunc = true))
        assertFalse(UnlockPolicy.forceThComment(enabled = true, mainFunc = false))
        assertFalse(UnlockPolicy.forceThComment(enabled = false, mainFunc = true))
    }

    @Test
    fun `summary lists only usable areas and the masked key`() {
        val servers = mapOf(
            "hk" to "https://hk.invalid",
            "th" to "",
            "tw" to "ftp://tw.invalid",
            "cn" to "https://cn.invalid",
        )
        val text = UnlockPolicy.summary(servers, "0123456789abcdef")
        assertTrue(text.contains("港区"))
        assertTrue(text.contains("大陆"))
        assertFalse(text.contains("泰区"))
        assertFalse(text.contains("台区"))
        assertTrue(text.contains("0123…ef"))
        assertFalse(text.contains("https://hk.invalid"))
    }

    @Test
    fun `describe never leaks addresses or the raw key`() {
        val servers = mapOf("hk" to "https://hk.invalid/secret-path", "th" to "https://th.invalid")
        val line = UnlockPolicy.describe(mainFunc = true, servers = servers, accessKey = "supersecretkey")
        assertTrue(line.contains("areas=hk,th"))
        assertTrue(line.contains("key=yes"))
        assertFalse(line.contains("hk.invalid"))
        assertFalse(line.contains("th.invalid"))
        assertFalse(line.contains("supersecretkey"))
    }

    @Test
    fun `area table is pinned to the upstream server keys`() {
        // 键顺序与上游 C0264m0.java:368 一致；改这里必须同时改 Prefs 的 K_ROAM_*_SERVER 与清单
        assertEquals(listOf("hk", "th", "tw", "cn"), UnlockPolicy.AREAS)
        assertEquals(setOf("hk", "th", "tw", "cn"), UnlockPolicy.AREA_LABELS.keys)
    }

    @Test
    fun `download rights only ever allow, never take away`() {
        // 宿主说能下就照旧；宿主说不能下，开关开着才放开
        assertTrue(UnlockPolicy.downloadAllowed(on = true, hostAllows = false))
        assertTrue(UnlockPolicy.downloadAllowed(on = true, hostAllows = true))
        assertTrue(UnlockPolicy.downloadAllowed(on = false, hostAllows = true))
        assertFalse(UnlockPolicy.downloadAllowed(on = false, hostAllows = false))
    }

    @Test
    fun `mini play is forced only for the MINIPLAYER menu type`() {
        assertTrue(UnlockPolicy.miniPlayForced(mainFunc = true, miniPlayOn = true, "MINIPLAYER"))
        assertTrue(UnlockPolicy.miniPlayForced(mainFunc = true, miniPlayOn = true, "PlayConfigType.MINIPLAYER"))
        assertFalse(UnlockPolicy.miniPlayForced(mainFunc = true, miniPlayOn = true, "FULLSCREEN"))
        assertFalse(UnlockPolicy.miniPlayForced(mainFunc = true, miniPlayOn = true, null))
        // 上游 C0161h6.java:1032 —— main_func 与 allow_mini_play 缺一不可
        assertFalse(UnlockPolicy.miniPlayForced(mainFunc = false, miniPlayOn = true, "MINIPLAYER"))
        assertFalse(UnlockPolicy.miniPlayForced(mainFunc = true, miniPlayOn = false, "MINIPLAYER"))
    }

    @Test
    fun `download and mini play anchors are pinned to the 740 evidence`() {
        // JVM 方法名不能带点号，所以 7.4.0 写成 740；证据：smali15 helper/i.smali:166 /
        // smali10 BiliVideoDetail.smali:507 / smali3 PlayConfig$PlayMenuConfig.smali
        assertEquals("com.bilibili.bangumi.ui.page.detail.helper.i", UnlockPolicy.BANGUMI_RIGHTS_HELPER)
        assertEquals("G", UnlockPolicy.BANGUMI_RIGHTS_METHOD)
        assertEquals("tv.danmaku.bili.videopage.data.view.model.BiliVideoDetail", UnlockPolicy.UGC_DETAIL_CLASS)
        assertEquals("canDownload", UnlockPolicy.UGC_CAN_DOWNLOAD_METHOD)
        assertEquals("MINIPLAYER", UnlockPolicy.MINI_PLAY_TYPE)
    }

    @Test
    fun `download rights feature sites and signatures are pinned`() {
        // 站点号唯一性：37/38/39 必须与 roam 已占用的 26..36 不冲突
        assertEquals(37, DownloadRightsFeature.SITE_BANGUMI)
        assertEquals(38, DownloadRightsFeature.SITE_UGC)
        assertEquals(39, DownloadRightsFeature.SITE_MINI_PLAY)
        assertEquals("roam.allow_download(bangumi helper.i.G)", DownloadRightsFeature.SIG_BANGUMI)
        assertEquals("roam.allow_download(BiliVideoDetail.canDownload)", DownloadRightsFeature.SIG_UGC)
        assertEquals("roam.allow_mini_play(PlayMenuConfig ctor)", DownloadRightsFeature.SIG_MINI_PLAY)
        assertEquals("com.bilibili.lib.media.resource.PlayConfig\$PlayMenuConfig", DownloadRightsFeature.HOST_MENU_CONFIG)
    }
}
