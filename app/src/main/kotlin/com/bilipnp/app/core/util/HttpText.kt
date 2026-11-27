package com.bilipnp.app.core.util

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 极简 GET 文本抓取（用户自填解析服务器专用）。
 *
 * 与 [com.bilipnp.app.feature.sponsor.SponsorClient] 的私有 get 同源思路，但**不写死主机**：
 * 主机来自用户在设置页填的解析服务器，因此这里只做「协议 + 上限 + 不跟随重定向」三道闸，
 * 不做主机白名单（白名单在调用方按 area 校验，见 `ParseRequestPolicy`）。
 *
 * 刻意不用 OkHttp：宿主自带的那份 OkHttp 版本随宿主升级而变，反射拿它的接口在 7.4.0 上
 * 属于额外的锚点负担；`HttpURLConnection` 是平台 API，稳定且零依赖。
 */
internal object HttpText {

    const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
    const val DEFAULT_READ_TIMEOUT_MS = 8_000

    /** 单次响应上限：搜索页 JSON 通常几十 KB，2 MiB 足够且能挡住恶意大包。 */
    const val DEFAULT_MAX_BYTES = 2 * 1024 * 1024

    /** 返回响应体文本；任何失败（协议、状态码、超时、超长）都返回 null，绝不抛。 */
    fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): String? = request("GET", url, null, headers, connectTimeoutMs, readTimeoutMs, maxBytes)

    /**
     * 表单 POST（`application/x-www-form-urlencoded`），语义与 [getText] 一致：失败返 null 不抛。
     *
     * 用于「自动领取卡券及经验」这类**由本模块自己发起**的宿主后端调用（上游 `CouponAutoReceiver` 同款）。
     */
    fun postForm(
        url: String,
        fields: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): String? {
        val body = encodeForm(fields).toByteArray(Charsets.UTF_8)
        return request("POST", url, body, headers, connectTimeoutMs, readTimeoutMs, maxBytes)
    }

    /** 表单编码：键值按 `&` 拼接，值做 UTF-8 百分号编码（与 `application/x-www-form-urlencoded` 一致）。 */
    fun encodeForm(fields: Map<String, String>): String = fields.entries.joinToString("&") { (k, v) ->
        java.net.URLEncoder.encode(k, "UTF-8") + "=" + java.net.URLEncoder.encode(v, "UTF-8")
    }

    /**
     * 原样提交一段**已编码**的表单体。
     *
     * 给需要签名的接口用：签名是对「拼好的 query」整体算的，二次编码会破坏签名，
     * 所以这里不做任何转义（上游 `CouponAutoReceiver.receiveShareExperience` 也是直接发 `signQuery` 的结果）。
     */
    fun postRawForm(
        url: String,
        encodedBody: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): String? = request("POST", url, encodedBody.toByteArray(Charsets.UTF_8), headers, connectTimeoutMs, readTimeoutMs, maxBytes)

    /**
     * JSON POST（`application/json`），语义与 [getText] 一致：失败返 null 不抛。
     *
     * 用于「微软翻译」这类需要 JSON 请求体的端点（2026-10-31 字幕翻译服务商）。
     */
    fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
        maxBytes: Int = DEFAULT_MAX_BYTES,
    ): String? {
        val body = jsonBody.toByteArray(Charsets.UTF_8)
        val h = HashMap(headers)
        h["Content-Type"] = "application/json"
        return request("POST", url, body, h, connectTimeoutMs, readTimeoutMs, maxBytes)
    }

    /**
     * 补齐请求头：**只在调用方没给 `Content-Type` 时**补表单默认值。
     *
     * 抽成纯函数是为了能被 JVM 单测钉住（`HttpTextTest`）—— 这条 header 语义
     * 曾经被写错过一次（H-2），且错得很安静：请求照样发出去，只是服务端按 400 拒。
     *
     * @param hasBody 无请求体（GET）时不加 `Content-Type`，避免污染缓存键
     */
    internal fun headersWithContentType(
        headers: Map<String, String>,
        hasBody: Boolean,
    ): Map<String, String> {
        if (!hasBody) return headers
        if (headers.keys.any { it.equals("Content-Type", true) }) return headers
        return headers + ("Content-Type" to "application/x-www-form-urlencoded")
    }

    private fun request(
        method: String,
        url: String,
        body: ByteArray?,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxBytes: Int,
    ): String? {
        val conn: HttpURLConnection? = runCatching {
            val u = URL(url)
            if (!u.protocol.equals("http", true) && !u.protocol.equals("https", true)) {
                Logger.w("parse", "refuse non-http scheme=${u.protocol}")
                return null
            }
            (u.openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                // 不跟随重定向：跟随会把请求（含 access_key）带到任意主机
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", USER_AGENT)
                // ★ 2026-11-08 审核修复 H-2：调用方显式给了 Content-Type 就必须保留。
                //   旧写法在 body != null 分支里**无条件**覆盖成表单类型，于是 postJson
                //   的 `application/json` 被改写，微软翻译（Azure v3 只认 JSON 体）恒 400，
                //   parseMicrosoft 拿到 null → 字幕翻译静默退回英文。
                for ((k, v) in headersWithContentType(headers, hasBody = body != null)) {
                    setRequestProperty(k, v)
                }
                if (body != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(body.size)
                }
            }
        }.getOrElse {
            Logger.w("parse", "open failed: ${it.javaClass.simpleName}")
            null
        }

        return runCatching {
            val live = conn ?: return null
            if (body != null) live.outputStream.use { it.write(body) }
            val code = live.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                Logger.w("parse", "http code=$code host=${live.url?.host}")
                return null
            }
            readCapped(live.inputStream, maxBytes)
        }.getOrElse {
            Logger.w("parse", "request failed: ${it.javaClass.simpleName}")
            null
        }.also {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readCapped(stream: InputStream?, maxBytes: Int): String? {
        stream ?: return null
        return stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    Logger.w("parse", "response exceeds $maxBytes bytes, truncated")
                    break
                }
                out.write(buf, 0, n)
            }
            out.toByteArray().toString(Charsets.UTF_8)
        }
    }

    private const val USER_AGENT = "bilipnp/1.0 (Android)"
}
