package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchPurifyPage] 的纯逻辑单测（2026-12-02 两个独立开关）。
 *
 * 语义：
 * - 「移除bilibili热搜榜单」只清 `/x/v2/search/square` 里 `type=="trending"` 的区块；
 * - 「移除搜索发现」清 `type=="recommend"` 的区块，并把 `/x/v2/search/recommend` 的 list 置空；
 * - 两个开关都关 / 未知路径 / 非法 JSON ⇒ 原样不动（返回 null）。
 */
class SearchPurifyPageTest {

    private fun rewrite(body: String?, path: String?, trending: Boolean, discover: Boolean): String? =
        SearchPurifyPage.rewriteBody(body, path, trending, discover)

    @Test
    fun `actionFor returns NONE when both switches are off`() {
        assertEquals(SearchPurifyPage.Action.NONE, SearchPurifyPage.actionFor(SearchPurifyPage.PATH_RECOMMEND, false, false))
        assertEquals(SearchPurifyPage.Action.NONE, SearchPurifyPage.actionFor(SearchPurifyPage.PATH_SQUARE, false, false))
    }

    @Test
    fun `actionFor maps each path to its own switch`() {
        assertEquals(SearchPurifyPage.Action.RECOMMEND, SearchPurifyPage.actionFor(SearchPurifyPage.PATH_RECOMMEND, false, true))
        assertEquals(SearchPurifyPage.Action.NONE, SearchPurifyPage.actionFor(SearchPurifyPage.PATH_RECOMMEND, true, false))
        assertEquals(SearchPurifyPage.Action.SQUARE, SearchPurifyPage.actionFor(SearchPurifyPage.PATH_SQUARE, true, false))
        assertEquals(SearchPurifyPage.Action.SQUARE, SearchPurifyPage.actionFor(SearchPurifyPage.PATH_SQUARE, false, true))
    }

    @Test
    fun `unknown or null path never touched`() {
        assertEquals(SearchPurifyPage.Action.NONE, SearchPurifyPage.actionFor(null, true, true))
        assertEquals(SearchPurifyPage.Action.NONE, SearchPurifyPage.actionFor("/x/v2/search/other", true, true))
        assertNull(rewrite("""{"code":0,"data":{"list":[1]}}""", "/x/v2/search/other", true, true))
    }

    @Test
    fun `recommend body clears data list`() {
        val out = rewrite(
            """{"code":0,"data":{"list":[{"id":1},{"id":2}]}}""",
            SearchPurifyPage.PATH_RECOMMEND, false, true,
        )
        assertNotNull(out)
        val data = org.json.JSONObject(out!!).getJSONObject("data")
        assertEquals(0, data.getJSONArray("list").length())
    }

    @Test
    fun `square body clears only the enabled block`() {
        val body = """{"code":0,"data":[
            {"type":"trending","data":{"list":[1,2]}},
            {"type":"recommend","data":{"list":[3,4]}},
            {"type":"history","data":{"list":[5,6]}}
        ]}"""
        val out = rewrite(body, SearchPurifyPage.PATH_SQUARE, true, false)
        assertNotNull(out)
        val arr = org.json.JSONObject(out!!).getJSONArray("data")
        assertEquals(0, arr.getJSONObject(0).getJSONObject("data").getJSONArray("list").length())
        assertEquals(2, arr.getJSONObject(1).getJSONObject("data").getJSONArray("list").length())
        assertEquals(2, arr.getJSONObject(2).getJSONObject("data").getJSONArray("list").length())
    }

    @Test
    fun `square body with both switches clears trending and recommend but not history`() {
        val body = """{"code":0,"data":[
            {"type":"trending","data":{"list":[1]}},
            {"type":"recommend","data":{"list":[2]}},
            {"type":"history","data":{"list":[3]}}
        ]}"""
        val out = rewrite(body, SearchPurifyPage.PATH_SQUARE, true, true)
        assertNotNull(out)
        val arr = org.json.JSONObject(out!!).getJSONArray("data")
        assertEquals(0, arr.getJSONObject(0).getJSONObject("data").getJSONArray("list").length())
        assertEquals(0, arr.getJSONObject(1).getJSONObject("data").getJSONArray("list").length())
        assertEquals(1, arr.getJSONObject(2).getJSONObject("data").getJSONArray("list").length())
    }

    @Test
    fun `malformed json returns null instead of throwing`() {
        assertNull(rewrite("not json", SearchPurifyPage.PATH_RECOMMEND, false, true))
        assertNull(rewrite("{", SearchPurifyPage.PATH_SQUARE, true, true))
    }

    @Test
    fun `null or empty body untouched`() {
        assertNull(rewrite(null, SearchPurifyPage.PATH_RECOMMEND, false, true))
        assertNull(rewrite("", SearchPurifyPage.PATH_SQUARE, true, true))
    }
}
