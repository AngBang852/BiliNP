package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 主题库（2026-11-08 用户要求）：
 * 「下的主题要有个列表能够随时切换还要能删除」「还要能显示当前应用的主题」。
 *
 * 存储：`roam.theme_lib` = JSON 数组，每项 `{name, id, json}`（json 是**规范化后**的
 * `{"user_equip":{...}}`，直接可被宿主皮肤解析器吃）。
 * 当前生效的主题仍是 `roam.theme_json`（上游口径），库只是「可选清单」。
 */
internal object ThemeLibrary {

    private const val TAG = "roam.theme_lib"
    private const val KEY = "roam.theme_lib"
    private const val MAX_ITEMS = 24

    data class Item(val name: String, val id: Long, val json: String)

    /**
     * 规范化主题 JSON（**这是「仓库主题导了没效果」的根因**）。
     *
     * 仓库里存的是装扮接口的**原始响应**：`{code,message,ttl,data:{...}}`，
     * 而宿主皮肤解析器（上游 `Themes.applyCustomTheme`）读的是 `user_equip`。
     * 直接把响应原文塞进去，等于字段对不上 → 存了但没效果。
     *
     * 这里按三种形态归一：
     * 1. 已是 `{"user_equip":{...}}` → 原样；
     * 2. 是接口响应（有 `data` 对象）→ 取 `data` 包成 `user_equip`；
     * 3. 是裸装扮对象（有 `properties` / `item_id`）→ 包成 `user_equip`。
     */
    fun normalize(raw: String): String? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (obj.optJSONObject("user_equip") != null) return obj.toString()
        val data = obj.optJSONObject("data")
        if (data != null) {
            return JSONObject().put("user_equip", data).toString()
        }
        if (obj.has("properties") || obj.has("item_id") || obj.has("part_id")) {
            return JSONObject().put("user_equip", obj).toString()
        }
        return obj.toString()
    }

    /** 主题名（规范化后从 user_equip 里取，取不到给个占位）。 */
    fun nameOf(normalized: String, fallback: String): String {
        val obj = runCatching { JSONObject(normalized) }.getOrNull() ?: return fallback
        val eq = obj.optJSONObject("user_equip") ?: obj
        val n = eq.optString("name", eq.optString("colorName", "")).trim()
        return n.ifEmpty { fallback }
    }

    fun idOf(normalized: String): Long {
        val obj = runCatching { JSONObject(normalized) }.getOrNull() ?: return -1L
        val eq = obj.optJSONObject("user_equip") ?: obj
        return eq.optLong("id", eq.optLong("item_id", -1L))
    }

    /** 全部已保存主题（新的在前）。 */
    fun items(): List<Item> {
        val raw = Prefs.string(KEY)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val json = o.optString("json", "")
            if (json.isBlank()) continue
            out.add(Item(o.optString("name", "未命名"), o.optLong("id", -1L), json))
        }
        return out
    }

    /** 保存一条（同名同 id 覆盖）。返回主题名。 */
    fun save(rawJson: String, fallbackName: String): String? {
        val normalized = normalize(rawJson) ?: return null
        val name = nameOf(normalized, fallbackName)
        val id = idOf(normalized)
        val list = items().toMutableList()
        list.removeAll { it.name == name || (id > 0 && it.id == id) }
        list.add(0, Item(name, id, normalized))
        while (list.size > MAX_ITEMS) list.removeAt(list.size - 1)
        persist(list)
        Logger.i(TAG, "saved themes=" + list.size + " nameLen=" + name.length)
        return name
    }

    /** 删除一条。 */
    fun delete(name: String): Boolean {
        val list = items().toMutableList()
        val removed = list.removeAll { it.name == name }
        if (removed) persist(list)
        return removed
    }

    /** 应用某条：写入 `roam.theme_json` 并打开「启用自制主题」。 */
    fun apply(item: Item): String {
        Prefs.putLocal(Prefs.K_ROAM_THEME_JSON, item.json)
        Prefs.putLocal(Prefs.K_ROAM_SKIN, true)
        return "已应用「" + item.name + "」，重启哔哩哔哩后生效"
    }

    /** 当前生效主题名（优先读 garb.conf，与宿主渲染一致）。 */
    fun currentName(): String {
        val raw = Prefs.string(Prefs.K_ROAM_THEME_JSON)
        if (raw.isBlank()) return ""
        return nameOf(raw, "未命名")
    }

    /**
     * 按「当前生效的那份 Garb」反查主题库里的条目（2026-11-09）。
     *
     * 用户报「我的主题没有显示当前应用的皮肤」：从装扮库应用时走的是
     * `applyFromProps`（写 `roam.theme_garb`），而 `currentName()` 读的是
     * `roam.theme_json` —— 两者不是同一个键，于是当前项永远显示不出来。
     * 这里统一：先看 theme_garb 里的 id/name，再回落到 theme_json。
     */
    fun currentNameFromGarb(): String {
        val garb = Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB)
        if (garb.isNotBlank()) {
            val obj = runCatching { org.json.JSONObject(garb) }.getOrNull()
            val name = obj?.optString("name", "").orEmpty()
            if (name.isNotBlank()) return name
        }
        return currentName()
    }

    /** 带 Context 的版本：从 garb.conf 读（真实生效的主题名）。 */
    fun currentName(ctx: android.content.Context): String {
        val fromConf = ThemeApplyFeature.currentName(ctx)
        if (fromConf.isNotBlank()) return fromConf
        return currentNameFromGarb()
    }

    private fun persist(list: List<Item>) {
        val arr = JSONArray()
        for (it in list) {
            arr.put(JSONObject().put("name", it.name).put("id", it.id).put("json", it.json))
        }
        Prefs.putLocal(KEY, if (arr.length() == 0) "" else arr.toString())
    }
}
