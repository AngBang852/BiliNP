package com.bilipnp.app.feature.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * site6 稍后再看：repairResponse / isUgcPlaylistRoute 纯逻辑守护 + 7.4.0 锚常量契约
 * （BiliCall@c13=classes4，n=dex4_dump:325 / m=dex4_dump:667，2026-10-14 实测）。
 */
class WatchLaterFixTest {

    // ---------- repairResponse ----------

    @Test
    fun `repair - ugc playlist uri rewritten to video`() {
        val raw = """
            {"code":0,"data":{"list":[
                {"aid":9527,"uri":"bilibili://music/playlist/playpage/9527?page_type=2","cid":111},
                {"aid":42,"uri":"bilibili://video/42","cid":222}
            ]}}
        """.trimIndent()
        val out = WatchLaterFix.repairResponse(raw)
        assertNotNull(out)
        val list = org.json.JSONObject(out).getJSONObject("data").getJSONArray("list")
        assertEquals("bilibili://video/9527", list.getJSONObject(0).getString("uri"))
        assertEquals("bilibili://video/42", list.getJSONObject(1).getString("uri"))
    }

    @Test
    fun `repair - oversized page cid moved to item`() {
        val big = Int.MAX_VALUE.toLong() + 7L
        val raw = """{"code":0,"data":{"list":[{"aid":1,"cid":0,"page":{"cid":$big,"n":1}}]}}"""
        val out = WatchLaterFix.repairResponse(raw)!!
        val item = org.json.JSONObject(out).getJSONObject("data").getJSONArray("list").getJSONObject(0)
        assertEquals(big, item.getLong("cid"))
        assertEquals(false, item.getJSONObject("page").has("cid"))
    }

    @Test
    fun `repair - in-range page cid untouched`() {
        val raw = """{"code":0,"data":{"list":[{"aid":1,"cid":0,"page":{"cid":123}}]}}"""
        assertNull(WatchLaterFix.repairResponse(raw))
    }

    @Test
    fun `repair - non-zero code or empty list`() {
        assertNull(WatchLaterFix.repairResponse("""{"code":-352}"""))
        assertNull(WatchLaterFix.repairResponse("""{"code":0,"data":{"list":[]}}"""))
        assertNull(WatchLaterFix.repairResponse("""{"code":0,"data":{}}"""))
    }

    @Test
    fun `repair - keeps oversized item even without top-level cid`() {
        // 顶层 cid 为 0 → 上移；不为 0 → 只摘除 page.cid，绝不覆盖真实身份
        val big = Int.MAX_VALUE.toLong() + 99L
        val raw = """{"code":0,"data":{"list":[{"aid":1,"cid":777,"page":{"cid":$big}}]}}"""
        val item = org.json.JSONObject(WatchLaterFix.repairResponse(raw)!!)
            .getJSONObject("data").getJSONArray("list").getJSONObject(0)
        assertEquals(777L, item.getLong("cid"))
        assertEquals(false, item.getJSONObject("page").has("cid"))
    }

    // ---------- isUgcPlaylistRoute ----------

    @Test
    fun `route - plain page_type=2`() {
        assertTrue(
            WatchLaterFix.isUgcPlaylistRoute("bilibili://music/playlist/playpage/9527?page_type=2"),
        )
    }

    @Test
    fun `route - extra params order and encodings`() {
        assertTrue(
            WatchLaterFix.isUgcPlaylistRoute(
                "bilibili://music/playlist/playpage/1?foo=1&page_type=%32",
            ),
        )
        assertTrue(
            WatchLaterFix.isUgcPlaylistRoute(
                "bilibili://music/playlist/playpage/1?page%5Ftype=2",
            ),
        )
        assertTrue(
            WatchLaterFix.isUgcPlaylistRoute(
                "bilibili://music/playlist/playpage/1?page_type=2&x=y#frag",
            ),
        )
    }

    @Test
    fun `route - rejects other values prefixes and missing query`() {
        assertFalse(WatchLaterFix.isUgcPlaylistRoute("bilibili://music/playlist/playpage/1?page_type=1"))
        assertFalse(WatchLaterFix.isUgcPlaylistRoute("bilibili://video/9527?page_type=2"))
        assertFalse(WatchLaterFix.isUgcPlaylistRoute("bilibili://music/playlist/playpage/1"))
        assertFalse(WatchLaterFix.isUgcPlaylistRoute(null))
    }

    // ---------- 锚常量契约 ----------

    @Test
    fun `anchor constants match 7_4_0 dump values`() {
        assertEquals("com.bilibili.okretro.call.BiliCall", WatchLaterFix.BILI_CALL)
        assertEquals("api.bilibili.com", WatchLaterFix.HOST)
        assertEquals("/x/v2/history/toview", WatchLaterFix.TOVIEW_PATH)
        assertEquals("bilibili://music/playlist/playpage/", WatchLaterFix.UGC_PLAYLIST_PREFIX)
        assertEquals(2, WatchLaterFix.PARSE_METHODS.size)
        assertEquals("n", WatchLaterFix.PARSE_METHODS[0])
        assertEquals("m", WatchLaterFix.PARSE_METHODS[1])
    }
}
