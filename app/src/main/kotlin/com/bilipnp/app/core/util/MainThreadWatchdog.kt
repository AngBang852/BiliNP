package com.bilipnp.app.core.util

import android.os.Looper
import android.os.SystemClock
import android.util.Log

/**
 * 主线程卡顿探针（2026-12-14）。
 *
 * ## 为什么需要它
 *
 * 「切底栏很卡」查了四轮都在猜：GXInfo 说掉帧、GPU 只占 3~5ms、
 * trace 里 p50=8.4ms 正常但偶发 `Skipped 62/128 frames`。
 * 猜不出**是哪一次分发卡住的**，必须先把它抓出来。
 *
 * ## 原理
 *
 * `Looper.setMessageLogging` 在每条消息分发前后各回调一次，只花两次
 * `uptimeMillis()`。用「开始」与「结束」的差值找出超阈值的消息；
 * 关键是**栈要在卡顿进行中抓** —— 早期版本在 `<<<<< Finished` 里取栈，
 * 那时目标消息早已返回，抓到的是探针自己的栈（真机实测白抓一轮）。
 *
 * 现在：主线程只更新两个 volatile 时间戳；后台看门狗线程每 [POLL_MS]
 * 检查一次，发现「刚开始、还没结束」且已超阈值，就 dump 主线程栈。
 * 主线程零额外开销，且栈是**当时**的，能直接指到卡住的代码。
 */
object MainThreadWatchdog {

    private const val TAG = "BiliNP-Stall"
    private const val POLL_MS = 50L

    /** 单次会话最多报多少条（避免卡死时把日志刷爆）。 */
    private const val MAX_REPORTS = 40

    @Volatile private var thresholdMs = 120L
    @Volatile private var started = false

    /** 当前正在分发的消息：开始时刻（0 = 空闲）。 */
    @Volatile private var dispatchStartAt = 0L
    @Volatile private var dispatchWhat = ""

    @Volatile private var reports = 0
    @Volatile private var countedStall = false

    fun install(threshold: Long = 120L) {
        if (started) return
        if (Looper.myLooper() != Looper.getMainLooper()) return
        started = true
        thresholdMs = threshold

        Looper.getMainLooper().setMessageLogging { line ->
            when {
                line.startsWith(">>>>> Dispatching to ") -> {
                    dispatchStartAt = SystemClock.uptimeMillis()
                    dispatchWhat = line.substringAfter("Dispatching to ", "").take(110)
                    countedStall = false
                }
                line.startsWith("<<<<< Finished to ") -> {
                    dispatchStartAt = 0L
                }
            }
        }

        Thread({
            while (true) {
                SystemClock.sleep(POLL_MS)
                if (!started) continue
                val at = dispatchStartAt
                if (at == 0L) continue
                val cost = SystemClock.uptimeMillis() - at
                if (cost < thresholdMs) continue
                // 同一条消息只报一次（但允许同一条消息「越来越慢」时继续累积钳制）
                if (countedStall) continue
                countedStall = true
                if (reports >= MAX_REPORTS) continue
                reports++
                dump(cost)
            }
        }, "bilipnp-stall-watchdog").apply { isDaemon = true }.start()

        Logger.i("lifecycle", "stall watchdog installed threshold=${threshold}ms")
    }

    private fun dump(cost: Long) {
        // 主线程栈：此刻正在跑什么，一目了然
        val frames = Looper.getMainLooper().thread.stackTrace
        val text = frames.take(28).joinToString("\n    ") { it.toString() }
        Log.w(TAG, "main-thread stall ${cost}ms #$reports target=$dispatchWhat\n    $text")
        // 落一份到模块日志（可读、可跨会话比对），只取前 14 帧 + 类名简写
        Logger.w(
            "lifecycle",
            "stall ${cost}ms #$reports target=" + dispatchWhat.take(80) + "\n    " +
                frames.take(14).joinToString("\n    ") {
                    it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber
                },
        )
    }

    /** 已报告的卡顿条数（验收时核对）。 */
    val count: Int get() = reports
}
