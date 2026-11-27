package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * **本地回环代理**（2026-11-05 第二版：流式 + Range 透传）。
 *
 * ## 为什么需要
 *
 * 采集站的 m3u8 / 分片普遍校验 `Referer`，宿主播放器拉流不带我们的 Referer → 403 →
 * 一直「正在缓冲」。所以播放器拿到的是 `http://127.0.0.1:<port>/<token>/m/<id>.m3u8`，
 * 由代理带上 `Referer`/`UA` 去拉。
 *
 * **`<token>` 是每进程随机的 128 bit 前缀（2026-11-08 审核 M-1）**：旧路由把自增 id
 * 直接暴露在路径里，同机任意应用顺序枚举就能读到用户正在看的换源流。路由解析与
 * token 门禁在 [ProxyRouteParser]（纯逻辑、有单测）。
 *
 * ## 第一版为什么会「有流量然后卡死」
 *
 * 第一版 `serveBinary` 是**先把整个分片读进内存再回写**，而且不认 `Range`：
 * - 分片动辄 5~20 MB，播放器等不到首字节，就卡住；
 * - ijk 对 fMP4/大文件会发 `Range: bytes=x-`，第一版返回 200 全量 → 解析错位 → 卡死；
 * - 另外 `entries` 超过 4096 条时整表 `clear()`，正在播的分片 id 被清掉 → 404 → 卡死。
 *
 * 现在：
 * 1. **流式转发**（8 KB 边读边写，不落内存）；
 * 2. **Range 透传**（客户端 Range → 上游 Range，状态码 206 原样回，`Content-Range` 一并透传）；
 * 3. `entries` 换成访问序 LRU（8192 条，逐条淘汰，不再整表清空）；
 * 4. 统计「段成功 / 段失败」，写进菜单的「上次解析」行，便于判断是代理还是播放器的问题。
 */
internal object UnlockProxy {

    private const val TAG = "unlock.proxy"
    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 15000
    private const val MAX_ENTRIES = 8192


    /** 播放器没给明确结束位置时，一次给多少字节（2 MB）。 */
    private const val RANGE_CHUNK = 2L * 1024 * 1024
    private const val MAX_TEXT_BYTES = 1024 * 1024

    /** 请求行上限（本地端口对同机所有应用可见，不能让它把内存打满）。 */
    private const val MAX_REQUEST_LINE = 2048

    /** 请求头条数 / 总字节上限 —— 旧的 `readLine()` 循环没有上限。 */
    private const val MAX_HEADERS = 64
    private const val MAX_HEADER_BYTES = 8192

    /**
     * 并发连接上限（线程池大小）；超出直接关连接，不排队。
     *
     * 取 12 而不是更小：hls.js 会并行拉若干分片，而「TS 拼流」分支会在
     * `awaitBytes` 里最多阻塞 15 秒 —— 池太小会让正常播放自己把自己挤死。
     */
    private const val MAX_CONNECTIONS = 12

    private class Entry(
        val url: String,
        val referer: String?,
        val playlist: Boolean,
        /** >= 0 表示这是「拼好的 TS 流」，值对应 [UnlockTsStream] 的任务 id。 */
        val tsId: Int = -1,
    )

