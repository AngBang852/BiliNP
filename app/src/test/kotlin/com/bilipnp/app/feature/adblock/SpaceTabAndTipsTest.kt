package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 「添加专栏标签」（漫游 `Settings.AddArticleTab`）与「屏蔽活动条」（漫游 `Settings.BlockTips`）
 * 的纯逻辑单测。
 *
 * `articleInsertIndex` 逐字对齐上游 `JSONPatch.customizeSpace` 里的扫描顺序：
 * 遇到 `article` 就不再补；遇到第一个 `opus` 就记下标并停止扫描；两者都没有就不补。
 */
class SpaceTabAndTipsTest {

    @Test
    fun `inserts before the first opus when no article is present`() {
        assertEquals(1, JsonHookFeature.articleInsertIndex(listOf("video", "opus", "likemusic")))
    }

    @Test
    fun `inserts at zero when opus is the first sub tab`() {
        assertEquals(0, JsonHookFeature.articleInsertIndex(listOf("opus")))
    }

    @Test
    fun `opus before article wins because the upstream loop breaks at opus`() {
        assertEquals(0, JsonHookFeature.articleInsertIndex(listOf("opus", "article")))
    }

    @Test
    fun `does not insert when article already comes first`() {
        assertNull(JsonHookFeature.articleInsertIndex(listOf("article", "opus")))
    }

    @Test
    fun `does not insert when there is no opus sub tab`() {
        assertNull(JsonHookFeature.articleInsertIndex(listOf("video", "likemusic")))
    }

    @Test
    fun `does not insert for an empty or null element list`() {
        assertNull(JsonHookFeature.articleInsertIndex(emptyList()))
        assertNull(JsonHookFeature.articleInsertIndex(listOf(null, null)))
    }

    @Test
    fun `mine tips are exactly the upstream liveTip and gameTips fields`() {
        assertEquals(listOf("liveTip", "gameTips"), JsonHookFeature.MINE_TIP_FIELDS)
    }
}
