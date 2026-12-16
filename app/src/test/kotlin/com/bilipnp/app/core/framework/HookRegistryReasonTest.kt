package com.bilipnp.app.core.framework

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * 旧字符串 reason 的结构化分类（2026-12-16）。
 *
 * 245 处 `register(...)` 仍走字符串重载；本测试钉住「分类器至少能把这九类区分出来」，
 * 避免 `statsByKind()` 再次退化成只有 RAW 一个柱子。
 */
class HookRegistryReasonTest {

    @Before
    fun clear() {
        HookRegistry.clear()
    }

    @Test
    fun `classifies the nine kinds`() {
        fun k(text: String, resolved: Boolean = false, armed: Boolean = false) =
            HookRegistry.classifyLegacy(text, resolved, armed)

        assertEquals(HookRegistry.ReasonKind.ARMED, k("armed via anchor", true, true))
        assertEquals(HookRegistry.ReasonKind.NO_CLASS, k("class not found: com.foo.Bar"))
        assertEquals(
            HookRegistry.ReasonKind.NO_CLASS,
            k("7.4.0 anchors absent: SplashInfo/getMode class, ids all 0-hit"),
        )
        assertEquals(HookRegistry.ReasonKind.DISABLED, k("superseded by 9.21 hook"))
        assertEquals(HookRegistry.ReasonKind.NO_METHOD, k("hasHonor() not found"))
        assertEquals(HookRegistry.ReasonKind.NO_METHOD, k("getListList not found"))
        assertEquals(HookRegistry.ReasonKind.ABSTRACT, k("abstract method: com.foo#x"))
        assertEquals(
            HookRegistry.ReasonKind.THREW,
            k("hook threw IllegalStateException: synthetic"),
        )
        assertEquals(HookRegistry.ReasonKind.GATE, k("blocked by hidden gate: 评论"))
        assertEquals(HookRegistry.ReasonKind.DISABLED, k("disabled by config"))
        assertEquals(HookRegistry.ReasonKind.MISS, k("anchor miss: unknown anchor id"))
        assertEquals(HookRegistry.ReasonKind.MISS, k("unresolved anchor"))
        assertEquals(HookRegistry.ReasonKind.RAW, k("some free text", resolved = true))
    }

    @Test
    fun `string register feeds statsByKind`() {
        HookRegistry.register(
            "test", 1, "com.foo.Bar", false, false, "class not found: com.foo.Bar",
        )
        HookRegistry.register(
            "test", 2, "com.foo#x", false, false, "x() not found",
        )
        HookRegistry.register(
            "test", 3, "gate", false, false, "blocked by hidden gate: 评论",
        )
        HookRegistry.register(
            "test", 4, "com.foo#ok", true, true, "armed via anchor",
        )
        val kinds = HookRegistry.statsByKind()
        assertEquals(1, kinds[HookRegistry.ReasonKind.NO_CLASS])
        assertEquals(1, kinds[HookRegistry.ReasonKind.NO_METHOD])
        assertEquals(1, kinds[HookRegistry.ReasonKind.GATE])
        assertEquals(1, kinds[HookRegistry.ReasonKind.ARMED])
    }
}
