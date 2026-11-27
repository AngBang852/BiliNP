package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * **装扮商城目录**（2026-11-09 建，2026-11-11 修「目录混进收藏集活动」）。
 *
 * 接口：
 * ```
 * GET api.bilibili.com/x/garb/v2/mall/partition/item/list
 *     ?part_id=6&group_id=0&sort_type=2&pn=<页码>&ps=20&offset_info=&user_info={}
 * → {code:0, data:{list:[{item_id,name,properties:{type,…}}], offset_info, has_more}}
 * ```
 *
 * ## ⚠ 2026-11-11 实测：`sort_type` 决定返回什么
 *
 * | sort_type | `properties.type` | 是不是装扮 | `suit/detail` |
 * |---|---|---|---|
 * | 0 | `dlc_act` | ❌ 收藏集/DLC 活动 | 全是空壳（抽 20/20） |
 * | 2 | `ip` | ✅ 真装扮（pn 1..12 → 227 条零重复） | 全部有 `suit_items`（抽 12/12） |
 *
 * 旧实现用 `sort_type=0`，于是「本地装扮库」里混进一堆活动 id ——
 * 用户点开全是「官方接口里查不到这条装扮」。
 * 现在用 [SkinMallPolicy.SORT_TYPE] 并过滤掉 `dlc_act`（见 [SkinMallPolicy]）。
 */
internal object SkinMall {

    private const val TAG = "roam"
    private const val API = "https://api.bilibili.com/x/garb/v2/mall/partition/item/list"
    private const val TIMEOUT_MS = 15000
    private const val PAGE_SIZE = 20

    /** 装扮主题类目（实测固定值）。 */
    private const val PART_ID = 6

    /** 在线目录缓存键（id → 名字）。 */
    private const val K_CATALOG = "roam.skin_catalog"

    /** 目录缓存版本（[SkinMallPolicy.CATALOG_VERSION]）；老版本缓存整份丢弃。 */
    private const val K_CATALOG_VER = "roam.skin_catalog_ver"

    data class Entry(val id: Long, val name: String)

    /** 拉取 [pages] 页目录（每页 20 条）。 */
    fun fetchCatalog(pages: Int, onPage: (Int, Int) -> Unit = { _, _ -> }): List<Entry> {
        val out = LinkedHashMap<Long, String>()
        for (pn in 1..pages) {
            val list = runCatching { fetchPage(pn) }.getOrNull()
            if (list.isNullOrEmpty()) {
                Logger.w(TAG, "mall: page $pn empty, stop")
                break
            }
            var added = 0
            for ((id, name) in list) {
                if (out.put(id, name) == null) added++
            }
            onPage(pn, out.size)
            if (added == 0) break
        }
        Logger.i(TAG, "mall: fetched=" + out.size + " pages=" + pages)
        return out.map { Entry(it.key, it.value) }
    }

