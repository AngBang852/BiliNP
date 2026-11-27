package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchTypeFilter] 的纯逻辑单测 —— 逐条对照上游 `SearchAll.filterSearchResult` 的行为。
 *
 * 上游可再读：`_scratch_brx\brx_src\integrations\...\patches\protobuf\hooks\SearchAll.kt:52-81`。
 */
class SearchTypeFilterTest {

    @Test
    fun `expand keeps empty set empty`() {
        assertTrue(SearchTypeFilter.expand(emptySet()).isEmpty())
    }

    @Test
    fun `expand replaces bangumi with the three pgc tokens`() {
        val out = SearchTypeFilter.expand(setOf("bangumi"))
        assertFalse("bangumi 应被移除", out.contains("bangumi"))
        assertEquals(setOf("ogv_pgc", "bgm_media", "pgc_media"), out)
    }

    @Test
    fun `expand appends product and special_s for ad but keeps ad`() {
        val out = SearchTypeFilter.expand(setOf("ad"))
        assertEquals(setOf("ad", "product", "special_s"), out)
    }

    @Test
    fun `expand leaves unrelated tokens untouched`() {
        val out = SearchTypeFilter.expand(setOf("video", "live"))
        assertEquals(setOf("video", "live"), out)
    }

    @Test
    fun `expand applies both rules at once`() {
        val out = SearchTypeFilter.expand(setOf("bangumi", "ad", "comic"))
        assertEquals(
            setOf("ogv_pgc", "bgm_media", "pgc_media", "ad", "product", "special_s", "comic"),
            out,
        )
    }

    @Test
    fun `shouldRemove uses substring containment like upstream`() {
        assertTrue(SearchTypeFilter.shouldRemove("search_video_card", setOf("video")))
        assertFalse(SearchTypeFilter.shouldRemove("search_live_card", setOf("video")))
    }

    @Test
    fun `shouldRemove honours the bangumi expansion`() {
        assertTrue(SearchTypeFilter.shouldRemove("ogv_pgc_module", setOf("bangumi")))
        assertTrue(SearchTypeFilter.shouldRemove("bgm_media_module", setOf("bangumi")))
        assertFalse("bangumi 本体 token 已被替换掉", SearchTypeFilter.shouldRemove("x_bangumi_y", setOf("bangumi")))
    }

    @Test
    fun `shouldRemove honours the ad expansion`() {
        assertTrue(SearchTypeFilter.shouldRemove("ad_product_card", setOf("ad")))
        assertTrue(SearchTypeFilter.shouldRemove("special_s_banner", setOf("ad")))
        assertTrue(SearchTypeFilter.shouldRemove("plain_ad_card", setOf("ad")))
    }

    @Test
    fun `shouldRemove is false when nothing configured or linktype missing`() {
        assertFalse(SearchTypeFilter.shouldRemove("search_video_card", emptySet()))
        assertFalse(SearchTypeFilter.shouldRemove(null, setOf("video")))
        assertFalse(SearchTypeFilter.shouldRemove("", setOf("video")))
    }

    @Test
    fun `TYPES mirrors the upstream array order and count`() {
        assertEquals(15, SearchTypeFilter.TYPES.size)
        assertEquals(
            listOf(
                "热搜横幅", "投稿视频", "相关搜索", "游戏", "UP主", "广告", "漫画",
                "频道", "番剧", "话题", "合集", "专栏", "动态", "直播", "课堂",
            ),
            SearchTypeFilter.TYPES.map { it.first },
        )
        // 这两个中文名与取值对不上，是上游取的名字，不要"顺手改"
        assertEquals("subject", SearchTypeFilter.TYPES.first { it.first == "话题" }.second)
        assertEquals("twitter", SearchTypeFilter.TYPES.first { it.first == "动态" }.second)
    }

    @Test
    fun `labelOf and summary are human readable`() {
        assertEquals("直播", SearchTypeFilter.labelOf("live"))
        assertEquals("unknown_token", SearchTypeFilter.labelOf("unknown_token"))
        assertEquals("未选择（不干预搜索结果）", SearchTypeFilter.summary(emptySet()))
        assertEquals("直播、番剧", SearchTypeFilter.summary(setOf("live", "bangumi")))
    }
}
