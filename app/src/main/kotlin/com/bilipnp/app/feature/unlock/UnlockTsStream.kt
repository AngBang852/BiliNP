package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.util.Logger
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 把 HLS（m3u8 + TS 分片）**边下边拼成一个连续 MPEG-TS 文件**。
 *
 * ## 为什么必须这么做（2026-11-06 实测结论）
 *
 * 拆开 B 站 APK 里的 `libijkffmpeg.so`，查 demuxer 注册名：
 * ```
 * 'hls,applehttp' : 不存在     ← HLS 解复用器**根本没编进去**
 * 'applehttp'     : 不存在
 * 'mpegts'        : 存在       ← TS 能解
 * 'mov,mp4'       : 存在
 * ```
 * （`hls` 这个字符串只出现在 HEVC 解码函数名里：`ff_hevc_hls_mvd_coding`，不是 demuxer。）
 *
 * 宿主自己播 HLS 走的是 `com.bilibili.sistersplayer.hls.Hls7Player` —— 一个 Kotlin 实现，
 * 它自己 fetch m3u8、自己拉 m4s 再喂给解码器。也就是说 **ijk 层永远不认识 `.m3u8`**，
 * 我们往 `segmentVideo` 里塞 m3u8 地址，结果只能是「一直加载」或「没画面」。
 *
 * ## 做法
 *
 * 后台线程按顺序拉每个 TS 分片，**追加写入**一个本地缓存文件；
 * 播放器请求 `http://127.0.0.1:PORT/t/<id>.ts` 时，代理从该文件按 `Range` 返回。
 * 边下边播，追上播放进度就等 —— 因为写的是同一个文件，`Range` 天然支持拖动。
 */
internal object UnlockTsStream {

    private const val TAG = "unlock.proxy"
    private const val CONNECT_MS = 15000
    private const val READ_MS = 20000

    /** 并行拉分片的线程数。 */
    private const val PREFETCH_THREADS = 4

    /** 预取窗口（同时最多几个分片在飞）。 */
    private const val PREFETCH_WINDOW = 8

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

    /** 缓存目录（应用私有）。 */
    @Volatile
    var cacheDir: File? = null

    fun attach(base: File) {
        cacheDir = File(base, "unlock-ts").apply { mkdirs() }
    }

    /** 一个正在拼流的任务。 */
    class Task(val id: Int, val source: String, val referer: String?) {
        /** 本任务内已验证可用的 (分片URL, Referer)，换源后不会串到别的源。 */
        @Volatile
        var goodCombo: Pair<String, String?>? = null

        val file: File
            get() = File(cacheDir ?: File("/data/local/tmp"), "u$id.ts")

        @Volatile
        var written: Long = 0
            private set

        @Volatile
        var finished: Boolean = false

        @Volatile
        var failed: String? = null

        /** 整集字节数预估（0 = 未知）。给 ijk 一个「文件总长」，它才会持续 Range 续拉。 */
        @Volatile
        var totalEstimate: Long = 0

        private val started = AtomicBoolean(false)
        private val raf = AtomicLong(0)

        fun start() {
            if (!started.compareAndSet(false, true)) return
            Thread({ runCatching { download() }.onFailure { failed = it.javaClass.simpleName } }, "unlock-ts-$id")
                .apply { isDaemon = true }
                .start()
        }

