package com.bilipnp.app.feature.roam.sync

import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.roam.DCardLibraryStore
import com.bilipnp.app.feature.roam.DigitalCard
import com.bilipnp.app.feature.roam.DigitalCardPolicy
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * **收藏集卡面拉取任务**（2026-12-05）。
 *
 * 与装扮 Job 共用状态机/令牌桶/journal，但接口口径完全不同（2026-12-05 实测）：
 *
 * - 目录 `sort_type=0` 的 `pn` **无效**（pn=1/2/3 返回同一批，只是顺序随机）；
 *   必须靠 `offset_info` 推进，游标形如 `pool::20 / pool::41 / pool::61`；
 * - 三个域名（api.bilibili.com / api.bilibili.cn / api.biliapi.net）的游标**通用**，
 *   同游标返回同一批（实测 20/20 重合），所以不需要按域名并集，只用来分摊限速；
 * - 卡面接口 `lottery/detail/v2` 在 `lottery_id=0` 时必 `-400`，必须在扫描阶段预筛。
 */
internal class DCardSyncJob(private val c: SyncContext) {

    private val ctx = c.ctx

    private class Cancelled : RuntimeException()

    fun run() {
        try {
            runInner()
        } catch (e: Cancelled) {
            // 同 SkinSyncJob：「停止」提交已完成部分，只有「取消」才回滚
            if (c.stopped && !c.cancelled) {
                commit()
            } else {
                throw e
            }
        }
    }

    private fun runInner() {
        val resume = resumable()
        val todo: List<Long>
        if (resume != null) {
            todo = resume
            Logger.i("roam", "sync: resume dcard total=${todo.size}")
        } else {
            c.enter(SyncPhase.SCAN, "扫描收藏集目录…")
            val catalog = scanCatalog()
            if (c.cancelled) throw Cancelled()
            // 先把目录元数据（lottery_id / 封面 / 销量）落库：
            // 卡面核验与断点恢复都靠它，不能等 commit
            mergeCatalogMeta(catalog)
            c.enter(SyncPhase.DIFF, "合并去重…")
            todo = buildTodo(catalog)
            SyncStore.writeTodo(ctx, "dcard", todo)
            c.setTotal(todo.size)
            c.persistJob(JSONObject().put("total", todo.size))
        }
        if (c.cancelled) throw Cancelled()
        if (!c.stopped && todo.isNotEmpty()) {
            c.enter(SyncPhase.VERIFY, "核验卡面…")
            verifyAll(todo)
        }
        if (c.cancelled) throw Cancelled()
        commit()
    }

    // ---- SCAN ---------------------------------------------------------------

    /**
     * `pn` 与 `offset_info` 一起推进。
     *
     * 停止条件（任一）：
     * - `has_more=0` 且再扫 1 页确认；
     * - 连续 3 个空页；
     * - 游标为空 / 与上次相同（游标不动）；
     * - 400 页上限。
     */
    private fun scanCatalog(): LinkedHashMap<Long, Candidate> {
        val out = LinkedHashMap<Long, Candidate>()
        var pn = 1
        var offset = ""
        var emptyStreak = 0
        var guard = 0
        while (guard < 400) {
            guard++
            if (!c.checkpoint()) throw Cancelled()
            val r = EndpointPool.get(pagePath(pn, offset), abort = { c.stopped || c.cancelled })
            if (r == null) {
                emptyStreak++
                c.note("目录第 $pn 页失败，稍后重试")
                if (emptyStreak >= 3) break
                pn++
                continue
            }
            if (r.throttled) {
                onThrottled()
                continue
            }
            if (r.http !in 200..299 || r.code != 0) {
                emptyStreak++
                if (emptyStreak >= 3) break
                pn++
                continue
            }
            val data = runCatching { JSONObject(r.body).optJSONObject("data") }.getOrNull()
            val arr = data?.optJSONArray("list")
            if (data == null || arr == null || arr.length() == 0) {
                emptyStreak++
                if (emptyStreak >= 3) break
                pn++
                continue
            }
            emptyStreak = 0
            for (i in 0 until arr.length()) {
                val act = DigitalCardPolicy.actOf(arr.optJSONObject(i)) ?: continue
                out[act.actId] = Candidate(
                    id = act.actId,
                    name = act.name,
                    source = "catalog",
                    cover = act.cover,
                    lotteryId = act.lotteryId,
                    sold = act.sold,
                )
            }
            val next = data.optString("offset_info")
            val hasMore = data.optInt("has_more", 0) != 0
            c.note("扫描收藏集 pn=$pn · 已收 ${out.size} 个")
            c.noteScan(out.size)
            pn++
            if (next.isBlank() || next == offset) break
            offset = next
            if (!hasMore) break
        }
        c.note("收藏集目录完成：${out.size} 个")
        Logger.i("roam", "sync: dcard scan pn=$pn got=${out.size}")
        return out
    }

