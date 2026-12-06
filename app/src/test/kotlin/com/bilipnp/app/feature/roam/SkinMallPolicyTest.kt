package com.bilipnp.app.feature.roam

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 商城目录条目筛选（2026-11-11 用户：「改」）。
 *
 * 夹具取自真实接口：
 * `GET /x/garb/v2/mall/partition/item/list?part_id=6&sort_type=0|2`
 */
class SkinMallPolicyTest {

    /** sort_type=0 真实返回的一条（`type=dlc_act`，收藏集活动）。 */
    private val dlcItem = JSONObject(
        """{"item_id":105107,"name":"干杯！2024最美的夜","part_id":0,"state":"active",
           "properties":{"dlc_act_id":"105107","type":"dlc_act",
                         "image_cover":"https://i0.hdslb.com/x.jpg"}}""",
    )

    /** sort_type=2 真实返回的一条（`type=ip`，真装扮）。 */
    private val suitItem = JSONObject(
        """{"item_id":428210001,"name":"秋一焰·共赏山色","part_id":6,"state":"active",
           "properties":{"item_id_card":"1791470959001","type":"ip",
                         "sale_type":"pay"}}""",
    )

    @Test
    fun sort_type_is_two() {
        // 0 会返回 dlc_act（收藏集活动），2 返回 ip
        assertEquals(2, SkinMallPolicy.SORT_TYPE)
    }

    @Test
    fun dlc_act_is_rejected() {
        val raw = SkinMallPolicy.parse(dlcItem)!!
        assertEquals("dlc_act", raw.type)
        assertFalse(SkinMallPolicy.accepts(raw))
    }

    @Test
    fun ip_suit_is_accepted() {
        val raw = SkinMallPolicy.parse(suitItem)!!
        assertEquals("ip", raw.type)
        assertTrue(SkinMallPolicy.accepts(raw))
    }

    @Test
    fun missing_item_id_is_rejected() {
        assertNull(SkinMallPolicy.parse(JSONObject("""{"name":"没有 id"}""")))
        assertNull(SkinMallPolicy.parse(null))
    }

    @Test
    fun unknown_type_still_passes_so_upstream_rename_does_not_wipe_catalog() {
        val weird = JSONObject(
            """{"item_id":1,"name":"新类型","properties":{"type":"brand_new"}}""",
        )
        assertTrue(SkinMallPolicy.accepts(SkinMallPolicy.parse(weird)!!))
    }

    @Test
    fun entries_filters_and_keeps_order() {
        val list = JSONArray()
        list.put(suitItem)
        list.put(dlcItem)
        list.put(JSONObject("""{"item_id":3,"name":"第二套装扮","properties":{"type":"ip"}}"""))
        val out = SkinMallPolicy.entries(list)
        assertEquals(
            listOf(428210001L to "秋一焰·共赏山色", 3L to "第二套装扮"),
            out,
        )
    }

    @Test
    fun rejected_count_matches() {
        val list = JSONArray()
        list.put(suitItem)
        list.put(dlcItem)
        list.put(dlcItem)
        assertEquals(2, SkinMallPolicy.rejectedCount(list))
    }

    @Test
    fun entries_dedupes_same_id() {
        val list = JSONArray()
        list.put(JSONObject("""{"item_id":9,"name":"旧名","properties":{"type":"ip"}}"""))
        list.put(JSONObject("""{"item_id":9,"name":"新名","properties":{"type":"ip"}}"""))
        assertEquals(listOf(9L to "新名"), SkinMallPolicy.entries(list))
    }

    @Test
    fun blank_name_gets_placeholder() {
        val list = JSONArray()
        list.put(JSONObject("""{"item_id":7,"name":"  ","properties":{"type":"ip"}}"""))
        assertEquals(listOf(7L to "item_7"), SkinMallPolicy.entries(list))
    }

    @Test
    fun catalog_version_is_four() {
        // v4：旧缓存（3217 条）里有 7 个空壳 id，整份作废旧缓存（见 SkinMallPolicy 注释）
        assertEquals(4, SkinMallPolicy.CATALOG_VERSION)
    }

    // ---- 预置清单过滤（2026-11-11 用户：「本地装扮库是不是混入收藏集了？」）----------

    @Test
    fun preset_drops_the_100k_to_200k_range() {
        // 实测该区间抽 26 条全是空壳（收藏集活动 id）
        assertFalse(SkinMallPolicy.acceptsPreset(105107, "干杯！2024最美的夜"))
        assertFalse(SkinMallPolicy.acceptsPreset(199999, "任意名字"))
        assertFalse(SkinMallPolicy.acceptsPreset(100000, "边界"))
    }

    @Test
    fun preset_keeps_small_id_real_suits() {
        // 0..99999 段实测 19/20 是真装扮，所以这一段**不能**按区间整段丢
        assertTrue(SkinMallPolicy.acceptsPreset(2233, "2233·周年庆典"))
        assertTrue(SkinMallPolicy.acceptsPreset(40834, "偶像梦幻祭2-二周年庆"))
    }

    @Test
    fun preset_small_id_collection_is_caught_by_name_or_catalog() {
        // 128 = 时光代理人（收藏集），id 落在 0..99999，区间规则抓不到；
        // 靠名字里的「收藏集」或收藏集目录反查（见 SkinMall 的 crossCheck）。
        assertTrue(SkinMallPolicy.acceptsPreset(128, "时光代理人"))
        assertFalse(SkinMallPolicy.acceptsPreset(128, "时光代理人收藏集"))
    }

    @Test
    fun preset_keeps_real_suit_ids() {
        // 实测 6/6 有 name
        assertTrue(SkinMallPolicy.acceptsPreset(115849301, "2233夏日摇滚派对"))
        assertTrue(SkinMallPolicy.acceptsPreset(201532201, "南方土豆子"))
        // 0..99999 段实测 19/20 有 name
        assertTrue(SkinMallPolicy.acceptsPreset(2233, "2233·周年庆典"))
    }

    @Test
    fun preset_drops_names_containing_收藏集() {
        assertFalse(SkinMallPolicy.acceptsPreset(228, "BLG·2023LPL出征收藏集"))
        assertFalse(SkinMallPolicy.acceptsPreset(113054, "月薪喵收藏集"))
    }

    @Test
    fun preset_drops_non_positive_ids() {
        assertFalse(SkinMallPolicy.acceptsPreset(0, "x"))
        assertFalse(SkinMallPolicy.acceptsPreset(-1, "x"))
    }
}