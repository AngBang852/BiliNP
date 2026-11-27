package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「启用隐藏功能」总闸的纯逻辑单测。
 *
 * 上游语义核对来源：`biliroaming\Mg.java:775`（设置页 `removePreference("hidden_group")`）、
 * `C0012ab.java:115`（抽屉是 `drawer && !hidden` 反向）、`He.java:379-384`（视频区四项 `z2 && 该项`）。
 */
class HiddenGatePolicyTest {

    private fun only(vararg onKeys: String): (String) -> Boolean = { it in onKeys }

    @Test
    fun `on 就是上游 hidden 的直通`() {
        assertTrue(HiddenGatePolicy.on(true))
        assertFalse(HiddenGatePolicy.on(false))
        assertEquals("hidden", HiddenGatePolicy.UPSTREAM_KEY)
        assertEquals("hidden_group", HiddenGatePolicy.UPSTREAM_GROUP_KEY)
        assertEquals("隐藏功能", HiddenGatePolicy.UPSTREAM_GROUP_TITLE)
        assertTrue(HiddenGatePolicy.SUMMARY.isNotEmpty())
    }

    @Test
    fun `门控判定是 hidden 与该开关的与`() {
        assertTrue(HiddenGatePolicy.isActive(true, true))
        assertFalse(HiddenGatePolicy.isActive(true, false))
        assertFalse(HiddenGatePolicy.isActive(false, true))
        assertFalse(HiddenGatePolicy.isActive(false, false))
    }

    @Test
    fun `抽屉是反向条件 drawer 且非 hidden`() {
        assertTrue(HiddenGatePolicy.isDrawerAllowed(true, false))
        assertFalse(HiddenGatePolicy.isDrawerAllowed(true, true))
        assertFalse(HiddenGatePolicy.isDrawerAllowed(false, false))
        assertFalse(HiddenGatePolicy.isDrawerAllowed(false, true))
        assertTrue(HiddenGatePolicy.DRAWER_INVERTED)
    }

    @Test
    fun `门控表里每一项的开关键都在 Prefs 白名单里`() {
        // 与 RoamSettingsTest 同款不变量：键不在白名单 → 设置页写不进去（历史缺陷，批次7 抓到过 5 个）
        val missing = HiddenGatePolicy.GATED.map { it.ourKey }.filter { it !in Prefs.KEY_WHITELIST }
        assertEquals("未被 Prefs 白名单收录: $missing", emptyList<String>(), missing)
    }

    @Test
    fun `门控表键不重复且站点与上游键都有取证`() {
        val ours = HiddenGatePolicy.GATED.map { it.ourKey }
        assertEquals(ours.size, ours.toSet().size)
        val upstream = HiddenGatePolicy.GATED.map { it.upstreamKey }
        assertEquals(upstream.size, upstream.toSet().size)
        assertTrue(HiddenGatePolicy.GATED.all { it.site.contains(".java:") })
        assertTrue(HiddenGatePolicy.GATED.all { it.label.isNotEmpty() })
    }

    @Test
    fun `运行期未移植的两项就是搜索区`() {
        val configOnly = HiddenGatePolicy.GATED.filter { !it.runtime }.map { it.upstreamKey }
        assertEquals(listOf("search_area_bangumi", "search_area_movie"), configOnly)
    }

    @Test
    fun `未移植清单不带本模块键 避免假装联动`() {
        assertTrue(HiddenGatePolicy.NOT_PORTED.all { it.ourKey.isEmpty() })
        assertTrue(HiddenGatePolicy.NOT_PORTED.all { it.site.isNotEmpty() })
        assertEquals(5, HiddenGatePolicy.NOT_PORTED.size)
    }

    @Test
    fun `计数只统计已打开的被门控项`() {
        val season = Prefs.K_ADBLOCK_RM_UGC_SEASON
        val vip = Prefs.K_ADBLOCK_RM_UP_VIP_LABEL
        val game = Prefs.K_ADBLOCK_PURIFY_GAME
        assertEquals(0, HiddenGatePolicy.activeCount(true, only()))
        assertEquals(2, HiddenGatePolicy.activeCount(true, only(season, vip)))
        assertEquals(2, HiddenGatePolicy.activeRuntimeCount(true, only(season, vip)))
        // 搜索区两项只有配置与入口 → 计入 activeCount，不计入运行期计数
        assertEquals(1, HiddenGatePolicy.activeCount(true, only(Prefs.K_ROAM_SEARCH_AREA_BANGUMI)))
        assertEquals(0, HiddenGatePolicy.activeRuntimeCount(true, only(Prefs.K_ROAM_SEARCH_AREA_BANGUMI)))
        assertEquals(4, HiddenGatePolicy.activeCount(true, only(season, vip, game, Prefs.K_ROAM_SEARCH_AREA_MOVIE)))
        assertEquals(3, HiddenGatePolicy.activeRuntimeCount(true, only(season, vip, game, Prefs.K_ROAM_SEARCH_AREA_MOVIE)))
    }

    @Test
    fun `总闸关时说明哪几项已开的开关不生效`() {
        val summary = HiddenGatePolicy.summary(false, only(Prefs.K_ADBLOCK_RM_UGC_SEASON))
        assertTrue(summary, summary.contains("已关闭"))
        assertTrue(summary, summary.contains("不生效"))
        assertTrue(summary, summary.contains("分集列表"))
    }

    @Test
    fun `总闸关且无人开时说明无差异`() {
        val summary = HiddenGatePolicy.summary(false, only())
        assertTrue(summary, summary.contains("无差异"))
        assertFalse(summary, summary.contains("不生效"))
    }

    @Test
    fun `总闸开时列出正在生效的门控项`() {
        val summary = HiddenGatePolicy.summary(true, only(Prefs.K_ADBLOCK_RM_CMD_DMS))
        assertTrue(summary, summary.contains("已开启"))
        assertTrue(summary, summary.contains("门控生效中"))
        assertTrue(summary, summary.contains("移除视频浮窗"))
    }

    @Test
    fun `总闸开但没人被门控时明说暂无差异`() {
        val summary = HiddenGatePolicy.summary(true, only())
        assertTrue(summary, summary.contains("暂无差异"))
    }

    @Test
    fun `只有配置入口的项在摘要里如实标注运行期未移植`() {
        val summary = HiddenGatePolicy.summary(true, only(Prefs.K_ROAM_SEARCH_AREA_BANGUMI))
        assertTrue(summary, summary.contains("运行期未移植"))
        assertTrue(summary, summary.contains("其它地区番剧搜索"))
    }

    @Test
    fun `describe 只记数量与状态便于 grep`() {
        assertEquals(
            "hidden=on gatedActive=1/${HiddenGatePolicy.GATED.size} notPorted=5",
            HiddenGatePolicy.describe(true, 1),
        )
        assertTrue(HiddenGatePolicy.describe(false, 0).startsWith("hidden=off"))
    }
}
