package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject

/**
 * 主题库（2026-11-08 ）：
 * 「下的主题要有个列表能够随时切换还要能删除」「还要能显示当前应用的主题」。
 *
 * 存储：`roam.theme_lib` = JSON 数组，每项 `{name, id, json, thumb}`（json 是**规范化后**的
 * `{"user_equip":{...}}`，直接可被宿主皮肤解析器吃）。
 * 当前生效的主题仍是 `roam.theme_json`（口径），库只是「可选清单」。
 *
 * ★ 2026-12-06：新增 `thumb` 字段。用户报「从本地装扮库应用后，我的主题里出现只有编号
 *   没有缩略图的条目」——根因有两条，都在写入侧：
 *   1. 从「装扮库 → 皮肤」应用时 `applyFromProps(id, "", props)` 传的是**空名字**，
 *      于是 Garb 的 `name` 为空 → 入库名退化成 `装扮#63784`；
 *   2. 那条记录的 JSON 是 **Garb 形态**（`headBgPath`…），而列表取图只认
 *      `user_equip.properties` → 缩略图恒为空。
 *   现在：入库时就把名字补全、把缩略图算好存下（[ThemeThumb]），渲染侧直接读。
 */
internal object ThemeLibrary {

    private const val TAG = "roam.theme_lib"
    private const val KEY = "roam.theme_lib"
    private const val MAX_ITEMS = 24

    /**
     * 名字是「占位编号」的形态：`装扮#63784` / `item_63784` / `未命名`。
     *
     * 刻意**不含**「导入的主题」——那是导入流程的兜底名，属于用户可见的正常名字，
     * 按占位处理会把它改名成别的东西。
     */
    private val PLACEHOLDER_NAME = Regex("""^(装扮#\d+|item_\d+|未命名)$""")

    data class Item(val name: String, val id: Long, val json: String, val thumb: String = "")

