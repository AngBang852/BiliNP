package com.bilipnp.app.ui.webui

import android.content.Context
import android.webkit.WebResourceResponse
import com.bilipnp.app.core.util.Logger
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * **WebUI 里的远程图片代理**（2026-11-13）。
 *
 * ## 事故
 *
 * 用户：「我的主题里的头像挂件缩略图显示不出来」。
 *
 * 页面侧（`index.html` 的 `node.type === 'thumb'`）是裸 `<img src="https://i0.hdslb.com/…">`，
 * 请求由 WebView 自己的网络栈发出：**没有 Referer、没有 B 站 UA**。
 * `i0.hdslb.com` 对 `/bfs/garb/item/…` 这类路径做防盗链，直接回 403 ——
 * 图片元素加载失败，页面上就是一块灰底（`.row-thumb-empty` 的底色）。
 *
 * 同一批量里「有的能显示、有的不能」也是这个原因：不同路径的防盗链策略不一样。
 * 原生渲染那条链路（`UiRenderer.fetchThumbBytes`）在 2026-11-12 已经补了 UA/Referer，
 * 但 WebUI 这条一直是裸请求。
 *
 * ## 做法
 *
 * `WebUiHost` 的 `shouldInterceptRequest` 拦下 `*.hdslb.com`（B 站图床 / 头像 / 装扮图），
 * 由模块自己**带 UA + Referer** 下载，写磁盘缓存（`cacheDir/webimg/<sha1>`，7 天），
 * 再把字节作为 `WebResourceResponse` 还给页面。
 *
 * 这样：
 * - 防盗链不再生效；
 * - 同一张图在多个页面（收藏集卡面、挂件、启动图「当前」行）复用同一份缓存，不再重复拉；
 * - 页面代码零改动，`<img>` 仍是 `<img>`。
 */
internal object WebImageProxy {

    private const val TAG = "webui"
    private const val UA = "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300"
    private const val REFERER = "https://www.bilibili.com/"
    private const val TIMEOUT_MS = 8000
    private const val MAX_BYTES = 12 * 1024 * 1024
    private const val MAX_AGE_MS = 7L * 24 * 3600 * 1000

    /** 同时最多 4 张，避免一屏 30 行把 WebView 的 IO 线程池全占满。 */
    private val gate = java.util.concurrent.Semaphore(4)

    /** 只代理 B 站图床；`bilibili.com` 的接口/页面不碰。 */
    fun shouldProxy(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "hdslb.com" || h.endsWith(".hdslb.com")
    }

    fun proxy(ctx: Context, url: String): WebResourceResponse? {
        runCatching {
            val pd = ctx.getExternalFilesDir("probe") ?: ctx.filesDir
            java.io.File(pd, "img.txt").appendText("REQ " + url.takeLast(30) + "\n")
        }
        // ★★★ 07:48 探针证明：请求到了这里（REQ 有两行），但既没有 OK 也没有 FAIL
        //   ⇒ `download()` 抛了异常，异常直接把整个 proxy() 打断（我加的 OK/FAIL 探针在它之后）。
        //   这里用 runCatching 兜住，并记录异常类型。
        val bytesRes = runCatching { readCache(ctx, url) ?: download(ctx, url) }
        bytesRes.exceptionOrNull()?.let { e ->
            runCatching {
                val pd2 = ctx.getExternalFilesDir("probe") ?: ctx.filesDir
                java.io.File(pd2, "img.txt").appendText(
                    "EX " + e.javaClass.simpleName + " " + (e.message ?: "") + "\n",
                )
            }
        }
        val bytes = bytesRes.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        return WebResourceResponse(
            mimeOf(bytes, url), null, 200, "OK",
            mapOf(
                "Cache-Control" to "public, max-age=604800",
                "Access-Control-Allow-Origin" to "*",
            ),
            ByteArrayInputStream(bytes),
        )
    }

    private fun cacheDir(ctx: Context): File =
        File(ctx.cacheDir, "webimg").apply { if (!exists()) mkdirs() }

    private fun cacheFile(ctx: Context, url: String): File =
        File(cacheDir(ctx), sha1(url) + ".bin")

    private fun readCache(ctx: Context, url: String): ByteArray? = runCatching {
        val f = cacheFile(ctx, url)
        if (!f.isFile) return null
        if (System.currentTimeMillis() - f.lastModified() > MAX_AGE_MS) return null
        f.readBytes().takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun download(ctx: Context, url: String): ByteArray? {
        gate.acquire()
        try {
            val bytes = fetch(url) ?: return null
            if (bytes.size > MAX_BYTES) return bytes
            runCatching { cacheFile(ctx, url).writeBytes(bytes) }
            Logger.i(TAG, "img proxy ${bytes.size / 1024}KB " + url.substringAfterLast('/').take(48))
            return bytes
        } finally {
            gate.release()
        }
    }

    private fun fetch(url: String): ByteArray? {
        fun once(u: String): ByteArray? = runCatching {
            val conn = (URL(u).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", REFERER)
                setRequestProperty("Accept", "image/avif,image/webp,image/png,image/*,*/*;q=0.8")
            }
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

        once(url)?.let { return it }
        // 部分老地址是 http，图床已强制 https
        if (url.startsWith("http://")) once("https://" + url.removePrefix("http://"))?.let { return it }
        return null
    }

    private fun sha1(s: String): String = runCatching {
        val md = MessageDigest.getInstance("SHA-1")
        md.digest(s.toByteArray()).joinToString("") { String.format("%02x", it.toInt() and 0xff) }
    }.getOrDefault(Integer.toHexString(s.hashCode()))

    /**
     * 按**内容魔数**判 MIME（2026-11-13）。
     *
     * 实测：套装 `image` 字段的 URL 后缀是 `.png`，内容却是 WebP
     * （item 2268 的 `…8b4d28e6….png` 解出来是 420×420 WebP）。
     * 按后缀回 `image/png` 会让 Chromium 按 PNG 解码失败 —— 缩略图又是一块灰底。
     * 这里先嗅探签名，判不出来才退回后缀。
     */
    private fun mimeOf(bytes: ByteArray, url: String): String {
        if (bytes.size >= 12) {
            val png = bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
            if (png) return "image/png"
            val riff = bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
            val webp = bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
                bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
            if (riff && webp) return "image/webp"
            if (bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte()
            ) return "image/gif"
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "image/jpeg"
            if (bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() &&
                bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()
            ) return "image/avif"
        }
        val u = url.substringBefore('?').lowercase()
        return when {
            u.endsWith(".webp") -> "image/webp"
            u.endsWith(".gif") -> "image/gif"
            u.endsWith(".avif") -> "image/avif"
            else -> "image/png"
        }
    }
}
