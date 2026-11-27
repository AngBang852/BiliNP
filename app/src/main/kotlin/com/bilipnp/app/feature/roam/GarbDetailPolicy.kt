package com.bilipnp.app.feature.roam

import org.json.JSONArray
import org.json.JSONObject

/**
 * 装扮详情响应的**三种形态**（2026-11-10 用户：
 * 「有些没有数据是真的官方下架了么？」）。
 *
 * 实测 `GET /x/garb/v2/mall/suit/detail?item_id=<id>` 只有三种结果：
 *
 * ## 1. 套装（SUIT）—— 正常
 * ```
 * {"code":0,"data":{"item_id":40834,"name":"偶像梦幻祭2-二周年庆","part_id":6,
 *   "suit_items":{"card":[…],"skin":[…],"space_bg":[…], …}}}
 * ```
 *
 * ## 2. 单品（SINGLE）—— 有数据，但没有 `suit_items`
 * ```
 * {"code":0,"data":{"item_id":33346,"name":"2021最美的夜赛博","part_id":9,
 *   "properties":{"head_bg":…,"tail_bg":…,"package_url":…,"image_preview":…}}}
 * ```
 * 这是「主题皮肤 / 粉丝牌」这类**单品**，皮肤数据就在 `data.properties` 里。
 * 旧代码只认 `suit_items`，于是这类全被显示成「接口没有返回部件数据」——
 * 看起来像"没数据"，其实**是能用的**。
 *
 * ## 3. 空壳（EMPTY）—— 这个 id 在官方那里没有详情
 * ```
 * {"code":0,"data":{"suit_items":{},"fan_user":{},"unlock_items":[],"activity_entrance":{}}}
 * ```
 * **注意 code 仍然是 0**，`data` 只有 151 字节空骨架，`name` / `state` / `part_id` 全空。
 * 这类可能是下架、未上架、地区限制或 id 本身不存在（接口不区分）。
 * ⇒ 这才是「真的没有数据」。
 *
 * 纯函数、不依赖 Android，可单测（`GarbDetailPolicyTest`）。
 */
internal object GarbDetailPolicy {

    enum class Kind {
        /** 有 `suit_items`：分部件套装。 */
        SUIT,

        /** 没有 `suit_items`，但顶层 `properties` 就是皮肤本体（单品）。 */
        SINGLE,

        /** 空壳 / 查不到：官方没有这条详情。 */
        EMPTY,
    }

    /** `suit_items` 的三种存放位置（接口不同版本放过不同层）。 */
    fun suitItemsOf(detail: JSONObject): JSONObject? {
        detail.optJSONObject("suit_items")?.let { return it }
        detail.optJSONObject("data")?.optJSONObject("suit_items")?.let { return it }
        detail.optJSONObject("item")?.optJSONObject("suit_items")?.let { return it }
        return null
    }

    /** 是否需要把这些"上层容器"再往下钻一层（`data.item` / `item.data`）。 */
    private fun deepest(detail: JSONObject): JSONObject {
        // fetchDetail 已经返回了 data，所以正常情况下 detail 就是 data 本体
        detail.optJSONObject("item")?.let { return it }
        return detail
    }

    /** 这件单品的皮肤属性（顶层 `properties`，且得真有皮肤字段）。 */
    fun singleProps(detail: JSONObject): JSONObject? {
        val props = deepest(detail).optJSONObject("properties") ?: return null
        return if (looksLikeSkin(props)) props else null
    }

    /**
     * 判断一份 `properties` 是不是「皮肤本体」。
     *
     * 用资产字段（而不是 `color` 这种人人都有的）判定：
     * 只要出现 `package_url` / `head_bg` / `tail_bg` / `side_bg` 之一，
     * 就是能被 [ThemeApplyFeature.applyFromProps] 吃下去的主题皮肤。
     */
    fun looksLikeSkin(props: JSONObject): Boolean {
        for (k in SKIN_KEYS) {
            if (props.optString(k).startsWith("http")) return true
        }
        return false
    }

    private val SKIN_KEYS = arrayOf(
        "package_url", "head_bg", "head_tab_bg", "tail_bg", "side_bg",
        "head_myself_bg", "image_preview", "image_cover",
    )

    /** 分类：给页面决定「显示分部件 / 显示单品 / 显示没数据」。 */
    fun classify(detail: JSONObject): Kind {
        val suit = suitItemsOf(detail)
        if (suit != null && suit.length() > 0) return Kind.SUIT
        if (singleProps(detail) != null) return Kind.SINGLE
        return Kind.EMPTY
    }

    /** 详情里的名字（空壳时为空串）。 */
    fun nameOf(detail: JSONObject): String {
        val d = deepest(detail)
        val direct = d.optString("name").trim()
        if (direct.isNotEmpty()) return direct
        return detail.optJSONObject("item")?.optString("name").orEmpty().trim()
    }

    /**
     * 把「单品」包成和套装同形的 `suit_items`：
     * `{"skin":[{name, item_id, properties}]}`。
     *
     * 这样 [BeautySubMenus] 的两级页面（分类索引 + 分类内条目）**不用改**就能显示单品。
     */
    fun singleAsSuit(detail: JSONObject): JSONObject? {
        val props = singleProps(detail) ?: return null
        val d = deepest(detail)
        val item = JSONObject()
            .put("item_id", d.optLong("item_id", 0L))
            .put("name", nameOf(detail))
            .put("properties", props)
        return JSONObject().put("skin", JSONArray().put(item))
    }

    /** 给用户的诊断文案（区分「真没数据」和「形态不同」）。 */
    fun reason(detail: JSONObject): String {
        val code = detail.optInt("code", 0)
        if (code != 0) return "接口返回码 $code（可能被限流或该接口临时不可用）"
        val name = nameOf(detail)
        val state = deepest(detail).optString("state").orEmpty()
        val partId = deepest(detail).optInt("part_id", -1)
        return if (name.isEmpty() && state.isEmpty() && partId < 0) {
            "官方接口里查不到这条装扮（可能已下架、未上架或有地区限制）"
        } else {
            "这条装扮没有分部件数据，也不是可识别的单品皮肤"
        }
    }
}