package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SponsorClient.hashPrefix] 的单测。
 *
 * 这个函数是**隐私边界**：只把 BVID 的哈希前缀发给第三方，
 * 服务端无法从请求反推用户在看什么。所以它的行为必须被钉死 ——
 * 一旦有人"顺手优化"成直接发 bvid，这里会红。
 */
class SponsorClientTest {

    @Test
    fun `matches the standard SHA-256 vector`() {
        // SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        assertEquals("ba78", SponsorClient.hashPrefix("abc", 4))
        assertEquals("ba7816bf", SponsorClient.hashPrefix("abc", 8))
        // 官方文档规定前缀最长 32 个**字符**（= 128 bit），不是完整的 64 字符摘要
        assertEquals("ba7816bf8f01cfea414140de5dae2223", SponsorClient.hashPrefix("abc", 32))
    }

    @Test
    fun `defaults to four characters and is lowercase hex`() {
        val p = SponsorClient.hashPrefix("BV1Q541167Qg")
        assertEquals(4, p.length)
        assertTrue("expected lowercase hex, got $p", p.all { it in "0123456789abcdef" })
    }

    @Test
    fun `is deterministic and case sensitive`() {
        assertEquals(SponsorClient.hashPrefix("BV1Q541167Qg"), SponsorClient.hashPrefix("BV1Q541167Qg"))
        // BVID 大小写有意义，哈希必须区分
        assertTrue(SponsorClient.hashPrefix("BV1Q541167Qg") != SponsorClient.hashPrefix("bv1q541167qg"))
    }

    @Test
    fun `length is clamped into the range the api accepts`() {
        // 官方文档：前缀长度 4..32
        assertEquals(4, SponsorClient.hashPrefix("BV1Q541167Qg", 0).length)
        assertEquals(4, SponsorClient.hashPrefix("BV1Q541167Qg", 1).length)
        assertEquals(32, SponsorClient.hashPrefix("BV1Q541167Qg", 64).length)
    }

    @Test
    fun `prefix never leaks the bvid`() {
        val bvid = "BV1Q541167Qg"
        val p = SponsorClient.hashPrefix(bvid, 32)
        assertTrue(!p.contains(bvid, ignoreCase = true))
        assertTrue(!p.contains("BV", ignoreCase = true))
    }

    // ---- 重定向解析（2026-12-29：主站 302 → 官方镜像）--------------------------------

    private val allowedHosts = setOf("bsb.prts.cc", "bsb.liangyixiao.top", "mirror.yqu.moe")
    private val allow: (java.net.URL) -> Boolean = { it.host in allowedHosts }

    @Test
    fun `absolute https redirect to an allowlisted mirror is followed`() {
        val target = SponsorClient.resolveRedirectUrl(
            "https://bsb.prts.cc/api/skipSegments/3b78",
            "https://bsb.liangyixiao.top/api/skipSegments/3b78",
            allow,
        )
        assertEquals("https://bsb.liangyixiao.top/api/skipSegments/3b78", target)
    }

    @Test
    fun `relative and protocol relative locations are resolved`() {
        assertEquals(
            "https://bsb.prts.cc/api/skipSegments/3dfb",
            SponsorClient.resolveRedirectUrl("https://bsb.prts.cc/api/skipSegments/3b78", "/api/skipSegments/3dfb", allow),
        )
        assertEquals(
            "https://mirror.yqu.moe/api/skipSegments/3b78",
            SponsorClient.resolveRedirectUrl(
                "https://bsb.prts.cc/api/skipSegments/3b78",
                "//mirror.yqu.moe/api/skipSegments/3b78",
                allow,
            ),
        )
    }

    @Test
    fun `redirect to a host outside the candidate list is refused`() {
        assertNull(
            SponsorClient.resolveRedirectUrl(
                "https://bsb.prts.cc/api/skipSegments/3b78",
                "https://evil.example/api/skipSegments/3b78",
                allow,
            ),
        )
        // 形似官方但不是：后缀相同也不行
        assertNull(
            SponsorClient.resolveRedirectUrl(
                "https://bsb.prts.cc/api/skipSegments/3b78",
                "https://bsb.liangyixiao.top.evil.example/api/skipSegments/3b78",
                allow,
            ),
        )
    }

    @Test
    fun `https is never downgraded to cleartext http`() {
        // http 目标即便 host 在清单里也拒绝（查询串里可能带私有 ID）
        assertNull(
            SponsorClient.resolveRedirectUrl(
                "https://bsb.prts.cc/api/skipSegments/3b78",
                "http://bsb.liangyixiao.top/api/skipSegments/3b78",
                allow,
            ),
        )
        // 本机回环的 http 例外（自建中转调试）
        assertEquals(
            "http://127.0.0.1:8080/api/skipSegments/3b78",
            SponsorClient.resolveRedirectUrl(
                "https://bsb.prts.cc/api/skipSegments/3b78",
                "http://127.0.0.1:8080/api/skipSegments/3b78",
            ) { true },
        )
    }

    @Test
    fun `missing or malformed location is refused`() {
        assertNull(SponsorClient.resolveRedirectUrl("https://bsb.prts.cc/api/skipSegments/3b78", null, allow))
        assertNull(SponsorClient.resolveRedirectUrl("https://bsb.prts.cc/api/skipSegments/3b78", "   ", allow))
        assertNull(SponsorClient.resolveRedirectUrl("https://bsb.prts.cc/api/skipSegments/3b78", "http://[bad", allow))
        assertNull(SponsorClient.resolveRedirectUrl("https://bsb.prts.cc/api/skipSegments/3b78", "file:///etc/passwd", allow))
    }
}
