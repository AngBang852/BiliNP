package com.bilipnp.app.core.framework

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 能力矩阵的等级边界（2026-12-13）。
 *
 * 这里只测「计数 → 等级」的判定，不测真机行为 —— 等级不等于功能可用，
 * 它只是把「谁全中、谁半残、谁全灭」变成一行日志。
 */
class FeatureCapabilityTest {

    @Before
    fun setUp() {
        HookRegistry.clear()
    }

    @After
    fun tearDown() {
        HookRegistry.clear()
    }

    private fun arm(feature: String, from: Int, count: Int, armedCount: Int) {
        repeat(count) { i ->
            HookRegistry.register(
                feature, from + i, "sig$i",
                resolved = i < armedCount,
                armed = i < armedCount,
                reason = if (i < armedCount) "ok" else "miss",
            )
        }
    }

    @Test
    fun `no sites is unknown`() {
        assertEquals(FeatureCapability.Level.UNKNOWN, FeatureCapability.of("adblock"))
    }

    @Test
    fun `all armed is full`() {
        arm("adblock", 100, 3, 3)
        assertEquals(FeatureCapability.Level.FULL, FeatureCapability.of("adblock"))
    }

    @Test
    fun `some miss is partial`() {
        arm("adblock", 200, 4, 2)
        assertEquals(FeatureCapability.Level.PARTIAL, FeatureCapability.of("adblock"))
    }

    @Test
    fun `all miss is none`() {
        arm("adblock", 300, 3, 0)
        assertEquals(FeatureCapability.Level.NONE, FeatureCapability.of("adblock"))
    }

    @Test
    fun `ninety five percent with enough sites is full`() {
        arm("adblock", 400, 20, 19)
        assertEquals(FeatureCapability.Level.FULL, FeatureCapability.of("adblock"))
    }

    @Test
    fun `small sample below threshold stays partial`() {
        arm("adblock", 500, 4, 3)
        assertEquals(FeatureCapability.Level.PARTIAL, FeatureCapability.of("adblock"))
    }

    @Test
    fun `report carries level and counts`() {
        arm("adblock", 600, 2, 1)
        val r = FeatureCapability.report()
        assertTrue(r, r.contains("PARTIAL"))
        assertTrue(r, r.contains("adblock armed=1/2"))
        assertTrue(r, r.contains("kinds="))
        assertTrue(r, r.contains("critical="))
    }

    // ---- 关键锚点标记（2026-12-13） ----------------------------------------

    @Test
    fun `critical anchors unresolved count as miss`() {
        // adblock 在 anchors.json 里有 critical 锚点；本测试没有解析过任何锚点
        assertEquals(false, FeatureCapability.criticalOf("adblock"))
    }

    @Test
    fun `feature without critical anchors reports na`() {
        // entry 没有标 critical 的锚点
        assertEquals(null, FeatureCapability.criticalOf("entry"))
    }

    @Test
    fun `warnings lists features whose critical anchors miss`() {
        // 没有解析过锚点 -> adblock 的 critical 视为 MISS -> 应出现在 warnings
        assertTrue(FeatureCapability.warnings().contains("adblock"))
        // entry 没有 critical，不应出现
        assertTrue(!FeatureCapability.warnings().contains("entry"))
    }
}
