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
        assertEquals("https://bsb.prts.cc", list[0])
        assertEquals("https://mine.example", list[1])
        assertEquals(2, list.size)
        assertEquals(2, list.size)
    }

    @Test
    fun `disabled node is skipped`() {
        val list = SponsorServer.candidates(setOf("https://bsbsb.cc"), null)
        assertFalse(list.contains("https://bsbsb.cc"))
        assertTrue(list.contains("https://bsb.prts.cc"))
    }

    @Test
    fun `custom deduplicated against official`() {
        // 2026-12-21：官方主站已换成 bsb.prts.cc；填同一个地址只保留一条。
        val list = SponsorServer.candidates(emptySet(), "https://bsb.prts.cc")
        assertEquals(1, list.count { it == "https://bsb.prts.cc" })
    }

    @Test
    fun `dead host is dropped even when set as custom`() {
        // bsbsb.top 已停服（DEAD_HOSTS），即使写成自定义节点也不进候选。
        val list = SponsorServer.candidates(emptySet(), "https://bsbsb.top")
        assertEquals(0, list.count { it == "https://bsbsb.top" })
    }

    @Test
    fun `empty custom adds nothing`() {
        val list = SponsorServer.candidates(emptySet(), "")
        // 2026-12-13：主站换成 bsb.prts.cc，备用保留 bsbsb.cc + bsbsb.top（后两者实测不可用，仅作恢复预留）
        assertEquals(1, list.size)
    }

    // ---- nextAfter（降级顺序）------------------------------------------------

    @Test
    fun `next after main is first backup`() {
        assertNull(SponsorServer.nextAfter("https://bsb.prts.cc"))
    }

    @Test
    fun `next after last candidate is null when no custom`() {
        assertEquals("https://bsb.prts.cc", SponsorServer.nextAfter("https://bsbsb.cc"))
    }

    @Test
    fun `next after unknown base falls back to first`() {
        assertEquals("https://bsb.prts.cc", SponsorServer.nextAfter("https://unknown.example"))
    }

    // ---- isOfficial / labelOf ----------------------------------------------

    @Test
    fun `official detection`() {
        assertTrue(SponsorServer.isOfficial("https://bsb.prts.cc"))
        assertFalse(SponsorServer.isOfficial("bsbsb.cc"))
        assertFalse(SponsorServer.isOfficial("https://mine.example"))
        assertFalse(SponsorServer.isOfficial(null))
    }

    @Test
    fun `labels`() {
        assertEquals("主站", SponsorServer.labelOf("https://bsb.prts.cc"))
        // 2026-12-13：官方备用已清空，bsbsb.cc 不再是官方节点 → 只能显示为「自定义」
        assertEquals("自定义", SponsorServer.labelOf("https://bsbsb.cc"))
        // 2026-12-04：原「备用 2（官方别名）」= 明文 http 节点，已从清单移除。
        // 它现在既不是候选也不是官方节点，因此只能显示为「自定义」。
        assertEquals("自定义", SponsorServer.labelOf("http://103.236.70.57:9876"))
        assertEquals("自定义", SponsorServer.labelOf("https://mine.example"))
    }

    @Test
    fun `no cleartext official node remains`() {
        // 安全批1 回归：官方清单里不允许出现 http://（凭据会明文出站）
        val official = listOf(SponsorServer.OFFICIAL_MAIN) + SponsorServer.OFFICIAL_BACKUPS
        assertTrue(official.none { it.startsWith("http://") })
    }

    @Test
    fun `all list includes disabled nodes`() {
        val all = SponsorServer.all(null)
        assertEquals(1, all.size)
        assertEquals("https://bsb.prts.cc", all[0])
    }
}
