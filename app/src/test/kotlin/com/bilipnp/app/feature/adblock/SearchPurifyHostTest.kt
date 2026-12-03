package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchPurifyHost.shouldClearBlock] 的 JVM 单测（2026-12-02 两个独立开关）。
 *
 * `SearchSquareType.type` 取值：trending / recommend / history；
 * history 与未知类型在任何开关组合下都不得清理（宁漏勿误杀）。
 */
class SearchPurifyHostTest {

    @Test
    fun `trending cleared only when hide trending is on`() {
        assertTrue(SearchPurifyHost.shouldClearBlock("trending", hideTrending = true, hideDiscover = false))
        assertTrue(SearchPurifyHost.shouldClearBlock("trending", hideTrending = true, hideDiscover = true))
        assertFalse(SearchPurifyHost.shouldClearBlock("trending", hideTrending = false, hideDiscover = true))
        assertFalse(SearchPurifyHost.shouldClearBlock("trending", hideTrending = false, hideDiscover = false))
    }

    @Test
    fun `recommend cleared only when hide discover is on`() {
        assertTrue(SearchPurifyHost.shouldClearBlock("recommend", hideTrending = false, hideDiscover = true))
        assertTrue(SearchPurifyHost.shouldClearBlock("recommend", hideTrending = true, hideDiscover = true))
        assertFalse(SearchPurifyHost.shouldClearBlock("recommend", hideTrending = true, hideDiscover = false))
        assertFalse(SearchPurifyHost.shouldClearBlock("recommend", hideTrending = false, hideDiscover = false))
    }

    @Test
    fun `history and unknown types never cleared`() {
        assertFalse(SearchPurifyHost.shouldClearBlock("history", true, true))
        assertFalse(SearchPurifyHost.shouldClearBlock("", true, true))
        assertFalse(SearchPurifyHost.shouldClearBlock("guess", true, true))
        assertFalse(SearchPurifyHost.shouldClearBlock(null, true, true))
    }
}
