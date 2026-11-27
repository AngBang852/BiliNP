package com.bilipnp.app.feature.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次2 site1「新式动态详情页评论修复」纯逻辑 + [CompatReflect] 反射工具 JVM 单测。
 * 运行期锚点（D2/l2/u.d()/Extend.b()/descriptor h·f·k·o/Fragment m·d·tt）
 * 已在 classes18 dump 全量实测（见 DynamicCommentFix KDoc）。
 */
class DynamicCommentFixTest {

    // ---- needsRepair -----------------------------------------------------------------

    @Test
    fun `needsRepair matches h=11 and f=0 only`() {
        assertTrue(DynamicCommentFix.needsRepair(11, 0L))
        assertFalse(DynamicCommentFix.needsRepair(11, 1L))
        assertFalse(DynamicCommentFix.needsRepair(10, 0L))
        assertFalse(DynamicCommentFix.needsRepair(12, 0L))
    }

    // ---- parseBusinessId --------------------------------------------------------------

    @Test
    fun `businessId parses within valid range`() {
        assertEquals(123L, DynamicCommentFix.parseBusinessId("123"))
        assertEquals(42L, DynamicCommentFix.parseBusinessId("  42  "))
        assertEquals(DynamicCommentFix.MAX_BUSINESS_ID, DynamicCommentFix.parseBusinessId("999999999999"))
    }

    @Test
    fun `businessId rejects zero negative overflow and garbage`() {
        assertEquals(0L, DynamicCommentFix.parseBusinessId("0"))
        assertEquals(0L, DynamicCommentFix.parseBusinessId("-5"))
        assertEquals(0L, DynamicCommentFix.parseBusinessId("1000000000000"))
        assertEquals(0L, DynamicCommentFix.parseBusinessId("abc"))
        assertEquals(0L, DynamicCommentFix.parseBusinessId("1.5"))
        assertEquals(0L, DynamicCommentFix.parseBusinessId(""))
        assertEquals(0L, DynamicCommentFix.parseBusinessId(null))
    }

    // ---- 常量契约（上游对齐） -----------------------------------------------------------

    @Test
    fun `retry delays match upstream 300 900 2200`() {
        assertTrue(longArrayOf(300L, 900L, 2200L).contentEquals(DynamicCommentFix.RETRY_DELAYS_MS))
        assertEquals(999_999_999_999L, DynamicCommentFix.MAX_BUSINESS_ID)
    }

    // ---- CompatReflect（继承链名字匹配反射） ---------------------------------------------

    @Suppress("unused")
    private open class Base {
        open fun h(): Int = 1
        var f: Long = 5L
        private var k: Int = 3
        fun o(v: Long, i: Int): Int = (v + i).toInt()
    }

    private class Derived : Base() {
        override fun h(): Int = 11
        fun tt() {}
    }

    @Test
    fun `findMethod searches hierarchy by name and arity`() {
        val d = Derived()
        assertEquals(11, CompatReflect.callMethod(d, "h"))
        assertNull(CompatReflect.callMethod(d, "nope"))
        assertNull(CompatReflect.findMethod(Derived::class.java, "h", 1))
    }

    @Test
    fun `setLongField and setIntField walk hierarchy`() {
        val d = Derived()
        assertTrue(CompatReflect.setLongField(d, "f", 7L))
        assertEquals(7L, d.f)
        assertTrue(CompatReflect.setIntField(d, "k", 11))
        assertEquals(11, CompatReflect.getField(d, "k"))
    }

    @Test
    fun `setIntField refuses long field and vice versa`() {
        val d = Derived()
        assertFalse(CompatReflect.setIntField(d, "f", 1))
        assertFalse(CompatReflect.setLongField(d, "k", 1L))
    }

    @Test
    fun `invokeVoid succeeds on void-capable method and fails on missing`() {
        val d = Derived()
        assertTrue(CompatReflect.invokeVoid(d, "o", 7L, 4))
        assertTrue(CompatReflect.invokeVoid(d, "tt"))
        assertFalse(CompatReflect.invokeVoid(d, "missing", 1))
        assertFalse(CompatReflect.invokeVoid(null, "tt"))
    }

    @Test
    fun `callMethod with args boxes primitives`() {
        val d = Derived()
        assertEquals(11, CompatReflect.callMethod(d, "o", 7L, 4))
    }
}
