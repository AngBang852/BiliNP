package com.bilipnp.app.core.framework

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批次6 · E 区「提示模块运行信息」文案单测。
 *
 * 重点不是"文案好不好看"，而是**不许说假话**：
 * 总开关关着时不能列出任何功能；一个都没开时不能显示空列表。
 */
class RunInfoTest {

    @Test
    fun labels_followMenuOrder() {
        assertEquals(
            listOf("去广告", "画质增强", "空降助手", "兼容修复", "漫游"),
            RunInfo.enabledLabels(true, true, true, true, true),
        )
    }

    @Test
    fun labels_skipDisabledOnes() {
        assertEquals(listOf("去广告", "漫游"), RunInfo.enabledLabels(true, false, false, false, true))
        assertTrue(RunInfo.enabledLabels(false, false, false, false, false).isEmpty())
    }

    @Test
    fun text_listsEnabledFeaturesWithHostVersion() {
        val t = RunInfo.text(
            hostVersionName = "7.4.0",
            hostVersionCode = 7040300L,
            master = true,
            enabled = listOf("去广告", "空降助手"),
        )
        assertTrue(t.startsWith("哔哩NP 已加载 · 宿主 7.4.0（7040300）"))
        assertTrue(t.contains("已启用：去广告、空降助手"))
        assertTrue(t.contains("adb logcat -s BiliNP"))
    }

    @Test
    fun text_masterOffDoesNotClaimAnyFeature() {
        val t = RunInfo.text("7.4.0", 7040300L, master = false, enabled = listOf("去广告"))
        assertTrue(t.contains("总开关已关闭"))
        assertFalse(t.contains("已启用"))
        assertFalse(t.contains("去广告"))
    }

    @Test
    fun text_allSwitchesOff() {
        val t = RunInfo.text("7.4.0", 7040300L, master = true, enabled = emptyList())
        assertTrue(t.contains("各功能开关都关着"))
        assertFalse(t.contains("已启用"))
    }
}