    private fun pagePath(pn: Int, offset: String): String = buildString {
        append("/x/garb/v2/mall/partition/item/list?part_id=6&group_id=0&sort_type=0")
        append("&pn=").append(pn).append("&ps=20&offset_info=")
        append(URLEncoder.encode(offset, "UTF-8"))
        append("&user_info=").append(URLEncoder.encode("{}", "UTF-8"))
    }

    /**
     * 把本次扫描到的目录元数据并入索引（`status`/`verifiedAt` 保持原值）。
     *
     * 只更新 `lottery_id` / 名字 / 封面 / 销量 —— 这几项决定「点开能不能拉卡面」，
     * 必须在核验前就正确，否则恢复任务时会把有 lottery 的活动当成 0 跳过。
     */
    private fun mergeCatalogMeta(catalog: Map<Long, Candidate>) {
        if (catalog.isEmpty()) return
        val map = LinkedHashMap<Long, DCardLibraryStore.Entry>()
        for (e in DCardLibraryStore.all(ctx)) map[e.id] = e
        for ((id, cand) in catalog) {
            val prev = map[id]
            map[id] = DCardLibraryStore.Entry(
                id = id,
                name = cand.name.ifBlank { prev?.name ?: "收藏集 #$id" },
                lotteryId = if (cand.lotteryId > 0L) cand.lotteryId else prev?.lotteryId ?: 0L,
                cover = cand.cover.ifBlank { prev?.cover.orEmpty() },
                sold = cand.sold.ifBlank { prev?.sold.orEmpty() },
                cards = prev?.cards ?: 0,
                status = prev?.status ?: "unknown",
                verifiedAt = prev?.verifiedAt ?: 0L,
                ended = prev?.ended ?: false,
            )
        }
        DCardLibraryStore.write(ctx, map.values.toList())
    }

    // ---- DIFF ---------------------------------------------------------------

    private fun buildTodo(catalog: LinkedHashMap<Long, Candidate>): List<Long> {
        val now = System.currentTimeMillis()
        val old = legacyAll()
        val out = ArrayList<Long>(catalog.size)
        var skipped = 0
        var noLottery = 0

        fun consider(id: Long, e: DCardLibraryStore.Entry?, cand: Candidate?) {
            val lottery = cand?.lotteryId ?: e?.lotteryId ?: 0L
            if (lottery <= 0L) {
                // 点开必 -400，不核验；commit 时标 no_lottery
                noLottery++
                skipped++
                return
            }
            if (e != null && e.status == "ok" && e.verifiedAt > 0L && now - e.verifiedAt <= DCardLibraryStore.CARDS_TTL_MS) {
                skipped++
                return
            }
            if (e != null && e.status == "empty" && e.verifiedAt > 0L && now - e.verifiedAt <= 7L * 24 * 3600 * 1000) {
                skipped++
                return
            }
            // 目录已无、但本地有卡面文件：保留，不再核验（「最全」）
            if (cand == null && e != null && DCardLibraryStore.cardsAt(ctx, id) > 0L) {
                skipped++
                return
            }
            out.add(id)
        }

        for ((id, cand) in catalog) consider(id, old[id], cand)
        for ((id, e) in old) if (!catalog.containsKey(id)) consider(id, e, null)
        c.skip(skipped)
        c.note("收藏集候选 ${catalog.size + old.size} 个 · 需核验 ${out.size} · 跳过 $skipped（无 lottery $noLottery）")
        Logger.i("roam", "sync: dcard diff todo=${out.size} skipped=$skipped noLottery=$noLottery")
        return out
    }

    private fun legacyAll(): LinkedHashMap<Long, DCardLibraryStore.Entry> {
        val out = LinkedHashMap<Long, DCardLibraryStore.Entry>()
        for (e in DCardLibraryStore.all(ctx)) out[e.id] = e
        return out
    }