    private fun fetchPage(pn: Int): List<Pair<Long, String>>? = runCatching {
        val q = buildString {
            append("?part_id=").append(PART_ID)
            // 2026-11-11：sort_type=2 才是真装扮（0 是 dlc_act 收藏集活动）
            append("&group_id=0&sort_type=").append(SkinMallPolicy.SORT_TYPE)
            append("&pn=").append(pn)
            append("&ps=").append(PAGE_SIZE)
            append("&offset_info=&user_info=").append(URLEncoder.encode("{}", "UTF-8"))
        }
        val conn = (URL(API + q).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
            setRequestProperty("Referer", "https://www.bilibili.com/")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            val obj = JSONObject(body)
            if (obj.optInt("code", -1) != 0) return null
            val arr = obj.optJSONObject("data")?.optJSONArray("list") ?: return null
            val rejected = SkinMallPolicy.rejectedCount(arr)
            if (rejected > 0) Logger.i(TAG, "mall: page $pn filtered $rejected non-suit entries")
            SkinMallPolicy.entries(arr)
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    // ---- 本地缓存 -----------------------------------------------------------

    /**
     * 预置目录文件（2026-11-09）：PC 侧枚举好的全量列表放在宿主的
     * `Android/data/<pkg>/files/np-mall-index.json`，进菜单即可用，不必先联网。
     *
     * ★ 2026-11-11 用户：「本地装扮库是不是混入收藏集了？」——**是**。
     * 这份 3965 条的预置清单混进了收藏集（dlc_act）活动 id（`100000..199999` 整段，
     * 实测抽 26 条全部是空壳）以及名字带「收藏集」的活动。
     * 读入时统一用 [SkinMallPolicy.acceptsPreset] 过滤（见那里的实测表）。
     */
    private const val PRESET_FILE = "np-mall-index.json"

    /**
     * 在线目录。
     *
     * ★ 2026-11-11：**旧缓存会整份作废**。老实现用 `sort_type=0` 抓到的是
     * 收藏集/DLC 活动（`dlc_act`），点开必然「官方接口里查不到」。
     * `roam.skin_catalog_ver` 低于 [SkinMallPolicy.CATALOG_VERSION] 时直接丢弃，
     * 让用户在「本地装扮库」点一次「刷新在线目录」重新拉（那次会写新版本号）。
     *
     * ★ 2026-11-12 用户：「模块菜单加载慢」——`cached()` 一页渲染里会被调用 2~3 次
     * （脚注计数一次、列表一次、搜索一次），每次都解析整份 JSON + 建 1656 条的
     * 收藏集黑名单，纯浪费。这里进程内缓存一份，[merge] / 版本变化时才失效。
     */
    fun cached(): List<Entry> {
        cache?.let { return it }
        val ver = Prefs.int(K_CATALOG_VER, 0)
        if (ver < SkinMallPolicy.CATALOG_VERSION) {
            if (Prefs.string(K_CATALOG).isNotBlank()) {
                Logger.i(TAG, "mall: drop stale catalog ver=$ver (need ${SkinMallPolicy.CATALOG_VERSION})")
            }
            return readPreset().also { cache = it }
        }
        val raw = Prefs.string(K_CATALOG)
        if (raw.isNotBlank()) {
            val arr = runCatching { JSONArray(raw) }.getOrNull()
            if (arr != null && arr.length() > 0) {
                // 2026-11-11：老缓存里可能已经混进收藏集，读的时候过一遍黑名单
                val ctx = Prefs.appContext
                val list = parse(arr)
                return (if (ctx != null) dropCollections(list, ctx) else list).also { cache = it }
            }
        }
        return readPreset().also { cache = it }
    }

    /** 进程内目录缓存（[merge] 时失效）。 */
    @Volatile private var cache: List<Entry>? = null

    /** 读预置文件（宿主的 external files dir，无需权限）。 */
    private fun readPreset(): List<Entry> = runCatching {
        val ctx = Prefs.appContext ?: return emptyList()
        val f = java.io.File(ctx.getExternalFilesDir(null), PRESET_FILE)
        if (!f.isFile) return emptyList()
        val arr = JSONArray(f.readText())
        dropCollections(parse(arr, fromPreset = true), ctx)
    }.getOrDefault(emptyList())

    private fun parse(arr: JSONArray, fromPreset: Boolean = false): List<Entry> {
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            val name = o.optString("name", "item_$id")
            // 2026-11-11：预置清单混着收藏集活动（dlc_act），点开必然「查不到」。
            // ★ 名字规则**只用在预置清单**上：在线目录已经按 `type=ip` 过滤过，
            //   而真实的「…收藏集专属」主题皮肤（如 55620 暹罗厘普收藏集专属）名字也含「收藏集」，
            //   对在线目录按名字砍会误杀。
            if (fromPreset && !SkinMallPolicy.acceptsPreset(id, name)) continue
            if (id > 0L) out.add(Entry(id, name))
        }
        return out
    }

    /**
     * 再拿**收藏集目录**反查一遍（2026-11-11）。
     *
     * 区间规则漏网的小 id 收藏集（如 `128 时光代理人`）名字里也没「收藏集」二字，
     * 但它的 id 一定在我们自己的收藏集目录里（[DigitalCardIndex]）——
     * 用这份目录当黑名单，命中就丢。
     */
    private fun dropCollections(
        list: List<Entry>,
        ctx: android.content.Context,
    ): List<Entry> {
        if (list.isEmpty()) return list
        val acts = runCatching { DigitalCardIndex.all(ctx) }.getOrDefault(emptyList())
        if (acts.isEmpty()) return list
        val bad = HashSet<Long>(acts.size * 2)
        for (a in acts) bad.add(a.id)
        val kept = list.filter { it.id !in bad }
        if (kept.size != list.size) {
            Logger.i(TAG, "mall: dropped ${list.size - kept.size} collection ids from catalog")
        }
        return kept
    }

    fun merge(newEntries: List<Entry>) {
        if (newEntries.isEmpty()) return
        val map = LinkedHashMap<Long, String>()
        for (e in cached()) map[e.id] = e.name
        for (e in newEntries) map[e.id] = e.name
        val arr = JSONArray()
        for ((id, name) in map) {
            arr.put(JSONObject().put("id", id).put("name", name))
        }
        Prefs.putLocal(K_CATALOG, arr.toString())
        // 2026-11-11：写缓存时打上版本号，旧版（含 dlc_act 的）下次读取会被丢弃
        Prefs.putLocal(K_CATALOG_VER, SkinMallPolicy.CATALOG_VERSION)
        cache = null
        Logger.i(TAG, "mall: cached=" + map.size)
    }

    fun count(): Int = cached().size

    fun search(query: String, limit: Int): List<Entry> {
        val all = cached()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return all.take(limit)
        val out = ArrayList<Entry>(limit)
        for (e in all) {
            if (e.name.lowercase().contains(q)) {
                out.add(e)
                if (out.size >= limit) break
            }
        }
        return out
    }
}
