package com.bilipnp.app.feature.roam.sync

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONObject

/**
 * 同步任务控制器（2026-12-05）。
 *
 * 一个任务 = 一个 [SyncContext] + 一个 runner 线程。Job 只关心「扫描/核验/提交」，
 * 暂停、停止、取消、进度、journal、断点都从这里走。
 */
internal class SyncContext(
    val ctx: Context,
    val kind: String,
    val mode: SyncMode,
) {

    private val lock = Object()

    @Volatile var phase: SyncPhase = SyncPhase.IDLE
        private set

    @Volatile var done: Int = 0
    @Volatile var total: Int = 0
        private set
    @Volatile var ok: Int = 0
    @Volatile var empty: Int = 0
    @Volatile var failed: Int = 0
    @Volatile var skipped: Int = 0
    @Volatile var added: Int = 0
    @Volatile var updated: Int = 0

    @Volatile var currentId: Long = 0L
    @Volatile var currentName: String = ""
    @Volatile var message: String = ""

    /** 扫描阶段已收条目数（SCAN 时 total 还是 0，UI 用它显示「已收 N 条」）。 */
    @Volatile var scanned: Int = 0
        private set

    val startedAt: Long = System.currentTimeMillis()
    @Volatile var updatedAt: Long = startedAt

    @Volatile private var pauseRequested = false
    @Volatile private var stopRequested = false
    @Volatile private var cancelRequested = false
    @Volatile private var phaseBeforePause: SyncPhase = SyncPhase.IDLE

    /** 自动暂停（被限速）时：原因 + 自动恢复时间点（elapsedRealtime）。 */
    @Volatile var pauseReason: String = ""
        private set
    @Volatile var autoPaused: Boolean = false
        private set
    @Volatile var autoResumeAt: Long = 0L
        private set

    /** 最近完成时间戳（算速度用，最多 120 个）。 */
    private val recent = ArrayDeque<Long>()

    /** 412 连续次数（达到 3 次自动暂停）。 */
    @Volatile var throttleStreak: Int = 0

    val cancelled: Boolean get() = cancelRequested
    val stopped: Boolean get() = stopRequested

    /** Job 每轮循环调用：true = 继续，false = 停止/取消。 */
    fun checkpoint(): Boolean {
        if (stopRequested || cancelRequested) return false
        if (pauseRequested) {
            synchronized(lock) {
                if (phase != SyncPhase.PAUSED) {
                    phaseBeforePause = phase
                    phase = SyncPhase.PAUSED
                }
                persistJob(null)
                while (pauseRequested && !stopRequested && !cancelRequested) {
                    // ★ 2026-12-05：被限速触发的暂停必须能自己续上。
                    //   手动暂停不设 autoResumeAt，保持暂停直到用户点「继续」。
                    if (autoPaused && autoResumeAt > 0L && SystemClock.elapsedRealtime() >= autoResumeAt) {
                        pauseRequested = false
                        autoPaused = false
                        pauseReason = ""
                        autoResumeAt = 0L
                        phase = phaseBeforePause
                        message = "限速冷却结束，已自动继续"
                        persistJob(null)
                        notifyUser("限速冷却结束，已自动继续")
                        Logger.i("roam", "sync: auto resume kind=$kind")
                        break
                    }
                    runCatching { lock.wait(300L) }
                }
                if (phase == SyncPhase.PAUSED && !pauseRequested) phase = phaseBeforePause
            }
            if (stopRequested || cancelRequested) return false
        }
        return true
    }

    /** 用户点「暂停」。 */
    fun requestPause() = requestPause("", 0L)

    /**
     * 暂停。
     *
     * @param reason 暂停原因（自动暂停时显示给用户）
     * @param autoResumeMs >0 = 自动暂停，到点自动继续；0 = 手动暂停
     */
    fun requestPause(reason: String, autoResumeMs: Long) {
        if (!phase.busy && phase != SyncPhase.PAUSED) return
        pauseReason = reason
        autoPaused = autoResumeMs > 0L
        autoResumeAt = if (autoResumeMs > 0L) SystemClock.elapsedRealtime() + autoResumeMs else 0L
        pauseRequested = true
        if (autoPaused) {
            notifyUser(reason.ifBlank { "已自动暂停" })
            Logger.w("roam", "sync: auto pause kind=$kind reason=$reason")
        } else {
            Logger.i("roam", "sync: pause requested kind=$kind")
        }
    }

    fun requestResume() {
        if (pauseRequested) {
            pauseRequested = false
            autoPaused = false
            pauseReason = ""
            autoResumeAt = 0L
            synchronized(lock) { lock.notifyAll() }
            Logger.i("roam", "sync: resume kind=$kind")
        }
    }

    /** 「停止」：不再派发，已完成的仍会提交。 */
    fun requestStop() {
        stopRequested = true
        pauseRequested = false
        autoPaused = false
        pauseReason = ""
        autoResumeAt = 0L
        synchronized(lock) { lock.notifyAll() }
        Logger.i("roam", "sync: stop requested kind=$kind")
    }

    /** 「取消并回滚」：断开在途请求，丢弃本次 journal。 */
    fun requestCancel() {
        cancelRequested = true
        stopRequested = false
        pauseRequested = false
        autoPaused = false
        pauseReason = ""
        autoResumeAt = 0L
        synchronized(lock) { lock.notifyAll() }
        EndpointPool.cancelActive()
        Logger.i("roam", "sync: cancel requested kind=$kind")
    }

    /** `start()` 里立即置为 SCAN：避免面板抢在 runner 之前读到 IDLE。 */
    fun markStarted() {
        if (phase == SyncPhase.IDLE) phase = SyncPhase.SCAN
        updatedAt = System.currentTimeMillis()
    }

    private fun notifyUser(msg: String) {
        val app = Prefs.appContext ?: ctx.applicationContext ?: return
        runCatching {
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(app, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun enter(p: SyncPhase, msg: String = "") {
        phase = p
        if (msg.isNotBlank()) message = msg
        updatedAt = System.currentTimeMillis()
        persistJob(null)
        Logger.i("roam", "sync: phase=$p kind=$kind ${if (msg.isNotBlank()) msg else ""}")
    }

    fun setTotal(n: Int) {
        total = n
        done = 0
        updatedAt = System.currentTimeMillis()
    }

    /** 记一条完成（ok/empty/failed/skipped 由调用方先加）。 */
    fun tick(id: Long, name: String) {
        synchronized(lock) {
            done++
            currentId = id
            currentName = name
            val now = System.nanoTime() / 1_000_000L
            recent.addLast(now)
            while (recent.size > 120) recent.removeFirst()
        }
        updatedAt = System.currentTimeMillis()
        if (done % 20 == 0) persistJob(null)
    }

    fun skip(n: Int = 1) {
        synchronized(lock) { skipped += n; done += n }
    }

    /** 恢复任务时把 journal 里已完成的条目计入 done（不重复核验）。 */
    fun presetDone(n: Int) {
        synchronized(lock) {
            done = n.coerceAtLeast(0)
            skipped = n.coerceAtLeast(0)
        }
    }

    fun markOk() { synchronized(lock) { ok++ } }
    fun markEmpty() { synchronized(lock) { empty++ } }
    fun markFailed() { synchronized(lock) { failed++ } }
    fun markAdded(n: Int = 1) { synchronized(lock) { added += n } }
    fun markUpdated(n: Int = 1) { synchronized(lock) { updated += n } }

    fun note(msg: String) {
        message = msg
        updatedAt = System.currentTimeMillis()
    }

    /** 扫描阶段每收一页更新一次（SCAN 没有 total，UI 靠它给进度感）。 */
    fun noteScan(n: Int) {
        scanned = n
        updatedAt = System.currentTimeMillis()
    }

    /** 最近 30 秒平均速度（条/秒）。 */
    fun rate(): Double {
        val now = System.nanoTime() / 1_000_000L
        val window = synchronized(lock) {
            recent.filter { now - it <= 30_000L }
        }
        if (window.size < 2) return 0.0
        val span = (now - window.first()).coerceAtLeast(1L)
        return window.size * 1000.0 / span
    }

    fun snapshot(): SyncSnapshot {
        val r = rate()
        val remain = (total - done).coerceAtLeast(0)
        val eta = if (r > 0.05 && remain > 0) (remain / r).toLong() else 0L
        return SyncSnapshot(
            kind = kind,
            mode = mode,
            phase = phase,
            done = done,
            total = total,
            ok = ok,
            empty = empty,
            failed = failed,
            skipped = skipped,
            added = added,
            updated = updated,
            currentId = currentId,
            currentName = currentName,
            startedAt = startedAt,
            updatedAt = updatedAt,
            rate = r,
            etaSec = eta,
            message = message,
            pauseReason = pauseReason,
            autoPaused = autoPaused,
            autoResumeInSec = if (autoPaused && autoResumeAt > 0L) {
                ((autoResumeAt - SystemClock.elapsedRealtime()) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            },
            scanned = scanned,
            indeterminate = phase == SyncPhase.SCAN || phase == SyncPhase.DIFF,
        )
    }

    /** 写任务快照（断点续传）。[extra] 里的字段会并入。 */
    @Synchronized
    fun persistJob(extra: JSONObject?) {
        runCatching {
            val o = JSONObject()
                .put("schema", 1)
                .put("kind", kind)
                .put("mode", mode.key)
                .put("phase", phase.name)
                .put("startedAt", startedAt)
                .put("updatedAt", System.currentTimeMillis())
                .put("done", done)
                .put("total", total)
                .put("ok", ok)
                .put("empty", empty)
                .put("failed", failed)
                .put("skipped", skipped)
                .put("added", added)
                .put("updated", updated)
                .put("lastId", currentId)
                .put("message", message)
            if (extra != null) {
                for (k in extra.keys()) o.put(k, extra.opt(k))
            }
            SyncStore.writeJob(ctx, kind, o)
        }
    }
}

/**
 * 同步引擎（单例）。
 *
 * 同一时刻只允许一个任务：两个页面共用一个引擎，避免装扮 + 收藏集同时打接口
 * 把风控触发概率翻倍。已有任务时再点「拉取数据」只会打开进度面板。
 */
internal object SyncEngine {

    private const val TAG = "roam"

    @Volatile private var current: SyncContext? = null
    @Volatile private var runner: Thread? = null

    /** 任务结束后的最后一次快照（面板收起前还能显示结果）。 */
    @Volatile private var last: SyncSnapshot = SyncSnapshot()

    /** 任务结束时间（状态条用它显示 8 秒「完成/失败」，而不是直接消失）。 */
    @Volatile private var finishedAt: Long = 0L

    fun snapshot(): SyncSnapshot = current?.snapshot() ?: last

    fun finishedAt(): Long = finishedAt

    /** 进程里有任务（哪怕刚启动、phase 还没走到 SCAN）。 */
    fun hasTask(): Boolean = current != null

    fun isActive(): Boolean {
        val c = current ?: return false
        return c.phase.busy || c.phase == SyncPhase.PAUSED
    }

    fun activeKind(): String = current?.kind.orEmpty()

    /** 启动一个任务；已有任务返回 false。 */
    fun start(ctx: Context, kind: String, mode: SyncMode): Boolean {
        synchronized(this) {
            // ★ 2026-12-05：用 current != null 而不是 isActive()。
            //   Job 已经 enter(DONE) 但 runner 还没走 finally 时，isActive() 为 false，
            //   旧实现会允许第二次 start 覆盖 current；旧 runner 的 finally 再把
            //   current 清成 null —— 新任务就从状态条/面板里「自动没了」。
            if (current != null) return false
            val c = SyncContext(ctx.applicationContext ?: ctx, kind, mode)
            // ★ 2026-12-05：先置 SCAN 再起线程。否则 `showPanel()` 抢在 runner 之前
            //   读到 IDLE，会弹「没有正在进行的任务」，而任务其实已经在跑。
            c.markStarted()
            current = c
            last = c.snapshot()
            finishedAt = 0L
            val t = Thread({
                try {
                    when (kind) {
                        "skin" -> SkinSyncJob(c).run()
                        "dcard" -> DCardSyncJob(c).run()
                        else -> c.enter(SyncPhase.FAILED, "未知任务：$kind")
                    }
                } catch (e: Throwable) {
                    if (c.cancelled) {
                        // 「取消并回滚」：把索引恢复成任务开始前那一版（.bak），再清断点
                        runCatching {
                            when (kind) {
                                "skin" -> SyncStore.rollback(
                                    com.bilipnp.app.feature.roam.SkinLibraryStore.file(ctx),
                                )
                                "dcard" -> SyncStore.rollback(
                                    com.bilipnp.app.feature.roam.DCardLibraryStore.file(ctx),
                                )
                            }
                        }
                        c.enter(SyncPhase.CANCELLED, "已取消并回滚")
                        SyncStore.clearJob(ctx, kind)
                    } else {
                        c.enter(SyncPhase.FAILED, "任务异常：" + e.javaClass.simpleName)
                        Logger.w(TAG, "sync: crash kind=$kind ${e.javaClass.simpleName}: ${e.message}")
                    }
                } finally {
                    // 只清自己：防止旧 runner 把新任务的 current 清掉
                    if (current === c) {
                        current = null
                        runner = null
                    }
                    // 异常退出时 phase 可能还停在 SCAN/VERIFY：状态条会一直显示「拉取中 0%」，
                    // 但点开面板又说没有任务。这里强制收尾成 FAILED。
                    if (!c.phase.finished && !c.cancelled) {
                        c.enter(SyncPhase.FAILED, "任务意外结束（停在 " + c.phase.label + "）")
                    }
                    last = c.snapshot()
                    finishedAt = System.currentTimeMillis()
                    Logger.i(TAG, "sync: runner exit kind=$kind phase=${c.phase}")
                }
            }, "bilinp-sync-$kind")
            t.isDaemon = true
            runner = t
            t.start()
            Logger.i(TAG, "sync: start kind=$kind mode=${mode.key}")
            return true
        }
    }

    fun pause() { current?.requestPause() }
    fun resume() { current?.requestResume() }
    fun stop() { current?.requestStop() }

    /** 取消并回滚（调用方负责二次确认）。 */
    fun cancel() { current?.requestCancel() }

    /**
     * 检测「上次中断」。
     *
     * 只有当前没有活动任务、且 job 文件里的阶段是活动态时才算中断；
     * 否则每次进页面都会误弹。
     */
    fun restore(ctx: Context, kind: String): RestoreInfo? {
        if (isActive()) return null
        val o = SyncStore.readJob(ctx, kind) ?: return null
        val phase = runCatching { SyncPhase.valueOf(o.optString("phase", "IDLE")) }.getOrDefault(SyncPhase.IDLE)
        if (!phase.busy && phase != SyncPhase.PAUSED) return null
        val todo = SyncStore.readTodo(ctx, kind)
        val journal = SyncStore.readJournal(ctx, kind)
        val done = journal.size.coerceAtMost(todo.size)
        return RestoreInfo(
            kind = kind,
            mode = SyncMode.of(o.optString("mode")),
            phase = phase,
            done = done,
            total = todo.size.coerceAtLeast(o.optInt("total", 0)),
            updatedAt = o.optLong("updatedAt", 0L),
        )
    }

    /** 放弃断点（清 job/journal/todo，不动已提交的索引）。 */
    fun discardRestore(ctx: Context, kind: String) {
        SyncStore.clearJob(ctx, kind)
        Logger.i(TAG, "sync: discard restore kind=$kind")
    }
}
