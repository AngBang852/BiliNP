package com.bilipnp.app.feature.roam

import org.json.JSONObject

/**
 * **收藏集（典藏卡）解析**（2026-11-11 用户：「典藏卡试一试看能不能挖出来」）。
 *
 * ## 挖到的接口（从 `h5/mall/digital-card` 的 `digital-card-next` 包里扒出来的）
 *
 * ```
 * GET /x/garb/v2/mall/home/recommend/list          → 收藏集活动列表（type=dlc_act）
 *      每项 properties: dlc_act_id / dlc_lottery_id / image_cover / sale_count_desc
 * GET /x/vas/dlc_act/lottery/detail/v2?act_id=&lottery_id=
 *      data.item_list[].card_info_list[].card_type_info
 *        name            卡名（如「干杯！洛天依」）
 *        overview_image  卡面图（1242×1863）
 *        scarcity        稀有度：40 = 大隐藏（典藏）、30 = 小隐藏、其他 = 普通
 *      data.scarcity_desc_list  概率说明
 * ```
 *
 * 这就是「典藏卡」：它在**收藏集体系**（dlc_act），不在装扮（suit）的 `suit_items` 里 ——
 * 所以装扮详情页永远看不到它。
 *
 * 纯解析函数，可单测（`DigitalCardPolicyTest`）。
 */
internal object DigitalCardPolicy {

    /** 一个收藏集活动。 */
    data class Act(val actId: Long, val lotteryId: Long, val name: String, val cover: String, val sold: String)

    /** 一张卡。 */
    data class Card(val name: String, val image: String, val scarcity: Int, val actName: String) {
        /** 稀有度文案。 */
        val rarity: String get() = scarcityLabel(scarcity)
    }

    /** 稀有度 → 文案（阈值取自真机数据：大隐藏 40、小隐藏 30）。 */
    fun scarcityLabel(scarcity: Int): String = when {
        scarcity >= 40 -> "大隐藏（典藏）"
        scarcity in 30..39 -> "小隐藏"
        scarcity in 1..29 -> "普通"
        else -> ""
    }

    /** 活动列表里的单项 → [Act]。 */
    fun actOf(item: JSONObject?): Act? {
        val o = item ?: return null
        val p = o.optJSONObject("properties") ?: return null
        if (!p.optString("type").equals("dlc_act", ignoreCase = true)) return null
        val actId = p.optString("dlc_act_id").toLongOrNull()
            ?: o.optLong("item_id", 0L).takeIf { it > 0 } ?: return null
        val lottery = p.optString("dlc_lottery_id").toLongOrNull() ?: 0L
        val name = o.optString("name").trim().ifBlank { "收藏集 #$actId" }
        val cover = p.optString("image_cover")
        val sold = o.optString("sale_count_desc")
        return Act(actId, lottery, name, cover, sold)
    }

    /**
     * `lottery/detail/v2` 的 `data` → 全部卡。
     *
     * 结构：`item_list[]` 是分档（`item_type`），每档里 `card_info_list[]` 才是具体卡面。
     */
    fun cardsOf(data: JSONObject?, actName: String = ""): List<Card> {
        val d = data ?: return emptyList()
        val items = d.optJSONArray("item_list") ?: return emptyList()
        val out = ArrayList<Card>()
        val seen = HashSet<String>()
        for (i in 0 until items.length()) {
            val tier = items.optJSONObject(i) ?: continue
            val list = tier.optJSONArray("card_info_list") ?: continue
            for (k in 0 until list.length()) {
                val info = list.optJSONObject(k)?.optJSONObject("card_type_info") ?: continue
                val name = info.optString("name").trim()
                val image = info.optString("overview_image")
                if (image.isBlank()) continue
                val key = name + "|" + image
                if (!seen.add(key)) continue
                val scarcity = info.optInt("scarcity", tier.optInt("scarcity", 0))
                out.add(Card(name.ifBlank { "未命名卡面" }, image, scarcity, actName))
            }
        }
        return out
    }

    /** 活动名（`lottery/detail/v2` 的 `data.name`）。 */
    fun actNameOf(data: JSONObject?): String = data?.optString("name").orEmpty().trim()
}