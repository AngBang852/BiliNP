package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 白名单与锁定分类的纯逻辑单测（2026-11-01 第二批）。
 */
class SponsorWhitelistTest {

    @Test
    fun `parseMid only accepts positive digits`() {
        assertEquals(12345L, SponsorWhitelist.parseMid("12345"))
        assertEquals(12345L, SponsorWhitelist.parseMid("  12345  "))
        assertNull(SponsorWhitelist.parseMid(""))
        assertNull(SponsorWhitelist.parseMid(null))
        assertNull(SponsorWhitelist.parseMid("abc"))
        assertNull(SponsorWhitelist.parseMid("12a34"))
        assertNull(SponsorWhitelist.parseMid("0"))
        assertNull(SponsorWhitelist.parseMid("-5"))
        // 超长（>12 位）不像真 mid，挡掉防止粘贴错内容
        assertNull(SponsorWhitelist.parseMid("1234567890123"))
    }

    @Test
    fun `mid of zero never matches`() {
        // 拿不到 mid 时不能误判成「已拉黑」——否则整个功能在识别失败时会静默失效
        assertFalse(SponsorWhitelist.contains(0L))
        assertFalse(SponsorWhitelist.contains(-1L))
    }
}

class LockCategoryPolicyTest {

    @Test
    fun `parses categories and reason`() {
        val locks = LockCategoryPolicy.parse(
            """{"categories":["sponsor","intro"],"reason":"vip locked","actionTypes":["skip"]}""",
        )
        assertEquals(2, locks.size)
        assertEquals("sponsor", locks[0].category)
        assertEquals("vip locked", locks[0].reason)
    }

    @Test
    fun `empty or malformed body yields empty list`() {
        assertTrue(LockCategoryPolicy.parse(null).isEmpty())
        assertTrue(LockCategoryPolicy.parse("").isEmpty())
        assertTrue(LockCategoryPolicy.parse("not json").isEmpty())
        assertTrue(LockCategoryPolicy.parse("{}").isEmpty())
        assertTrue(LockCategoryPolicy.parse("""{"categories":[]}""").isEmpty())
    }

    @Test
    fun `blank category entries are dropped`() {
        val locks = LockCategoryPolicy.parse("""{"categories":["","sponsor"],"reason":"x"}""")
        assertEquals(1, locks.size)
        assertEquals("sponsor", locks[0].category)
    }

    @Test
    fun `describe joins with reason`() {
        val locks = listOf(
            LockCategoryPolicy.Lock("sponsor", "vip locked"),
            LockCategoryPolicy.Lock("intro", "vip locked"),
        )
        assertEquals("广告、过场 已被服务端锁定：vip locked", LockCategoryPolicy.describe(locks) { it.let { k ->
            when (k) {
                "sponsor" -> "广告"
                "intro" -> "过场"
                else -> k
            }
        } })
    }

    @Test
    fun `describe without reason omits the colon part`() {
        val locks = listOf(LockCategoryPolicy.Lock("sponsor", ""))
        assertEquals("广告 已被服务端锁定", LockCategoryPolicy.describe(locks) { "广告" })
    }

    @Test
    fun `describe of empty list is empty`() {
        assertEquals("", LockCategoryPolicy.describe(emptyList()) { it })
    }
}
