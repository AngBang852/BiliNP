package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 换源的 **HTTP 层**（2026-11-05）。
 *
 * 只用 `HttpURLConnection`：模块里已有同样写法（`SponsorClient`），不引第三方库。
 * 三个必须做对的点，都是踩过的坑：
 *
 * 1. **Referer 必须是源站自己** —— 绝大多数采集站/接口会校验 `Referer`，为空直接 403；
 * 2. **UA 用宿主进程的 UA** —— 空 UA 会被 CDN 当爬虫；
 * 3. **超时卡死到 3.5s** —— 与 6457 脚本一致的 `API_TIMEOUT`，否则一个死站拖垮整轮搜索。
 */
internal object UnlockClient {

    private const val TAG = "unlock.http"

    /**
     * 单请求超时。
     *
     * 实测（2026-11-05，本机直连）：这些 MacCMS 站**普遍要 8~12 秒**才回第一个字节，
     * 原来照搬脚本的 3.5 s 会让「能用的站」全部超时 —— 表现就是「只有内置那个快的站命中，
     * 其它全 miss」。现在放到 9 s，配合解析层 30 s 总预算。
     */
    private const val TIMEOUT_MS = 15000
    private const val MAX_BYTES = 4 * 1024 * 1024

    internal data class Resp(val json: JSONObject?, val latencyMs: Long, val error: String?)

    /** 按规则发一次 GET，返回 JSON（失败给 error 文案，不抛）。 */
    fun getJson(req: UnlockRequest, keyword: String, source: String): Resp {
        val (urlTemplate, query) = req.expand(keyword, source)
        val full = buildUrl(urlTemplate, query)
        val start = System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        return try {
            val u = URL(full)
            if (u.protocol !in setOf("http", "https")) {
                return Resp(null, 0, "unsupported scheme: ${u.protocol}")
            }
            conn = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = req.method.ifEmpty { "GET" }
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Referer", "${u.protocol}://${u.host}/")
                setRequestProperty("User-Agent", userAgent())
                for ((k, v) in req.headers) setRequestProperty(k, v)
            }
            val code = conn.responseCode
            val latency = System.currentTimeMillis() - start
            if (code !in 200..299) {
                return Resp(null, latency, "http $code")
            }
            val text = conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                val sb = StringBuilder()
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES) return Resp(null, latency, "body too large")
                    sb.append(String(buf, 0, n, Charsets.UTF_8))
                }
                sb.toString()
            }
            if (text.isBlank() || text.trimStart().startsWith("<")) {
                return Resp(null, latency, "not-json")
            }
            val obj = runCatching { JSONObject(text) }.getOrNull()
            Resp(obj, latency, if (obj == null) "json-parse" else null)
        } catch (e: Exception) {
            Logger.d(TAG, "request failed: ${e.javaClass.simpleName}")
            Resp(null, System.currentTimeMillis() - start, e.javaClass.simpleName)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun buildUrl(base: String, query: Map<String, String>): String {
        if (query.isEmpty()) return base
        val sb = StringBuilder(base)
        sb.append(if (base.contains('?')) '&' else '?')
        var first = true
        for ((k, v) in query) {
            if (!first) sb.append('&')
            first = false
            sb.append(URLEncoder.encode(k, "UTF-8")).append('=').append(URLEncoder.encode(v, "UTF-8"))
        }
        return sb.toString()
    }

    private fun userAgent(): String =
        runCatching { System.getProperty("http.agent") }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
}
