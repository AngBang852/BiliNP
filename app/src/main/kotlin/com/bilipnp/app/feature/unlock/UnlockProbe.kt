package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL

/**
 * **直链可播性探测**（2026-11-05，为「有流量过一会儿卡死」而加）。
 *
 * ## 现象与根因
 *
 * 内置源 girigiri 返回的不是 HLS，而是**直链 .mp4**：
 * ```
 * 01$https://ana.girigirilove.com/.../SousounoFrierenCHT/01.mp4
 * HEAD → Content-Length: 295836667 (295 MB), Accept-Ranges: bytes
 * 前 128 字节 → ftyp / free / mdat ...     ← mdat 在前
 * 末 256 字节 → sgpd / roll / audta / meta / hdlr / ilst  ← moov 在**文件尾部**
 * ```
 * 也就是说这是 **非 faststart** 的 mp4（moov 在尾部）。播放器要先拿 moov 才能出画面，
 * 而 moov 在 295 MB 之后 ⇒ 只能整段下载 ⇒ 表现正是「有数据流量、过一会儿卡死」。
 *
 * ## 判据（只看前 1 KB，代价极小）
 *
 * ```
 * 前 1 KB 里 "moov" 出现在 "mdat" 之前  → faststart，可播
 * "mdat" 先出现                        → 非 faststart，跳过（换下一个源）
 * 拿不到 / 不是 mp4                      → 不拦，交给播放器
 * ```
 *
 * 只对 `.mp4` / `.m4v` 做这个判断；`.m3u8` 一律放行。
 */
internal object UnlockProbe {

    private const val TAG = "unlock.probe"
    /**
     * 探测超时。
     *
     * 2026-11-06 修：原来是 4 s，而实测这些采集站 CDN **普遍 8~12 秒**才回第一个字节，
     * 于是 `fetchHead` 一直超时 → `looksLikeHls` 恒为 false → 所有 HLS 源都被当成 mp4
     * 直链丢给播放器 → 必然播不了。放到 15 s，与 UnlockClient 对齐。
     */
    private const val TIMEOUT_MS = 15000

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

    /** 返回 true = 这个直链可以直接交给播放器；false = 会卡死，跳过。 */
    fun isDirectPlayable(url: String, referer: String?): Boolean {
        val path = url.substringBefore('?').lowercase()
        if (path.endsWith(".m3u8")) return true
        if (!path.endsWith(".mp4") && !path.endsWith(".m4v")) return true
        val head = fetchHead(url, referer) ?: return true   // 拿不到就别拦，交给播放器试
        val moov = head.indexOf("moov")
        val mdat = head.indexOf("mdat")
        if (moov >= 0 && (mdat < 0 || moov < mdat)) return true
        if (mdat >= 0 && moov < 0) {
            Logger.i(TAG, "跳过非 faststart mp4（moov 在尾部，需整段下载）")
            return false
        }
        return true
    }

    /**
     * **看内容判断是不是 HLS**（2026-11-06，为「地址里没有 m3u8 但其实还是 m3u8」而加）。
     *
     * 真机日志：`rule=乐子 tail=565ae8176d3351` —— 这个地址**没有 `.m3u8` 后缀**，
     * 所以被当成 mp4 直链直接丢给播放器，而 B 站 ijk 没有 HLS demuxer，必然播不了。
     * 但采集站确实会把播放列表挂在无后缀地址上（`/20260116/xxxx/<hash>`）。
     *
     * 判据：读前 128 字节，以 `#EXTM3U` 开头就是 HLS —— 比看后缀可靠。
     */
    fun looksLikeHls(url: String, referer: String?): Boolean {
        if (url.lowercase().contains("m3u8")) return true
        val head = fetchHead(url, referer) ?: return false
        return head.trimStart().startsWith("#EXTM3U", ignoreCase = true)
    }

