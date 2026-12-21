package com.bilipnp.app.core.framework

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [HookRegistry] 的登记语义：唯一性守卫、逐 site 明细、以及 `update = true` 的改写路径。
 *
 * `update` 是 2026-10-16 真机复验后补的：AB 配置面在装机期解析不到 `Contract` 实现类，
 * 只能先记一条 `MISSED`，运行期 watcher 解析到再挂 —— 不提供改写通道的话，面板上
 * 「明明已经在用」的 site 会永远显示 MISSED，而二次 `register` 又会 fail-loud 成
 * `DUPLICATE hook id=…`（真机实测踩过）。
 */
class HookRegistryTest {

    @Before
    fun setUp() {
        HookRegistry.clear()
    }

    @After
    fun tearDown() {
        HookRegistry.clear()
    }

    @Test
    fun `register writes one entry that reportOf reads back`() {
        assertTrue(HookRegistry.register("adblock", 47, "sig", true, true, "armed on X#get"))

        val detail = HookRegistry.reportOf("adblock")
        assertTrue(detail, detail.contains("ARMED"))
        assertTrue(detail, detail.contains("47"))
        assertTrue(detail, detail.contains("armed on X#get"))
        assertEquals(1 to 1, HookRegistry.statsOf("adblock"))
    }

    @Test
    fun `same id twice fails loud and keeps the first entry`() {
        assertTrue(HookRegistry.register("adblock", 47, "sig", false, false, "unresolved"))
        assertFalse(HookRegistry.register("adblock", 47, "sig", true, true, "armed later"))

        val detail = HookRegistry.reportOf("adblock")
        assertTrue(detail, detail.contains("MISSED"))
        assertFalse(detail, detail.contains("armed later"))
        assertEquals(0 to 1, HookRegistry.statsOf("adblock"))
    }

    @Test
    fun `update rewrites the entry so the panel stops lying`() {
        assertTrue(HookRegistry.register("adblock", 47, "sig", false, false, "unresolved"))
        assertTrue(HookRegistry.register("adblock", 47, "sig", true, true, "armed later", update = true))

        val detail = HookRegistry.reportOf("adblock")
        assertTrue(detail, detail.contains("ARMED"))
        assertTrue(detail, detail.contains("armed later"))
        assertFalse(detail, detail.contains("unresolved"))
        assertEquals(1 to 1, HookRegistry.statsOf("adblock"))
    }

    @Test
    fun `update is idempotent and never adds a second entry`() {
        HookRegistry.register("adblock", 50, "sig", false, false, "a")
        HookRegistry.register("adblock", 50, "sig", true, true, "b", update = true)
        HookRegistry.register("adblock", 50, "sig", true, true, "c", update = true)

        assertEquals(1 to 1, HookRegistry.statsOf("adblock"))
        assertTrue(HookRegistry.reportOf("adblock").contains("c"))
    }

    @Test
    fun `different sites under one feature stay separate`() {
        assertTrue(HookRegistry.register("adblock", 47, "sig", true, true, "a"))
        assertTrue(HookRegistry.register("adblock", 48, "sig", true, true, "b"))

        assertEquals(2 to 2, HookRegistry.statsOf("adblock"))
        assertEquals(2, HookRegistry.report().split("\n").count { it.trimStart().startsWith("- 4") })
    }

    @Test
    fun `clear resets entries and id claims`() {
        HookRegistry.register("adblock", 47, "sig", true, true, "a")
        HookRegistry.clear()

        assertEquals(0 to 0, HookRegistry.statsOf("adblock"))
        assertTrue(HookRegistry.register("adblock", 47, "sig", true, true, "again"))
    }

    @Test
    fun `report on empty registry is just the summary`() {
        val report = HookRegistry.report()
        assertTrue(report, report.startsWith("hook report: armed=0/0"))
        assertFalse(report, report.contains("["))
    }

    /**
     * 2026-12-13 日志收敛：`report()` 被 50+ 个 feature 各调一次，
     * 改为「只输出自上次以来新增的条目」——每条只出现一次，避免刷屏与超长降级。
     */
    @Test
    fun `report emits each entry only once`() {
        HookRegistry.register("adblock", 47, "sig", true, true, "first")
        assertTrue(HookRegistry.report().contains("first"))

        HookRegistry.register("adblock", 48, "sig", true, true, "second")
        val second = HookRegistry.report()
        assertTrue(second, second.contains("second"))
        assertFalse(second, second.contains("first"))

        assertFalse(HookRegistry.report().contains("second"))
    }

    // ---- 2026-12-13 结构化 reason：能力矩阵的输入 ----------------------------

    @Test
    fun `structured reasons land in statsByKind`() {
        HookRegistry.register("adblock", 47, "sig", false, false, HookRegistry.Reason.noClass("X"))
        HookRegistry.register("adblock", 48, "sig", false, false, HookRegistry.Reason.noMethod("Y#z"))
        HookRegistry.register("adblock", 49, "sig", true, true, HookRegistry.Reason.armed("ok"))

        val byKind = HookRegistry.statsByKind()
        assertEquals(1, byKind[HookRegistry.ReasonKind.NO_CLASS] ?: 0)
        assertEquals(1, byKind[HookRegistry.ReasonKind.NO_METHOD] ?: 0)
        assertEquals(1, byKind[HookRegistry.ReasonKind.ARMED] ?: 0)
    }

    @Test
    fun `string overload classifies armed vs raw`() {
        HookRegistry.register("adblock", 50, "sig", true, true, "plain")
        // 2026-12-21：未命中任何特征且 resolved=true 才归 RAW；resolved=false 归 MISS（classifyLegacy 口径）。
        HookRegistry.register("adblock", 51, "sig", true, false, "plain miss")

        val byKind = HookRegistry.statsByKind()
        assertEquals(1, byKind[HookRegistry.ReasonKind.ARMED] ?: 0)
        assertEquals(1, byKind[HookRegistry.ReasonKind.RAW] ?: 0)
    }

    @Test
    fun `report summary carries missed kinds`() {
        HookRegistry.register("adblock", 52, "sig", false, false, HookRegistry.Reason.noClass("X"))
        val report = HookRegistry.report()
        assertTrue(report, report.contains("missed=NO_CLASS:1"))
    }
}
