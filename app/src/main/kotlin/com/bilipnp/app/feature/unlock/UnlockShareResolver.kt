package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL

/**
 * **「分享页」解包**（2026-11-06）。
 *
 * ## 为什么要这一步
 *
 * 真机日志里乐子给出的播放入口是：
 * ```
 * https://vip1.lz-cdn5.com/share/51f3eb940fd73a19119534c063967bff
 * ```
 * 这个地址**不是流**，是一张 HTML 分享页（301 补一个 `/`，然后返回
 * `<!doctype html>` + artplayer + hls.js）。真正的播放列表写在内联脚本里：
 *
 * ```html
 * <script>
 *   var redirecturl = "http://vip.okzybo.com";
 *   var videoid = "51f3eb940fd73a19119534c063967bff";
 *   var main = "/20220402/3883_f0756678/index.m3u8?sign=327692dad5a925d3808e86f18a3a5ea6";
 *   var xml  = "/20220402/3883_f0756678/index.xml?sign=...";
 * </script>
 * ```
 *
 * 所以「地址里没有 m3u8」不是采集站给错了，而是**要再解析一层 HTML**。
 * 把 `main` 取出、按分享页的 origin 拼成绝对地址，才是真正的 m3u8。
 *
 * 实测（PC，2026-11-06）：
 * ```
 * GET https://vip1.lz-cdn5.com/20220402/3883_f0756678/index.m3u8?sign=3276...
 * → 200，96 字节，内容就是 #EXTM3U 的 master 列表
 * ```
 */
internal object UnlockShareResolver {

    private const val TAG = "unlock.share"
    private const val TIMEOUT_MS = 15000
    private const val MAX_HTML = 256 * 1024

    /** 只认这几种「播放地址变量」，按优先级排列。 */
    private val CANDIDATES = listOf(
        Regex("""var\s+main\s*=\s*["']([^"']+)["']"""),
        Regex("""url\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),
        Regex("""source\s*:\s*["']([^"']+\.m3u8[^"']*)["']"""),
        Regex("""["'](/?[^"']*?\.m3u8[^"']*)["']"""),
    )

    /**
     * 如果 [url] 是分享页，返回真正的 m3u8 地址；否则返回 null（调用方继续用原地址）。
     *
     * 判定顺序：先取内容 → 是 `#EXTM3U` 就直接回 null（本来就是列表）→
     * 是 HTML 就按正则找工作 `main` → 拼绝对地址 → **再验证一次确实是列表**才返回。
     */
    fun unwrap(url: String, referer: String?): String? {
        val body = fetchText(url, referer) ?: return null
        if (body.startsWith("#EXTM3U", ignoreCase = true)) return null
        if (!body.contains("<html", ignoreCase = true) && !body.contains("<script", ignoreCase = true)) {
            return null
        }
        val origin = originOf(url)
        for (re in CANDIDATES) {
            val m = re.find(body) ?: continue
            val raw = m.groupValues[1].trim()
            if (raw.isEmpty()) continue
            val abs = absolutize(raw, origin, url)
            if (abs == url) continue
            // 验证：真的是 HLS 列表才认
            val head = fetchText(abs, referer) ?: continue
            if (head.startsWith("#EXTM3U", ignoreCase = true)) {
                Logger.i(TAG, "share page unwrapped ok")
                return abs
            }
        }
        Logger.w(TAG, "share page but no m3u8 found")
        return null
    }

    private fun originOf(url: String): String {
        val scheme = url.substringBefore("://", "https")
        val rest = url.substringAfter("://", "")
        val host = rest.substringBefore('/')
        return "$scheme://$host"
    }

    private fun absolutize(raw: String, origin: String, base: String): String = when {
        raw.startsWith("http://") || raw.startsWith("https://") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> origin + raw
        else -> base.substringBeforeLast('/', base) + "/" + raw
    }

    private fun fetchText(url: String, referer: String?): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120 Mobile Safari/537.36",
            )
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
        val bytes = conn.inputStream.use { input ->
            val buf = ByteArray(MAX_HTML)
            var read = 0
            while (read < buf.size) {
                val n = input.read(buf, read, buf.size - read)
                if (n <= 0) break
                read += n
            }
            buf.copyOf(read)
        }
        conn.disconnect()
        String(bytes, Charsets.UTF_8)
    }.getOrNull()
}
