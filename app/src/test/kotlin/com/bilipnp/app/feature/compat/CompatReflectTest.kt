package com.bilipnp.app.feature.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CompatReflect 缓存层的回归测试（2026-12-30 审核修复 P1-2）。
 *
 * 缓存把「沿继承链找方法/字段」的结果按 Class 记住（含未命中的负缓存）。
 * 这里钉住三点：1) 命中语义与原来一致（含父类声明、私有字段）；2) 负缓存不改变返回值；
 * 3) 多次调用拿到的是同一份缓存对象（用引用相等间接验证确实走了缓存）。
 */
class CompatReflectTest {

    open class Base {
        @Suppress("unused")
        private val hidden: String = "base-field"

        fun inherited(): String = "from-base"

        fun add(a: Int, b: Int): Int = a + b
    }

    class Sub : Base() {
        var own: String = "sub-field"

        fun ownMethod(): String = "sub"

        companion object {
            @JvmStatic
            fun staticEcho(s: String): String = "echo:$s"
        }
    }

    class WithCtor(val v: String)

    @Test
    fun `findMethod walks superclass chain and caches`() {
        assertEquals("from-base", CompatReflect.callMethod(Sub(), "inherited"))
        assertEquals("from-base", CompatReflect.callMethod(Sub(), "inherited"))
        val first = CompatReflect.findMethod(Sub::class.java, "inherited", 0)
        val second = CompatReflect.findMethod(Sub::class.java, "inherited", 0)
        assertNotNull(first)
        assertTrue("第二次查找应命中缓存，返回同一 Method 实例", first === second)
        assertNull(CompatReflect.callMethod(Sub(), "noSuchMethod"))
        assertNull(CompatReflect.callMethod(Sub(), "noSuchMethod"))
        assertNull(CompatReflect.findMethod(Sub::class.java, "noSuchMethod", 0))
    }

    @Test
    fun `callMethod with args matches by count`() {
        assertEquals(3, CompatReflect.callMethod(Sub(), "add", 1, 2))
        assertEquals(5, CompatReflect.callMethod(Sub(), "add", 2, 3))
        assertNull(CompatReflect.callMethod(Sub(), "add", 1))
    }

    @Test
    fun `getField reads private superclass field and caches`() {
        assertEquals("base-field", CompatReflect.getField(Sub(), "hidden"))
        assertEquals("base-field", CompatReflect.getField(Sub(), "hidden"))
        assertEquals("sub-field", CompatReflect.getField(Sub(), "own"))
        assertNull(CompatReflect.getField(Sub(), "missing"))
        assertNull(CompatReflect.getField(Sub(), "missing"))
    }

    @Test
    fun `setField writes reference field and rejects wrong type`() {
        val s = Sub()
        assertTrue(CompatReflect.setField(s, "own", "changed"))
        assertEquals("changed", s.own)
        assertFalse(CompatReflect.setField(s, "own", 123))
        assertEquals("changed", s.own)
        assertTrue(CompatReflect.setField(s, "own", null))
        assertNull(s.own)
    }

    @Test
    fun `newInstance caches by arg signature`() {
        val a = CompatReflect.newInstance(WithCtor::class.java, "x") as WithCtor
        val b = CompatReflect.newInstance(WithCtor::class.java, "y") as WithCtor
        assertEquals("x", a.v)
        assertEquals("y", b.v)
        assertNull(CompatReflect.newInstance(WithCtor::class.java, 1))
        assertNull(CompatReflect.newInstance(WithCtor::class.java, 1))
    }

    @Test
    fun `callStatic matches assignable arg and caches`() {
        assertEquals("echo:hi", CompatReflect.callStatic(Sub::class.java, "staticEcho", "hi"))
        assertEquals("echo:yo", CompatReflect.callStatic(Sub::class.java, "staticEcho", "yo"))
        assertNull(CompatReflect.callStatic(Sub::class.java, "staticEcho", 1))
        assertNull(CompatReflect.callStatic(Sub::class.java, "noSuchStatic"))
    }

    @Test
    fun `findMethodsByName returns declarations along hierarchy`() {
        val names = CompatReflect.findMethodsByName(Sub::class.java, "inherited").map { it.name }
        assertEquals(listOf("inherited"), names)
        assertTrue(CompatReflect.findMethodsByName(Sub::class.java, "nope").isEmpty())
    }
}
