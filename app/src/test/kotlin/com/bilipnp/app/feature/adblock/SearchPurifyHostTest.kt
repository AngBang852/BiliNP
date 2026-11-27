package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchPurifyHost.shouldClearBlock] 的 JVM 单测：
 * `SearchSquareType.type` 取值（SquareTypes 枚举：trending/recommend/history）与
 * `adblock.search.purify_types` 勾选集（words/trending/recommend）的命中矩阵。
 * history（搜索历史）与未知类型在任何勾选组合下都不得清理（宁漏勿误杀）。
 */
class SearchPurifyHostTest {

    @Test
    fun `trending cleared only when trending checked`() {
        assertTrue(SearchPurifyHost.shouldClearBlock("trending", setOf("trending")))
        assertTrue(SearchPurifyHost.shouldClearBlock("trending", setOf("trending", "words")))
        assertFalse(SearchPurifyHost.shouldClearBlock("trending", setOf("words")))
        assertFalse(SearchPurifyHost.shouldClearBlock("trending", setOf("recommend")))
        assertFalse(SearchPurifyHost.shouldClearBlock("trending", emptySet()))
    }

    @Test
    fun `recommend cleared only when recommend checked`() {
        assertTrue(SearchPurifyHost.shouldClearBlock("recommend", setOf("recommend")))
        assertTrue(SearchPurifyHost.shouldClearBlock("recommend", setOf("recommend", "trending")))
        assertFalse(SearchPurifyHost.shouldClearBlock("recommend", setOf("words")))
        assertFalse(SearchPurifyHost.shouldClearBlock("recommend", setOf("trending")))
        assertFalse(SearchPurifyHost.shouldClearBlock("recommend", emptySet()))
    }

    @Test
    fun `history and unknown types never cleared`() {
        val all = setOf("words", "trending", "recommend")
        assertFalse(SearchPurifyHost.shouldClearBlock("history", all))
        assertFalse(SearchPurifyHost.shouldClearBlock("", all))
        assertFalse(SearchPurifyHost.shouldClearBlock("guess", all))
        assertFalse(SearchPurifyHost.shouldClearBlock(null, all))
    }

    @Test
    fun `square type tokens match upstream square parser strings`() {
        // dexsql 取证：com.bilibili.search.discover.SquareTypes 的 clinit 里
        // TRENDING="trending"、RECOMMEND="recommend"、HISTORY="history"；
        // 本模块 purify 键的 token 与之同字面量，命中判定不做任何归一。
        assertEquals("trending", SearchPurifyPage.TOKEN_TRENDING)
        assertEquals("recommend", SearchPurifyPage.TOKEN_RECOMMEND)
    }

    @Test
    fun `stardust extra blanked only with master plus adblock plus words`() {
        // site61（首次进搜索页残留词）：置空 BiliMainSearchDiscoverDataLoader#f 的
        // search_default_word 入参，要求 master + feat.adblock + words 三者同时成立 ——
        // 早装常驻钩子在开关全关/未 init（读默认 false）时必须原样透传（BLOCKER-3）。
        val words = setOf("words")
        assertTrue(SearchPurifyHost.shouldBlankStardustExtra(true, true, words))
        assertTrue(SearchPurifyHost.shouldBlankStardustExtra(true, true, setOf("words", "trending")))
        // 总闸任一关闭：不置空。
        assertFalse(SearchPurifyHost.shouldBlankStardustExtra(false, true, words))
        assertFalse(SearchPurifyHost.shouldBlankStardustExtra(true, false, words))
        assertFalse(SearchPurifyHost.shouldBlankStardustExtra(false, false, words))
        // 勾了别的项但没勾「默认关键词」：不置空。
        assertFalse(SearchPurifyHost.shouldBlankStardustExtra(true, true, setOf("trending")))
        assertFalse(SearchPurifyHost.shouldBlankStardustExtra(true, true, emptySet()))
    }
}
