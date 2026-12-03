package com.bilipnp.app.feature.sponsor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Sponsor921CoverPolicyTest {
    @Test fun readsNativeSpaceArchive() {
        val json = JSONObject("""{"archive":{"item":[{"bvid":"BV18eyUzJEHm","title":" 样本标题 "},{"bvid":"not-a-video","title":"其他内容"}]}}""")
        assertEquals(listOf(HomeFeedLabels.FeedCard("BV18eyUzJEHm", "样本标题")), Sponsor921CoverPolicy.spaceCards(json))
    }

    @Test fun retainsStableCoverKeyAcrossThumbnailSizes() {
        val key = "2069ed802a5ad0879f7856625d378a7a9ad4d4cd"
        val payload = JSONObject("""{"archive":{"item":[{"bvid":"BV18eyUzJEHm","title":"投稿样本","cover":"http://i0.hdslb.com/bfs/archive/$key.jpg"}]}}""")
        assertEquals(key, Sponsor921CoverPolicy.spaceCards(payload).single().coverKey)
        assertEquals(key, Sponsor921CoverPolicy.coverKey("https://i2.hdslb.com/bfs/archive/$key.jpg@320w.webp"))
        assertEquals("", Sponsor921CoverPolicy.coverKey("https://i0.hdslb.com/bfs/face/$key.jpg"))
    }

    @Test fun readsActualCursorItemArray() {
        val data = JSONObject("""{"item":[{"bvid":"BV1ujNV6qEXg","title":"分页投稿","cover":"https://i0.hdslb.com/bfs/archive/2069ed802a5ad0879f7856625d378a7a9ad4d4cd.jpg"}],"next_cursor":"next"}""")
        val card = Sponsor921CoverPolicy.spaceCards(data).single()
        assertEquals("BV1ujNV6qEXg", card.bvid)
        assertEquals("2069ed802a5ad0879f7856625d378a7a9ad4d4cd", card.coverKey)
    }

    @Test fun readsPagedSpaceArchiveButNotUnrelatedCards() {
        val json = JSONObject("""{"list":{"vlist":[{"bvid":"BV1ujNV6qEXg","title":"投稿视频"},{"bvid":"BV1ujNV6qEXg","title":"投稿视频"}]}}""")
        assertEquals(1, Sponsor921CoverPolicy.spaceCards(json).size)
        assertTrue(Sponsor921CoverPolicy.spaceCards(JSONObject("""{"unrelated":$json}""")).isEmpty())
    }
}
