package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONArray
import org.json.JSONObject

/**
 * **本地表情库**（2026-11-11 用户：「如果从官方的表情列表发不出去，那其实完全可以做一个我们的
 * 本地表情列表直接当图片发送出去？」）。
 *
 * ## 为什么需要
 *
 * 宿主的表情面板发消息时会带 `emoji_package_id` + emote id，**服务端按「是否拥有」校验** ——
 * 我们只把 `suit_items.emoji_package` 写进本地 Garb，服务端并不知道你买了这套装扮，
 * 所以面板里能显示、真发出去会被拒。换句话说：**注入能看、不能发**。
 *
 * ## 这里做什么
 *
 * 把装扮里那套表情（`properties.item_emoji_list`，一套 20 张左右）**存进模块自己的列表**，
 * 之后可以在「美化 → 本地表情」里：
 * - 单张保存到相册；
 * - 复制图片直链。
 *
 * 保存到相册后，在宿主里用**自带的图片按钮**（评论 / 私信都支持发图）选这张，
 * 就是「当图片发出去」—— 绕开表情包的服务端校验。
 *
 * 存储：`roam.local_emotes` = `[{pack,name,url}]`，最多 [MAX_ITEMS] 条。
 */
internal object LocalEmotes {

    private const val KEY = "roam.local_emotes"
    private const val MAX_ITEMS = 400

    data class Item(val pack: String, val name: String, val url: String)

    fun all(): List<Item> {
        val raw = Prefs.string(KEY)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            if (url.isBlank()) continue
            out.add(
                Item(
                    pack = o.optString("pack", ""),
                    name = o.optString("name", "").ifBlank { "表情" },
                    url = url,
                ),
            )
        }
        return out
    }

    /**
     * 记下一整套表情（同名同 URL 就地更新，新的排前面）。
     *
     * ★★ 2026-12-04 修（审核 P2）：原来直接 `Prefs.putLocal(KEY, json)` **不看返回值**。
     *   `Prefs` 对字符串有 256KB 上限，400 条表情 + 长 URL 完全可能触顶，而
     *   `putLocal` 超限时返回 `false` 且**静默**（只写一行日志）——
     *   用户点「应用」看到的是"已应用"，实际一条都没存进去。
     *
     * @param pack 装扮名（用来分组显示）
     * @return `true` = 已落盘；`false` = 被上限/白名单拒绝（调用方应提示用户）
     */
    fun remember(pack: String, urls: List<String>, names: List<String> = emptyList()): Boolean {
        if (urls.isEmpty()) return true
        val old = all()
        val seen = LinkedHashMap<String, Item>()
        for ((i, u) in urls.withIndex()) {
            val n = names.getOrNull(i).orEmpty().ifBlank { "表情 " + (i + 1) }
            seen[u] = Item(pack, n, u)
        }
        // 旧条目排后面（同 URL 以本次为准）
        for (o in old) if (!seen.containsKey(o.url)) seen[o.url] = o
        val list = seen.values.toList().take(MAX_ITEMS)
        val arr = JSONArray()
        for (it in list) {
            arr.put(JSONObject().put("pack", it.pack).put("name", it.name).put("url", it.url))
        }
        val ok = Prefs.putLocal(KEY, if (list.isEmpty()) "" else arr.toString())
        if (!ok) com.bilipnp.app.core.util.Logger.w("roam", "local_emotes: putLocal rejected (items=${list.size})")
        return ok
    }

    fun count(): Int = all().size

    /** 清空（页面上的「清空本地表情」）。 */
    fun clear() {
        Prefs.putLocal(KEY, "")
    }

    // ---- 面板用：排序 / 移除 / 最近使用 / 分组 ---------------------------------

    /**
     * **按包顺序重排**（2026-12-08 用户：「排序要改成长按拖动排序」）。
     *
     * @param order 包的显示顺序（`Item.pack` 列表）
     */
    fun reorderPacks(order: List<String>) {
        if (order.isEmpty()) return
        val all = all()
        val byPack = LinkedHashMap<String, MutableList<Item>>()
        for (it in all) {
            byPack.getOrPut(it.pack.ifBlank { "本地表情" }) { ArrayList() }.add(it)
        }
        val out = ArrayList<Item>(all.size)
        for (p in order) {
            byPack.remove(p)?.let { out.addAll(it) }
        }
        // 未在 order 里的包追加到末尾（避免丢数据）
        for (list in byPack.values) out.addAll(list)
        write(out)
    }

    /** 按 URL 移除一条（面板「设置」页的「移除」）。 */
    fun remove(url: String) {
        val keep = all().filterNot { it.url == url }
        write(keep)
        Prefs.putLocal(K_RECENT, recent().filterNot { it == url }.joinToString("\n"))
    }

    /**
     * **移除整套表情包**（2026-12-08 用户：「已应用按钮再点一次变回应用，表情包从表情界面去掉」）。
     *
     * 按 [Item.pack] 整组删除，并清理「最近使用」里已失效的 URL。
     * 如果被删的是当前「已应用」那套，调用方还要清 `roam.emoji_applied_pack`。
     */
    fun removePack(pack: String) {
        if (pack.isBlank()) return
        val keep = all().filterNot { it.pack == pack }
        write(keep)
        val remain = keep.map { it.url }.toSet()
        Prefs.putLocal(K_RECENT, recent().filter { it in remain }.joinToString("\n"))
    }

    /**
     * 把某一条往前后挪一位（面板「设置」页的「上移 / 下移」）。
     *
     * @param delta -1 = 上移，+1 = 下移
     * @return 移动后的下标；没动返回 -1
     */
    fun move(url: String, delta: Int): Int {
        val list = all().toMutableList()
        val from = list.indexOfFirst { it.url == url }
        if (from < 0) return -1
        val to = (from + delta).coerceIn(0, list.size - 1)
        if (to == from) return from
        val item = list.removeAt(from)
        list.add(to, item)
        write(list)
        return to
    }

    /** 记一次「最近使用」（面板点某个表情时调用）。 */
    fun markUsed(url: String) {
        if (url.isBlank()) return
        val list = ArrayList<String>()
        list.add(url)
        for (u in recent()) {
            if (u != url && list.size < MAX_RECENT) list.add(u)
        }
        Prefs.putLocal(K_RECENT, list.joinToString("\n"))
    }

    /** 最近使用的 URL 列表（新的在前）。 */
    fun recent(): List<String> {
        val raw = Prefs.string(K_RECENT)
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').filter { it.isNotBlank() }.take(MAX_RECENT)
    }

    /** 最近使用的条目（按 URL 映射回 [Item]，失效的丢掉）。 */
    fun recentItems(): List<Item> {
        val byUrl = all().associateBy { it.url }
        return recent().mapNotNull { byUrl[it] }
    }

    /** 按 [Item.pack] 分组，保持原顺序（面板底部那一排表情包）。 */
    fun packs(): List<Pair<String, List<Item>>> {
        val out = LinkedHashMap<String, MutableList<Item>>()
        for (it in all()) {
            out.getOrPut(it.pack.ifBlank { "本地表情" }) { ArrayList() }.add(it)
        }
        return out.map { it.key to it.value.toList() }
    }

    private fun write(list: List<Item>) {
        val arr = JSONArray()
        for (it in list) {
            arr.put(JSONObject().put("pack", it.pack).put("name", it.name).put("url", it.url))
        }
        Prefs.putLocal(KEY, if (list.isEmpty()) "" else arr.toString())
    }

    private const val K_RECENT = "roam.local_emotes_recent"
    private const val MAX_RECENT = 24
}
