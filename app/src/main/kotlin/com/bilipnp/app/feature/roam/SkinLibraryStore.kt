package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **新的本地装扮库**（2026-12-05）。
 *
 * 与旧实现的分工：
 * `SkinIndex`：PC 侧生成的 `np-skin-index.json`，只作为**首次迁移源**与兜底；
 * `SkinMall`：在线目录（`id+name`），只作为迁移补充与探测；
 * 本对象：`files/bilipnp/skin-index.json`，是「拉取数据」之后列表的唯一主源。
 *
 * 字段比旧库多：`cover`（列表/详情兜底）、`parts`（筛选）、`verifiedAt`（TTL）、
 * `kind`（suit/single）、`hasPkg`、`source`（catalog/legacy/preset）。
 */
internal object SkinLibraryStore {

    private const val TAG = "roam"
    private const val FILE = "skin-index.json"
    private const val REJECTED = "skin-rejected.json"

    /** 空壳复核 TTL：7 天内不重复打详情。 */
    const val REJECT_TTL_MS = 7L * 24 * 3600 * 1000
    /** 已核验条目的 TTL：增量模式 7 天内跳过。 */
    const val VERIFY_TTL_MS = 7L * 24 * 3600 * 1000

    data class Entry(
        val id: Long,
        val name: String,
        val cover: String = "",
        val parts: String = "",
        val verifiedAt: Long = 0L,
        val kind: String = "",
        val hasPkg: Boolean = false,
        val source: String = "catalog",
    )

    @Volatile private var cache: List<Entry>? = null
    @Volatile private var cacheAt: Long = -1L
    private val migrating = AtomicBoolean(false)

    fun file(ctx: Context): File = File(ctx.filesDir, "bilipnp/$FILE")

    fun rejectedFile(ctx: Context): File = File(ctx.filesDir, "bilipnp/$REJECTED")

    fun all(ctx: Context): List<Entry> {
        val f = file(ctx)
        if (f.isFile) {
            val stamp = f.lastModified()
            cache?.let { if (stamp == cacheAt) return it }
            val list = runCatching { parse(JSONArray(f.readText())) }
                .getOrElse {
                    Logger.w(TAG, "skin_store: parse failed ${it.javaClass.simpleName}")
                    emptyList()
                }
            cache = list
            cacheAt = stamp
            return list
        }
        // 新库还没建：先用旧双源顶上，后台迁移（不阻塞首屏）
        migrateAsync(ctx)
        return SkinMall.cached().map { Entry(it.id, it.name, source = "preset") }
    }

    fun count(ctx: Context): Int = all(ctx).size

    /**
     * 备份导出专用：新库还没建时同步完成迁移，避免导出线程拿到
     * all() 的“仅 SkinMall 预设”兜底结果，漏掉旧 SkinIndex 索引。
     */
    fun allForBackup(ctx: Context): List<Entry> {
        if (file(ctx).isFile) return all(ctx)
        return migrateNow(ctx)
    }

    fun invalidate() {
        cache = null
        cacheAt = -1L
    }

