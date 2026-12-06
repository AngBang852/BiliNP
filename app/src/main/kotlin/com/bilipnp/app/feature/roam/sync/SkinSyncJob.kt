package com.bilipnp.app.feature.roam.sync

import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.entry.menu.PartIndex
import com.bilipnp.app.feature.roam.GarbDetailPolicy
import com.bilipnp.app.feature.roam.SkinIndex
import com.bilipnp.app.feature.roam.SkinLibraryStore
import com.bilipnp.app.feature.roam.SkinMall
import com.bilipnp.app.feature.roam.SkinMallPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/**
 * **装扮库拉取任务**（2026-12-05）。
 *
 * 流程：`SCAN`（目录两档并集）→ `DIFF`（去重/TTL/黑名单）→ `VERIFY`（逐条详情核验）
 * → `COMMIT`（原子写 + 清 journal）。
 *
 * 关键口径全部来自 2026-12-04 的实测（`docs/2026-12-04_本地装扮库数据全量更新.md`）：
 * - `sort_type=1` 与 `2` 是两档排序，取并集；实测 `sort_type=1` 只有 1 页（19 条）；
 * - 装扮目录靠 `pn` 翻页（`offset_info` 恒 `pool::0`，无效）；
 * - 分页有空洞（第 82/83 页空、84 页有数据），**连续 8 个空页**才停；
 * - 空结果必须退避复核（412 期间会返回 `code=0,data={}` 的假空）；
 * - 下架但详情仍可打开的条目要保留（12-04 的 153 条）。
 */
internal class SkinSyncJob(private val c: SyncContext) {

    private val ctx = c.ctx

    private class Cancelled : RuntimeException()

    fun run() {
        try {
            runInner()
        } catch (e: Cancelled) {
            // ★ 2026-12-05：「停止」不是失败。停止时把已核验的部分提交掉，
            //   标 STOPPED；只有「取消」才把异常抛给引擎去回滚。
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
            Logger.i("roam", "sync: resume skin total=${todo.size}")
        } else {
            c.enter(SyncPhase.SCAN, "扫描官方目录…")
            val catalog = scanCatalog()
            if (c.cancelled) throw Cancelled()
            c.enter(SyncPhase.DIFF, "合并去重…")
            todo = buildTodo(catalog)
            SyncStore.writeTodo(ctx, "skin", todo)
            c.setTotal(todo.size)
            c.persistJob(JSONObject().put("total", todo.size))
        }
        if (c.cancelled) throw Cancelled()
        if (!c.stopped && todo.isNotEmpty()) {
            c.enter(SyncPhase.VERIFY, "核验详情…")
            verifyAll(todo)
        }
        if (c.cancelled) throw Cancelled()
        commit()
    }

    // ---- SCAN ---------------------------------------------------------------

