package com.bilipnp.app.feature.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * site5 UGC 合集多 P 路由修复：纯逻辑守护 + 7.4.0 锚点常量契约
 * （w1 签名=dex10_dump:121919，字段类型=dex10_dump:113363/113483，2026-10-14 实测）。
 */
class UgcSeasonMultipartFixTest {

    private class FakeDetail(val ugcSeason: Any?, val mPageList: List<Any?>)

    private class WeirdPages(val ugcSeason: Any?, val mPageList: Any?)

    @Test
    fun `multipart season - two pages`() {
        val detail = FakeDetail(Any(), listOf(Any(), Any()))
        assertTrue(UgcSeasonMultipartFix.isMultipartSeason(detail))
    }

    @Test
    fun `single page is not multipart`() {
        val detail = FakeDetail(Any(), listOf(Any()))
        assertFalse(UgcSeasonMultipartFix.isMultipartSeason(detail))
    }

    @Test
    fun `null season is not multipart`() {
        val detail = FakeDetail(null, listOf(Any(), Any()))
        assertFalse(UgcSeasonMultipartFix.isMultipartSeason(detail))
    }

    @Test
    fun `non-list page field is not multipart`() {
        val detail = WeirdPages(Any(), "not-a-list")
        assertFalse(UgcSeasonMultipartFix.isMultipartSeason(detail))
    }

    @Test
    fun `anchor constants match 7_4_0 dump values`() {
        assertEquals(
            "tv.danmaku.bili.videopage.player.datasource.b",
            UgcSeasonMultipartFix.DATA_SOURCE_CLASS,
        )
        assertEquals(
            "tv.danmaku.bili.videopage.data.view.model.BiliVideoDetail",
            UgcSeasonMultipartFix.DETAIL_CLASS,
        )
        assertEquals("w1", UgcSeasonMultipartFix.ROUTER_METHOD)
        assertEquals("ugcSeason", UgcSeasonMultipartFix.FIELD_SEASON)
        assertEquals("mPageList", UgcSeasonMultipartFix.FIELD_PAGES)
    }
}
