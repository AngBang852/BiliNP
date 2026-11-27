package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 离线装扮索引（2026-11-08，来自用户提供的 `skin.db`）。
 *
 * 数据来源：B站装扮库的 SQLite 导出（4073 条，其中 3658 条可用），每条 `data` 是
 * 完整的 `{code,data}` 响应，`data.suit_items.skin[0].properties` 里含**全部颜色字段
 * 和资源图片 URL**（`i0.hdslb.com/bfs/garb/item/...`）。
 *
 * 关键结论：这份数据里**没有 `package_url`**（没有整包 zip），所以不能走
 * 「下载 zip → 解压 → 本地路径」那条链；但资源都是独立图片 URL，宿主的图片加载器
 * 能直接加载 http URL —— 于是可以直接用 properties 构造 Garb，**无需下载任何文件**。
 *
 * 索引由 PC 侧脚本从 skin.db 精简生成（只保留颜色 + 资源键），约 6.6MB，
 * 放在宿主自己的外部目录 `Android/data/<pkg>/files/np-skin-index.json`，
 * 宿主读自己的目录不需要任何存储权限。
 */
internal object SkinIndex {

    private const val TAG = "roam"
    private const val FILE_NAME = "np-skin-index.json"

    /** Garb 需要的资源键（与 ThemeApplyFeature 的 paths 对应）。 */
    val RES_KEYS = arrayOf(
        "head_bg", "head_tab_bg", "side_bg", "side_bg_bottom", "tail_bg",
        "head_myself_bg", "head_myself_squared_bg", "head_myself_mp4_bg",
        "tail_icon_pub_btn_bg", "tail_icon_selected_pub_btn_bg",
        "tail_icon_main", "tail_icon_channel", "tail_icon_dynamic",
        "tail_icon_shop", "tail_icon_myself",
        "tail_icon_selected_main", "tail_icon_selected_channel",
        "tail_icon_selected_dynamic", "tail_icon_selected_shop",
        "tail_icon_selected_myself",
    )

    data class Item(val id: Long, val name: String, val props: JSONObject)

    @Volatile private var cache: List<Item>? = null
    @Volatile private var cacheAt: Long = 0L

    /**
     * 索引里的 id 上限（2026-11-09）：用来判断「用户输入的 id 是不是新皮肤」。
     * skin.db 快照最大 id 之外的一律走在线抓取。
     */
    fun maxId(ctx: android.content.Context): Long = all(ctx).maxOfOrNull { it.id } ?: 0L

    /** 索引文件（宿主外部私有目录，优先；其次 Download 兜底）。 */
    fun indexFile(ctx: Context): File? {
        val candidates = ArrayList<File>(2)
        runCatching { ctx.getExternalFilesDir(null) }.getOrNull()?.let {
            candidates.add(File(it, FILE_NAME))
        }
        candidates.add(File("/sdcard/Download/$FILE_NAME"))
        return candidates.firstOrNull { it.isFile }
    }

    /** 读取并解析（进程内缓存；文件更新后自动重载）。 */
    fun all(ctx: Context): List<Item> {
        val file = indexFile(ctx) ?: run {
            Logger.w(TAG, "skin_index: file missing")
            return emptyList()
        }
        val stamp = file.lastModified()
        cache?.let { if (stamp == cacheAt) return it }
        val list = runCatching {
            val text = file.readText()
            val arr = JSONArray(text)
            val out = ArrayList<Item>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val props = o.optJSONObject("p") ?: continue
                out.add(Item(o.optLong("id"), o.optString("name"), props))
            }
            out
        }.onFailure {
            Logger.w(TAG, "skin_index: parse failed " + it.javaClass.simpleName)
        }.getOrDefault(emptyList())
        Logger.i(TAG, "skin_index: loaded " + list.size + " items")
        cache = list
        cacheAt = stamp
        return list
    }

    /** 按名字模糊搜索（大小写不敏感，空查询返回前 [limit] 条）。 */
    fun search(ctx: Context, query: String, limit: Int): List<Item> {
        val all = all(ctx)
        val q = query.trim()
        if (q.isEmpty()) return all.take(limit)
        val lower = q.lowercase()
        val out = ArrayList<Item>(limit)
        for (item in all) {
            if (item.name.lowercase().contains(lower)) {
                out.add(item)
                if (out.size >= limit) break
            }
        }
        return out
    }

    fun count(ctx: Context): Int = all(ctx).size
}
