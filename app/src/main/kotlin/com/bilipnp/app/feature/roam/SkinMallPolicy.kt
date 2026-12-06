package com.bilipnp.app.feature.roam

import org.json.JSONArray
import org.json.JSONObject

/**
 * 商城目录的**条目筛选**（2026-11-11，用户：「改」）。
 *
 * ## 背景（实测 2026-11-11，`/x/garb/v2/mall/partition/item/list?part_id=6`）
 *
 * `sort_type` 决定返回的是**什么东西**：
 *
 * | sort_type | `properties.type` | 是什么 | `suit/detail` |
 * |---|---|---|---|
 * | 0 | `dlc_act` | 收藏集 / DLC 活动 | ❌ 全是空壳（抽 20/20 条都没有 name） |
 * | 1 | `ip` | 真装扮 | ✅ 有 `suit_items` |
 * | 2 | `ip` | 真装扮（翻页正常，pn 1..12 拿到 227 条零重复） | ✅ 有 `suit_items`（抽 12/12） |
 *
 * 旧实现用 `sort_type=0`，于是「本地装扮库」里混进一堆收藏集活动 ——
 * 点进去必然「官方接口里查不到这条装扮」，看起来像全挂了。
 *
 * ⇒ 抓目录用 `sort_type=2`，并且**只收 `ipx`**。
 *
 * 纯函数、不依赖 Android，可单测（`SkinMallPolicyTest`）。
 */
internal object SkinMallPolicy {

    /** 抓目录用的 sort_type（实测 2 分页最稳）。 */
    const val SORT_TYPE = 2

    /**
     * 目录缓存的**结构版本**：老缓存里混着 dlc_act，版本一变就整份丢弃重拉。
     *
     * v2 → v3（2026-11-11）：除了在线目录，**预置清单**也混着收藏集，
     * 现在读入时统一过滤（[acceptsPreset]），并作废旧缓存。
     *
     * v3 → v4（2026-12-04）：旧缓存（3217 条，2026-11-30 前写入）里有 7 个 id
     * （`166` / `233925101` / `404368101` / `413834601` / `414842801` / `416134001` /
     * `429870401`）的 `suit/detail` 已经是 `code=0, data={}`，点进去是空壳；
     * 新预置清单（3435 条）逐条核验过，整份作废旧缓存后改用预置。
     */
    const val CATALOG_VERSION = 4

    /**
     * **预置目录的条目过滤**（2026-11-11 用户：「本地装扮库是不是混入收藏集了？」）。
     *
     * 预置文件 `np-mall-index.json` 是 PC 侧枚举的 3965 条，混进了收藏集（dlc_act）活动 id ——
     * 点开全是「官方接口里查不到这条装扮」。实测（每档抽 20 条打 `suit/detail`）：
     *
     * | id 区间 | 条数 | `suit/detail` |
     * |---|---|---|
     * | `< 100000` | 543 | ✅ 19/20 有 name（少数是收藏集，见名字规则） |
     * | `100000..199999` | 1520 | ❌ **20/20 空壳**（这批就是收藏集活动 id） |
     * | `200000..999999` | 0 | — |
     * | `>= 1000000` | 1902 | ✅ 6/6 有 name |
     *
     * 所以：**整段丢掉 `100000..199999`**，再按名字丢掉明显是收藏集的
     * （`…收藏集` / `…出征收藏集`）。
     */
    fun acceptsPreset(id: Long, name: String): Boolean {
        if (id <= 0L) return false
        // 实测 20/20 空壳的那一段
        if (id in 100_000L..199_999L) return false
        // 名字里带「收藏集」的（活动名，不是装扮名）
        if (name.contains("收藏集")) return false
        return true
    }

    /** 一条目录条目的最小信息。 */
    data class Raw(val id: Long, val name: String, val type: String, val partId: Int, val state: String)

    /** 一条列表项 → [Raw]（缺 item_id 返回 null）。 */
    fun parse(item: JSONObject?): Raw? {
        val o = item ?: return null
        val id = o.optLong("item_id", 0L)
        if (id <= 0L) return null
        val props = o.optJSONObject("properties")
        return Raw(
            id = id,
            name = o.optString("name", "").trim(),
            type = props?.optString("type", "").orEmpty(),
            partId = o.optInt("part_id", 0),
            state = o.optString("state", ""),
        )
    }

    /**
     * 这条能不能进「本地装扮库」。
     *
     * 只排除**已知不是装扮**的类型（`dlc_act`），其它类型一律放行 ——
     * 宁可多留几条，也不要因为上游改了 type 名字就把整个目录清空。
     */
    fun accepts(raw: Raw): Boolean {
        if (raw.id <= 0L) return false
        if (raw.type.equals("dlc_act", ignoreCase = true)) return false
        return true
    }

    /**
     * 解析一整页 `data.list`。
     *
     * @return `id to name`（保留顺序、去重、已过滤掉活动条目）
     */
    fun entries(list: JSONArray?): List<Pair<Long, String>> {
        val arr = list ?: return emptyList()
        val out = LinkedHashMap<Long, String>()
        for (i in 0 until arr.length()) {
            val raw = parse(arr.optJSONObject(i)) ?: continue
            if (!accepts(raw)) continue
            out[raw.id] = raw.name.ifEmpty { "item_${raw.id}" }
        }
        return out.map { it.key to it.value }
    }

    /** 统计一页里被过滤掉多少（仅用于日志）。 */
    fun rejectedCount(list: JSONArray?): Int {
        val arr = list ?: return 0
        var n = 0
        for (i in 0 until arr.length()) {
            val raw = parse(arr.optJSONObject(i)) ?: continue
            if (!accepts(raw)) n++
        }
        return n
    }
}