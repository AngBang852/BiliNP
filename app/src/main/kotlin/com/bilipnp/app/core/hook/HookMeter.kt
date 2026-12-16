package com.bilipnp.app.core.hook

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 两模式统一的 hook 计量（2026-12-15）。
 *
 * ## 为什么要有它
 *
 * 之前只有 Zygisk 模式有埋点（`ArtHookBridge` 自带报表），LSPosed 模式一片黑 ——
 * 于是「Zygisk 卡、LSPosed 顺」只能靠感觉说。这里把计量抽出来，两个桥都往里记，
 * **口径一致**（`own` 都扣掉调原方法的时间），才能拿同一张表对比。
 *
 * ## 口径
 *
 * - `hits`：本窗口该 hook 被触发次数；
 * - `own`：**我们自己的净开销** = 整次拦截器耗时 − 调用原方法（proceed）耗时；
 * - `peak`：单次 `own` 峰值（抓 GC/锁竞争/首次初始化这类尖刺）；
 * - `cpu%`：本窗口内所有 hook 的 `own` 合计 ÷ 窗口时长；
 * - `idle`：`own` 接近 0 的调用占比（这些 hook 只是"过一遍"→ 可以考虑不装/摘钩）。
 *
 * 只在 debug 包 + [enabled] 打开时计量（`nanoTime` ×2 + 原子递增本身有成本）。
 */
object HookMeter {

    private const val IDLE_NS = 5_000L  // 5µs 以内算"白过一遍"

    @Volatile
    var enabled: Boolean = false
        private set

    fun setEnabled(on: Boolean) {
        enabled = on
    }

    private val rows = ConcurrentHashMap<String, Row>()

    class Row(val id: String, val label: String) {
        val hits = AtomicLong(0)
        val ownNanos = AtomicLong(0)
        val backupNanos = AtomicLong(0)
        val peak = AtomicLong(0)
        val idleHits = AtomicLong(0)

        // 窗口增量游标（只在主线程刷新）
        var winHits = 0L
        var winOwn = 0L
        var winPeak = 0L
        var winIdle = 0L
    }

    private fun rowOf(id: String?, label: String): Row {
        val key = (id ?: label)
        return rows.getOrPut(key) { Row(key, label) }
    }

    /** 拦截器入口/出口。`ownNs` 必须是"扣掉 proceed 之后"的净开销。 */
    fun record(id: String?, label: String, ownNs: Long) {
        if (!enabled) return
        val r = rowOf(id, label)
        r.hits.incrementAndGet()
        r.ownNanos.addAndGet(ownNs)
        if (ownNs < IDLE_NS) r.idleHits.incrementAndGet()
        val cur = r.peak.get()
        if (ownNs > cur) r.peak.compareAndSet(cur, ownNs)
    }

    /** 取一行的 [Row]（供 Chain 记 proceed 时间用）。 */
    fun rowFor(id: String?, label: String): Row = rowOf(id, label)

    fun addBackup(id: String?, label: String, ns: Long) {
        if (!enabled) return
        rowOf(id, label).backupNanos.addAndGet(ns)
    }

    fun reportWindow(limit: Int = 20, windowMs: Long = 10_000L): String {
        if (rows.isEmpty()) return "meter: no hooks"
        var totalOwn = 0L
        var totalHits = 0L
        val snap = ArrayList<Triple<Row, Long, Long>>(rows.size)
        for (r in rows.values) {
            val h = r.hits.get()
            val o = r.ownNanos.get() - r.backupNanos.get()
            val id = r.idleHits.get()
            val dh = h - r.winHits
            val dow = o - r.winOwn
            val did = id - r.winIdle
            if (dh > 0 || dow != 0L) snap.add(Triple(r, dh, dow))
            r.winHits = h
            r.winOwn = o
            r.winIdle = id
            totalOwn += dow.coerceAtLeast(0)
            totalHits += dh
            if (dh > 0) r.winPeak = r.peak.getAndSet(0)
        }
        val pct = if (windowMs > 0) totalOwn * 100.0 / (windowMs * 1_000_000.0) else 0.0
        val sb = StringBuilder()
        sb.append("meter window: hooks=").append(rows.size)
            .append(" calls=").append(totalHits)
            .append(" own=").append(totalOwn / 1_000_000L).append("ms")
            .append(" ownPerSec=").append(totalOwn / windowMs).append("us/s")
            .append(" cpu=").append(String.format("%.2f", pct)).append('%')
        val hot = snap.filter { it.second > 0 }.sortedByDescending { it.third }.take(limit)
        for ((r, dh, dow) in hot) {
            sb.append("\n  ").append(r.label)
                .append(" n=").append(dh)
                .append(" own=").append(dow / 1_000_000L).append("ms")
                .append(" avg=").append(dow / dh / 1000L).append("us")
                .append(" peak=").append(r.winPeak / 1000L).append("us")
        }
        return sb.toString()
    }

    private val reportStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 启动周期性上报（仅调试模式）。 */
    fun startPeriodicReport() {
        if (!reportStarted.compareAndSet(false, true)) return
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val task = object : Runnable {
            override fun run() {
                runCatching {
                    if (enabled && com.bilipnp.app.core.util.DebugMode.on) {
                        com.bilipnp.app.core.util.Logger.i("hook", reportWindow())
                    }
                }
                handler.postDelayed(this, 10_000L)
            }
        }
        handler.postDelayed(task, 10_000L)
    }
}