        private fun download() {
            runCatching { file.delete() }
            var plText = fetchText(source, referer) ?: run {
                failed = "列表拉取失败"
                finished = true
                return
            }
            var plBase = source

            // ★ 2026-11-06 修：**必须先判断 master，再解析分片**。
            //
            // 真机日志：`ts start id=2 segs=1` + `ts done bytes=14605` —— 总共才 14 KB。
            // 原因：master playlist 里唯一一行非注释就是变体地址 `2100k/hls/mixed.m3u8`，
            // 旧的 `parseSegments` 把它当成「一个分片」直接下载，于是"拼"出来的
            // 其实是那段 m3u8 文本。播放器拿到 14 KB 文本必然黑屏。
            // 现在：只要含 `#EXT-X-STREAM-INF` 就一直往下一层剥，最多 3 层。
            repeat(3) {
                if (!plText.contains("#EXT-X-STREAM-INF")) return@repeat
                val variant = firstVariant(plText) ?: return@repeat
                val abs = absolutize(variant, plBase)
                val inner = fetchText(abs, referer) ?: return@repeat
                plText = inner
                plBase = abs.substringBeforeLast('/', abs)
            }

            // 估算整集字节数（给 ijk 一个文件总长，否则它读完第一个区间就不再续拉）
            val segs = parseSegments(plText, plBase)
            totalEstimate = estimateTotal(plText, segs, plBase)
            Logger.i(TAG, "ts total~" + (totalEstimate / 1024 / 1024) + "MB est")
            if (segs.isEmpty()) {
                failed = "没有分片"
                finished = true
                return
            }
            // 诊断：404 时要能分辨「我们拼错」还是「列表本身换了根」。
            Logger.i(TAG, "plbase=" + plBase.replace('?', '_').takeLast(44))
            Logger.i(TAG, "seg0=" + segs.first().replace('?', '_').takeLast(44))

            // 有些站要求分片也带上列表那串 sign 参数（否则 403）。先按原样拉，失败再补一次。
            val signQuery = plBase.substringAfter('?', "")
            val signSuffix = if (signQuery.isEmpty() || plBase.indexOf('?') < 0) "" else "?" + signQuery
            // 分片根还有两种可能：master 所在目录、站点根。404 时依次再试。
            val originRoot = run {
                val scheme = source.substringBefore("://", "https")
                scheme + "://" + source.substringAfter("://", "").substringBefore('/') + "/"
            }
            val masterDir = source.substringBefore('?').substringBeforeLast('/', "") + "/"
            val roots = listOf("", masterDir, originRoot)
            Logger.i(TAG, "ts start id=$id segs=${segs.size}")

            // ★ 并行预取（2026-11-06）：单线程按序拉时，实测只有 ~80 KB/s，
            //   一集 200 MB 要 40 分钟，边下边播根本追不上播放进度。
            //   这里用「预取窗口 + 按序写出」：同时拉 WINDOW 个分片，写的时候仍按顺序，
            //   保证拼出来的 TS 时间轴连续，但吞吐能到 3~5 倍。
            val pool = java.util.concurrent.Executors.newFixedThreadPool(PREFETCH_THREADS) { r ->
                Thread(r, "unlock-ts-seg").apply { isDaemon = true }
            }
            try {
                file.outputStream().use { out ->
                    val pending = ArrayDeque<java.util.concurrent.Future<ByteArray?>>()
                    var next = 0
                    fun submitMore() {
                        while (next < segs.size && pending.size < PREFETCH_WINDOW) {
                            val s = segs[next++]
                            pending.addLast(pool.submit(java.util.concurrent.Callable { fetchSegFor(this, s, signSuffix, referer, roots) }))
                        }
                    }
                    submitMore()
                    while (pending.isNotEmpty()) {
                        val bytes = runCatching { pending.removeFirst().get(60, java.util.concurrent.TimeUnit.SECONDS) }
                            .getOrNull()
                        if (bytes == null || bytes.isEmpty()) {
                            failed = "分片失败 idx=" + (next - pending.size - 1)
                            Logger.w("unlock.proxy", "seg fail at idx=" + (next - pending.size - 1))
                            break
                        }
                        out.write(bytes)
                        out.flush()
                        synchronized(this) { written += bytes.size }
                        submitMore()
                    }
                }
            } finally {
                runCatching { pool.shutdownNow() }
            }
            synchronized(this) { written = file.length() }
            finished = true
            Logger.i(TAG, "ts done id=$id bytes=${file.length()} failed=$failed")
        }

        /** 等到 `pos` 字节可用（播放追上下载时用）。返回 false = 等不到。 */
        fun awaitBytes(pos: Long, timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (pos < file.length() || finished) return true
                runCatching { Thread.sleep(120) }
            }
            return false
        }

