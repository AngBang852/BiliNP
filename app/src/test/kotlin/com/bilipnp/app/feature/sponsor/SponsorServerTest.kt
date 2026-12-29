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
        // 2026-12-29：官方镜像重新进入备用清单，主站之后紧跟第一个备用，自定义永远排最后。
        assertEquals(SponsorServer.OFFICIAL_BACKUPS.first(), list[1])
        assertEquals("https://mine.example", list.last())
        assertEquals(SponsorServer.OFFICIAL_BACKUPS.size + 2, list.size)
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
        // 2026-12-29：主站 + 6 个官方镜像（/api/mirror/nodes 的 online/ready 节点）。
        assertEquals(1 + SponsorServer.OFFICIAL_BACKUPS.size, list.size)
    }

    // ---- nextAfter（降级顺序）------------------------------------------------

    @Test
    fun `next after main is first backup`() {
        assertEquals(SponsorServer.OFFICIAL_BACKUPS.first(), SponsorServer.nextAfter("https://bsb.prts.cc"))
    }

    @Test
    fun `next after last candidate wraps to main when no custom`() {
        // 2026-12-29：候选多于一个时改为循环，表尾节点的下一个是主站。
        assertEquals("https://bsb.prts.cc", SponsorServer.nextAfter(SponsorServer.OFFICIAL_BACKUPS.last()))
    }

    @Test
    fun `next after unknown base falls back to first`() {
        assertEquals("https://bsb.prts.cc", SponsorServer.nextAfter("https://unknown.example"))
    }

    // ---- isOfficial / labelOf ----------------------------------------------

    @Test
    fun `official detection`() {
        assertTrue(SponsorServer.isOfficial("https://bsb.prts.cc"))
        assertTrue(SponsorServer.isOfficial(SponsorServer.OFFICIAL_BACKUPS.first()))
        assertFalse(SponsorServer.isOfficial("bsbsb.cc"))
        assertFalse(SponsorServer.isOfficial("https://mine.example"))
        assertFalse(SponsorServer.isOfficial(null))
    }

    @Test
    fun `labels`() {
        assertEquals("主站", SponsorServer.labelOf("https://bsb.prts.cc"))
        assertEquals("备用 1", SponsorServer.labelOf(SponsorServer.OFFICIAL_BACKUPS.first()))
        // 2026-12-13：bsbsb.cc 已不在官方清单 → 只能显示为「自定义」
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
        assertEquals(1 + SponsorServer.OFFICIAL_BACKUPS.size, all.size)
        assertEquals("https://bsb.prts.cc", all[0])
    }

    @Test
    fun `official backups are https unique and well formed`() {
        val all = listOf(SponsorServer.OFFICIAL_MAIN) + SponsorServer.OFFICIAL_BACKUPS
        assertTrue(all.all { it.startsWith("https://") })
        assertEquals(all.size, all.toSet().size)
        // 全部能被 normalize 原样接受（不带尾部斜杠 / 路径 / 查询串）
        assertTrue(all.all { SponsorServer.normalize(it) == it })
        // 重定向落点必须能通过 allowedHosts 校验：host 不能为空、不能重复
        val hosts = all.map { SponsorServer.hostOf(it) }
        assertTrue(hosts.all { it.isNotEmpty() })
        assertEquals(hosts.size, hosts.toSet().size)
    }
}
