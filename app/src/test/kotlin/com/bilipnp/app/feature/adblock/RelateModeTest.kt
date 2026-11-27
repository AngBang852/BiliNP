package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [AdFilter.normalizeRelateMode] 的 JVM 单测：
 * 三值域 off/nothing/only_av + 任意脏输入回落 "off"（宁可不动，不可误删）。
 */
class RelateModeTest {

    @Test
    fun `known modes pass through`() {
        assertEquals("off", AdFilter.normalizeRelateMode("off"))
        assertEquals("nothing", AdFilter.normalizeRelateMode("nothing"))
        assertEquals("only_av", AdFilter.normalizeRelateMode("only_av"))
    }

    @Test
    fun `case and whitespace are normalized`() {
        assertEquals("nothing", AdFilter.normalizeRelateMode("  NOTHING "))
        assertEquals("only_av", AdFilter.normalizeRelateMode("Only_AV"))
        assertEquals("off", AdFilter.normalizeRelateMode("OFF"))
    }

    @Test
    fun `unknown or empty falls back to off`() {
        for (dirty in listOf("", "   ", "all", "av_only", "promote", "on", "none?")) {
            assertEquals("input='$dirty'", "off", AdFilter.normalizeRelateMode(dirty))
        }
    }

    @Test
    fun `null falls back to off`() {
        assertEquals("off", AdFilter.normalizeRelateMode(null))
    }
}