    /**
     * 规范化主题 JSON（**这是「仓库主题导了没效果」的根因**）。
     *
     * 仓库里存的是装扮接口的**原始响应**：`{code,message,ttl,data:{...}}`，
     * 而宿主皮肤解析器（ `Themes.applyCustomTheme`）读的是 `user_equip`。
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

    /** 全部已保存主题（新的在前）。`thumb` 缺失时按 JSON 现算一次（旧记录兼容）。 */
    fun items(): List<Item> {
        val raw = Prefs.string(KEY)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Item>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val json = o.optString("json", "")
            if (json.isBlank()) continue
            val stored = o.optString("thumb", "")
            out.add(
                Item(
                    name = o.optString("name", "未命名"),
                    id = o.optLong("id", -1L),
                    json = json,
                    // 旧记录没有 thumb 字段：现算（列表最多 24 条，代价可接受）
                    thumb = stored.ifBlank { ThemeThumb.of(json) },
                ),
            )
        }
        return out
    }

    /**
     * 保存一条（同 id 覆盖；无 id 时同名覆盖）。返回主题名。
     *
     * ★ 2026-12-06 数据安全修正：旧实现是 `removeAll { it.name == name || it.id == id }` ——
     *   只要**名字**相同就删，而两套不同装扮恰好同名是常态（「2233人生百戏」有多个年份版本、
     *   不同装扮也会共用「默认」之类名字）。应用 A 会把名字相同的 B 一起删掉。
     *   现在只有「id 相同」或「双方都没有 id 且同名」才替换。
     *
     * 名字优先级：JSON 里的真名 > [fallbackName] > `装扮#<id>`。
     * 缩略图在入库时算好，避免每次渲染重算、也避免「Garb 形态取不到图」。
     */
    fun save(rawJson: String, fallbackName: String): String? {
        val normalized = normalize(rawJson) ?: return null
        val id = idOf(normalized)
        val rawName = nameOf(normalized, "").trim()
        // 真名 > 调用方给的兜底名 > 编号占位
        val name = when {
            rawName.isNotBlank() && !PLACEHOLDER_NAME.matches(rawName) -> rawName
            fallbackName.isNotBlank() && !PLACEHOLDER_NAME.matches(fallbackName) -> fallbackName
            rawName.isNotBlank() -> rawName
            fallbackName.isNotBlank() -> fallbackName
            id > 0 -> "装扮#$id"
            else -> "未命名"
        }
        val thumb = ThemeThumb.of(normalized)
        val list = items().toMutableList()
        val prev = list.firstOrNull { sameEntry(it, id, name) }
        list.removeAll { sameEntry(it, id, name) }
        list.add(
            0,
            Item(
                name = name,
                id = id,
                json = normalized,
                // 新 JSON 算不出图时，沿用上一次的缩略图（避免「换个入口应用一次图就没了」）
                thumb = thumb.ifBlank { prev?.thumb.orEmpty() },
            ),
        )
        while (list.size > MAX_ITEMS) list.removeAt(list.size - 1)
        persist(list)
        Logger.i(TAG, "saved themes=" + list.size + " nameLen=" + name.length +
            " thumb=" + if (thumb.isBlank()) "none" else "ok" + " id=$id")
        return name
    }

    /**
     * 是否「同一条记录」。
     *
     * 新条目有 id：只按 id 认（名字相同但是另一套，不能删）；
     * 新条目没 id（导入的裸 JSON）：只按名字认，且**不能**误伤有 id 的条目。
     */
    private fun sameEntry(existing: Item, newId: Long, newName: String): Boolean =
        if (newId > 0L) existing.id == newId else existing.id <= 0L && existing.name == newName

    /**
     * 旧记录自愈（2026-12-06）：把「只有编号 + 没缩略图」的历史条目补好。
     *
     * 用户报的就是这种条目 —— 它们是修复前从「装扮库 → 皮肤」应用的，
     * 名字在写入时就是空的。这里按 id 回查本地装扮库/在线目录拿真名，
     * 缩略图按 JSON 重算。只改名字与缩略图，不动 json 本体。
     *
     * @return true = 有改动并已落盘
     */
    fun upgrade(ctx: android.content.Context): Boolean {
        val list = items()
        if (list.isEmpty()) return false
        // 先把名字映射一次取出来（避免逐条去解析同一个大文件）
        var nameMap: Map<Long, String>? = null
        var changed = false
        val out = ArrayList<Item>(list.size)
        for (it in list) {
            var name = it.name
            var thumb = it.thumb
            if (thumb.isBlank()) thumb = ThemeThumb.of(it.json)
            if (PLACEHOLDER_NAME.matches(name) && it.id > 0L) {
                if (nameMap == null) nameMap = nameById(ctx)
                val real = nameMap?.get(it.id).orEmpty()
                if (real.isNotBlank()) {
                    Logger.i(TAG, "upgrade: rename id=${it.id} -> ${real.take(30)}")
                    name = real
                }
            }
            if (name != it.name || thumb != it.thumb) changed = true
            out.add(it.copy(name = name, thumb = thumb))
        }
        // ★ 自愈**只改名、只补缩略图，绝不删条目**。
        //   任何去重都有真删的风险：改名后可能出现「同一套出现两次」，但两套不同装扮
        //   恰好同名也是常态（「2233人生百戏」就有多个年份版本）。宁可多一行，
        //   不可少一套 —— 用户点「删除」是显式动作，自愈是隐式的，隐式操作不该丢数据。
        if (changed) persist(out)
        return changed
    }

    @Volatile private var upgradedOnce = false

    /**
     * 后台自愈一次（每个进程最多跑一次）。改完就刷新当前页面。
     *
     * 不能在渲染线程直接跑：`SkinLibraryStore.all()` 要解析几 MB 的索引，
     * 页面首帧会被拖住。
     */
    fun upgradeAsync(ctx: android.content.Context) {
        if (upgradedOnce) return
        upgradedOnce = true
        val app = ctx.applicationContext ?: ctx
        Thread {
            val changed = runCatching { upgrade(app) }.getOrDefault(false)
            if (changed) {
                runCatching { com.bilipnp.app.feature.entry.menu.BeautySubMenus.hook?.invoke() }
            }
        }.apply { isDaemon = true; name = "bilinp-theme-upgrade" }.start()
    }

    /** id → 真名（本地装扮库优先，其次在线目录；都不含编号占位名）。 */
    private fun nameById(ctx: android.content.Context): Map<Long, String> {
        val out = HashMap<Long, String>()
        runCatching {
            for (e in SkinLibraryStore.all(ctx)) {
                if (e.name.isNotBlank() && !PLACEHOLDER_NAME.matches(e.name)) out[e.id] = e.name
            }
        }
        runCatching {
            for (e in SkinMall.cached()) {
                if (e.id in out) continue
                if (e.name.isNotBlank() && !PLACEHOLDER_NAME.matches(e.name)) out[e.id] = e.name
            }
        }
        return out
    }

    /**
     * 删除一条。按完整 Item 定位，不能按名字 removeAll：同名但 id/JSON 不同的
     * 主题是合法共存项（save 也按 id 区分），按名字删会误删整组。
     */
    fun delete(item: Item): Boolean {
        val list = items().toMutableList()
        val index = list.indexOf(item)
        if (index < 0) return false
        list.removeAt(index)
        persist(list)
        return true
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
            arr.put(
                JSONObject()
                    .put("name", it.name)
                    .put("id", it.id)
                    .put("json", it.json)
                    .put("thumb", it.thumb),
            )
        }
        Prefs.putLocal(KEY, if (arr.length() == 0) "" else arr.toString())
    }
}
