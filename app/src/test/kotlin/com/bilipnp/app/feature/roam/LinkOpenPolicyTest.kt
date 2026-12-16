package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LinkOpenPolicy] 的 JVM 单测（批次7 E 区「在外部浏览器打开链接」的判定层）。
 *
 * 两类无法自解释的故障：**该外置的外链还在内置浏览器里**（功能像没生效），
 * 或**站内页面/深链被甩给系统浏览器**（点击直接失败，比不开功能更糟）。
 * 第三、四组用例专门看住后面这一类。
 */
class LinkOpenPolicyTest {

    private val web = "tv.danmaku.bili.ui.webview.MWebActivity"

    // ------------------------------------------------------------------ 开关与组件判定

    @Test
    fun `switch off keeps everything internal`() {
        assertEquals(
            LinkOpenAction.KEEP_INTERNAL,
            LinkOpenPolicy.decide(
                forceBrowserOn = false,
                componentClassName = web,
                scheme = "https",
                authority = "www.google.com",
            ),
        )
    }

    @Test
    fun `non web component is never rewritten`() {
        val others = listOf(
            "tv.danmaku.bili.ui.main2.MainActivity",
            "tv.danmaku.bili.ui.video.VideoDetailsActivity",
            "com.bilibili.web.MWebActivityHelper", // 含该串但不是后缀 → 不算
            "",
        )
        for (c in others) {
            assertFalse("$c must not be treated as web activity", LinkOpenPolicy.isWebActivity(c))
            assertEquals(
                LinkOpenAction.KEEP_INTERNAL,
                LinkOpenPolicy.decide(true, c, "https", "www.google.com"),
            )
        }
    }

    @Test
    fun `web activity suffix matches the real 7_4_0 class name`() {
        assertTrue(LinkOpenPolicy.isWebActivity(web))
        assertTrue(LinkOpenPolicy.isWebActivity("MWebActivity"))
        // 7.4.0 也有以它作 superclass 的子类；只要类名后缀是 MWebActivity 都在治理面内
        assertTrue(LinkOpenPolicy.isWebActivity("tv.danmaku.bili.ui.webview.BangumiMWebActivity"))
        assertFalse(LinkOpenPolicy.isWebActivity(null))
    }

    // ------------------------------------------------------------------ 站内域（保持内部）

    @Test
    fun `bilibili owned hosts stay internal`() {
        val keep = listOf(
            "www.bilibili.com",
            "bilibili.com",
            "m.bilibili.com",
            "b23.tv",
            "www.b23.tv",
            "space.bilibili.com",
        )
        for (h in keep) {
            assertTrue("$h should be keep-internal", LinkOpenPolicy.isKeepInternalAuthority(h))
            assertEquals(
                "https://$h/x",
                LinkOpenAction.KEEP_INTERNAL,
                LinkOpenPolicy.decide(true, web, "https", h),
            )
        }
    }

