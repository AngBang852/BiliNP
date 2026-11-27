package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「上限 / 下限」区间解析的纯逻辑测试。
 *
 * 用户 2026-10-19 定案：三种过滤（时长 / 播放量 / 评论数）都用「开关 + 一个输入框写上限下限」，
 * 例 `1-500`。这里把写法与边界钉死，防止以后改坏。
 */
class HomeRangeFilterTest {

    @Test
    fun `parse full range`() {
        val r = HomeRangeFilter.parse("1-500")!!
        assertEquals(1L, r.min)
        assertEquals(500L, r.max)
        assertTrue(r.contains(1))
        assertTrue(r.contains(500))
        assertFalse(r.contains(0))
        assertFalse(r.contains(501))
    }

    @Test
    fun `open ended ranges`() {
        val ge = HomeRangeFilter.parse("10-")!!
        assertEquals(10L, ge.min)
        assertNull(ge.max)
        assertFalse(ge.contains(9))
        assertTrue(ge.contains(10))

        val le = HomeRangeFilter.parse("-500")!!
        assertNull(le.min)
        assertEquals(500L, le.max)
        assertTrue(le.contains(500))
        assertFalse(le.contains(501))
    }

    @Test
    fun `single value means lower bound`() {
        val r = HomeRangeFilter.parse("500")!!
        assertEquals(500L, r.min)
        assertNull(r.max)
        assertTrue(r.contains(500))
        assertFalse(r.contains(499))
    }

    @Test
    fun `separator variants and spaces are accepted`() {
        for (spec in listOf("1-500", "1 - 500", "1~500", "1～500", "1—500")) {
            val r = HomeRangeFilter.parse(spec)
            assertEquals("spec=$spec", 1L, r?.min)
            assertEquals("spec=$spec", 500L, r?.max)
        }
    }

    @Test
    fun `invalid specs fall back to off`() {
        assertNull(HomeRangeFilter.parse(null))
        assertNull(HomeRangeFilter.parse(""))
        assertNull(HomeRangeFilter.parse("   "))
        assertNull(HomeRangeFilter.parse("-"))
        assertNull(HomeRangeFilter.parse("abc"))
        assertNull(HomeRangeFilter.parse("1-x"))
        // 上下限颠倒 = 非法，不按「空区间」处理（那样会把整页清空）
        assertNull(HomeRangeFilter.parse("500-1"))
    }

    @Test
    fun `keep treats unknown values as pass`() {
        val r = HomeRangeFilter.parse("1-500")
        assertTrue(HomeRangeFilter.keep(null, r))
        assertTrue(HomeRangeFilter.keep(-1L, r))
        assertTrue(HomeRangeFilter.keep(1_000_000L, null)) // 未配置 = 全放行
        assertFalse(HomeRangeFilter.keep(1_000_000L, r))
    }

    @Test
    fun `summary and describe are human readable`() {
        assertEquals("范围：1 ~ 500", HomeRangeFilter.summary("1-500"))
        assertEquals("范围：10 ~ 不限", HomeRangeFilter.summary("10-"))
        assertEquals("范围：不限 ~ 500", HomeRangeFilter.summary("-500"))
        assertEquals("", HomeRangeFilter.summary(""))
        assertEquals("range=1..500", HomeRangeFilter.describe("1-500"))
        assertEquals("range=10..-", HomeRangeFilter.describe("10-"))
        assertEquals("range=off", HomeRangeFilter.describe("bad"))
    }
}
