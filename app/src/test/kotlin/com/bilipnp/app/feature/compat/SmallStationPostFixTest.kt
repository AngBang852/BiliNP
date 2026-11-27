package com.bilipnp.app.feature.compat

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SmallStationPostFix 纯逻辑守护：占位识别、dynamic id 校验、opus/detail 解析、段落文本、缓存。
 * 锚点常量同步 7.4.0 dump 实测值（c18.cls.txt:728742 = i2()Ljava/lang/String;，2026-10-14）。
 */
class SmallStationPostFixTest {

    // ---------- isSmallStationMarker ----------

    @Test
    fun `marker - both phrases`() {
        assertTrue(SmallStationPostFix.isSmallStationMarker("小站图文内容请升级到最新版本查看"))
    }

    @Test
    fun `marker - missing either phrase`() {
        assertFalse(SmallStationPostFix.isSmallStationMarker("小站图文内容"))
        assertFalse(SmallStationPostFix.isSmallStationMarker("请升级到最新版本"))
        assertFalse(SmallStationPostFix.isSmallStationMarker(""))
        assertFalse(SmallStationPostFix.isSmallStationMarker(null))
    }

    // ---------- isValidDynamicId ----------

    @Test
    fun `dynamic id - valid 6 to 20 digits starting 1-9`() {
        assertTrue(SmallStationPostFix.isValidDynamicId("123456"))
        assertTrue(SmallStationPostFix.isValidDynamicId("98765432109876543210"))
    }

    @Test
    fun `dynamic id - rejects bad shapes`() {
        assertFalse(SmallStationPostFix.isValidDynamicId("012345")) // 0 开头
        assertFalse(SmallStationPostFix.isValidDynamicId("12345")) // 5 位
        assertFalse(SmallStationPostFix.isValidDynamicId("123456789012345678901")) // 21 位
        assertFalse(SmallStationPostFix.isValidDynamicId("12a456"))
        assertFalse(SmallStationPostFix.isValidDynamicId(null))
    }

    // ---------- parseOpusDetail ----------

    // opus/detail 真实形状：{"code":0,"data":{"item":{...}}}（impl 与上游一致，夹具须含 item 层）
    private fun envelope(itemJson: String?, code: Int = 0): JSONObject =
        JSONObject(
            "{\"code\":$code,\"data\":" +
                (if (itemJson == null) "null" else "{\"item\":$itemJson}") +
                "}",
        )

    @Test
    fun `parse - title text image line blocks`() {
        val item = """
            {"id_str":"1234567","modules":[
                {"module_title":{"text":" 标题在这里 "},"module_content":{"paragraphs":[]}},
                {"module_content":{"paragraphs":[
                    {"para_type":1,"text":{"nodes":[{"word":{"words":"第一段"}},
                        {"rich":{"text":"富文本"}}]}},
                    {"para_type":2,"pic":{"pics":[
                        {"url":"http://i0.hdslb.com/a.jpg","width":800,"height":600},
                        {"url":"ftp://bad/x.jpg","width":1,"height":1}
                    ]}},
                    {"para_type":3},
                    {"para_type":1,"text":{"nodes":[]}}
                ]}}
            ]}
        """.trimIndent()
        val content = SmallStationPostFix.parseOpusDetail(envelope(item), "1234567")
        assertNotNull(content)
        assertEquals("标题在这里", content!!.title)
        assertEquals(3, content.blocks.size)
        assertEquals(SmallStationPostFix.Block.TEXT, content.blocks[0].type)
        assertEquals("第一段富文本", content.blocks[0].text)
        assertEquals(SmallStationPostFix.Block.IMAGE, content.blocks[1].type)
        assertEquals("http://i0.hdslb.com/a.jpg", content.blocks[1].url)
        assertEquals(800, content.blocks[1].width)
        assertEquals(SmallStationPostFix.Block.LINE, content.blocks[2].type)
        assertEquals(1, content.pictures.size)
    }

    @Test
    fun `parse - id_str mismatch`() {
        val item = """{"id_str":"999","modules":[]}"""
        assertNull(SmallStationPostFix.parseOpusDetail(envelope(item), "1234567"))
    }

    @Test
    fun `parse - non-zero code or missing item`() {
        assertNull(SmallStationPostFix.parseOpusDetail(envelope("""{"id_str":"1"}""", code = -352), "1"))
        assertNull(SmallStationPostFix.parseOpusDetail(envelope(null), "1"))
    }

    @Test
    fun `parse - empty blocks`() {
        val item = """{"id_str":"42","modules":[]}"""
        assertNull(SmallStationPostFix.parseOpusDetail(envelope(item), "42"))
    }

    // ---------- paragraphText ----------

    @Test
    fun `paragraph - words and rich join`() {
        val p = JSONObject(
            """{"text":{"nodes":[
                {"word":{"words":"A"}},{"rich":{"text":"B"}},
                {"word":{"words":"C"}},null
            ]}}""",
        )
        assertEquals("ABC", SmallStationPostFix.paragraphText(p))
    }

    @Test
    fun `paragraph - no text nodes`() {
        assertEquals("", SmallStationPostFix.paragraphText(JSONObject("""{"para_type":1}""")))
    }

    // ---------- Cache ----------

    @Test
    fun `cache - positive and negative ttl separate presence`() {
        val cache = SmallStationPostFix.Cache(maxEntries = 8, ttlMs = 60_000, negativeTtlMs = 1)
        val content = SmallStationPostFix.PostContent(
            "t",
            listOf(SmallStationPostFix.Block.text("x")),
            emptyList(),
        )
        cache.put("a", content)
        assertTrue(cache.get("a").present)
        cache.put("b", null)
        assertTrue(cache.get("b").present) // 负值刚写入仍在窗口内
        assertTrue(cache.get("missing").let { !it.present && it.value == null })
    }

    @Test
    fun `cache - lru eviction`() {
        val cache = SmallStationPostFix.Cache(maxEntries = 2, ttlMs = 60_000, negativeTtlMs = 60_000)
        fun block() = SmallStationPostFix.PostContent("t", emptyList(), emptyList())
        cache.put("k1", block())
        cache.put("k2", block())
        cache.put("k3", block())
        assertFalse(cache.get("k1").present)
        assertTrue(cache.get("k2").present)
        assertTrue(cache.get("k3").present)
    }

    // ---------- 锚点常量契约 ----------

    @Test
    fun `anchor constants match 7_4_0 dump values`() {
        assertEquals("com.bilibili.lib.ui.ComposeActivity", SmallStationPostFix.COMPOSE_ACTIVITY)
        assertEquals(
            "com.bilibili.bplus.followinglist.detail.DynamicDetailFragment",
            SmallStationPostFix.DETAIL_FRAGMENT,
        )
        assertEquals("dy_no_content", SmallStationPostFix.PLACEHOLDER_ID)
        assertEquals("小站图文内容", SmallStationPostFix.MARKER_TITLE)
        assertEquals("最新版本", SmallStationPostFix.MARKER_VERSION)
        assertArrayEquals(longArrayOf(250L, 700L, 1500L, 3200L), SmallStationPostFix.RETRY_DELAYS_MS)
    }
}
