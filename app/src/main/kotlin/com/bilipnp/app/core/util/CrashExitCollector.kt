package com.bilipnp.app.core.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Pulls Android's per-process exit history on the next host launch.
 *
 * The Java UncaughtExceptionHandler only sees uncaught exceptions in this process. Native
 * crashes, ANRs, low-memory kills, early startup crashes and subprocess deaths never reach it.
 * ApplicationExitInfo (API 30+) provides those after the fact, including a system trace when
 * available. Entries are de-duplicated in the private crash directory and written with the
 * same header format as installCrashHandler so the existing crash-log page can display them.
 */
object CrashExitCollector {
    private const val MAX_EXITS = 20
    private const val MAX_TRACE_BYTES = 256 * 1024
    private const val FIRST_LOOKBACK_MS = 72L * 60L * 60L * 1000L
    private const val JAVA_MARKER_WINDOW_MS = 30_000L
    private val started = AtomicBoolean(false)

    fun collectAsync(ctx: Context, packageName: String) {
        if (Build.VERSION.SDK_INT < 30 || packageName.isBlank()) return
        if (!started.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext ?: ctx
        Thread({
            runCatching { collect(appCtx, packageName) }
                .onFailure { Logger.w("crash", "exit-info collector failed: ${it.javaClass.simpleName}") }
        }, "bilinp-exit-info").apply { isDaemon = true }.start()
    }

    private fun collect(ctx: Context, packageName: String) {
        val dir = Logger.crashFile()?.parentFile ?: return
        val seenFile = File(dir, "exit_seen.txt")
        val seen = runCatching {
            seenFile.readLines().filter { it.isNotBlank() }.takeLast(256).toMutableSet()
        }.getOrDefault(mutableSetOf())
        val firstRun = seen.isEmpty()
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val exits = runCatching { am.getHistoricalProcessExitReasons(packageName, 0, MAX_EXITS) }
            .getOrElse { emptyList() }
        if (exits.isEmpty()) return
        val now = System.currentTimeMillis()
        val cutoff = now - FIRST_LOOKBACK_MS
        val javaMarker = readJavaMarker(dir)
        var changed = false
        var added = 0
        // Oldest first keeps the crash file chronological (the log page reads it tail-first).
        for (info in exits.reversed()) {
            val key = "${info.timestamp}:${info.pid}:${info.reason}"
            if (!seen.add(key)) continue
            changed = true
            if (firstRun && info.timestamp < cutoff) continue
            if (!shouldRecordReason(info.reason)) continue
            if (info.reason == ApplicationExitInfo.REASON_CRASH && javaMarker != null &&
                javaMarker.first == info.pid &&
                abs(info.timestamp - javaMarker.second) <= JAVA_MARKER_WINDOW_MS) {
                // installCrashHandler already wrote this Java crash synchronously.
                continue
            }
            if (Logger.appendCrash(format(info, packageName))) added++
        }
        if (changed) {
            runCatching {
                dir.mkdirs()
                val tmp = File(dir, "exit_seen.tmp")
                tmp.writeText(seen.toList().takeLast(256).joinToString("\n"))
                if (!tmp.renameTo(seenFile)) {
                    seenFile.writeText(seen.toList().takeLast(256).joinToString("\n"))
                    tmp.delete()
                }
            }
        }
        if (added > 0) Logger.i("crash", "exit-info recorded=$added")
    }

    private fun readJavaMarker(dir: File): Pair<Int, Long>? = runCatching {
        val parts = File(dir, "last_java_crash").readText().trim().split(Regex("\\s+"))
        if (parts.size != 2) return@runCatching null
        parts[0].toInt() to parts[1].toLong()
    }.getOrNull()

    internal fun shouldRecordReason(reason: Int): Boolean = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF,
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_LOW_MEMORY,
        ApplicationExitInfo.REASON_CRASH,
        ApplicationExitInfo.REASON_CRASH_NATIVE,
        ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        ApplicationExitInfo.REASON_DEPENDENCY_DIED,
        ApplicationExitInfo.REASON_OTHER -> true
        else -> false
    }

    internal fun reasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "进程主动退出"
        ApplicationExitInfo.REASON_SIGNALED -> "信号终止"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "低内存被系统回收"
        ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native 崩溃"
        ApplicationExitInfo.REASON_ANR -> "ANR 无响应"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "进程初始化失败"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "资源使用过量"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程死亡"
        ApplicationExitInfo.REASON_OTHER -> "其他退出原因"
        else -> "未知原因"
    }

    private fun format(info: ApplicationExitInfo, packageName: String): String {
        val sb = StringBuilder()
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(info.timestamp))
        // Keep the exact header shape recognized by LogWindow.crash.
        sb.append("\n=== ").append(time).append(" · thread=系统退出记录 pid=").append(info.pid).append(" ===\n")
        sb.append("reason=").append(reasonLabel(info.reason)).append(" (").append(info.reason).append(")")
        sb.append("  process=").append(info.processName ?: packageName).append('\n')
        info.description?.takeIf { it.isNotBlank() }?.let { sb.append("description=").append(it).append('\n') }
        val trace = runCatching { readTrace(info) }.getOrNull()
        if (trace.isNullOrBlank()) {
            sb.append("〔系统未提供 trace；仅记录退出原因〕\n")
        } else {
            sb.append(trace.trimEnd()).append('\n')
        }
        return sb.toString()
    }

    private fun readTrace(info: ApplicationExitInfo): String? {
        val input = info.traceInputStream ?: return null
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            var truncated = false
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (n == 0) continue
                if (total + n > MAX_TRACE_BYTES) {
                    out.write(buf, 0, MAX_TRACE_BYTES - total)
                    total = MAX_TRACE_BYTES
                    truncated = true
                    break
                }
                out.write(buf, 0, n)
                total += n
            }
            val text = out.toByteArray().toString(Charsets.UTF_8)
            return if (truncated) text + "\n〔trace 超过 ${MAX_TRACE_BYTES / 1024} KiB，已截断〕" else text
        }
    }
}
