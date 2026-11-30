package com.bilipnp.app.feature.roam

import org.json.JSONObject

/**
 * 无登录游客视角的评论公开性复查。
 *
 * 只用匿名设备标识 buvid3/buvid4（由 `finger/spi` 现场获取），**不读取、不转发**
 * 宿主的 SESSDATA / access_key / 任何登录 Cookie —— 这样查到的就是「其他用户能否看到」。
 *
 * 判据：`GET /x/v2/reply/detail?type&oid&root=<rpid>&next=0`
 * - `code == 0` 且 `data.root.rpid == rpid` ⇒ 游客可见（通过）；
 * - `code == 0` 但 root 为空/不匹配，或 `code == -404 / 12006` ⇒ 游客不可见；
 * - 其它 code（-352 风控、-403、-400 等）与网络异常 ⇒ RETRY，不计入任何证据。
 */
internal object GuestCommentChecker {

    enum class Result { VISIBLE, NOT_VISIBLE, RETRY }

    data class Target(
        val oid: Long,
        val type: Int,
        val rpid: Long,
        val root: Long = 0L,
    )

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val REFERER = "https://www.bilibili.com/"

    @Volatile
    private var anonymousCookie: String? = null
    private val cookieLock = Any()

    fun check(target: Target): Result {
        val cookie = anonymousCookie() ?: return Result.RETRY
        val json = getJson(detailUrl(target), cookie) ?: return Result.RETRY
        return classify(json, target)
    }

    /** 纯解析：把一次 detail 回包归为三类之一（单测直接覆盖）。 */
    internal fun classify(json: JSONObject?, target: Target): Result {
        json ?: return Result.RETRY
        val code = json.optInt("code", Int.MIN_VALUE)
        if (code == 0) {
            val rootRpid = json.optJSONObject("data")
                ?.optJSONObject("root")
                ?.optLong("rpid", -1L) ?: -1L
            return if (rootRpid == target.rpid) Result.VISIBLE else Result.NOT_VISIBLE
        }
        return when (code) {
            CommentCheckPolicy.CODE_NOT_FOUND, CommentCheckPolicy.CODE_DELETED -> Result.NOT_VISIBLE
            else -> Result.RETRY
        }
    }

    internal fun detailUrl(target: Target): String =
        "https://api.bilibili.com/x/v2/reply/detail?type=${target.type}" +
            "&oid=${target.oid}&root=${target.rpid}&next=0"

    /** 现场申请匿名设备标识；失败返回 null（本次算 RETRY，不产生证据）。 */
    private fun anonymousCookie(): String? {
        anonymousCookie?.let { return it }
        synchronized(cookieLock) {
            anonymousCookie?.let { return it }
            val json = getJson("https://api.bilibili.com/x/frontend/finger/spi", cookie = "") ?: return null
            if (json.optInt("code", Int.MIN_VALUE) != 0) return null
            val data = json.optJSONObject("data") ?: return null
            val b3 = data.optString("b_3").takeIf { it.isNotBlank() } ?: return null
            val b4 = data.optString("b_4").takeIf { it.isNotBlank() } ?: return null
            // 仅匿名设备标识；不写日志、不落盘、不携带任何用户凭据。
            return "buvid3=$b3; buvid4=$b4".also { anonymousCookie = it }
        }
    }

    private fun getJson(url: String, cookie: String): JSONObject? {
        // 原生 TLS 直连，绕开宿主可能安装的全局 CookieHandler / okhttp 拦截器，
        // 保证请求里只有现场申请的匿名设备标识，绝无登录态。
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val path = (uri.rawPath ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        var socket: javax.net.ssl.SSLSocket? = null
        return runCatching {
            socket = (javax.net.ssl.SSLSocketFactory.getDefault()
                .createSocket(host, 443) as javax.net.ssl.SSLSocket).apply {
                soTimeout = 8_000
                val params = sslParameters
                params.endpointIdentificationAlgorithm = "HTTPS"
                sslParameters = params
                startHandshake()
            }
            val out = socket!!.outputStream.bufferedWriter(Charsets.UTF_8)
            out.write("GET $path HTTP/1.1\r\n")
            out.write("Host: $host\r\n")
            out.write("User-Agent: $UA\r\n")
            out.write("Referer: $REFERER\r\n")
            out.write("Accept: application/json\r\n")
            out.write("Accept-Encoding: identity\r\n")
            if (cookie.isNotEmpty()) out.write("Cookie: $cookie\r\n")
            out.write("Connection: close\r\n\r\n")
            out.flush()
            val raw = socket!!.inputStream.readBytes()
            val text = decodeHttpResponse(raw) ?: return null
            JSONObject(text)
        }.getOrNull().also {
            runCatching { socket?.close() }
        }
    }

    /** 解析 HTTP/1.1 响应：返回 body 文本；非 200 或无 body 返 null。 */
    private fun decodeHttpResponse(raw: ByteArray): String? {
        val marker = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        var split = -1
        for (i in 0..raw.size - marker.size) {
            var ok = true
            for (j in marker.indices) if (raw[i + j] != marker[j]) { ok = false; break }
            if (ok) { split = i; break }
        }
        if (split < 0) return null
        val header = String(raw, 0, split, Charsets.ISO_8859_1)
        val status = header.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: return null
        if (status != 200) return null
        val body = raw.copyOfRange(split + 4, raw.size)
        return if (header.contains("Transfer-Encoding: chunked", ignoreCase = true)) {
            decodeChunked(body)
        } else {
            String(body, Charsets.UTF_8)
        }
    }

    private fun decodeChunked(body: ByteArray): String? {
        var pos = 0
        val out = java.io.ByteArrayOutputStream()
        while (pos < body.size) {
            val lineEnd = indexOfCrLf(body, pos)
            if (lineEnd < 0) return null
            val sizeText = String(body, pos, lineEnd - pos, Charsets.ISO_8859_1)
                .substringBefore(';').trim()
            val size = sizeText.toIntOrNull(16) ?: return null
            pos = lineEnd + 2
            if (size == 0) break
            if (pos + size > body.size) return null
            out.write(body, pos, size)
            pos += size + 2
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun indexOfCrLf(data: ByteArray, from: Int): Int {
        for (i in from..data.size - 2) {
            if (data[i] == '\r'.code.toByte() && data[i + 1] == '\n'.code.toByte()) return i
        }
        return -1
    }
}
