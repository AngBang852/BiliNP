package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收藏集（典藏卡）解析（2026-11-11 用户：「典藏卡试一试看能不能挖出来」）。
 *
 * 夹具取自真实接口：
 * `/x/vas/dlc_act/lottery/detail/v2?act_id=105107&lottery_id=105108`
 */
class DigitalCardPolicyTest {

    private val actItem = JSONObject(
        """{"item_id":128,"name":"时光代理人","state":"active",
           "sale_count_desc":"已售63万+份",
           "properties":{"dlc_act_id":"128","dlc_lottery_id":"31",
                         "image_cover":"https://i0.hdslb.com/cover.png","type":"dlc_act"}}""",
    )

    /** 真机返回的卡档（大隐藏 scarcity=40 / 小隐藏 30）。 */
    private val lotteryDetail = JSONObject(
        """{
          "lottery_id":105108,
          "name":"2024最美的夜",
          "item_list":[
            {"item_type":1,"scarcity":30,
             "card_info_list":[
               {"card_type_info":{"id":1,"name":"干杯！洛天依",
                 "overview_image":"https://i0.hdslb.com/a.png","scarcity":40},
                "card_scarcity":40},
               {"card_type_info":{"id":2,"name":"干杯！天命人",
                 "overview_image":"https://i0.hdslb.com/b.png","scarcity":30},
                "card_scarcity":30}
             ]}
          ],
          "scarcity_desc_list":["大隐藏：…","小隐藏：…"]
        }""",
    )

    @Test
    fun act_is_parsed_with_ids() {
        val act = DigitalCardPolicy.actOf(actItem)!!
        assertEquals(128L, act.actId)
        assertEquals(31L, act.lotteryId)
        assertEquals("时光代理人", act.name)
        assertEquals("已售63万+份", act.sold)
        assertEquals("https://i0.hdslb.com/cover.png", act.cover)
    }

    @Test
    fun non_dlc_items_are_rejected() {
        val suit = JSONObject("""{"item_id":40834,"name":"装扮","properties":{"type":"ip"}}""")
        assertNull(DigitalCardPolicy.actOf(suit))
        assertNull(DigitalCardPolicy.actOf(null))
    }

    @Test
    fun cards_are_flattened_from_card_info_list() {
        val cards = DigitalCardPolicy.cardsOf(lotteryDetail, "2024最美的夜")
        assertEquals(2, cards.size)
        assertEquals("干杯！洛天依", cards[0].name)
        assertEquals("https://i0.hdslb.com/a.png", cards[0].image)
        assertEquals("2024最美的夜", cards[0].actName)
    }

    @Test
    fun scarcity_labels_mark_rare_cards() {
        val cards = DigitalCardPolicy.cardsOf(lotteryDetail)
        assertEquals("大隐藏（典藏）", cards[0].rarity)
        assertEquals("小隐藏", cards[1].rarity)
    }

    @Test
    fun scarcity_thresholds() {
        assertEquals("大隐藏（典藏）", DigitalCardPolicy.scarcityLabel(40))
        assertEquals("大隐藏（典藏）", DigitalCardPolicy.scarcityLabel(50))
        assertEquals("小隐藏", DigitalCardPolicy.scarcityLabel(30))
        assertEquals("小隐藏", DigitalCardPolicy.scarcityLabel(39))
        assertEquals("普通", DigitalCardPolicy.scarcityLabel(10))
        assertEquals("", DigitalCardPolicy.scarcityLabel(0))
    }

    @Test
    fun cards_without_image_are_skipped() {
        val data = JSONObject(
            """{"item_list":[{"card_info_list":[
                 {"card_type_info":{"name":"没图"}},
                 {"card_type_info":{"name":"有图","overview_image":"https://a/x.png"}}]}]}""",
        )
        val cards = DigitalCardPolicy.cardsOf(data)
        assertEquals(1, cards.size)
        assertEquals("有图", cards[0].name)
    }

    @Test
    fun duplicate_cards_are_deduped() {
        val data = JSONObject(
            """{"item_list":[{"card_info_list":[
                 {"card_type_info":{"name":"同名","overview_image":"https://a/x.png"}},
                 {"card_type_info":{"name":"同名","overview_image":"https://a/x.png"}}]}]}""",
        )
        assertEquals(1, DigitalCardPolicy.cardsOf(data).size)
    }

    @Test
    fun act_name_from_detail() {
        assertEquals("2024最美的夜", DigitalCardPolicy.actNameOf(lotteryDetail))
        assertEquals("", DigitalCardPolicy.actNameOf(null))
    }

    @Test
    fun empty_data_gives_no_cards() {
        assertTrue(DigitalCardPolicy.cardsOf(JSONObject("{}")).isEmpty())
        assertTrue(DigitalCardPolicy.cardsOf(null).isEmpty())
    }

    @Test
    fun blank_name_gets_placeholder() {
        val data = JSONObject(
            """{"item_list":[{"card_info_list":[{"card_type_info":{"name":"","overview_image":"https://a/y.png"}}]}]}""",
        )
        assertEquals("未命名卡面", DigitalCardPolicy.cardsOf(data)[0].name)
    }
}