    /** 扫描目录：`sort_type=2` 与 `sort_type=1` 并集。 */
    private fun scanCatalog(): LinkedHashMap<Long, Candidate> {
        val out = LinkedHashMap<Long, Candidate>()
        // 2 是主档（翻页正常）；1 是另一档排序（实测只有 1 页），放后面扫
        for (sort in intArrayOf(2, 1)) {
            var pn = 1
            var emptyStreak = 0
            var pages = 0
            val failedPages = ArrayList<Int>()
            val limit = if (sort == 1) 3 else 500
            while (pn <= limit) {
                if (!c.checkpoint()) throw Cancelled()
                if (c.cancelled) throw Cancelled()
                val r = EndpointPool.get(pagePath(sort, pn), abort = { c.stopped || c.cancelled })
                if (r == null) {
                    // 单页失败：记下来，末尾重试；先继续
                    emptyStreak++
                    failedPages.add(pn)
                    c.note("目录第 $pn 页失败，稍后重试")
                    if (emptyStreak >= 8) break
                    pn++
                    continue
                }
                if (r.throttled) {
                    onThrottled()
                    continue
                }
                if (r.http !in 200..299 || r.code != 0) {
                    emptyStreak++
                    if (emptyStreak >= 8) break
                    pn++
                    continue
                }
                val arr = runCatching {
                    JSONObject(r.body).optJSONObject("data")?.optJSONArray("list")
                }.getOrNull()
                if (arr == null || arr.length() == 0) {
                    emptyStreak++
                    if (emptyStreak >= 8) break
                    pn++
                    continue
                }
                emptyStreak = 0
                pages++
                var added = 0
                for ((id, name) in SkinMallPolicy.entries(arr)) {
                    if (out.put(id, Candidate(id, name, "catalog")) == null) added++
                }
                c.note("扫描目录 sort=$sort pn=$pn · 已收 ${out.size} 条")
                c.noteScan(out.size)
                // 一页全是重复 → 说明已经绕回，停
                if (added == 0) break
                pn++
            }
            // 失败页重试一轮：分页有空洞，单页失败不代表后面没数据
            for (p in failedPages.take(10)) {
                if (!c.checkpoint()) throw Cancelled()
                val r = EndpointPool.get(pagePath(sort, p), abort = { c.stopped || c.cancelled }) ?: continue
                if (r.throttled) {
                    onThrottled()
                    continue
                }
                if (r.http !in 200..299 || r.code != 0) continue
                val arr = runCatching {
                    JSONObject(r.body).optJSONObject("data")?.optJSONArray("list")
                }.getOrNull() ?: continue
                var added = 0
                for ((id, name) in SkinMallPolicy.entries(arr)) {
                    if (out.put(id, Candidate(id, name, "catalog")) == null) added++
                }
                if (added > 0) c.note("重试第 $p 页：+$added")
            }
            Logger.i("roam", "sync: scan sort=$sort pages=$pages failed=${failedPages.size} got=${out.size}")
        }
        c.note("目录扫描完成：${out.size} 条")
        return out
    }

    private fun pagePath(sort: Int, pn: Int): String = buildString {
        append("/x/garb/v2/mall/partition/item/list?part_id=6&group_id=0&sort_type=")
        append(sort)
        append("&pn=").append(pn).append("&ps=20&offset_info=&user_info=")
        append(URLEncoder.encode("{}", "UTF-8"))
    }

    // ---- DIFF ---------------------------------------------------------------

    /**
     * 候选 = 在线目录 ∪ 现有库（含下架）。
     *
     * - 7 天内确认过空壳的跳过；
     * - 增量模式：7 天内核验过的跳过；
     * - 全量模式：全部进 todo。
     */
    private fun buildTodo(catalog: LinkedHashMap<Long, Candidate>): List<Long> {
        val now = System.currentTimeMillis()
        val old = legacyAll()
        val rejected = SkinLibraryStore.rejected(ctx)
        val out = ArrayList<Long>(catalog.size + old.size)
        var skipped = 0

        fun consider(id: Long, e: SkinLibraryStore.Entry?) {
            val rejectAt = rejected[id]
            if (rejectAt != null && now - rejectAt <= SkinLibraryStore.REJECT_TTL_MS) {
                skipped++
                return
            }
            if (c.mode == SyncMode.INCREMENTAL && e != null && e.verifiedAt > 0L &&
                now - e.verifiedAt <= SkinLibraryStore.VERIFY_TTL_MS
            ) {
                skipped++
                return
            }
            out.add(id)
        }

        for ((id, _) in catalog) consider(id, old[id])
        for ((id, e) in old) {
            if (!catalog.containsKey(id)) consider(id, e)
        }
        c.skip(skipped)
        c.note("候选 ${catalog.size + old.size} 条 · 需核验 ${out.size} · 跳过 $skipped")
        Logger.i("roam", "sync: diff todo=${out.size} skipped=$skipped catalog=${catalog.size} old=${old.size}")
        return out
    }

    /** 现有库（新库不存在时用旧双源，避免第一次拉取丢历史条目）。 */
    private fun legacyAll(): LinkedHashMap<Long, SkinLibraryStore.Entry> {
        val out = LinkedHashMap<Long, SkinLibraryStore.Entry>()
        val f = SkinLibraryStore.file(ctx)
        if (f.isFile) {
            for (e in SkinLibraryStore.all(ctx)) out[e.id] = e
            return out
        }
        for (m in SkinMall.cached()) {
            out[m.id] = SkinLibraryStore.Entry(m.id, m.name, source = "preset")
        }
        for (item in SkinIndex.all(ctx)) {
            val cover = item.props.optString("image_cover")
            val old = out[item.id]
            out[item.id] = SkinLibraryStore.Entry(
                id = item.id,
                name = item.name.ifBlank { old?.name ?: "item_${item.id}" },
                cover = cover,
                source = "legacy",
            )
        }
        return out
    }

