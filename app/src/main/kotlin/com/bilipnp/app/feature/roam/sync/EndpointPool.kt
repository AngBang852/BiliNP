package com.bilipnp.app.feature.roam.sync

import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * **多入口 + 令牌桶 + 限速熔断**（2026-12-05）。
 *
 * ## 为什么是三个域名
 *
 * 2026-12-05 实测（同一台机器、同一时刻）：
 *
 * | 域名 | DNS | `suit/detail` | 装扮目录 | 收藏集目录 |
 * |---|---|---|---|---|
 * | api.bilibili.com | 36.158.237.x / 111.48.57.x | 3179B | 一致 | 同游标同结果 |
 * | api.bilibili.cn | 111.48.166.x | 3179B | 一致 | 同游标同结果 |
 * | api.biliapi.net | 223.111.250.x / 117.169.96.x | 3179B | 一致 | 同游标同结果 |
 *
 * 三个域名解析到**不同 IP 段**，响应结构完全一致；收藏集的 `offset_info`
 * （`pool::20/41/61`）跨域通用。所以它们可以当三个独立入口分摊请求，
 * 单 IP 的压力降到 1/3，比单域硬扛更不容易触发 412。
 *
 * ## 限速口径（避免官方熔断）
 *
 * - 每个入口独立令牌桶：初始 **1.1s/条**（约 0.9 QPS），带 ±120ms 抖动；
 * - 三入口合计约 2.7 QPS，但分散在三个 IP 段；
 * - 任一入口 412：该入口冷却 **120s**、间隔升到 3s；三入口合计仍可用；
 * - 连续 412 达到 3 次由 [SyncEngine] 自动暂停（不在这里做全局判断）；
 * - 连续成功会**缓慢**加速：每 100 条成功减 50ms，下限 900ms（不再更快）；
 * - 非 412 失败：间隔 +100ms（上限 2500ms），由调用方重试一次并换入口。
 */
internal object EndpointPool {

    private const val TAG = "roam"

    /** 三个实测同构的入口。顺序 = 轮询顺序。 */
    private val HOSTS = arrayOf(
        "api.bilibili.com",
        "api.bilibili.cn",
        "api.biliapi.net",
    )

    private const val MIN_INTERVAL_MS = 900L
    private const val MAX_INTERVAL_MS = 3_000L
    private const val THROTTLE_COOLDOWN_MS = 120_000L

    private class Endpoint(val host: String) {
        /** 两条请求之间的最小间隔。 */
        @Volatile var intervalMs: Long = 1_100L

        /** 下一次可以发请求的时间（nanoTime 毫秒）。 */
        @Volatile var nextAt: Long = 0L

        /** 冷却截止时间（nanoTime 毫秒）。 */
        @Volatile var cooldownUntil: Long = 0L

        @Volatile var okStreak: Int = 0

        fun now(): Long = System.nanoTime() / 1_000_000L

        /** 取一个令牌；暂停/取消时返回 false。 */
        @Synchronized
        fun acquire(abort: () -> Boolean): Boolean {
            while (true) {
                if (abort()) return false
                val t = now()
                val cool = cooldownUntil
                if (t < cool) {
                    sleep(Math.min(cool - t, 400L))
                    continue
                }
                val slot = nextAt
                if (t >= slot) {
                    val jitter = Random.nextLong(-120L, 121L)
                    nextAt = t + intervalMs + jitter
                    return true
                }
                sleep(Math.min(slot - t, 300L))
            }
        }

        fun onOk() {
            okStreak++
            if (okStreak >= 100) {
                okStreak = 0
                intervalMs = (intervalMs - 50L).coerceAtLeast(MIN_INTERVAL_MS)
            }
        }

        fun onError() {
            intervalMs = (intervalMs + 100L).coerceAtMost(MAX_INTERVAL_MS)
        }

        fun onThrottled() {
            okStreak = 0
            intervalMs = (intervalMs + 600L).coerceAtMost(MAX_INTERVAL_MS)
            cooldownUntil = now() + THROTTLE_COOLDOWN_MS
        }

        fun inCooldown(): Boolean = now() < cooldownUntil

        fun cooldownLeftMs(): Long = (cooldownUntil - now()).coerceAtLeast(0L)
    }

    private val endpoints = HOSTS.map { Endpoint(it) }
    private val cursor = AtomicInteger(0)

    /** 当前在途连接（「取消」时直接断开，避免等 12s 超时）。 */
    @Volatile
    private var active: HttpURLConnection? = null

    data class HttpResult(
        val http: Int,
        val code: Int,
        val body: String,
        val host: String,
        val throttled: Boolean,
    )

    fun isThrottled(r: HttpResult?): Boolean = r != null && (r.throttled || r.http == 412 || r.code == -412)

    /**
     * 选一个入口：优先不在冷却的，轮询；全在冷却就选冷却最早结束的（acquire 会等）。
     */
    private fun pick(): Endpoint {
        val start = cursor.getAndIncrement()
        var best: Endpoint? = null
        for (i in endpoints.indices) {
            val ep = endpoints[(start + i) % endpoints.size]
            if (!ep.inCooldown()) return ep
            if (best == null || ep.cooldownLeftMs() < best!!.cooldownLeftMs()) best = ep
        }
        return best ?: endpoints[0]
    }

    /**
     * GET 一个路径（不带 host）。
     *
     * @param abort 返回 true = 用户取消/停止，立即放弃（不再发新请求）
     * @return null = 网络/解析失败（调用方决定是否重试）；throttled=true = 被限速
     */
    fun get(
        path: String,
        timeoutMs: Int = 12_000,
        abort: () -> Boolean = { false },
    ): HttpResult? {
        val ep = pick()
        if (!ep.acquire(abort)) return null
        if (abort()) return null
        val url = "https://${ep.host}$path"
        var conn: HttpURLConnection? = null
        return runCatching {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
                setRequestProperty("Referer", "https://www.bilibili.com/")
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Accept-Encoding", "identity")
            }
            active = conn
            val http = conn!!.responseCode
            val stream = if (http in 200..299) conn!!.inputStream else conn!!.errorStream
            val body = stream?.use { it.readBytes() }?.toString(Charsets.UTF_8).orEmpty()
            val code = runCatching { JSONObject(body).optInt("code", 0) }.getOrDefault(0)
            val throttled = http == 412 || code == -412
            if (throttled) {
                ep.onThrottled()
                Logger.w(TAG, "sync: 412 host=${ep.host} cool=${THROTTLE_COOLDOWN_MS}ms")
            } else if (http in 200..299 && code == 0) {
                ep.onOk()
            } else {
                ep.onError()
            }
            HttpResult(http, code, body, ep.host, throttled)
        }.onFailure {
            ep.onError()
            Logger.w(TAG, "sync: http fail host=${ep.host} ${it.javaClass.simpleName}")
        }.getOrNull().also {
            runCatching { conn?.disconnect() }
            active = null
        }
    }

    /** 断开在途连接（取消时调用）。 */
    fun cancelActive() {
        runCatching { active?.disconnect() }
        active = null
    }

    /** 所有入口的当前状态（日志/诊断用）。 */
    fun status(): String = endpoints.joinToString(" | ") {
        "${it.host}:${it.intervalMs}ms${if (it.inCooldown()) "/cool" + (it.cooldownLeftMs() / 1000) + "s" else ""}"
    }

    private fun sleep(ms: Long) {
        if (ms <= 0L) return
        runCatching { Thread.sleep(ms.coerceAtMost(400L)) }
    }
}
