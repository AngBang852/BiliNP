package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LinkOpenPolicy] 的 JVM 单测（批次7 E 区「在外部浏览器打开链接」的判定层）。
 *
 * 这里锁的是**与上游 `Q0` case11 逐条件对应的真值表**。任何一个格子反了，用户会遇到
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
        // 只有内置浏览器才是改写对象（上游 className.endsWith("MWebActivity")）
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
        // 上游 C0301nf.c 用 matcher.matches()（全匹配）→ 只认"以 bilibili.com / b23.tv 结尾"。
        // 本模块改成点边界后缀匹配（F13：上游会把 evilbilibili.com 判成站内），并剥端口。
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
        // 上游正则原文字面仍保留（审计取证用；行为已不依赖它）
        assertEquals(".*bilibili\\.com|.*b23\\.tv", LinkOpenPolicy.KEEP_INTERNAL_HOST_REGEX)
    }

    @Test
    fun `bilibili owned host stays internal whatever the scheme case`() {
        // 站内域 + http（非 https）依然保持内部：host 判定优先，与 scheme 无关
        assertEquals(
            LinkOpenAction.KEEP_INTERNAL,
            LinkOpenPolicy.decide(true, web, "http", "www.bilibili.com"),
        )
        // 大写 host：上游 `matches()` 大小写敏感会判站外，本模块统一 lowercase 后判站内（收紧/纠偏第③处）。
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
        // 本模块的刻意偏离（见文件头）：上游不看 scheme，会把 bilibili:// 深链甩给系统浏览器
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
        // 上游要求 (data != null) && (authority != null)
        assertEquals(LinkOpenAction.KEEP_INTERNAL, LinkOpenPolicy.decide(true, web, "https", null))
        // 无 scheme（URI 不带 scheme）→ 本模块不外置
        assertEquals(LinkOpenAction.KEEP_INTERNAL, LinkOpenPolicy.decide(true, web, null, "example.com"))
        assertEquals(LinkOpenAction.KEEP_INTERNAL, LinkOpenPolicy.decide(true, null, null, null))
    }

    @Test
    fun `empty authority counts as external like upstream matches semantics`() {
        // "https:///path" 这种病态 URI：authority = ""，matches() 判否 → 与上游同为外置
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