    // ---- VERIFY -------------------------------------------------------------

    private fun verifyAll(todo: List<Long>) {
        val idx = AtomicInteger(0)
        val workers = ArrayList<Thread>(3)
        for (n in 0 until 3) {
            val t = Thread({
                while (true) {
                    if (!c.checkpoint()) return@Thread
                    if (c.cancelled || c.stopped) return@Thread
                    val i = idx.getAndIncrement()
                    if (i >= todo.size) return@Thread
                    val id = todo[i]
                    try {
                        verifyOne(id)
                    } catch (e: Cancelled) {
                        return@Thread
                    } catch (e: Throwable) {
                        Logger.w("roam", "sync: dcard crash id=$id ${e.javaClass.simpleName}")
                        c.markFailed()
                        c.tick(id, "")
                    }
                }
            }, "bilinp-dcard-verify-$n")
            t.isDaemon = true
            workers.add(t)
            t.start()
        }
        for (t in workers) runCatching { t.join() }
        c.note("卡面核验结束：成功 ${c.ok} · 空壳 ${c.empty} · 失败 ${c.failed}")
    }

    private fun verifyOne(id: Long) {
        if (!c.checkpoint()) throw Cancelled()
        val e = DCardLibraryStore.all(ctx).firstOrNull { it.id == id }
        val lottery = e?.lotteryId ?: 0L
        if (lottery <= 0L) {
            // 扫描阶段已经预筛过，这里只兜底
            c.markEmpty()
            SyncStore.appendJournal(ctx, "dcard", JournalEntry(id = id, ok = false, kind = "no_lottery"))
            c.tick(id, "")
            return
        }
        var r = EndpointPool.get(cardsPath(id, lottery), abort = { c.stopped || c.cancelled })
        if (r != null && r.throttled) {
            onThrottled()
            c.markFailed()
            c.tick(id, "")
            return
        }
        if (r == null) {
            if (!c.checkpoint()) throw Cancelled()
            r = EndpointPool.get(cardsPath(id, lottery), abort = { c.stopped || c.cancelled })
        }
        if (r == null || r.http !in 200..299 || r.code != 0) {
            c.markFailed()
            c.tick(id, "")
            return
        }
        val data = runCatching { JSONObject(r.body).optJSONObject("data") }.getOrNull()
        if (data == null) {
            c.markFailed()
            c.tick(id, "")
            return
        }
        var cards = DigitalCardPolicy.cardsOf(data, e?.name.orEmpty())
        if (cards.isEmpty()) {
            // 退避复核一次
            if (!sleepInterruptible(800L)) throw Cancelled()
            val again = EndpointPool.get(cardsPath(id, lottery), abort = { c.stopped || c.cancelled })
            if (again != null && again.throttled) {
                onThrottled()
                c.markFailed()
                c.tick(id, "")
                return
            }
            val d2 = again?.let { runCatching { JSONObject(it.body).optJSONObject("data") }.getOrNull() }
            if (d2 != null) cards = DigitalCardPolicy.cardsOf(d2, e?.name.orEmpty())
        }
        if (cards.isEmpty()) {
            c.markEmpty()
            SyncStore.appendJournal(ctx, "dcard", JournalEntry(id = id, ok = false, kind = "empty"))
            c.tick(id, "")
            return
        }
        DCardLibraryStore.writeCards(ctx, id, cards)
        val name = DigitalCardPolicy.actNameOf(data).ifBlank { e?.name.orEmpty() }
        SyncStore.appendJournal(
            ctx, "dcard",
            JournalEntry(id = id, ok = true, name = name, kind = "ok", cards = cards.size),
        )
        c.markOk()
        c.tick(id, name)
    }

    private fun cardsPath(actId: Long, lotteryId: Long): String = buildString {
        append("/x/vas/dlc_act/lottery/detail/v2?act_id=").append(actId)
        append("&lottery_id=").append(lotteryId)
        append("&user_info=").append(URLEncoder.encode("{}", "UTF-8"))
    }

    // ---- COMMIT -------------------------------------------------------------

