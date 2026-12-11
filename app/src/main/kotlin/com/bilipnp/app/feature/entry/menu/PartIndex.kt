package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.io.File

/**
 * **套装包含部件索引**（2026-11-24）。
 *
 * 「本地装扮库」要按「包含某部件」筛选（例如只看有动态卡片的套装），
 * 但套装是否含某部件只有 `suit/detail` 里才知道。这里把**已经抓过详情**的套装
 * 记成 `id → card,thumbup,…`，筛选时直接查本地索引，避免每次全量联网。
 *
 * 数据文件：`files/garb-part-index.json`。
 */
internal object PartIndex {

    private const val TAG = "entry"
    private const val FILE = "garb-part-index.json"

    /** 筛选里能选的部件（显示名 → suit_items 键）。 */
    val PARTS: List<Pair<String, String>> = listOf(
        "动态卡片" to "card",
        "评论背景" to "card_bg",
        "头像挂件" to "pendant",
        "空间头图" to "space_bg",
        "点赞效果" to "thumbup",
        "加载动画" to "loading",
        "进度条" to "play_icon",
        // ★ 2026-12-09 表情「应用」下线，但装扮库的筛选/查看/保存仍然保留：
        //   用户 2026-12-09 明确要求「本地装扮库里要还能筛选表情」。
        "表情包" to "emoji_package",
        "皮肤" to "skin",
    )

    private val cache = HashMap<Long, String>()
    private var loaded = false

    @Synchronized
    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            val f = File(ctx.filesDir, FILE)
            if (!f.isFile) return@runCatching
            val o = JSONObject(f.readText())
            for (k in o.keys()) {
                val id = k.toLongOrNull() ?: continue
                cache[id] = o.optString(k)
            }
            Logger.i(TAG, "part_index: loaded " + cache.size)
        }
    }

    @Synchronized
    private fun save(ctx: Context) {
        runCatching {
            val o = JSONObject()
            for ((k, v) in cache) o.put(k.toString(), v)
            File(ctx.filesDir, FILE).writeText(o.toString())
        }
    }

    /** 记录一套装扮包含的部件（从 suit/detail JSON 解析）。 */
    fun record(ctx: Context, id: Long, detail: String) {
        if (detail.isBlank()) return
        val parts = parse(detail) ?: return
        load(ctx)
        if (cache[id] == parts) return
        cache[id] = parts
        save(ctx)
    }

    fun partsOf(ctx: Context, id: Long): String {
        load(ctx)
        return cache[id].orEmpty()
    }

    /**
     * 直接记录部件键（2026-12-05）。
     *
     * 「拉取数据」在核验详情时已经解析出 `suit_items` 的键，没必要为了筛选
     * 再抓一轮详情；这里收一份现成的 `card,skin,…`。
     */
    fun recordParts(ctx: Context, id: Long, parts: String) {
        if (id <= 0L || parts.isBlank()) return
        recordPartsBatch(ctx, mapOf(id to parts))
    }

    /**
     * 批量记录（2026-12-05）。
     *
     * 逐条 [recordParts] 会在每条核验后把整个索引重写一遍（几千条 × 4000 次），
     * 拉取场景必须一次落盘。
     */
    @Synchronized
    fun recordPartsBatch(ctx: Context, parts: Map<Long, String>) {
        if (parts.isEmpty()) return
        load(ctx)
        var changed = false
        for ((id, raw) in parts) {
            if (id <= 0L || raw.isBlank()) continue
            val normalized = raw.split(',').map { it.trim() }
                .filter { it.isNotBlank() }.distinct().joinToString(",")
            if (normalized.isBlank() || cache[id] == normalized) continue
            cache[id] = normalized
            changed = true
        }
        if (changed) save(ctx)
    }

    fun has(ctx: Context, id: Long, part: String): Boolean {
        if (part.isBlank()) return true
        return partsOf(ctx, id).split(',').any { it == part }
    }

    fun indexedCount(ctx: Context): Int {
        load(ctx)
        return cache.size
    }

    private fun parse(detail: String): String? = runCatching {
        val root = JSONObject(detail)
        val suit = root.optJSONObject("suit_items")
            ?: root.optJSONObject("data")?.optJSONObject("suit_items")
            ?: root.optJSONObject("item")?.optJSONObject("suit_items")
        if (suit != null) {
            val keys = suit.keys().asSequence().filter { it.isNotBlank() }.toList()
            return@runCatching if (keys.isEmpty()) null else keys.joinToString(",")
        }
        // 单品：顶层 properties 就是本体，用 type 兜底
        val type = root.optString("type")
        if (type.isNotBlank()) type else null
    }.getOrNull()
}
