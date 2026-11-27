package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页 tab 注入的纯逻辑（[TabInjectPolicy]）单测。
 * 规格表逐字对照上游 `biliroaming\C0122fb.java`（tabId/name/uri/reportId/pos 五字段）。
 */
class TabInjectPolicyTest {

    @Test
    fun `all three switches off means nothing to add`() {
        assertTrue(TabInjectPolicy.desiredTabs(false, false, false).isEmpty())
    }

    @Test
    fun `bangumi switch adds both mainland and hmt tabs`() {
        val tabs = TabInjectPolicy.desiredTabs(true, false, false)
        assertEquals(listOf("50", "60"), tabs.map { it.tabId })
        assertEquals(listOf("追番（大陆）", "追番（港澳台）"), tabs.map { it.name })
        assertEquals(listOf("bangumi", "bangumi"), tabs.map { it.reportId })
    }

    @Test
    fun `movie switch adds film and jptv tabs`() {
        val tabs = TabInjectPolicy.desiredTabs(false, true, false)
        assertEquals(listOf("70", "80"), tabs.map { it.tabId })
        assertEquals(listOf("影视（大陆）", "戏剧（港澳台）"), tabs.map { it.name })
        assertEquals(listOf("film", "jptv"), tabs.map { it.reportId })
        assertEquals(listOf("bilibili://pgc/home?home_flow_type=2", "bilibili://following/home_activity_tab/168644"), tabs.map { it.uri })
    }

    @Test
    fun `korea switch adds hk and tw tabs`() {
        val tabs = TabInjectPolicy.desiredTabs(false, false, true)
        assertEquals(listOf("803", "804"), tabs.map { it.tabId })
        assertEquals(listOf("韩综（港澳）", "韩综（台湾）"), tabs.map { it.name })
        assertEquals(listOf("koreavhk", "koreavtw"), tabs.map { it.reportId })
    }

    @Test
    fun `所有的 tab 按 pos 升序排列`() {
        val tabs = TabInjectPolicy.desiredTabs(true, true, true)
        assertEquals(listOf(50, 60, 70, 80, 803, 804), tabs.map { it.pos })
        assertEquals(listOf("50", "60", "70", "80", "803", "804"), tabs.map { it.tabId })
    }

    @Test
    fun `each tab id carries its own uri and position`() {
        val tabs = TabInjectPolicy.desiredTabs(true, true, true).associateBy { it.tabId }
        assertEquals("bilibili://pgc/home", tabs.getValue("50").uri)
        assertEquals("bilibili://following/home_activity_tab/6544", tabs.getValue("60").uri)
        assertEquals("bilibili://following/home_activity_tab/163541", tabs.getValue("803").uri)
        assertEquals("bilibili://following/home_activity_tab/95636", tabs.getValue("804").uri)
        assertEquals(50, tabs.getValue("50").pos)
        assertEquals(803, tabs.getValue("803").pos)
    }

    @Test
    fun `missing tabs skips ids the host already sent`() {
        val wanted = TabInjectPolicy.desiredTabs(true, true, false)
        val missing = TabInjectPolicy.missingTabs(listOf("50", "70"), wanted)
        assertEquals(listOf("60", "80"), missing.map { it.tabId })
    }

    @Test
    fun `missing tabs is empty when host already has everything`() {
        val wanted = TabInjectPolicy.desiredTabs(false, false, true)
        val missing = TabInjectPolicy.missingTabs(listOf("803", "804"), wanted)
        assertTrue(missing.isEmpty())
    }

    @Test
    fun `null entries in the host tab list do not crash the diff`() {
        val wanted = TabInjectPolicy.desiredTabs(false, true, false)
        val missing = TabInjectPolicy.missingTabs(listOf("", "70"), wanted)
        assertEquals(listOf("80"), missing.map { it.tabId })
    }

    @Test
    fun `anchors are pinned to the 740 smali evidence`() {
        // 证据：smali9\...\MainResourceManager.smali:463 的 a;->k(TabResponse)Z
        assertEquals("tv.danmaku.bili.ui.main2.resource.a", TabInjectPolicy.HOST_HOOK_CLASS)
        assertEquals("k", TabInjectPolicy.HOST_HOOK_METHOD)
        assertEquals("tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabResponse", TabInjectPolicy.HOST_TAB_RESPONSE)
        assertEquals("tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabData", TabInjectPolicy.HOST_TAB_DATA)
        assertEquals("tv.danmaku.bili.ui.main2.resource.MainResourceManager\$Tab", TabInjectPolicy.HOST_TAB)
        assertEquals("tabData", TabInjectPolicy.FIELD_TAB_DATA)
        assertEquals("tab", TabInjectPolicy.FIELD_TAB)
        assertEquals(40, TabInjectFeature.SITE)
    }

    @Test
    fun `describe never leaks tab payload`() {
        assertEquals("home tabs desired=6 added=2", TabInjectPolicy.describe(6, 2))
    }
}
