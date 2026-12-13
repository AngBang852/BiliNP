package com.bilipnp.app.core.resolve

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 候选匹配的纯反射单测。
 *
 * 这些用例锁的是「锚点校验的边界」：名字/参数个数/返回类型/静态性/继承链。
 * 任何一条放宽，都可能把同名但语义不同的方法挂上去 —— 比 MISSED 更难排查。
 */
class AnchorMatchTest {

    @Suppress("unused")
    private open class Base {
        fun inherited(): Boolean = true
        fun over(a: Int): Int = a
        fun over(a: Int, b: Int): Int = a + b
    }

    @Suppress("unused")
    private class Child : Base() {
        fun isValid(): Boolean = true
        fun list(): List<String> = emptyList()
        fun bytes(): ByteArray = ByteArray(0)
        fun staticLike(): String = ""
    }

    @Test
    fun `class only candidate matches any existing class`() {
        val c = AnchorCandidate("whatever")
        assertTrue(AnchorMatch.matches(Child::class.java, c))
    }

    @Test
    fun `method name and param count match`() {
        val c = AnchorCandidate("x", method = "isValid", paramCount = 0)
        assertTrue(AnchorMatch.matches(Child::class.java, c))
    }

    @Test
    fun `param count mismatch misses`() {
        val c = AnchorCandidate("x", method = "isValid", paramCount = 1)
        assertFalse(AnchorMatch.matches(Child::class.java, c))
    }

    @Test
    fun `null param count accepts any overload`() {
        val c = AnchorCandidate("x", method = "over")
        assertNotNull(AnchorMatch.methodFor(Child::class.java, c))
    }

    @Test
    fun `return type is checked when declared`() {
        assertTrue(
            AnchorMatch.matches(
                Child::class.java,
                AnchorCandidate("x", method = "isValid", paramCount = 0, returnType = "boolean"),
            ),
        )
        assertFalse(
            AnchorMatch.matches(
                Child::class.java,
                AnchorCandidate("x", method = "isValid", paramCount = 0, returnType = "int"),
            ),
        )
    }

    @Test
    fun `reference and array return types`() {
        assertTrue(
            AnchorMatch.matches(
                Child::class.java,
                AnchorCandidate("x", method = "list", paramCount = 0, returnType = "java.util.List"),
            ),
        )
        assertTrue(
            AnchorMatch.matches(
                Child::class.java,
                AnchorCandidate("x", method = "bytes", paramCount = 0, returnType = "byte[]"),
            ),
        )
        assertTrue(
            AnchorMatch.matches(
                Child::class.java,
                AnchorCandidate("x", method = "bytes", paramCount = 0, returnType = "[B"),
            ),
        )
    }

    @Test
    fun `inherited method is found along superclass chain`() {
        val c = AnchorCandidate("x", method = "inherited", paramCount = 0, returnType = "boolean")
        assertTrue(AnchorMatch.matches(Child::class.java, c))
    }

    @Test
    fun `overload selection follows param count`() {
        val one = AnchorMatch.methodFor(Child::class.java, AnchorCandidate("x", method = "over", paramCount = 1))
        val two = AnchorMatch.methodFor(Child::class.java, AnchorCandidate("x", method = "over", paramCount = 2))
        assertNotNull(one)
        assertNotNull(two)
        assertEquals(1, one!!.parameterCount)
        assertEquals(2, two!!.parameterCount)
    }

    @Test
    fun `static flag is checked when declared`() {
        val inst = AnchorCandidate("x", method = "isValid", paramCount = 0, isStatic = true)
        assertFalse(AnchorMatch.matches(Child::class.java, inst))
        val any = AnchorCandidate("x", method = "isValid", paramCount = 0, isStatic = false)
        assertTrue(AnchorMatch.matches(Child::class.java, any))
    }

    @Test
    fun `missing method returns null and does not throw`() {
        assertNull(AnchorMatch.methodFor(Child::class.java, AnchorCandidate("x", method = "nope")))
        assertFalse(AnchorMatch.matches(Child::class.java, AnchorCandidate("x", method = "nope")))
    }

    @Test
    fun `class candidate has no method`() {
        assertNull(AnchorMatch.methodFor(Child::class.java, AnchorCandidate("x")))
    }

    // ---- 参数类型：区分同参数个数的重载 ------------------------------------

    @Suppress("unused")
    private class Source

    @Suppress("unused")
    private class Other

    @Suppress("unused")
    private class WithOverloads {
        fun a(z: Boolean, src: Source): String = ""
        fun a(z: Boolean, other: Other): String = ""
        fun a(z: Boolean): String = ""
    }

    @Test
    fun `param types pick the right overload`() {
        val src = AnchorCandidate(
            "x", method = "a", paramCount = 2,
            paramTypes = listOf("boolean", "Source"),
        )
        val other = AnchorCandidate(
            "x", method = "a", paramCount = 2,
            paramTypes = listOf("boolean", "Other"),
        )
        val m1 = AnchorMatch.methodFor(WithOverloads::class.java, src)
        val m2 = AnchorMatch.methodFor(WithOverloads::class.java, other)
        assertNotNull(m1)
        assertNotNull(m2)
        assertEquals("Source", m1!!.parameterTypes[1].simpleName)
        assertEquals("Other", m2!!.parameterTypes[1].simpleName)
    }

    @Test
    fun `unknown param type misses instead of falling back`() {
        val bad = AnchorCandidate(
            "x", method = "a", paramCount = 2,
            paramTypes = listOf("boolean", "Nope"),
        )
        assertNull(AnchorMatch.methodFor(WithOverloads::class.java, bad))
        assertFalse(AnchorMatch.matches(WithOverloads::class.java, bad))
    }

    @Test
    fun `param type count must equal param count`() {
        val bad = AnchorCandidate(
            "x", method = "a", paramCount = 1,
            paramTypes = listOf("boolean", "Source"),
        )
        assertNull(AnchorMatch.methodFor(WithOverloads::class.java, bad))
    }
}
