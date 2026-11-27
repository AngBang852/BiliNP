package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [UidCopyFeature.strip] 的 JVM 单测（参考实现「复制UID时去掉"UID:"前缀」的运行时等价实现）。
 *
 * 口径：**只在整条文本就是 `UID[:：]数字` 时**才去前缀；任何多余字符 = 不动（宁漏勿误伤）。
 */
class UidCopyFeatureTest {

    @Test
    fun `plain uid is stripped`() {
        assertEquals("12345", UidCopyFeature.strip("UID:12345"))
    }

    @Test
    fun `full-width colon is accepted`() {
        assertEquals("12345", UidCopyFeature.strip("UID：12345"))
    }

    @Test
    fun `case and surrounding whitespace are tolerated`() {
        assertEquals("12345", UidCopyFeature.strip("uid:12345"))
        assertEquals("12345", UidCopyFeature.strip("Uid: 12345"))
        assertEquals("12345", UidCopyFeature.strip("  UID:12345  "))
        assertEquals("12345", UidCopyFeature.strip("UID : 12345"))
    }

    @Test
    fun `long but valid uid passes`() {
        assertEquals("12345678901234567890", UidCopyFeature.strip("UID:12345678901234567890"))
    }

    @Test
    fun `non-uid content is never touched`() {
        for (dirty in listOf(
            "我的UID:12345",      // 前缀有其它字
            "UID:12345 的投稿",    // 后缀有其它字
            "UID:abc",            // 非数字
            "UID:",               // 没数字
            "UID:12345\nUID:678", // 多行
            "12345",              // 本来就没前缀
            "https://space.bilibili.com/12345",
        )) {
            assertNull("input='$dirty'", UidCopyFeature.strip(dirty))
        }
    }

    @Test
    fun `over long uid is rejected`() {
        assertNull(UidCopyFeature.strip("UID:123456789012345678901")) // 21 位 > 20
    }

    @Test
    fun `empty and null are rejected`() {
        assertNull(UidCopyFeature.strip(null))
        assertNull(UidCopyFeature.strip(""))
        assertNull(UidCopyFeature.strip("   "))
    }

    @Test
    fun `oversized payload is rejected before regex`() {
        assertNull(UidCopyFeature.strip("UID:" + "1".repeat(200)))
    }
}