    private fun commit() {
        if (c.cancelled) throw Cancelled()
        c.enter(SyncPhase.COMMIT, "提交收藏集目录…")
        val journal = SyncStore.readJournal(ctx, "dcard")
        val old = legacyAll()
        val now = System.currentTimeMillis()
        val out = LinkedHashMap<Long, DCardLibraryStore.Entry>(old)
        var added = 0
        var updated = 0
        for ((id, e) in journal) {
            val prev = out[id]
            val entry = if (e.ok) {
                DCardLibraryStore.Entry(
                    id = id,
                    name = e.name.ifBlank { prev?.name ?: "收藏集 #$id" },
                    lotteryId = prev?.lotteryId ?: 0L,
                    cover = prev?.cover.orEmpty(),
                    sold = prev?.sold.orEmpty(),
                    cards = e.cards,
                    status = "ok",
                    verifiedAt = if (e.at > 0) e.at else now,
                    ended = prev?.ended ?: false,
                )
            } else {
                DCardLibraryStore.Entry(
                    id = id,
                    name = prev?.name ?: "收藏集 #$id",
                    lotteryId = prev?.lotteryId ?: 0L,
                    cover = prev?.cover.orEmpty(),
                    sold = prev?.sold.orEmpty(),
                    cards = 0,
                    status = if (e.kind == "no_lottery") "no_lottery" else "empty",
                    verifiedAt = if (e.at > 0) e.at else now,
                    ended = prev?.ended ?: false,
                )
            }
            if (prev == null) added++ else updated++
            out[id] = entry
        }
        // lottery_id=0 的活动点开必 -400：统一标 no_lottery，列表里隐藏
        for ((id, e) in out) {
            if (e.lotteryId <= 0L && e.status != "no_lottery") {
                out[id] = e.copy(status = "no_lottery")
            }
        }
        // 目录里已经不在、但卡面文件还在 → 标记 ended，继续可见（「最全」）
        for ((id, e) in out) {
            if (!journal.containsKey(id) && DCardLibraryStore.cardsAt(ctx, id) > 0L && e.status != "ok") {
                out[id] = e.copy(status = "ok", ended = true)
            }
        }
        val ok = DCardLibraryStore.write(ctx, out.values.toList())
        if (!ok) {
            c.enter(SyncPhase.FAILED, "收藏集索引写入失败（空间或权限问题）")
            return
        }
        DCardLibraryStore.markSync(now)
        c.markAdded(added)
        c.markUpdated(updated)
        Logger.i("roam", "sync: dcard commit total=${out.size} added=$added updated=$updated")
        SyncStore.clearJob(ctx, "dcard")
        DCardLibraryStore.invalidate()
        val doneMsg = if (journal.isEmpty()) {
            "已是最新：没有需要核验的条目（跳过 " + c.skipped + "）"
        } else {
            "完成：新增 " + added + " · 更新 " + updated + " · 空壳 " + journal.count { !it.value.ok }
        }
        c.enter(if (c.stopped) SyncPhase.STOPPED else SyncPhase.DONE, doneMsg)
    }

    // ---- 公共 ---------------------------------------------------------------

    private fun onThrottled() {
        c.throttleStreak++
        Logger.w("roam", "sync: dcard throttled streak=${c.throttleStreak} pool=${EndpointPool.status()}")
        if (c.throttleStreak >= 3) {
            c.note("官方限速（412），90 秒后自动继续")
            c.requestPause("官方限速（412），90 秒后自动继续", 90_000L)
            c.throttleStreak = 0
        }
        sleepInterruptible(1_200L)
    }

    private fun sleepInterruptible(ms: Long): Boolean {
        var left = ms
        while (left > 0) {
            if (c.cancelled || c.stopped) return false
            if (!c.checkpoint()) return false
            val step = Math.min(left, 300L)
            runCatching { Thread.sleep(step) }
            left -= step
        }
        return true
    }

    private fun resumable(): List<Long>? {
        val job = SyncStore.readJob(ctx, "dcard") ?: return null
        val phase = runCatching { SyncPhase.valueOf(job.optString("phase", "IDLE")) }.getOrDefault(SyncPhase.IDLE)
        if (phase != SyncPhase.VERIFY && phase != SyncPhase.COMMIT && phase != SyncPhase.PAUSED) return null
        val todo = SyncStore.readTodo(ctx, "dcard")
        if (todo.isEmpty()) return null
        val journal = SyncStore.readJournal(ctx, "dcard")
        c.setTotal(todo.size)
        c.presetDone(journal.size)
        Logger.i("roam", "sync: resume dcard total=${todo.size} done=${journal.size}")
        return todo.filter { it !in journal }
    }
}