    @Test
    fun `keep internal host check tightens the upstream full match`() {
        assertTrue(LinkOpenPolicy.isKeepInternalAuthority("www.bilibili.com"))
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority("www.bilibili.com.cn"))
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority("bilibili.com.evil.io"))
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority("notbilibili.com.example"))
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority(""))
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority(null))
        // F13 的两条新增边界
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority("evilbilibili.com"))
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority("evilbilibili.com.cn"))
        assertFalse(LinkOpenPolicy.isKeepInternalAuthority("xb23.tv"))
        assertTrue(LinkOpenPolicy.isKeepInternalAuthority("www.bilibili.com:443"))
        assertTrue(LinkOpenPolicy.isKeepInternalAuthority("b23.tv:8080"))
        assertTrue(LinkOpenPolicy.isKeepInternalAuthority("WWW.B23.TV:443"))
        assertEquals(".*bilibili\\.com|.*b23\\.tv", LinkOpenPolicy.KEEP_INTERNAL_HOST_REGEX)
    }

    @Test
    fun `bilibili owned host stays internal whatever the scheme case`() {
        // 站内域 + http（非 https）依然保持内部：host 判定优先，与 scheme 无关
        assertEquals(
            LinkOpenAction.KEEP_INTERNAL,
            LinkOpenPolicy.decide(true, web, "http", "www.bilibili.com"),
        )
        // 现实中 `Uri.getAuthority()` 一般已小写，这条只为把「大小写不敏感」这件事钉住。
        assertEquals(
            LinkOpenAction.KEEP_INTERNAL,
            LinkOpenPolicy.decide(true, web, "https", "WWW.BILIBILI.COM"),
        )
        assertEquals(
            LinkOpenAction.KEEP_INTERNAL,
            LinkOpenPolicy.decide(true, web, "https", "WWW.BILIBILI.COM:443"),
        )
    }

    // ------------------------------------------------------------------ 外链（改写）

    @Test
    fun `external https host is rewritten to action view`() {
        val external = listOf(
            "www.google.com",
            "example.com",
            "github.com",
            "s.click.taobao.com",
            "youtu.be",
        )
        for (h in external) {
            assertEquals(
                "$h should open externally",
                LinkOpenAction.OPEN_EXTERNAL,
                LinkOpenPolicy.decide(true, web, "https", h),
            )
        }
        assertEquals(LinkOpenPolicy.EXTERNAL_ACTION, "android.intent.action.VIEW")
    }

    @Test
    fun `http scheme is also rewritten`() {
        assertEquals(
            LinkOpenAction.OPEN_EXTERNAL,
            LinkOpenPolicy.decide(true, web, "http", "example.com"),
        )
    }

    @Test
    fun `scheme check is case insensitive`() {
        assertEquals(
            LinkOpenAction.OPEN_EXTERNAL,
            LinkOpenPolicy.decide(true, web, "HTTPS", "example.com"),
        )
        assertEquals(
            LinkOpenAction.OPEN_EXTERNAL,
            LinkOpenPolicy.decide(true, web, "Http", "example.com"),
        )
        assertTrue(LinkOpenPolicy.isExternalScheme("hTtPs"))
    }

    // ------------------------------------------------------------------ 深链 / 缺失字段（保持内部）

    @Test
    fun `deep links are never externalized`() {
        val schemes = listOf("bilibili", "bilibili://", "bstar", "file", "ftp", "intent", "market")
        for (s in schemes) {
            assertEquals(
                "$s must stay internal",
                LinkOpenAction.KEEP_INTERNAL,
                LinkOpenPolicy.decide(true, web, s, "video"),
            )
            assertFalse(LinkOpenPolicy.isExternalScheme(s))
        }
        assertFalse(LinkOpenPolicy.isExternalScheme(null))
        assertFalse(LinkOpenPolicy.isExternalScheme(""))
    }

    @Test
    fun `missing authority or scheme keeps internal`() {
        assertEquals(LinkOpenAction.KEEP_INTERNAL, LinkOpenPolicy.decide(true, web, "https", null))
        // 无 scheme（URI 不带 scheme）→ 本模块不外置
        assertEquals(LinkOpenAction.KEEP_INTERNAL, LinkOpenPolicy.decide(true, web, null, "example.com"))
        assertEquals(LinkOpenAction.KEEP_INTERNAL, LinkOpenPolicy.decide(true, null, null, null))
    }

    @Test
    fun `empty authority counts as external like upstream matches semantics`() {
        assertEquals(
            LinkOpenAction.OPEN_EXTERNAL,
            LinkOpenPolicy.decide(true, web, "https", ""),
        )
    }

    // ------------------------------------------------------------------ 日志行

    @Test
    fun `describe carries every decision input`() {
        val line = LinkOpenPolicy.describe(web, "https", "example.com", LinkOpenAction.OPEN_EXTERNAL)
        assertTrue(line.contains("action=OPEN_EXTERNAL"))
        assertTrue(line.contains("scheme=https"))
        assertTrue(line.contains("authority=example.com"))
        assertTrue(line.contains(web))
    }
}