    private fun parse(arr: JSONArray): List<Entry> {
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            if (id <= 0L) continue
            out.add(
                Entry(
                    id = id,
                    name = o.optString("name", "item_$id"),
                    cover = o.optString("cover"),
                    parts = o.optString("parts"),
                    verifiedAt = o.optLong("verifiedAt", 0L),
                    kind = o.optString("kind"),
                    hasPkg = o.optInt("pkg", 0) != 0,
                    source = o.optString("source", "catalog"),
                ),
            )
        }
        return out
    }

    fun serialize(list: List<Entry>): String {
        val arr = JSONArray()
        for (e in list.sortedBy { it.id }) {
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("name", e.name)
                    .put("cover", e.cover)
                    .put("parts", e.parts)
                    .put("verifiedAt", e.verifiedAt)
                    .put("kind", e.kind)
                    .put("pkg", if (e.hasPkg) 1 else 0)
                    .put("source", e.source),
            )
        }
        return arr.toString()
    }

    fun write(ctx: Context, list: List<Entry>): Boolean {
        val ok = com.bilipnp.app.feature.roam.sync.SyncStore.writeAtomic(file(ctx), serialize(list))
        if (ok) {
            cache = list
            cacheAt = file(ctx).lastModified()
        }
        Logger.i(TAG, "skin_store: write n=${list.size} ok=$ok")
        return ok
    }

    // 空壳黑名单 ---------------------------------------------------------

    fun rejected(ctx: Context): Map<Long, Long> = runCatching {
        val f = rejectedFile(ctx)
        if (!f.isFile) return emptyMap()
        val o = JSONObject(f.readText())
        val out = HashMap<Long, Long>()
        for (k in o.keys()) {
            val id = k.toLongOrNull() ?: continue
            out[id] = o.optLong(k, 0L)
        }
        out
    }.getOrDefault(emptyMap())

    fun writeRejected(ctx: Context, map: Map<Long, Long>) {
        val o = JSONObject()
        for ((id, at) in map) o.put(id.toString(), at)
        com.bilipnp.app.feature.roam.sync.SyncStore.writeAtomic(rejectedFile(ctx), o.toString())
    }

    fun isRejectedRecently(ctx: Context, id: Long, now: Long = System.currentTimeMillis()): Boolean {
        val at = rejected(ctx)[id] ?: return false
        return now - at <= REJECT_TTL_MS
    }

    // 上次同步时间 -------------------------------------------------------

    fun lastSyncAt(ctx: Context): Long = Prefs.long("roam.skin.last_sync", 0L)

    fun markSync(at: Long = System.currentTimeMillis()) {
        Prefs.putLocal("roam.skin.last_sync", at)
    }

    // 首次迁移 -----------------------------------------------------------

    /**
     * 把旧双源并成新库。
     *
     * 只在后台跑一次：`SkinIndex.all()` 要解析 7.9MB，不能放主线程。
     * 迁移是**只增不减**的：旧库有的 id 全部保留（`verifiedAt=0`，下次拉取会核验），
     * 这样升级后列表不会突然变空。
     */
    @Synchronized
    private fun migrateNow(ctx: Context): List<Entry> {
        if (file(ctx).isFile) return all(ctx)
        val map = LinkedHashMap<Long, Entry>()
        // 1) 旧双源：在线目录（快）
        for (e in SkinMall.cached()) {
            map[e.id] = Entry(e.id, e.name, source = "preset")
        }
        // 2) 预置索引（7.9MB，后台/备份线程解析；带 cover）
        for (item in SkinIndex.all(ctx)) {
            val cover = item.props.optString("image_cover")
            val old = map[item.id]
            map[item.id] = Entry(
                id = item.id,
                name = item.name.ifBlank { old?.name ?: "item_${item.id}" },
                cover = cover,
                source = "legacy",
            )
        }
        if (map.isNotEmpty()) {
            write(ctx, map.values.toList())
            Logger.i(TAG, "skin_store: migrated n=${map.size}")
        }
        return map.values.toList()
    }

    fun migrateAsync(ctx: Context) {
        if (!migrating.compareAndSet(false, true)) return
        val app = ctx.applicationContext ?: ctx
        Thread {
            try {
                if (file(app).isFile) return@Thread
                migrateNow(app)
            } catch (e: Throwable) {
                Logger.w(TAG, "skin_store: migrate failed ${e.javaClass.simpleName}")
            } finally {
                migrating.set(false)
                // 迁移完成后让当前页面刷新一次，列表从旧双源切到新库
                runCatching {
                    com.bilipnp.app.feature.entry.menu.BeautySubMenus.hook?.invoke()
                }
            }
        }.apply { isDaemon = true; name = "bilinp-skin-migrate" }.start()
    }
}