    private val entries = object : LinkedHashMap<Int, Entry>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Entry>?): Boolean =
            size > MAX_ENTRIES
    }
    private val seq = AtomicInteger(1)

    /**
     * **路径 token**（2026-11-08 审核修复 M-1）。
     *
     * 旧实现把条目 id 直接暴露在路径里（`/m/1.m3u8`），而 id 是自增整数 ——
     * 同机任意应用顺序枚举就能读到用户正在看的换源流，也能把本地代理当成
     * "带 Referer 的取址器"用。现在所有路由都带一段**每进程随机**的 128 bit 前缀，
     * 不匹配一律 404（连 404 里都不回显预期形态）。
     *
     * 边界：token 只防**盲扫枚举**，不防"拿到完整 URL 的人"——外部播放器
     * （`UnlockParsePage` 把本地地址交给第三方播放器）本来就会持有它。
     * 进程重启后 token 变更，旧地址自然失效。
     */
    private val token: String = ByteArray(16)
        .also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    /** 连接处理线程池：固定大小，替掉"每 accept 一条裸 Thread"。 */
    private val connPool = java.util.concurrent.Executors.newFixedThreadPool(MAX_CONNECTIONS) { r ->
        Thread(r, "bilipnp-unlock-conn").apply { isDaemon = true }
    }

    /** 在飞连接配额（线程数 × 2，留一点排队余量；满了直接拒，不排队）。 */
    private val connSlots = java.util.concurrent.Semaphore(MAX_CONNECTIONS * 2)

    /** 被限流拒掉的连接数（诊断用，进 `stats()`）。 */
    private val rejectCount = AtomicInteger(0)

    @Volatile
    private var port: Int = 0

    private val okCount = AtomicInteger(0)
    private val failCount = AtomicInteger(0)
    private val reqCount = AtomicInteger(0)
    private val listCount = AtomicInteger(0)

    /** master playlist 被折叠成媒体列表的次数（>0 说明源是多码率，折叠生效）。 */
    private val collapseCount = AtomicInteger(0)

    /** 上一次返回给播放器的媒体列表（前 200 字符，诊断用）。 */
    @Volatile
    private var lastServed: String = ""

    fun lastServed(): String = lastServed

    /** 给菜单看的统计：请求数（列表 / 折叠）/ 段成功 / 失败。 */
    fun stats(): String =
        "请求 " + reqCount.get() + "（列表 " + listCount.get() + "/折叠 " + collapseCount.get() +
            "）/ 段 " + okCount.get() + " / 失败 " + failCount.get() + " / 限流 " + rejectCount.get()

    fun resetStats() {
        okCount.set(0)
        reqCount.set(0)
        collapseCount.set(0)
        failCount.set(0)
        rejectCount.set(0)
    }

    @Synchronized
    fun ensureStarted(): Int? {
        if (port > 0) return port
        return runCatching {
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            port = server.localPort
            Thread({
                while (!server.isClosed) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    // ★ 2026-11-08 M-1：不再"每连接一条裸线程"（本地应用开几千个连接就能
                    //   把模块进程的线程与内存打满）。这里用固定池 + 配额：抢不到配额直接关，
                    //   不排队 —— 排队只会把内存换成"更长的内存"。
                    if (!connSlots.tryAcquire()) {
                        rejectCount.incrementAndGet()
                        runCatching { sock.close() }
                        continue
                    }
                    runCatching {
                        connPool.execute {
                            try {
                                handle(sock)
                            } finally {
                                connSlots.release()
                            }
                        }
                    }.onFailure {
                        connSlots.release()
                        runCatching { sock.close() }
                    }
                }
            }, "bilipnp-unlock-proxy").apply { isDaemon = true }.start()
            Logger.i(TAG, "proxy listening 127.0.0.1:$port token=${token.take(6)}…")
            port
        }.getOrElse {
            Logger.w(TAG, "proxy start failed: ${it.javaClass.simpleName}")
            null
        }
    }

    /**
     * 本地代理的 **token 化基地址**：`http://127.0.0.1:<port>/<token>`。
     *
     * 覆盖层构造播放页 URL 时必须用它 —— 自己拼 `http://host:port/` 会少一段 token，
     * 直接被代理判 404（这是 M-1 之后最容易踩的一处）。
     *
     * @return null = 代理没起来（调用方回退"自己造页面"）
     */
    fun origin(): String? {
        val p = ensureStarted() ?: return null
        return "http://127.0.0.1:$p/$token"
    }

    /**
     * 把远端地址映射成本地地址；失败返回 null（调用方回退直连）。
     *
     * **按 URL 后缀判断类型**（2026-11-05 修）：之前一律当「播放列表」，而内置源返回的是
     * **295 MB 的 .mp4 直链**，`fetchText` 会把整个文件读进内存 → 表现为「有流量、过一会儿卡死」。
     * 现在只有 `.m3u8` 走列表逻辑，其余一律按二进制流式转发。
     */
    fun localize(url: String, referer: String?): String? {
        val p = ensureStarted() ?: return null
        val isPlaylist = url.substringBefore('?').lowercase().endsWith(".m3u8")
        val id = register(Entry(url, referer, playlist = isPlaylist))
        return if (isPlaylist) "http://127.0.0.1:$p/$token/m/$id.m3u8"
        else "http://127.0.0.1:$p/$token/s/$id"
    }

    /**
     * 把 HLS 源映射成**一条连续的 MPEG-TS 直链**（2026-11-06）。
     *
     * 为什么不用普通 `localize`：B 站定制版 `libijkffmpeg.so` 里**没有 `hls,applehttp`
     * demuxer**（实测字符串只有 `mpegts` / `mov,mp4` / `flv`），ijk 层永远解不了 m3u8。
     * 所以这里把分片在后台拼成一个 `.ts` 文件，播放器只看到一个普通 TS 流，
     * `Range` 直接由文件提供，拖动也能用。
     */
    fun localizeTs(url: String, referer: String?, cacheDir: java.io.File): String? {
        val p = ensureStarted() ?: return null
        UnlockTsStream.attach(cacheDir)
        val task = UnlockTsStream.create(url, referer)
        val id = register(Entry(url, referer, playlist = false, tsId = task.id))
        return "http://127.0.0.1:$p/$token/t/$id.ts"
    }

    private fun register(e: Entry): Int {
        val id = seq.getAndIncrement()
        synchronized(entries) { entries[id] = e }
        return id
    }

    // ------------------------------------------------------------------ 连接处理

    private fun handle(sock: Socket) {
        runCatching {
            sock.soTimeout = READ_TIMEOUT_MS
            sock.tcpNoDelay = true
            val input = sock.getInputStream().bufferedReader()
            val requestLine = input.readLine() ?: return@runCatching
            if (requestLine.length > MAX_REQUEST_LINE) {
                writeSimple(sock, 414, "text/plain", "uri too long".toByteArray())
                return@runCatching
            }
            // 只服务 GET：取流/取页面都只需要 GET，其余方法一律 405。
            if (!requestLine.startsWith("GET ")) {
                writeSimple(sock, 405, "text/plain", "method not allowed".toByteArray())
                return@runCatching
            }
            var range: String? = null
            var headerCount = 0
            var headerBytes = 0
            while (true) {
                val line = input.readLine() ?: break
                if (line.isEmpty()) break
                headerBytes += line.length
                // ★ 2026-11-08 M-1：旧实现对 headers 循环没有任何上限，本地应用可以
                //   用一条永不结束的头把连接和内存一直挂着。
                if (++headerCount > MAX_HEADERS || headerBytes > MAX_HEADER_BYTES) {
                    writeSimple(sock, 431, "text/plain", "headers too large".toByteArray())
                    return@runCatching
                }
                if (line.startsWith("Range:", ignoreCase = true)) {
                    range = line.substringAfter(':').trim().take(64)
                }
            }
            val path = requestLine.split(' ').getOrNull(1) ?: return@runCatching

            // 路由形态：`/<token>/<route>[/<id>[.ext]]`
            //   ★ 2026-11-08 M-1：解析与 token 门禁抽到 [ProxyRouteParser]（可被 JVM 单测
            //   钉住）。旧路由（`/m/1.m3u8`）不带 token，同机任何应用都能按自增 id 枚举。
            when (val route = ProxyRouteParser.parse(path, token)) {
                ProxyRoute.Player -> {
                    serveAsset(sock, "player.html")
                    return@runCatching
                }
                ProxyRoute.HlsJs -> {
                    // player.html 里是相对路径 `src="hls.js"`
                    serveAsset(sock, "hls.min.js")
                    return@runCatching
                }
                is ProxyRoute.Media -> {
                    // 磁力相关路由已随功能一起移除（2026-11-08 收口，见 docs/阶段记录）。
                    val entry = synchronized(entries) { entries[route.id] }
                    if (entry == null) {
                        writeSimple(sock, 404, "text/plain", "not found".toByteArray())
                        return@runCatching
                    }
                    reqCount.incrementAndGet()
                    when {
                        entry.tsId >= 0 -> {
                            listCount.incrementAndGet()
                            serveTs(sock, entry.tsId, range)
                        }
                        entry.playlist -> {
                            listCount.incrementAndGet()
                            servePlaylist(sock, entry)
                        }
                        else -> serveStream(sock, entry, range)
                    }
                }
                ProxyRoute.NotFound -> {
                    failCount.incrementAndGet()
                    writeSimple(sock, 404, "text/plain", "not found".toByteArray())
                }
            }
        }.onFailure { Logger.d(TAG, "conn: ${it.javaClass.simpleName}") }
        runCatching { sock.close() }
    }

    /**
     * 返回「拼好的 TS 流」的字节区间。
     *
     * 下载线程边下边写同一个文件；播放器请求的区间超出已下载范围时，
     * 最多等 20 秒让它追上（顺序播放时基本不会等）。
     */
    private fun serveTs(sock: Socket, tsId: Int, range: String?) {
        val task = UnlockTsStream.get(tsId) ?: run {
            failCount.incrementAndGet()
            writeSimple(sock, 404, "text/plain", "ts task gone".toByteArray())
            return
        }
        var start = 0L
        if (range != null) {
            val m = Regex("""bytes=(\d+)-""").find(range)
            start = m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        }

        // ★ 2026-11-06 关键改法：**给 ijk 一个「有明确总长的文件」**。
        //
        // 前两次都死在这点上：
        //   · `Content-Range: …/*`（总长未知）→ 它读完第一个区间就不再续拉；
        //   · 200 + 无 Content-Length 的连续流 → 4 秒左右直接断开。
        // 现在按「普通文件」声明总长（用播放列表估算），它就会像播本地文件一样
        // 持续按区间续拉；数据还没下到的地方，这里挂起等（最多 15 秒）。
        val total = maxOf(task.totalEstimate, task.written).coerceAtLeast(1)
        var desiredEnd = start + RANGE_CHUNK - 1
        if (range != null) {
            val m = Regex("""bytes=(\d+)-(\d*)""").find(range)
            val explicit = m?.groupValues?.get(2)?.toLongOrNull()
            if (explicit != null && explicit > start) desiredEnd = explicit
        }
        task.awaitBytes(desiredEnd + 1, 15000)
        val realEnd = minOf(desiredEnd, task.written - 1)
        if (realEnd < start) {
            failCount.incrementAndGet()
            writeSimple(sock, 416, "text/plain", "range not ready".toByteArray())
            return
        }
        val bytes = task.readRange(start, realEnd) ?: ByteArray(0)
        val header = buildString {
            append(if (range != null) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            append("Content-Type: video/mp2t\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Content-Range: bytes ").append(start).append('-').append(realEnd)
                .append('/').append(total).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        okCount.incrementAndGet()
        runCatching {
            sock.getOutputStream().write(header.toByteArray())
            sock.getOutputStream().write(bytes)
            sock.getOutputStream().flush()
        }
    }


    /** assets 缓存（播放页与 hls.js 只有几百 KB，首次读到内存后复用）。 */
    private val assetCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    /**
     * 把模块 assets 里的播放页/脚本发给 WebView。
     *
     * 走同一个 127.0.0.1 端口，页面与 m3u8 **同源** —— 不用处理 CORS，
     * 也不受 `file://` 页面的各种限制。
     */
    private fun serveAsset(sock: Socket, name: String) {
        val bytes = assetCache.getOrPut(name) {
            // ★ 2026-11-07 修「点线路后整屏黑」：宿主进程里 `Prefs.appContext.assets`
            //   是**B 站自己的** assets，`player.html` / `hls.min.js` 在那里根本不存在
            //   ⇒ 404 ⇒ WebView 白屏/黑屏，而且不产生任何 console 输出。
            //   必须走 [ModuleAssets]（module-classloader → 模块 APK zip → packageContext 三级）。
            runCatching {
                val ctx = Prefs.appContext
                if (ctx == null) {
                    ByteArray(0)
                } else {
                    com.bilipnp.app.ui.nativeui.ModuleAssets
                        .open(ctx, name).use { it.readBytes() }
                }
            }.getOrDefault(ByteArray(0))
        }
        if (bytes.isEmpty()) {
            failCount.incrementAndGet()
            Logger.w(TAG, "asset missing: " + name)
            writeSimple(sock, 404, "text/plain", "asset missing".toByteArray())
            return
        }
        Logger.i(TAG, "asset served: " + name + " " + bytes.size + "B")
        val type = if (name.endsWith(".js")) "application/javascript" else "text/html"
        okCount.incrementAndGet()
        runCatching {
            val out = sock.getOutputStream()
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: " + type + "; charset=utf-8\r\n" +
                "Content-Length: " + bytes.size + "\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
            out.write(head.toByteArray())
            out.write(bytes)
            out.flush()
        }
    }

    private fun servePlaylist(sock: Socket, entry: Entry) {
        var text = fetchText(entry.url, entry.referer)
        if (text == null) {
            failCount.incrementAndGet()
            writeSimple(sock, 502, "text/plain", "upstream failed".toByteArray())
            return
        }
        var base = entry.url.substringBeforeLast('/', entry.url)

        // ★ 2026-11-05：**把 master playlist 折叠成媒体列表**。
        //
        // 真机现象：一次「有声音没画面」、一次「什么都没有」。原因是采集站给的是多码率
        // master（`#EXT-X-STREAM-INF` + 可选的 `#EXT-X-MEDIA:TYPE=AUDIO`），
        // 宿主播放器（ijk）对「独立音轨 rendition」支持很差 —— 挑到纯音频变体就「只有声音」，
        // 挑到不支持的变体就完全黑屏。
        //
        // 做法：遇到 master 就直接取**带 RESOLUTION 的变体**的媒体列表内容返回，
        // 让播放器永远只看到一个普通媒体列表（音视频混流的 TS 分片）。
        var collapsed = false
        if (text.contains("#EXT-X-STREAM-INF")) {
            val variant = firstVariantUri(text)
            if (variant != null) {
                val abs = absolutize(variant, base)
                val inner = fetchText(abs, entry.referer)
                if (inner != null && inner.contains("#EXTINF")) {
                    text = inner
                    base = abs.substringBeforeLast('/', abs)
                    collapsed = true
                    collapseCount.incrementAndGet()
                }
            }
        }
        if (!collapsed && text.contains("#EXT-X-STREAM-INF")) {
            // 折叠失败（变体拉不到）：**不能**把 STREAM-INF 丢掉 —— 那样播放器会把变体 URI
            // 当成分片直接解析，必然全黑。这里改为让播放器直连原始 master（不重写），
            // 至少交给它自己选码率。
            okCount.incrementAndGet()
            writeSimple(sock, 200, "application/vnd.apple.mpegurl", text.toByteArray())
            return
        }

        val sb = StringBuilder(text.length + 256)
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.isEmpty() -> sb.append('\n')
                // master 的标签在折叠后不该再出现；保险起见全部丢弃
                line.startsWith("#EXT-X-STREAM-INF") -> {}
                line.startsWith("#EXT-X-MEDIA") -> {}
                line.startsWith("#EXT-X-I-FRAME-STREAM-INF") -> {}
                line.startsWith("#") ->
                    if (line.contains("URI=\"")) sb.append(rewriteUriAttr(line, base, entry.referer)).append('\n')
                    else sb.append(line).append('\n')
                else -> sb.append(
                    childUrl(line, base, entry.referer, line.contains(".m3u8")),
                ).append('\n')
            }
        }
        okCount.incrementAndGet()
        val body = sb.toString()
        lastServed = body.take(200)
        // hls.js 从别的 origin 取列表时必须给 CORS 头
        writeSimple(sock, 200, "application/vnd.apple.mpegurl", body.toByteArray())
    }

    /**
     * 取 master playlist 里**带视频的那个变体**。
     *
     * 不能盲取第一个：master 里常混着「纯音频」变体（`#EXT-X-STREAM-INF` 只有 BANDWIDTH、
     * 没有 `RESOLUTION`），选到它就变成「有声音没画面」。
     * 判据：优先挑带 `RESOLUTION=` 的；都没有才退回第一个。
     */
    private fun firstVariantUri(text: String): String? {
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

    private fun rewriteUriAttr(line: String, base: String, referer: String?): String {
        val start = line.indexOf("URI=\"")
        if (start < 0) return line
        val end = line.indexOf('"', start + 5)
        if (end < 0) return line
        val raw = line.substring(start + 5, end)
        val abs = absolutize(raw, base)
        val local = childUrl(abs, base, referer, abs.contains(".m3u8"))
        return line.substring(0, start + 5) + local + line.substring(end)
    }

    private fun childUrl(raw: String, base: String, referer: String?, playlist: Boolean): String {
        val abs = absolutize(raw, base)
        val id = register(Entry(abs, referer, playlist))
        val p = port
        val path = if (playlist) "m" else "s"
        // ★ 必须**保留原扩展名**（2026-11-06）：上一版返回 `http://127.0.0.1:port/s/123`，
        //   没有 `.ts`/`.m4s` 后缀，宿主播放器（ijk/ffmpeg）无法判断分片容器类型，
        //   表现就是「一直加载」或「没画面」。现在按原 URL 的后缀回一个同名后缀。
        val ext = extensionOf(abs)
        return "http://127.0.0.1:$p/$token/$path/$id" + if (ext.isNotEmpty()) ".$ext" else ""
    }

    /**
     * 按扩展名给 Content-Type（2026-11-06）。
     *
     * 不能沿用上游的 `Content-Type`：这些采集站 CDN 常返回 `application/octet-stream`
     * 或干脆不回，宿主播放器据此判断容器类型失败 → 「一直加载」。
     * 分片就是 MPEG-TS，直接告诉它 `video/mp2t`。
     */
    private fun contentTypeFor(url: String): String = when (extensionOf(url)) {
        "ts", "m2ts" -> "video/mp2t"
        "m4s", "mp4", "m4v" -> "video/mp4"
        "aac", "m4a" -> "audio/mp4"
        "m3u8" -> "application/vnd.apple.mpegurl"
        else -> "application/octet-stream"
    }

    /** 取 URL 的扩展名（path 段）；没有就返回空串。 */
    private fun extensionOf(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val name = path.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return ""
        val ext = name.substring(dot + 1).lowercase()
        return if (ext.length in 1..5 && ext.all { it.isLetterOrDigit() }) ext else ""
    }

    /**
     * **流式转发**分片：不落内存、透传 Range 与 206。
     *
     * 这是「有流量但卡死」的关键修复：第一版把整个分片读完才回写，播放器等不到首字节。
     */
    private fun serveStream(sock: Socket, entry: Entry, range: String?) {
        val conn = open(entry.url, entry.referer, range)
        if (conn == null) {
            failCount.incrementAndGet()
            writeSimple(sock, 502, "text/plain", "upstream failed".toByteArray())
            return
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                failCount.incrementAndGet()
                writeSimple(sock, 502, "text/plain", "upstream $code".toByteArray())
                return
            }
            val type = contentTypeFor(entry.url)
            val len = conn.contentLengthLong
            val head = StringBuilder()
            head.append("HTTP/1.1 ").append(if (code == 206) "206 Partial Content" else "200 OK").append("\r\n")
            head.append("Content-Type: ").append(type).append("\r\n")
            if (len >= 0) head.append("Content-Length: ").append(len).append("\r\n")
            conn.getHeaderField("Content-Range")?.let { head.append("Content-Range: ").append(it).append("\r\n") }
            head.append("Accept-Ranges: bytes\r\n")
            head.append("Access-Control-Allow-Origin: *\r\n")
            head.append("Connection: close\r\n\r\n")

            val out: OutputStream = BufferedOutputStream(sock.getOutputStream(), 32 * 1024)
            out.write(head.toString().toByteArray())
            out.flush()

            // 边读边写：8 KB 缓冲，客户端断开就停
            val buf = ByteArray(8 * 1024)
            conn.inputStream.use { ins ->
                while (true) {
                    val n = runCatching { ins.read(buf) }.getOrDefault(-1)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    out.flush()
                }
            }
            okCount.incrementAndGet()
        } catch (e: Exception) {
            failCount.incrementAndGet()
            Logger.d(TAG, "stream: ${e.javaClass.simpleName}")
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    // ------------------------------------------------------------------ HTTP

    private fun open(url: String, referer: String?, range: String?): HttpURLConnection? = runCatching {
        val u = URL(url)
        (u.openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("Accept", "*/*")
            setRequestProperty("User-Agent", System.getProperty("http.agent") ?: "Mozilla/5.0")
            setRequestProperty("Referer", referer ?: "${u.protocol}://${u.host}/")
            if (!range.isNullOrBlank()) setRequestProperty("Range", range)
        }
    }.getOrNull()

    /** 拉 m3u8 文本；**上限 1 MB**，超了返回 null（防止把大文件当列表读进内存）。 */
    private fun fetchText(url: String, referer: String?): String? {
        val conn = open(url, referer, null) ?: return null
        return try {
            if (conn.responseCode !in 200..299) {
                null
            } else if (conn.contentLengthLong > MAX_TEXT_BYTES) {
                null
            } else {
                val buf = StringBuilder()
                var total = 0
                var tooBig = false
                conn.inputStream.bufferedReader().use { r ->
                    val chunk = CharArray(8192)
                    while (!tooBig) {
                        val n = r.read(chunk)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_TEXT_BYTES) {
                            tooBig = true
                            break
                        }
                        buf.appendRange(chunk, 0, n)
                    }
                }
                val text = if (tooBig) "" else buf.toString()
                if (!text.contains("#EXTM3U")) null else text
            }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun writeSimple(sock: Socket, code: Int, type: String, body: ByteArray) {
        runCatching {
            val out = BufferedOutputStream(sock.getOutputStream())
            out.write(
                ("HTTP/1.1 $code OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray(),
            )
            out.write(body)
            out.flush()
        }
    }

    private fun absolutize(raw: String, base: String): String = when {
        raw.startsWith("http://") || raw.startsWith("https://") -> raw
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> {
            val scheme = base.substringBefore("://")
            val host = base.substringAfter("://").substringBefore('/')
            "$scheme://$host$raw"
        }
        else -> base + "/" + raw
    }
}
