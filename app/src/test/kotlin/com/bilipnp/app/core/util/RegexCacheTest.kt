package com.bilipnp.app.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 正则编译缓存的回归测试（审核报告 L-2）。
 *
 * 钉住三件事：
 * 1. 同一 pattern 重复编译返回**同一个实例**（热路径不再每次都新建 Pattern）；
 * 2. 非法表达式返回 null 且**被缓存**（不缓存会让用户写错一条正则后，每轮都重新解析并再抛一次）；
 * 3. 缓存有上界（关键词集是用户可配的，不能无限长）。
 */
class RegexCacheTest {

    @Test
    fun `same pattern returns the same compiled instance`() {
        RegexCache.clear()
        val a = RegexCache.compile("""^广告.*$""")
        val b = RegexCache.compile("""^广告.*$""")
        assertNotNull(a)
        assertSame(a, b)
    }

    @Test
    fun `invalid pattern is null and stays cached`() {
        RegexCache.clear()
        assertNull(RegexCache.compile("[unclosed"))
        // 第二次仍然返回 null（命中缓存），且不抛
        assertNull(RegexCache.compile("[unclosed"))
        assertEquals(1, RegexCache.size())
    }

    @Test
    fun `cache size is bounded`() {
        RegexCache.clear()
        repeat(200) { RegexCache.compile("kw$it") }
        assertTrue("cache should stay bounded, was " + RegexCache.size(), RegexCache.size() <= 64)
    }

    @Test
    fun `null and non-null patterns coexist in the cache`() {
        RegexCache.clear()
        assertNull(RegexCache.compile("("))
        assertNotNull(RegexCache.compile("ok"))
        assertNull(RegexCache.compile("("))
        assertEquals(2, RegexCache.size())
    }

    @Test
    fun `clear empties the cache`() {
        RegexCache.compile("x")
        RegexCache.clear()
        assertEquals(0, RegexCache.size())
    }
}
