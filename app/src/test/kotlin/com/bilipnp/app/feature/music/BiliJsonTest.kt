package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiliJsonTest {

    @Test
    fun nav_parsesKeysAndLogin() {
        val json = """{"code":0,"data":{"isLogin":true,"mid":123,"uname":"u","wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png","sub_url":"https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"}}}"""
        val n = BiliJson.parseNav(json)
        assertNotNull(n)
        assertTrue(n!!.isLogin)
        assertEquals(123L, n.mid)
        assertEquals("7cd084941338484aae1ad9425b84077c", n.imgKey)
        assertEquals("4932caff0ff746eab6f01bf08b70ac45", n.subKey)
    }

    @Test
    fun nav_numericLoginStillWorks() {
        val json = """{"code":0,"data":{"isLogin":1,"mid":7,"wbi_img":{"img_url":"https://x/a.png","sub_url":"https://x/b.png"}}}"""
        val n = BiliJson.parseNav(json)
        assertTrue(n!!.isLogin)
    }

    @Test
    fun favFolders_readsList() {
        val json = """{"code":0,"data":{"list":[{"id":1,"title":"默认收藏夹","media_count":5},{"id":2,"title":"歌单","media_count":3}]}}"""
        val list = BiliJson.parseFavFolders(json)
        assertEquals(2, list.size)
        assertEquals("默认收藏夹", list[0].title)
        assertEquals(5, list[0].count)
    }

    @Test
    fun favResources_skipsInvalidAndReadsHasMore() {
        val json = """{"code":0,"data":{"has_more":true,"medias":[
            {"id":1,"bvid":"BV1aaa","title":"正常","cover":"//i0.hdslb.com/a.jpg","duration":180,"upper":{"name":"UP1"},"attr":0},
            {"id":2,"bvid":"BV1bbb","title":"失效","cover":"","duration":10,"upper":{"name":"UP2"},"attr":1}
        ]}}"""
        val (list, more) = BiliJson.parseFavResources(json)
        assertEquals(1, list.size)
        assertTrue(more)
        assertEquals("BV1aaa", list[0].bvid)
        assertEquals(180_000L, list[0].durationMs)
        assertEquals("https://i0.hdslb.com/a.jpg", list[0].cover)
        assertEquals("UP1", list[0].artist)
    }

    @Test
    fun search_cleansEmAndParsesDuration() {
        val json = """{"code":0,"data":{"result":[
            {"aid":1,"bvid":"BV1xxx","title":"<em class=\"keyword\">晴天</em> - 周杰伦","author":"音乐UP","pic":"http://i0.hdslb.com/b.jpg","duration":"03:45","play":100}
        ]}}"""
        val list = BiliJson.parseSearch(json)
        assertEquals(1, list.size)
        assertEquals("晴天 周杰伦", list[0].displayTitle)
        assertEquals(225_000L, list[0].durationMs)
        assertEquals("https://i0.hdslb.com/b.jpg", list[0].cover)
        assertEquals("音乐UP", list[0].artist)
    }

    @Test
    fun view_readsCidAndOwner() {
        val json = """{"code":0,"data":{"bvid":"BV1vvv","aid":9,"title":"t","pic":"https://i0.hdslb.com/p.jpg","duration":200,"owner":{"name":"up"},"cid":555,"pages":[{"cid":555}]}}"""
        val t = BiliJson.parseView(json)
        assertNotNull(t)
        assertEquals(555L, t!!.cid)
        assertEquals("up", t.artist)
        assertEquals(200_000L, t.durationMs)
    }

    @Test
    fun playUrl_picksStreams() {
        val json = """{"code":0,"data":{"dash":{"duration":200,"audio":[
            {"id":30216,"baseUrl":"https://a/64.m4s","bandwidth":64000},
            {"id":30280,"base_url":"https://a/192.m4s","bandwidth":192000}
        ]}}}"""
        val r = BiliJson.parsePlayUrl(json)
        assertNotNull(r)
        assertEquals(2, r!!.streams.size)
        assertEquals("https://a/192.m4s", r.streams[1].url)
        assertEquals(200_000L, r.durationMs)
    }

    @Test
    fun playUrl_errorReturnsNull() {
        assertNull(BiliJson.parsePlayUrl("{\"code\":-101,\"message\":\"not login\"}"))
    }

    @Test
    fun subtitleUrls_normalizesScheme() {
        val json = """{"code":0,"data":{"subtitle":{"subtitles":[{"lan":"zh-CN","subtitle_url":"//aisubtitle.hdslb.com/x.json"}]}}}"""
        val urls = BiliJson.parseSubtitleUrls(json)
        assertEquals(1, urls.size)
        assertEquals("https://aisubtitle.hdslb.com/x.json", urls[0])
    }

    @Test
    fun durationFormats() {
        assertEquals(0L, BiliJson.parseDuration(""))
        assertEquals(225_000L, BiliJson.parseDuration("03:45"))
        assertEquals(3_723_000L, BiliJson.parseDuration("1:02:03"))
        assertEquals(225_000L, BiliJson.parseDuration("225"))
    }

    @Test
    fun badJson_isNullNotThrow() {
        assertNull(BiliJson.parseNav("not json"))
        assertNull(BiliJson.parseView("not json"))
        assertFalse(BiliJson.parseSearch("not json").isNotEmpty())
    }

    @Test
    fun biliOwnedHost_matchesByHostOnly() {
        assertTrue(isBiliOwnedHost("https://api.bilibili.com/x/web-interface/nav"))
        assertTrue(isBiliOwnedHost("https://aisubtitle.hdslb.com/x.json"))
        assertTrue(isBiliOwnedHost("https://upos-sz.bilivideo.com/x.m4s"))
        assertFalse(isBiliOwnedHost("https://evil.example/?next=bilibili.com"))
        assertFalse(isBiliOwnedHost("https://notbilibili.com/x"))
        assertFalse(isBiliOwnedHost("https://bilibili.com.evil.example/x"))
        assertFalse(isBiliOwnedHost("not a url"))
    }
}