    // ---- VERIFY -------------------------------------------------------------

    /**
     * 3 个 worker 并发，但全局受 [EndpointPool] 的三入口令牌桶约束（约 2.7 QPS 上限，
     * 且分散到三个 IP 段）。每个 worker 处理一条，暂停/停止在取任务前检查。
     */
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
                        Logger.w("roam", "sync: verify crash id=$id ${e.javaClass.simpleName}")
                        c.markFailed()
                        c.tick(id, "")
                    }
                }
            }, "bilinp-skin-verify-$n")
            t.isDaemon = true
            workers.add(t)
            t.start()
        }
        for (t in workers) runCatching { t.join() }
        c.note("核验结束：成功 ${c.ok} · 空壳 ${c.empty} · 失败 ${c.failed}")
    }

    /**
     * 核验一条。
     *
     * 412 时不写 journal（留待下次重试），只计入 failed —— 避免把限速误判成空壳。
     */
    private fun verifyOne(id: Long) {
        if (!c.checkpoint()) throw Cancelled()
        var r = EndpointPool.get(detailPath(id), abort = { c.stopped || c.cancelled })
        if (r != null && r.throttled) {
            onThrottled()
            c.markFailed()
            c.tick(id, "")
            return
        }
        if (r == null) {
            // 网络失败：重试一次（EndpointPool 会自动换入口）
            if (!c.checkpoint()) throw Cancelled()
            r = EndpointPool.get(detailPath(id), abort = { c.stopped || c.cancelled })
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
        var kind = GarbDetailPolicy.classify(data)
        // 空结果退避复核两次：412 期间会返回假空（code=0, data={}）
        var round = 0
        while (kind == GarbDetailPolicy.Kind.EMPTY && round < 2) {
            round++
            if (!sleepInterruptible(if (round == 1) 800L else 1_600L)) throw Cancelled()
            val again = EndpointPool.get(detailPath(id), abort = { c.stopped || c.cancelled })
            if (again != null && again.throttled) {
                onThrottled()
                c.markFailed()
                c.tick(id, "")
                return
            }
            val d2 = again?.let { runCatching { JSONObject(it.body).optJSONObject("data") }.getOrNull() }
            if (d2 != null) {
                kind = GarbDetailPolicy.classify(d2)
                if (kind != GarbDetailPolicy.Kind.EMPTY) {
                    record(id, d2, kind)
                    return
                }
            }
        }
        if (kind == GarbDetailPolicy.Kind.EMPTY) {
            c.markEmpty()
            SyncStore.appendJournal(ctx, "skin", JournalEntry(id = id, ok = false, kind = "empty"))
            c.tick(id, "")
            return
        }
        record(id, data, kind)
    }

    private fun record(id: Long, data: JSONObject, kind: GarbDetailPolicy.Kind) {
        val name = GarbDetailPolicy.nameOf(data)
        val suit = GarbDetailPolicy.suitItemsOf(data)
        val props = data.optJSONObject("properties")
            ?: suit?.optJSONArray("skin")?.optJSONObject(0)?.optJSONObject("properties")
        val parts = when {
            suit != null && suit.length() > 0 -> suit.keys().asSequence().joinToString(",")
            kind == GarbDetailPolicy.Kind.SINGLE -> "skin"
            else -> ""
        }
        val cover = props?.optString("image_cover").orEmpty().ifBlank { data.optString("image_cover") }
        val pkg = props?.optString("package_url").orEmpty().startsWith("http")
        val detailKind = if (kind == GarbDetailPolicy.Kind.SUIT) "suit" else "single"
        SyncStore.appendJournal(
            ctx, "skin",
            JournalEntry(
                id = id, ok = true, name = name, cover = cover, parts = parts,
                hasPkg = pkg, kind = detailKind,
            ),
        )
        // 部件索引在 commit 时批量写：逐条写会把整个索引重写几千次
        c.markOk()
        c.tick(id, name)
    }

    private fun detailPath(id: Long): String = "/x/garb/v2/mall/suit/detail?item_id=$id"

    // ---- COMMIT -------------------------------------------------------------

    private fun commit() {
        if (c.cancelled) throw Cancelled()
        c.enter(SyncPhase.COMMIT, "提交结果…")
        val journal = SyncStore.readJournal(ctx, "skin")
        val old = legacyAll()
        val out = LinkedHashMap<Long, SkinLibraryStore.Entry>(old)
        var added = 0
        var updated = 0
        var removed = 0
        val now = System.currentTimeMillis()
        for ((id, e) in journal) {
            if (!e.ok) {
                if (out.remove(id) != null) removed++
                continue
            }
            val prev = out[id]
            val entry = SkinLibraryStore.Entry(
                id = id,
                name = e.name.ifBlank { prev?.name ?: "item_$id" },
                cover = e.cover.ifBlank { prev?.cover.orEmpty() },
                parts = e.parts.ifBlank { prev?.parts.orEmpty() },
                verifiedAt = if (e.at > 0) e.at else now,
                kind = e.kind,
                hasPkg = e.hasPkg,
                source = "catalog",
            )
            if (prev == null) added++ else updated++
            out[id] = entry
        }
        val ok = SkinLibraryStore.write(ctx, out.values.toList())
        if (!ok) {
            c.enter(SyncPhase.FAILED, "索引写入失败（空间或权限问题）")
            return
        }
        // 空壳黑名单：只保留本次确认的 + 未过期的
        val rejected = HashMap<Long, Long>()
        for ((id, at) in SkinLibraryStore.rejected(ctx)) {
            if (now - at <= SkinLibraryStore.REJECT_TTL_MS) rejected[id] = at
        }
        for ((id, e) in journal) if (!e.ok) rejected[id] = if (e.at > 0) e.at else now
        SkinLibraryStore.writeRejected(ctx, rejected)
        // 部件索引一次落盘（筛选页不用再抓一轮详情）
        val partsMap = journal.filter { it.value.ok && it.value.parts.isNotBlank() }
            .mapValues { it.value.parts }
        if (partsMap.isNotEmpty()) runCatching { PartIndex.recordPartsBatch(ctx, partsMap) }
        SkinLibraryStore.markSync(now)
        c.markAdded(added)
        c.markUpdated(updated)
        Logger.i("roam", "sync: commit total=${out.size} added=$added updated=$updated removed=$removed rejected=${rejected.size}")
        // 成功收尾：清断点
        SyncStore.clearJob(ctx, "skin")
        SkinLibraryStore.invalidate()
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
        Logger.w("roam", "sync: throttled streak=${c.throttleStreak} pool=${EndpointPool.status()}")
        if (c.throttleStreak >= 3) {
            c.note("官方限速（412），90 秒后自动继续")
            // 自动暂停 + 自动恢复：用户不需要盯着，冷却结束自己续上
            c.requestPause("官方限速（412），90 秒后自动继续", 90_000L)
            c.throttleStreak = 0
        }
        // 冷却由 EndpointPool 负责；这里只等一个可中断的短间隔，避免空转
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

    /**
     * 是否可恢复：job 文件里已经是 VERIFY/COMMIT，且 todo 存在。
     * SCAN 阶段中断不恢复（目录扫描便宜，重扫更可靠）。
     */
    private fun resumable(): List<Long>? {
        val job = SyncStore.readJob(ctx, "skin") ?: return null
        val phase = runCatching { SyncPhase.valueOf(job.optString("phase", "IDLE")) }.getOrDefault(SyncPhase.IDLE)
        if (phase != SyncPhase.VERIFY && phase != SyncPhase.COMMIT && phase != SyncPhase.PAUSED) return null
        val todo = SyncStore.readTodo(ctx, "skin")
        if (todo.isEmpty()) return null
        val journal = SyncStore.readJournal(ctx, "skin")
        c.setTotal(todo.size)
        c.presetDone(journal.size)
        Logger.i("roam", "sync: resume skin total=${todo.size} done=${journal.size}")
        return todo.filter { it !in journal }
    }
}
