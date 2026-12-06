package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **新的收藏集卡面库**（2026-12-05）。
 *
 * 旧实现只有 `dcard-index.json`（id/name/sold/lottery），卡面每次点开实时拉，
 * 目录里 `lottery_id=0` 的活动点开必 `-400`。新库把「目录 + 卡面」分开：
 *
 * ```text
 * files/bilipnp/dcard-index.json    目录（含 cards 数量 / status / verifiedAt）
 * files/bilipnp/dcard/<actId>.json  该活动的卡面清单（name/image/scarcity）
 * ```
 *
 * `status`：
 * - `ok`：卡面接口返回了至少一张卡；
 * - `empty`：接口正常但一张卡都没有（空壳，不进可用列表）；
 * - `no_lottery`：`lottery_id=0`，点开必 -400（不进可用列表）；
 * - `unknown`：从旧库迁移、还没核验（先显示，拉取后会被改成 ok/empty）。
 */
internal object DCardLibraryStore {

    private const val TAG = "roam"
    private const val FILE = "dcard-index.json"
    private const val DIR = "dcard"

    /** 卡面 TTL：24 小时内不重复拉（卡面变化不频繁）。 */
    const val CARDS_TTL_MS = 24L * 3600 * 1000

    data class Entry(
        val id: Long,
        val name: String,
        val lotteryId: Long = 0L,
        val cover: String = "",
        val sold: String = "",
        val cards: Int = 0,
        val status: String = "unknown",
        val verifiedAt: Long = 0L,
        val ended: Boolean = false,
    ) {
        /** 列表里能不能显示（空壳 / 无 lottery 不显示）。 */
        val visible: Boolean get() = status == "ok" || status == "unknown"
    }

    @Volatile private var cache: List<Entry>? = null
    @Volatile private var cacheAt: Long = -1L
    private val migrating = AtomicBoolean(false)

    fun file(ctx: Context): File = File(ctx.filesDir, "bilipnp/$FILE")

    fun dir(ctx: Context): File = File(ctx.filesDir, "bilipnp/$DIR").apply { if (!isDirectory) mkdirs() }

    fun cardsFile(ctx: Context, actId: Long): File = File(dir(ctx), "$actId.json")

    fun all(ctx: Context): List<Entry> {
        val f = file(ctx)
        if (f.isFile) {
            val stamp = f.lastModified()
            cache?.let { if (stamp == cacheAt) return it }
            val list = runCatching { parse(JSONArray(f.readText())) }
                .getOrElse {
                    Logger.w(TAG, "dcard_store: parse failed ${it.javaClass.simpleName}")
                    emptyList()
                }
            cache = list
            cacheAt = stamp
            return list
        }
        migrateAsync(ctx)
        return DigitalCardIndex.all(ctx).map {
            Entry(
                id = it.id,
                name = it.name,
                lotteryId = it.lotteryId,
                sold = it.sold,
                status = if (it.lotteryId > 0L) "ok" else "unknown",
                verifiedAt = 0L,
            )
        }
    }

    fun count(ctx: Context): Int = all(ctx).size

    fun visibleCount(ctx: Context): Int = all(ctx).count { it.visible }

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
                    name = o.optString("name", "收藏集 #$id"),
                    lotteryId = o.optLong("lottery", 0L),
                    cover = o.optString("cover"),
                    sold = o.optString("sold"),
                    cards = o.optInt("cards", 0),
                    status = o.optString("status", "unknown"),
                    verifiedAt = o.optLong("verifiedAt", 0L),
                    ended = o.optInt("ended", 0) != 0,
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
                    .put("lottery", e.lotteryId)
                    .put("cover", e.cover)
                    .put("sold", e.sold)
                    .put("cards", e.cards)
                    .put("status", e.status)
                    .put("verifiedAt", e.verifiedAt)
                    .put("ended", if (e.ended) 1 else 0),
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
        Logger.i(TAG, "dcard_store: write n=${list.size} ok=$ok")
        return ok
    }

    // ---- 卡面文件 -----------------------------------------------------------

    fun cards(ctx: Context, actId: Long): List<DigitalCardPolicy.Card> = runCatching {
        val f = cardsFile(ctx, actId)
        if (!f.isFile) return emptyList()
        val o = JSONObject(f.readText())
        val arr = o.optJSONArray("cards") ?: return emptyList()
        val out = ArrayList<DigitalCardPolicy.Card>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val image = c.optString("image")
            if (image.isBlank()) continue
            out.add(
                DigitalCardPolicy.Card(
                    name = c.optString("name", "未命名卡面"),
                    image = image,
                    scarcity = c.optInt("scarcity", 0),
                    actName = c.optString("act", ""),
                    animation = c.optString("anim"),
                    firstFrame = c.optString("first"),
                    isVideo = c.optInt("video", 0) != 0,
                ),
            )
        }
        out
    }.getOrDefault(emptyList())

    fun cardsAt(ctx: Context, actId: Long): Long = runCatching {
        val f = cardsFile(ctx, actId)
        if (f.isFile) f.lastModified() else 0L
    }.getOrDefault(0L)

    /** 卡面文件格式版本（2026-12-05：v2 起带动图字段）。 */
    fun cardsVersion(ctx: Context, actId: Long): Int = runCatching {
        val f = cardsFile(ctx, actId)
        if (!f.isFile) 0 else JSONObject(f.readText()).optInt("v", 0)
    }.getOrDefault(0)

    fun writeCards(ctx: Context, actId: Long, cards: List<DigitalCardPolicy.Card>): Boolean = runCatching {
        val arr = JSONArray()
        for (c in cards) {
            arr.put(
                JSONObject()
                    .put("name", c.name)
                    .put("image", c.image)
                    .put("scarcity", c.scarcity)
                    .put("act", c.actName)
                    .put("anim", c.animation)
                    .put("first", c.firstFrame)
                    .put("video", if (c.isVideo) 1 else 0),
            )
        }
        val o = JSONObject().put("v", 3).put("at", System.currentTimeMillis()).put("cards", arr)
        com.bilipnp.app.feature.roam.sync.SyncStore.writeAtomic(cardsFile(ctx, actId), o.toString())
    }.getOrDefault(false)

    // ---- 上次同步 -----------------------------------------------------------

    fun lastSyncAt(ctx: Context): Long = Prefs.long("roam.dcard.last_sync", 0L)

    fun markSync(at: Long = System.currentTimeMillis()) {
        Prefs.putLocal("roam.dcard.last_sync", at)
    }

    // ---- 迁移 ---------------------------------------------------------------

    fun migrateAsync(ctx: Context) {
        if (!migrating.compareAndSet(false, true)) return
        val app = ctx.applicationContext ?: ctx
        Thread {
            try {
                if (file(app).isFile) return@Thread
                val old = DigitalCardIndex.all(app)
                if (old.isEmpty()) return@Thread
                val list = old.map {
                    Entry(
                        id = it.id,
                        name = it.name,
                        lotteryId = it.lotteryId,
                        sold = it.sold,
                        status = if (it.lotteryId > 0L) "ok" else "unknown",
                        verifiedAt = 0L,
                    )
                }
                write(app, list)
                Logger.i(TAG, "dcard_store: migrated n=${list.size}")
            } catch (e: Throwable) {
                Logger.w(TAG, "dcard_store: migrate failed ${e.javaClass.simpleName}")
            } finally {
                migrating.set(false)
                runCatching {
                    com.bilipnp.app.feature.entry.menu.BeautySubMenus.hook?.invoke()
                }
            }
        }.apply { isDaemon = true; name = "bilinp-dcard-migrate" }.start()
    }
}
