package com.bilipnp.app.feature.compat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [PreviewNotice] 纯逻辑：说明解析、充电路由白名单、aid 缓存 TTL/LRU。 */
class PreviewNoticeTest {

    private fun viewInfoOf(title: String, subtitle: String, link: String): ByteArray {
        val prompt = ProtoWire.Writer()
            .message(1, ProtoWire.Writer().text(1, title).bytes())
            .text(2, subtitle)
            .message(6, ProtoWire.Writer().text(6, link).bytes())
        return ProtoWire.Writer().message(2, prompt.bytes()).bytes()
    }

    @Test
    fun parseNotice_extractsTitleSubtitleLink() {
        val notice = PreviewNotice.parseNotice(viewInfoOf("试看 6 分钟", "充电专享", "https://www.bilibili.com/h5/upower/pay?oid=1"))
        assertEquals("试看 6 分钟\n充电专享", notice.message)
        assertEquals("https://www.bilibili.com/h5/upower/pay?oid=1", notice.link)
    }

    @Test
    fun parseNotice_emptyPromptFallsBack() {
        val notice = PreviewNotice.parseNotice(ByteArray(0))
        assertEquals(PreviewNotice.FALLBACK_MESSAGE, notice.message)
        assertEquals("", notice.link)
    }

    @Test
    fun parseNotice_whitespaceOnlyTrimsToFallback() {
        val notice = PreviewNotice.parseNotice(viewInfoOf("  ", "", ""))
        assertEquals(PreviewNotice.FALLBACK_MESSAGE, notice.message)
    }

    @Test
    fun safeRoute_payPathRewrittenToNativeIndex() {
        assertEquals("/h5/upower/index", PreviewNotice.safeRoute("https", "www.bilibili.com", "/h5/upower/pay"))
    }

    @Test
    fun safeRoute_officialDomainsPassThrough() {
        assertEquals("/h5/upower/index", PreviewNotice.safeRoute("https", "www.bilibili.com", "/h5/upower/index"))
        assertEquals("/x", PreviewNotice.safeRoute("https", "sub.bilibili.com", "/x"))
        // ★ 2026-12-04：`bilibili://` 不再无条件放行 —— 原来这条断言钉的是
        //   「任意深链都交给路由器」这个开放重定向行为。现在只允许充电页。
        assertNull(PreviewNotice.safeRoute("bilibili", "any.host", "/video/av1"))
        assertEquals("/h5/upower/index", PreviewNotice.safeRoute("bilibili", "any.host", "/h5/upower/pay"))
    }

    @Test
    fun safeRoute_foreignHostRejected() {
        assertNull(PreviewNotice.safeRoute("https", "evil.example.com", "/h5/upower/pay"))
        assertNull(PreviewNotice.safeRoute("http", "www.bilibili.com", "/h5/upower/index"))
        assertNull(PreviewNotice.safeRoute("https", null, "/h5/upower/pay"))
        assertNull(PreviewNotice.safeRoute(null, "www.bilibili.com", "/h5/upower/pay"))
        // 模仿域：bilibili.com.evil.example.com 不在白名单
        assertNull(PreviewNotice.safeRoute("https", "bilibili.com.evil.example.com", "/pay"))
    }

    // safeDestination(Uri.parse/rewrite) 依赖 android.net.Uri，属设备层逻辑，
    // JVM 单测 stub 无法验证；路由白名单的纯逻辑已由 safeRoute_* 全覆盖。

    @Test
    fun noticeCache_positiveAndNegativeTtl() {
        var now = 0L
        val cache = PreviewNotice.NoticeCache(8, 1000L, 100L, clock = { now })
        val notice = PreviewNotice.Notice("m", "l")
        cache.put(1L, notice)
        cache.put(2L, null)
        assertEquals(notice, cache.lookup(1L).value)
        assertTrue(cache.lookup(1L).present)
        assertTrue(cache.lookup(2L).present)
        assertNull(cache.lookup(2L).value) // 负缓存命中
        now = 150L
        assertFalse(cache.lookup(2L).present) // 负值 100ms 过期
        assertTrue(cache.lookup(1L).present) // 正值 1000ms 仍在
        now = 1100L
        assertFalse(cache.lookup(1L).present)
    }

    @Test
    fun noticeCache_evictsEldestWithinCapacity() {
        var now = 0L
        val cache = PreviewNotice.NoticeCache(2, 10_000L, 10_000L, clock = { now })
        cache.put(1L, PreviewNotice.Notice("a", ""))
        cache.put(2L, PreviewNotice.Notice("b", ""))
        now = 1L
        cache.put(3L, PreviewNotice.Notice("c", "")) // 容量 2，触发 LRU 驱逐 1
        assertFalse(cache.lookup(1L).present)
        assertTrue(cache.lookup(2L).present)
        assertTrue(cache.lookup(3L).present)
    }

    @Test
    fun constants_matchUpstreamContract() {
        // 9.20+ 统一详情页（7.4.0 的 `com.bilibili.video.videodetail.VideoDetailsActivity` 已消失；
        // PreviewNotice 的 KDoc 记的是 dexsql 实测 onCreate/onBackPressed 在位）。
        assertEquals(
            "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity",
            PreviewNotice.ACTIVITY,
        )
        assertEquals("videoview_container_page", PreviewNotice.HOST_CONTAINER_ID)
        assertEquals("tv.danmaku.bili", PreviewNotice.HOST_PACKAGE)
        assertArrayEquals(longArrayOf(0L, 250L, 800L, 1600L), PreviewNotice.RENDER_DELAYS_MS)
        assertEquals(32, PreviewNotice.CACHE_MAX_ENTRIES)
        assertEquals(300_000L, PreviewNotice.CACHE_TTL_MS)
        assertEquals(1_000L, PreviewNotice.CACHE_NEGATIVE_TTL_MS)
        assertEquals("com.bilibili.lib.blrouter.RouteRequest\$Builder", PreviewNotice.ROUTE_REQUEST_BUILDER)
        assertEquals("com.bilibili.lib.blrouter.BLRouter", PreviewNotice.BLROUTER)
    }
}
