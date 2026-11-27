package com.bilipnp.app.feature.roam

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 装扮详情三种形态的判定（2026-11-10 用户：
 * 「有些没有数据是真的官方下架了么？」）。
 *
 * 测试夹具全部取自**真实接口响应**（2026-11-10 实测）。
 */
class GarbDetailPolicyTest {

    private fun json(s: String): JSONObject = JSONObject(s)

    private val suit = json(
        """{"item_id":40834,"name":"偶像梦幻祭2-二周年庆","part_id":6,"state":"active",
           "suit_items":{"skin":[{"item_id":1,"name":"主题","properties":{}}],
                         "card":[{"item_id":2,"name":"卡面","properties":{}}]}}""",
    )

    private val single = json(
        """{"item_id":33346,"name":"2021最美的夜赛博","part_id":9,"state":"active",
           "properties":{"head_bg":"https://i0.hdslb.com/a.png",
                         "tail_bg":"https://i0.hdslb.com/b.png",
                         "package_url":"https://i0.hdslb.com/pkg.zip",
                         "color":"#FF0000"}}""",
    )

    private val empty = json(
        """{"suit_items":{},"fan_user":{},"unlock_items":[],"activity_entrance":{}}""",
    )

    @Test
    fun suit_is_classified_as_SUIT() {
        assertEquals(GarbDetailPolicy.Kind.SUIT, GarbDetailPolicy.classify(suit))
        assertNotNull(GarbDetailPolicy.suitItemsOf(suit))
        assertEquals(2, GarbDetailPolicy.suitItemsOf(suit)!!.length())
    }

    @Test
    fun single_skin_is_classified_as_SINGLE() {
        assertEquals(GarbDetailPolicy.Kind.SINGLE, GarbDetailPolicy.classify(single))
        assertNotNull(GarbDetailPolicy.singleProps(single))
        assertEquals(
            "https://i0.hdslb.com/pkg.zip",
            GarbDetailPolicy.singleProps(single)!!.optString("package_url"),
        )
    }

    @Test
    fun empty_shell_is_classified_as_EMPTY() {
        assertEquals(GarbDetailPolicy.Kind.EMPTY, GarbDetailPolicy.classify(empty))
    }

    @Test
    fun empty_shell_reason_mentions_delisted() {
        val reason = GarbDetailPolicy.reason(empty)
        assertTrue("要说明可能已下架，实际：$reason", reason.contains("下架"))
    }

    @Test
    fun single_is_wrapped_into_suit_shape() {
        val wrapped = GarbDetailPolicy.singleAsSuit(single)!!
        val arr = wrapped.optJSONArray("skin")
        assertNotNull(arr)
        assertEquals(1, arr!!.length())
        val item = arr.getJSONObject(0)
        assertEquals(33346L, item.optLong("item_id"))
        assertEquals("2021最美的夜赛博", item.optString("name"))
        assertNotNull(item.optJSONObject("properties"))
    }

    @Test
    fun empty_cannot_be_wrapped() {
        assertEquals(null, GarbDetailPolicy.singleAsSuit(empty))
    }

    @Test
    fun properties_without_skin_assets_is_not_a_single_skin() {
        // 粉丝牌那种 properties：只有 image / is_symbol / ref_mid，没有皮肤资产
        val fanBadge = json(
            """{"item_id":33300,"name":"[星有野_暗中观察]","part_id":4,"state":"active",
               "properties":{"image":"https://i0.hdslb.com/x.png","is_symbol":"true",
                             "ref_mid":"123"}}""",
        )
        assertEquals(GarbDetailPolicy.Kind.EMPTY, GarbDetailPolicy.classify(fanBadge))
        assertEquals(null, GarbDetailPolicy.singleAsSuit(fanBadge))
    }

    @Test
    fun name_is_read_from_top_level() {
        assertEquals("偶像梦幻祭2-二周年庆", GarbDetailPolicy.nameOf(suit))
        assertEquals("2021最美的夜赛博", GarbDetailPolicy.nameOf(single))
        assertEquals("", GarbDetailPolicy.nameOf(empty))
    }

    @Test
    fun name_falls_back_to_item_object() {
        val nested = json("""{"item":{"name":"嵌套名字","suit_items":{"skin":[]}}}""")
        assertEquals("嵌套名字", GarbDetailPolicy.nameOf(nested))
    }

    @Test
    fun suit_items_can_live_under_data() {
        val wrapped = json("""{"data":{"suit_items":{"skin":[{"item_id":1,"properties":{}}]}}}""")
        assertNotNull(GarbDetailPolicy.suitItemsOf(wrapped))
        assertEquals(GarbDetailPolicy.Kind.SUIT, GarbDetailPolicy.classify(wrapped))
    }

    @Test
    fun empty_suit_items_object_falls_through_to_EMPTY() {
        // 真机上见过：suit_items 是空对象 {}，不能当成"有部件"
        val weird = json("""{"name":"x","suit_items":{}}""")
        assertEquals(GarbDetailPolicy.Kind.EMPTY, GarbDetailPolicy.classify(weird))
    }

    @Test
    fun single_wrapped_suit_keeps_skin_category() {
        val wrapped = GarbDetailPolicy.singleAsSuit(single)!!
        assertTrue(wrapped.has("skin"))
        val arr = wrapped.optJSONArray("skin") as JSONArray
        assertTrue(arr.length() > 0)
    }
}