        fun readRange(start: Long, endInclusive: Long): ByteArray? = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val len = (endInclusive - start + 1).coerceAtLeast(0)
                if (len <= 0) return@use ByteArray(0)
                raf.seek(start)
                val buf = ByteArray(len.toInt())
                var read = 0
                while (read < buf.size) {
                    val n = raf.read(buf, read, buf.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == buf.size) buf else buf.copyOf(read)
            }
        }.getOrNull()
    }

    private val tasks = ConcurrentHashMap<Int, Task>()
    private var nextId = 0

    @Synchronized
    fun create(source: String, referer: String?): Task {
        val t = Task(++nextId, source, referer)
        tasks[t.id] = t
        t.start()
        return t
    }

    fun get(id: Int): Task? = tasks[id]

    fun clear() {
        tasks.values.forEach { runCatching { it.file.delete() } }
        tasks.clear()
    }

    // ---- HLS 解析 ----

    /**
     * 估算整集字节数：`#EXTINF:` 秒数求和 × 码率。
     *
     * ijk 只认「有明确总长的文件服务」：总长未知时它读完第一个区间就不再续拉，
     * 表现为「拉一次就停」。给个合理估算值即可，不需要精确。
     */
    private fun estimateTotal(playlist: String, segs: List<String>, url: String): Long {
        var seconds = 0.0
        for (line in playlist.lineSequence()) {
            val t = line.trim()
            if (!t.startsWith("#EXTINF:")) continue
            val v = t.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: continue
            seconds += v
        }
        if (seconds <= 0.0 && segs.isNotEmpty()) seconds = segs.size * 4.0
        if (seconds <= 0.0) return 0
        val bw = Regex("BANDWIDTH=(\\d+)").find(playlist)?.groupValues?.get(1)?.toLongOrNull()
            ?: Regex("(\\d{3,4})k").find(url)?.groupValues?.get(1)?.toLongOrNull()?.times(1000)
            ?: 800_000L
        return (seconds * bw / 8.0).toLong()
    }
    private fun parseSegments(playlist: String, base: String): List<String> {
        val out = ArrayList<String>()
        for (raw in playlist.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            out.add(absolutize(line, base))
        }
        return out
    }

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

    /**
     * 相对地址 → 绝对地址。
     *
     * ★ 2026-11-06 修：旧实现里 `origin` 恒为字符串 `"https:"`，于是分片若是
     * **以 `/` 开头的绝对路径**（这些站常见，如 `/20230714/26684_c692be58/1000k/hls/xxx.ts`），
     * 拼出来的就是 `https:/20230714/...` —— 缺 host，`HttpURLConnection` 直接抛异常，
     * 表现为 `ts done bytes=0 failed=分片失败`。
     */
    private fun absolutize(raw: String, base: String): String {
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        val scheme = base.substringBefore("://", "https")
        val authority = base.substringAfter("://", "").substringBefore('/')
        val origin = "$scheme://$authority"
        return when {
            raw.startsWith("//") -> "$scheme:$raw"
            raw.startsWith("/") -> origin + raw
            else -> base.substringBeforeLast('/', base) + "/" + raw
        }
    }

    private fun fetchText(url: String, referer: String?): String? = runCatching {
        val c = open(url, referer)
        val text = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        if (text.isBlank()) null else text
    }.getOrNull()

    /**
     * 拉一个分片，**多通道重试**（2026-11-06）。
     *
     * 这些 CDN 对分片请求的要求各不相同：有的要带列表那串 `?sign=`，有的要站点自己的
     * Referer，有的两者都不要。只试一种就会出现「列表拉到了、分片全 403」。
     * 这里按「原样 → 带 sign → 带 sign + 自身 origin 作 Referer → 无 Referer」依次试，
     * 全失败才放弃，每种的 status 都会写进日志。
     */
    /**
     * 拉一个分片。
     *
     * ★ 2026-11-06：**记住成功的那一组 (候选, Referer)**，之后优先用它。
     * 之前每条分片都按「4 个候选 URL × 3 个 Referer」全试一遍，一旦某个站开始超时，
     * 就变成对同一个分片连环重试，日志里刷满 `seg exc InterruptedIOException`，
     * 进度条不动 → 播放器没数据可读 → 黑屏。
     */
    private fun fetchSegFor(task: Task,
        seg: String,
        signSuffix: String,
        referer: String?,
        roots: List<String>,
    ): ByteArray? {
        val noQuery = seg.indexOf('?') < 0
        val withSign = if (signSuffix.isNotEmpty() && noQuery) seg + signSuffix else seg
        val ownOrigin = run {
            val scheme = seg.substringBefore("://", "https")
            scheme + "://" + seg.substringAfter("://", "").substringBefore('/') + "/"
        }
        val fileName = seg.substringAfterLast('/')
        val candidates = LinkedHashSet<String>()
        candidates.add(seg)
        candidates.add(withSign)
        for (root in roots) {
            if (root.isEmpty()) continue
            candidates.add(root + fileName)
            if (signSuffix.isNotEmpty()) candidates.add(root + fileName + signSuffix)
        }
        val refs = listOf(referer, ownOrigin, null)

        // 已知可用组合优先
        val known = task.goodCombo
        if (known != null) {
            val bytes = fetchBytes(known.first, known.second)
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        for (u in candidates) {
            for (ref in refs) {
                val bytes = fetchBytes(u, ref)
                if (bytes != null && bytes.isNotEmpty()) {
                    task.goodCombo = u to ref
                    return bytes
                }
            }
        }
        return null
    }

    private fun fetchBytes(url: String, referer: String?): ByteArray? {
        val c = runCatching { open(url, referer) }.getOrNull() ?: run {
            Logger.w(TAG, "seg open failed tail=" + url.takeLast(20))
            return null
        }
        return try {
            val code = c.responseCode
            if (code !in 200..299) {
                Logger.w(TAG, "seg http=$code tail=" + url.takeLast(20))
                c.disconnect()
                return null
            }
            val bytes = c.inputStream.use { it.readBytes() }
            c.disconnect()
            if (bytes.isEmpty()) Logger.w(TAG, "seg empty tail=" + url.takeLast(20))
            bytes
        } catch (e: Exception) {
            Logger.w(TAG, "seg exc " + e.javaClass.simpleName + " tail=" + url.takeLast(20))
            runCatching { c.disconnect() }
            null
        }
    }

    private fun open(url: String, referer: String?): HttpURLConnection {
        val u = URL(url)
        val c = u.openConnection() as HttpURLConnection
        c.connectTimeout = CONNECT_MS
        c.readTimeout = READ_MS
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "*/*")
        if (!referer.isNullOrBlank()) c.setRequestProperty("Referer", referer)
        return c
    }
}
