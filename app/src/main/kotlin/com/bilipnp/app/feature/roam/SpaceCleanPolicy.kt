package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * 用户空间页的 5 个「移除入口」开关（2026-11-30）。
 *
 * 9.21 `/x/v2/space` 实测结构：
 * - `ad_container_path` = `bilibili://mall/smallshop?...`（小店入口）；
 * - `ad_source_content_v2` 是同一入口的广告内容，和入口一起移除；
 * - `space_button_list[]` 是「充电 / 大航海 / 充电问答」等按钮，字段
 *   `title / module_type / url`；
 * - `tab2[]` 是主页/动态/投稿/追番等分页，小店分页也从这里移除。
 *
 * 只删这些入口字段/数组项，不动卡片、头像、视频列表。
 */
internal object SpaceCleanPolicy {

    const val K_SHOP_ENTRY = Prefs.K_ROAM_SPACE_HIDE_SHOP_ENTRY
    const val K_SHOP_TAB = Prefs.K_ROAM_SPACE_HIDE_SHOP_TAB
    const val K_CHARGE_QA = Prefs.K_ROAM_SPACE_HIDE_CHARGE_QA
    const val K_GUARD = Prefs.K_ROAM_SPACE_HIDE_GUARD
    const val K_CHARGE_BUTTON = Prefs.K_ROAM_SPACE_HIDE_CHARGE_BUTTON

    val KEYS = listOf(K_SHOP_ENTRY, K_SHOP_TAB, K_CHARGE_QA, K_GUARD, K_CHARGE_BUTTON, Prefs.K_ROAM_SPACE_HIDE_RESERVATION)

    fun enabled(): Boolean = KEYS.any { Prefs.bool(it) }

    /** 对 `/x/v2/space` 的 `data` 原地删除；有改动返回 true。 */
    fun apply(
        data: JSONObject,
        hideShopEntry: Boolean = Prefs.bool(K_SHOP_ENTRY),
        hideShopTab: Boolean = Prefs.bool(K_SHOP_TAB),
        hideQa: Boolean = Prefs.bool(K_CHARGE_QA),
        hideGuard: Boolean = Prefs.bool(K_GUARD),
        hideCharge: Boolean = Prefs.bool(K_CHARGE_BUTTON),
        hideReservation: Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ROAM) &&
            Prefs.bool(Prefs.K_ROAM_SPACE_HIDE_RESERVATION),
    ): Boolean {
        var changed = false
        // The space H5 initializes its floating reservation store from this exact array.
        if (hideReservation && data.has("reservation_card_list")) {
            data.remove("reservation_card_list")
            changed = true
        }

        // 1) 小店入口：广告容器路径 + 其内容 + 按钮列表里的「小店」项
        if (hideShopEntry) {
            val path = data.optString("ad_container_path")
            if (path.contains("mall", true) || path.contains("shop", true)) {
                data.remove("ad_container_path")
                data.remove("ad_source_content_v2")
                changed = true
            }
            changed = removeArrayItems(data, "space_button_list") { item ->
                val title = item.optString("title")
                val type = item.optString("module_type")
                val url = item.optString("url")
                title.contains("小店") || title.contains("店铺") ||
                    type.equals("shop", true) || type.equals("mall", true) ||
                    url.contains("smallshop", true) || url.contains("/mall/home", true)
            } || changed
            // 9.21 还有两处会画小店入口：images.purchase_button / card.entrance / entry。
            data.optJSONObject("images")?.let { imgs ->
                for (k in listOf("purchase_button", "entrance_button")) {
                    val b = imgs.optJSONObject(k) ?: continue
                    val uri = b.optString("uri")
                    if (uri.contains("mall", true) || uri.contains("shop", true)) {
                        imgs.remove(k)
                        changed = true
                    }
                }
            }
            data.optJSONObject("card")?.optJSONObject("entrance")?.let { entrance ->
                val icon = entrance.optString("icon")
                val jump = entrance.optString("jump_url")
                if (icon.contains("mall", true) || jump.contains("mall", true) || jump.contains("shop", true)) {
                    data.optJSONObject("card")?.remove("entrance")
                    changed = true
                }
            }
            data.optJSONObject("entry")?.let { entry ->
                val jump = entry.optString("jump_link")
                if (jump.contains("mall", true) || jump.contains("smallshop", true)) {
                    data.remove("entry")
                    changed = true
                }
            }
        }

        // 2) 小店分页：tab2 里标题/param 命中
        if (hideShopTab) {
            changed = removeArrayItems(data, "tab2") { item ->
                val title = item.optString("title")
                val param = item.optString("param")
                title.contains("小店") || title.contains("店铺") ||
                    param.equals("shop", true) || param.equals("mall", true)
            } || changed
        }

        // 3/4/5) 按钮列表：充电 / 充电问答 / 大航海
        if (hideQa || hideGuard || hideCharge) {
            if (hideCharge && data.has("elec")) {
                // 9.21 的「充电」按钮同时由 data.elec 的 upower 状态渲染；
                // 只删 space_button_list 不够，整段 elec 一起移除。
                data.remove("elec")
                changed = true
            }
            changed = removeArrayItems(data, "space_button_list") { item ->
                val title = item.optString("title")
                val type = item.optString("module_type")
                val url = item.optString("url")
                val qa = title.contains("问答") || title.contains("提问") ||
                    type.contains("qa", true) || type.contains("answer", true) ||
                    url.contains("question", true) || url.contains("answer", true)
                val guard = title.contains("大航海") || title.contains("舰队") || title.contains("提督") ||
                    type.contains("guard", true) || type.contains("fleet", true) ||
                    url.contains("guard", true) || url.contains("fleet", true) || url.contains("captain", true)
                val charge = !qa && (
                    type.equals("charge", true) || type.contains("upower", true) ||
                        title == "充电" || title.startsWith("充电") ||
                        url.contains("upower", true)
                    )
                (hideQa && qa) || (hideGuard && guard) || (hideCharge && charge)
            } || changed
        }
        return changed
    }

    private fun removeArrayItems(
        data: JSONObject,
        key: String,
        drop: (JSONObject) -> Boolean,
    ): Boolean {
        val arr = data.optJSONArray(key) ?: return false
        val kept = JSONArray()
        var removed = 0
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i)
            if (item != null && drop(item)) {
                removed++
            } else {
                kept.put(arr.opt(i))
            }
        }
        if (removed == 0) return false
        data.put(key, kept)
        return true
    }
}
