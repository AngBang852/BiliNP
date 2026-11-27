package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * **收藏集目录库**（2026-11-11 用户：
 * 「要全量数据库，要有刷新目录可以拉取新的收藏集入库。要有搜索框。其实就是和本地装扮库一样」）。
 *
 * 存储：`files/bilipnp/dcard-index.json` = `[{id,name,sold}]`。
 * 与装扮目录（`SkinMall` 存 Prefs）分开放：收藏集可能有几千个活动，
 * Prefs 单值上限 256KB 撑不住，而且刷新是「增量合并」。
 *
 * 抓取来源：`/x/garb/v2/mall/partition/item/list?part_id=6&sort_type=0`
 * （`pn` + `offset_info` 双参数分页，见 [DigitalCard.acts]）。
 */
internal object DigitalCardIndex {

    private const val TAG = "roam"
    private const val FILE_NAME = "dcard-index.json"

    /**
     * 目录条目。
     *
     * ★ `lotteryId` 必须一起存（2026-11-11）：卡面接口
     * `lottery/detail/v2?act_id=&lottery_id=` 里 `lottery_id=0` 会 **-400**，
     * 只靠 act_id 打不开卡面。目录接口的 `properties.dlc_lottery_id` 就是它。
     */
    data class Entry(val id: Long, val name: String, val sold: String, val lotteryId: Long = 0L)

    @Volatile private var cache: List<Entry>? = null
    @Volatile private var cacheAt: Long = -1L

    private fun indexFile(ctx: android.content.Context): File =
        File(ctx.filesDir, "bilipnp/$FILE_NAME")

    fun all(ctx: android.content.Context): List<Entry> {
        val f = indexFile(ctx)
        if (!f.isFile) return emptyList()
        val stamp = f.lastModified()
        cache?.let { if (stamp == cacheAt) return it }
        val list = runCatching {
            val arr = JSONArray(f.readText())
            val out = ArrayList<Entry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optLong("id", 0L)
                if (id <= 0L) continue
                out.add(
                    Entry(
                        id,
                        o.optString("name", "收藏集 #$id"),
                        o.optString("sold", ""),
                        o.optLong("lottery", 0L),
                    ),
                )
            }
            out
        }.getOrElse {
            Logger.w(TAG, "dcard_index read failed " + it.javaClass.simpleName)
            emptyList()
        }
        cache = list
        cacheAt = stamp
        return list
    }

    fun count(ctx: android.content.Context): Int = all(ctx).size

    /**
     * 增量合并（按 id 去重，新名字覆盖旧的）。
     *
     * @return 新增条数
     */
    fun merge(ctx: android.content.Context, incoming: List<Entry>): Int {
        if (incoming.isEmpty()) return 0
        val map = LinkedHashMap<Long, Entry>()
        for (e in all(ctx)) map[e.id] = e
        var added = 0
        for (e in incoming) {
            if (map.put(e.id, e) == null) added++
        }
        write(ctx, map.values.toList())
        Logger.i(TAG, "dcard_index merge added=$added total=" + map.size)
        return added
    }

    /** 清空（「清空目录」用）。 */
    fun clear(ctx: android.content.Context) {
        write(ctx, emptyList())
    }

    private fun write(ctx: android.content.Context, list: List<Entry>) {
        runCatching {
            val f = indexFile(ctx)
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            for (e in list) {
                arr.put(
                    JSONObject().put("id", e.id).put("name", e.name)
                        .put("sold", e.sold).put("lottery", e.lotteryId),
                )
            }
            f.writeText(arr.toString())
            cache = list
            cacheAt = f.lastModified()
        }.onFailure { Logger.w(TAG, "dcard_index write failed " + it.javaClass.simpleName) }
    }

    /** 从抓到的活动转成索引条目。 */
    fun entriesOf(acts: List<DigitalCardPolicy.Act>): List<Entry> =
        acts.map { Entry(it.actId, it.name, it.sold, it.lotteryId) }

    /** 上一次刷新时间（毫秒），0 = 从未刷新。 */
    fun lastRefresh(ctx: android.content.Context): Long =
        Prefs.long("roam.dcard_index_at", 0L)

    fun markRefreshed(ctx: android.content.Context) {
        Prefs.putLocal("roam.dcard_index_at", System.currentTimeMillis())
    }
}