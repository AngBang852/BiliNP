package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「服务器连接」的纯逻辑单测（2026-11-04）。
 *
 * 只测不碰 `Prefs` 的那半边：地址规范化、host 提取、候选顺序、official 判定、降级顺序。
 * 读写配置的部分属于设备层，与 `SponsorUi`/`SubtitleStylePolicy` 同一分工。
 */
class SponsorServerTest {

    // ---- normalize ----------------------------------------------------------

    @Test
    fun `normalizes bare host to https`() {
        assertEquals("https://bsbsb.cc", SponsorServer.normalize("bsbsb.cc"))
        assertEquals("https://bsbsb.cc", SponsorServer.normalize("  https://bsbsb.cc/  "))
    }

    @Test
    fun `keeps explicit http and port`() {
        assertEquals(
            "http://103.236.70.57:9876",
            SponsorServer.normalize("http://103.236.70.57:9876"),
        )
        assertEquals("https://example.com:8443", SponsorServer.normalize("example.com:8443"))
    }

    @Test
    fun `strips trailing path-less slashes only`() {
        assertEquals("https://example.com", SponsorServer.normalize("https://example.com///"))
        // 带路径的地址保留路径（自定义中转常见 `/test` 前缀）
        assertEquals("https://example.com/test/api", SponsorServer.normalize("https://example.com/test/api"))
    }

    @Test
    fun `rejects garbage`() {
        assertNull(SponsorServer.normalize(null))
        assertNull(SponsorServer.normalize(""))
        assertNull(SponsorServer.normalize("   "))
        assertNull(SponsorServer.normalize("ftp://example.com"))
        assertNull(SponsorServer.normalize("https://"))
        assertNull(SponsorServer.normalize("https:///path"))
    }

    // ---- hostOf -------------------------------------------------------------

    @Test
    fun `host includes port when present`() {
        assertEquals("bsbsb.top", SponsorServer.hostOf("https://bsbsb.top"))
        assertEquals("103.236.70.57:9876", SponsorServer.hostOf("http://103.236.70.57:9876"))
        assertEquals("", SponsorServer.hostOf("nonsense"))
    }

    // ---- candidates ---------------------------------------------------------

    @Test
    fun `order is main then backups then custom`() {
        val list = SponsorServer.candidates(emptySet(), "https://mine.example")
        assertEquals("https://bsbsb.top", list[0])
        assertEquals("https://bsbsb.cc", list[1])
        assertEquals("http://103.236.70.57:9876", list[2])
        assertEquals("https://mine.example", list[3])
    }

    @Test
    fun `disabled node is skipped`() {
        val list = SponsorServer.candidates(setOf("https://bsbsb.cc"), null)
        assertFalse(list.contains("https://bsbsb.cc"))
        assertTrue(list.contains("https://bsbsb.top"))
    }

    @Test
    fun `custom deduplicated against official`() {
        val list = SponsorServer.candidates(emptySet(), "https://bsbsb.top")
        assertEquals(1, list.count { it == "https://bsbsb.top" })
    }

    @Test
    fun `empty custom adds nothing`() {
        val list = SponsorServer.candidates(emptySet(), "")
        assertEquals(3, list.size)
    }

    // ---- nextAfter（降级顺序）------------------------------------------------

    @Test
    fun `next after main is first backup`() {
        assertEquals("https://bsbsb.cc", SponsorServer.nextAfter("https://bsbsb.top"))
    }

    @Test
    fun `next after last candidate is null when no custom`() {
        assertNull(SponsorServer.nextAfter("http://103.236.70.57:9876"))
    }

    @Test
    fun `next after unknown base falls back to first`() {
        assertEquals("https://bsbsb.top", SponsorServer.nextAfter("https://unknown.example"))
    }

    // ---- isOfficial / labelOf ----------------------------------------------

    @Test
    fun `official detection`() {
        assertTrue(SponsorServer.isOfficial("https://bsbsb.top"))
        assertTrue(SponsorServer.isOfficial("bsbsb.cc"))
        assertFalse(SponsorServer.isOfficial("https://mine.example"))
        assertFalse(SponsorServer.isOfficial(null))
    }

    @Test
    fun `labels`() {
        assertEquals("主站", SponsorServer.labelOf("https://bsbsb.top"))
        assertEquals("备用 1", SponsorServer.labelOf("https://bsbsb.cc"))
        assertEquals("备用 2（官方别名）", SponsorServer.labelOf("http://103.236.70.57:9876"))
        assertEquals("自定义", SponsorServer.labelOf("https://mine.example"))
    }

    @Test
    fun `all list includes disabled nodes`() {
        val all = SponsorServer.all(null)
        assertEquals(3, all.size)
        assertEquals("https://bsbsb.top", all[0])
    }
}