    /**
     * **整链验证**：这个命中到底能不能播（2026-11-06）。
     *
     * 真机踩到的坑：13 个源里挑中一个「媒体列表能解析出 370 条分片、但第一个分片 404」的源，
     * 结果整条链路卡死。只看「搜索有没有结果、列表能不能解析」是不够的，
     * 必须真的去拉**第一个分片**。
     *
     * 判据：
     * - HLS：分享页解包 → 剥 master → 取前 2 条分片 → 逐个试几种根/Referer → 拿到字节即通过；
     * - 直链：交给 [isDirectPlayable]（mp4 看 faststart）。
     */
    fun verifyPlayable(url: String, referer: String?): Boolean {
        val real = UnlockShareResolver.unwrap(url, referer) ?: url
        if (!looksLikeHls(real, referer)) return isDirectPlayable(real, referer)
        val pl = fetchText(real, referer) ?: return false
        var text = pl
        var base = real
        repeat(3) {
            if (!text.contains("#EXT-X-STREAM-INF")) return@repeat
            val variant = firstVariant(text) ?: return@repeat
            val abs = absolutize(variant, base)
            val inner = fetchText(abs, referer) ?: return@repeat
            text = inner
            base = abs.substringBeforeLast('/', abs)
        }
        val segs = text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.contains(".m3u8") }
            .take(2).toList()
        if (segs.isEmpty()) return false
        val origin = run {
            val scheme = real.substringBefore("://", "https")
            scheme + "://" + real.substringAfter("://", "").substringBefore('/') + "/"
        }
        val masterDir = real.substringBefore('?').substringBeforeLast('/', "") + "/"
        val roots = listOf("", masterDir, origin)
        for (s in segs) {
            val abs = absolutize(s, base)
            if (fetchSome(abs, referer, roots)) return true
        }
        return false
    }

    /** 依次试「原地址 / 换根 / 换 Referer」，拿到非空字节就算成功。 */
    private fun fetchSome(seg: String, referer: String?, roots: List<String>): Boolean {
        val name = seg.substringAfterLast('/')
        val cands = LinkedHashSet<String>()
        cands.add(seg)
        for (r in roots) if (r.isNotEmpty()) cands.add(r + name)
        val refs = listOf(referer, null)
        for (u in cands) {
            for (ref in refs) {
                val b = fetchHead(u, ref)
                if (b != null && b.isNotEmpty()) return true
            }
        }
        return false
    }

    private fun fetchText(url: String, referer: String?): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
        val t = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        String(t, Charsets.UTF_8)
    }.getOrNull()

    private fun firstVariant(text: String): String? {
        var pending: String? = null
        var firstAny: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pending = line
                continue
            }
            if (pending != null) {
                if (line.startsWith("#")) continue
                if (firstAny == null) firstAny = line
                if (pending.contains("RESOLUTION=")) return line
                pending = null
            }
        }
        return firstAny
    }

    private fun absolutize(raw: String, base: String): String {
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        val scheme = base.substringBefore("://", "https")
        val authority = base.substringAfter("://", "").substringBefore('/')
        val origin = scheme + "://" + authority
        return when {
            raw.startsWith("//") -> scheme + ":" + raw
            raw.startsWith("/") -> origin + raw
            else -> base.substringBeforeLast('/', base) + "/" + raw
        }
    }

    /** 拉前 1 KB（Range 请求）；失败回退普通 GET 前 1 KB。 */
    private fun fetchHead(url: String, referer: String?): String? = runCatching {
        val u = URL(url)
        val conn = (u.openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Range", "bytes=0-1023")
            setRequestProperty("User-Agent", System.getProperty("http.agent") ?: "Mozilla/5.0")
            setRequestProperty("Referer", referer ?: "${u.protocol}://${u.host}/")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val bytes = ByteArray(1024)
            var total = 0
            conn.inputStream.use { ins ->
                while (total < bytes.size) {
                    val n = ins.read(bytes, total, bytes.size - total)
                    if (n <= 0) break
                    total += n
                }
            }
            // 只用来找 ASCII 标记（moov/mdat），直接按字节转字符串足够
            String(bytes, 0, total, Charsets.ISO_8859_1)
        } finally {
            runCatching { conn.disconnect() }
        }
    }.getOrNull()
}
