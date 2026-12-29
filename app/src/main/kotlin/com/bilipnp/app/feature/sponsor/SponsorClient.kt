package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * 「空降助手」数据源客户端。
 *
 * 通过社区公开的 HTTP API 获取空降片段数据。
 * 本文件只调用公开 HTTP API，不复制任何源码。
 *
 * 契约（已按官方 API 文档核对，2026-10-13）：
 * - `GET /api/skipSegments/{sha256(BVID) 前 4 位}`
 * - 响应是**数组的数组**：`[{ videoID, segments: [...] }]`，哈希前缀会命中多个视频
 * - `segment` 单位是**秒（浮点）**，不是毫秒
 * - 必带请求头 `origin` 与 `x-ext-version`
 * - `404`（无数据）与 `429`（请求过快）是**正常语义**，不是故障
 *
 * 安全约束（技术方案 §5.2 / 风险 R16）：URL 由常量拼接，运行期再校验
 * `scheme == "https"` 且 `host` 命中白名单，且**禁止跟随重定向** ——
 * 模块代码跑在宿主进程里，宿主的 `usesCleartextTraffic=true` 对本模块同样生效，
 * 不能依赖清单文件兜底。
 */
object SponsorClient {

    /**
     * API 根 —— **运行期从 [SponsorServer] 取**（主站 → 备用 → 自定义，见该文件）。
     *
     * 2026-11-04 之前这里是 `private const val BASE = "https://bsbsb.top/api"`，
     * 主站挂了就整条功能停摆。现在每个请求都走 `base()`，失败自动换下一个节点。
     */
    private fun base(): String = SponsorServer.active() + "/api"

    /**
     * 必带请求头。官方文档要求，原「空降助手」实现**缺失**这两个头（§5.2.1 修正项 1）。
     * 具体取值服务端如何校验未经验证，此处取稳定标识。
     */
    private const val HEADER_ORIGIN = "https://bsbsb.top"
    private const val HEADER_EXT_VERSION = "bilipnp/1.0"
    private const val USER_AGENT = "bilipnp/1.0"

    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 8_000

    /** 响应体上限，防止恶意/异常响应把内存打满。 */
    private const val MAX_BODY_BYTES = 256 * 1024

    /** 同一视频两次请求之间的最小间隔，避免触发 429。 */
    private const val MIN_INTERVAL_MS = 1_000L

    @Volatile
    private var lastRequestAt = 0L

    /** 最近一次请求失败的原因（404/429 属正常语义，不记）；空 = 无失败。供「请求失败提示」消费。 */
    @Volatile
    var lastFailure: String? = null
        private set

    private fun noteFailure(reason: String?) {
        lastFailure = reason
    }

    /**
     * BVID 的 SHA256 十六进制**前 4 位**。
     *
     * ★ 这是隐私设计，不要"优化"成直接发 bvid：只发哈希前缀，服务端无法从请求反推
     * 用户在看什么（技术方案 §5.2 保留项）。
     */
    fun hashPrefix(bvid: String, chars: Int = 4): String {
        val d = MessageDigest.getInstance("SHA-256").digest(bvid.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            sb.append("0123456789abcdef"[v and 0xF])
        }
        return sb.substring(0, chars.coerceIn(4, 32))
    }

    /**
     * 拉取并解析片段。
     *
     * 任何失败（网络不可达 / TLS 失败 / 5xx / 响应被劫持 / 解析失败）都返回空列表
     * 并只记一行诊断 —— 空降是**增强功能**，绝不能因为它让宿主播放出错。
     */
    fun fetchSegments(bvid: String, cid: Long, durationMs: Long): List<SkipSegment> {
        if (bvid.isEmpty()) return emptyList()
        val prefix = runCatching { hashPrefix(bvid) }.getOrNull() ?: return emptyList()
        val url = "${base()}/skipSegments/$prefix"

        val body = get(url) ?: return emptyList()
        val list = SegmentParser.parse(body, bvid, cid, durationMs)
        // ★ 2026-12-29：原来写 `bvid=… cid=…`，被 Logger.ID_FIELD 整条脱敏成 <redacted>，
        //   真机上根本看不出请求成功没有。这里只记条数（无标识），日志页/ logcat 可直接验收。
        Logger.d("sponsor", "fetch ok n=${list.size} seg")
        return list
    }

    /**
     * URL 是否允许：scheme 合法（https，或清单里显式给出的 http 备用别名）且 host 在清单里。
     *
     * 白名单是**运行期从 [SponsorServer] 当前候选清单**算出来的，所以用户停用/新增节点后
     * 立刻生效，不需要改代码里的常量。
     */
    private fun allowedUrl(u: URL): Boolean {
        val scheme = u.protocol.lowercase()
        if (scheme != "https" && scheme != "http") return false
        val host = if (u.port > 0) "${u.host}:${u.port}" else u.host
        return host in SponsorServer.allowedHosts() && u.host.isNotEmpty()
    }

    /**
     * 带凭据的请求（POST 面）必须是 https；只有本机回环允许明文 http。
     *
     * ★ 2026-12-04 安全批1：`vote` / `setUsername` / `userInfo` 会把**私有 ID**
     *   （服务端据此鉴权的凭据）拼进查询串。原来白名单里有一个明文 http 的官方别名，
     *   一旦请求降级到那个节点，凭据就明文出站。那个节点已从
     *   [SponsorServer.OFFICIAL_BACKUPS] 移除，这里再加一道**运行期**闸：
     *   即使用户自定义了一个 http 地址，写操作也不会把凭据送到明文链路上。
     */
    private fun secureForCredentials(u: URL): Boolean {
        if (u.protocol.equals("https", true)) return true
        if (!u.protocol.equals("http", true)) return false
        return u.host.lowercase() in setOf("127.0.0.1", "localhost", "::1")
    }

    /** 单次 GET 的结果（值语义，避免多线程共用可变字段互相串扰）。 */
    private sealed class Attempt {
        /** 2xx 且是 JSON（或空体）。 */
        class Ok(val body: String) : Attempt()

        /** 正常无数据（404/429）或不该再重试的失败（4xx / 非白名单 URL）。 */
        object NoData : Attempt()

        /** 值得换节点重试的失败（5xx / 网络异常 / 非 JSON 响应 / 非法重定向）。 */
        object Retryable : Attempt()

        /** 白名单内的重定向目标（已解析为绝对 URL 并通过 https + 候选 host 校验）。 */
        class Redirect(val url: String) : Attempt()
    }

    /** 最多跟随几次重定向（主站 302 → 官方镜像；同时防重定向环）。 */
    private const val MAX_REDIRECTS = 3

    /**
     * 解析并校验重定向目标。
     *
     * ★ 2026-12-29：主站 `bsb.prts.cc` 的 `/api/skipSegments/<hash4>` 现在约 4 成请求回 302，
     *   `Location` 指向官方镜像（`bsb.liangyixiao.top` / `bsb.wufeng.site` / `mirror.yqu.moe` …）。
     *   原来 `instanceFollowRedirects=false` 且 3xx 直接当失败 → 这些请求全部变成 0 条片段。
     *   这里**不放开自动跟随**（自动跟随会把请求带去任意主机），而是手动解析 `Location`：
     *   只接受 **https（或本机回环 http）** 且 host 在 [SponsorServer.allowedHosts] 候选清单里的目标；
     *   其它一律拒绝并当失败处理（换节点或放弃）。
     *
     * @return 绝对 URL；location 为空 / 非法 / 目标不在白名单时返回 null
     */
    internal fun resolveRedirectUrl(fromUrl: String, location: String?, allowed: (URL) -> Boolean): String? {
        val raw = location?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return try {
            val target = URL(URL(fromUrl), raw)
            if (!secureForCredentials(target)) return null
            if (!allowed(target)) return null
            target.toString()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 带**自动重定向 + 自动降级**的 GET。
     *
     * - 重定向：`getOnce` 返回 [Attempt.Redirect] 时，在同一节点上跟随到白名单内的目标，最多 [MAX_REDIRECTS] 跳；
     *   跟随成功仍把**起始候选节点**记为可用（不把随机镜像钉成 active，保留服务端自己的负载均衡）。
     * - 降级：节点不可用（5xx / 网络异常 / 非 JSON / 非法重定向 / 重定向过多）时按 [SponsorServer.nextAfter]
     *   换下一个候选，最多换 [MAX_FAILOVER] 次。
     */
    private fun get(url: String): String? {
        val startBase = SponsorServer.active()
        var base = startBase
        var hops = 0
        while (true) {
            var attemptUrl = rebase(url, base)
            var redirects = 0
            var retryable = false
            while (true) {
                when (val r = getOnce(attemptUrl)) {
                    is Attempt.Ok -> {
                        SponsorServer.markOk(base)
                        return r.body
                    }
                    is Attempt.NoData -> return null
                    is Attempt.Redirect -> {
                        if (redirects >= MAX_REDIRECTS) {
                            Logger.w("sponsor", "too many redirects, give up")
                            noteFailure("redirect loop")
                            retryable = true
                        } else {
                            redirects++
                            Logger.i("sponsor", "redirect $redirects -> ${SponsorServer.hostOf(r.url)}")
                            attemptUrl = r.url
                        }
                    }
                    Attempt.Retryable -> retryable = true
                }
                if (!retryable) continue else break
            }
            if (!retryable) return null
            // 没结果：区分「正常无数据」与「节点不可用」—— 能走到这里都是后者
            val next = SponsorServer.nextAfter(base) ?: return null
            if (hops >= MAX_FAILOVER) return null
            hops++
            Logger.i("sponsor", "server failover ${SponsorServer.hostOf(base)} -> ${SponsorServer.hostOf(next)}")
            base = next
        }
    }

    /** 把 url 的协议+主机段换成 [base]（路径与查询串保持不变）。 */
    private fun rebase(url: String, base: String): String {
        val idx = url.indexOf("://")
        if (idx < 0) return url
        val rest = url.substring(idx + 3)
        val slash = rest.indexOf('/')
        if (slash < 0) return base
        return base + rest.substring(slash)
    }

    /** 最多换几个节点（备用清单现有 6 个，3 次降级 + 起始节点 = 一次请求最多试 4 个）。 */
    private const val MAX_FAILOVER = 3

    /** 单次 GET（不降级、不跟随重定向）。 */
    private fun getOnce(url: String): Attempt {
        // 限流：同一进程内串行化，避免短时间内反复触发 429。
        // ★ 2026-12-14 性能修复：原来 `Thread.sleep(wait)` 在 `synchronized(this)` **里面**，
        //   dvm_lock_sample 实测 bilipnp-video-labels 线程在这个锁上互等 100ms~4s，
        //   把整条标签拉取流水线堵成串行。改成锁外睡。
        var wait = 0L
        synchronized(this) {
            val now = System.currentTimeMillis()
            wait = MIN_INTERVAL_MS - (now - lastRequestAt)
            lastRequestAt = now + (if (wait > 0) wait else 0L)
        }
        if (wait > 0) runCatching { Thread.sleep(wait) }

        var conn: HttpURLConnection? = null
        return try {
            val u = URL(url)
            // 运行期双重校验：scheme + host 必须在**当前候选清单**里
            if (!allowedUrl(u)) {
                Logger.e("sponsor", "refuse non-whitelisted url scheme=${u.protocol} host=${u.host}")
                return Attempt.NoData
            }

            conn = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                // 禁止**自动**跟随重定向：跟随会把请求（含查询串）带到任意主机。
                // 白名单内的重定向由 get() 手动解析 Location 后跟随（见 resolveRedirectUrl）。
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("origin", HEADER_ORIGIN)
                setRequestProperty("x-ext-version", HEADER_EXT_VERSION)
            }

            val code = conn.responseCode
            when {
                code == HttpURLConnection.HTTP_OK -> {
                    val body = readCapped(conn.inputStream)
                    // ★ 9.24：已停服节点会返回 200 + 纯文本（实测 `Service unavailable`）。
                    //   原来直接交给 parser → 解析成空列表、且不换节点，表现就是
                    //   「片段永远是 0 条、标记/按钮都没有」。这里识别为非 JSON 即换节点。
                    val head = body?.trimStart()?.firstOrNull()
                    if (body == null) {
                        noteFailure(null)
                        Attempt.NoData
                    } else if (head != '[' && head != '{') {
                        Logger.w("sponsor", "node returned non-json payload, failover")
                        noteFailure("non-json body")
                        Attempt.Retryable
                    } else {
                        noteFailure(null)
                        Attempt.Ok(body)
                    }
                }
                // 404 = 该视频没有标注；429 = 请求过快。两者都是正常语义，不是故障。
                code == HttpURLConnection.HTTP_NOT_FOUND -> {
                    Logger.d("sponsor", "no data (404)")
                    noteFailure(null)
                    Attempt.NoData
                }
                code == 429 -> {
                    Logger.d("sponsor", "rate limited (429)")
                    noteFailure(null)
                    Attempt.NoData
                }
                code in 300..399 -> {
                    val target = resolveRedirectUrl(url, conn.getHeaderField("Location")) { allowedUrl(it) }
                    if (target != null) {
                        Logger.i("sponsor", "http $code -> ${SponsorServer.hostOf(target)}")
                        noteFailure(null)
                        Attempt.Redirect(target)
                    } else {
                        // 没有 Location / 目标不在候选清单 / 不是 https：拒绝跟随，按节点失败处理
                        Logger.w("sponsor", "unexpected redirect code=$code")
                        noteFailure("redirect $code")
                        Attempt.Retryable
                    }
                }
                else -> {
                    Logger.w("sponsor", "http code=$code")
                    noteFailure("HTTP $code")
                    // 5xx 之类：换节点可能就好了；4xx（除 404/429）不折腾
                    if (code >= 500) Attempt.Retryable else Attempt.NoData
                }
            }
        } catch (t: Throwable) {
            Logger.d("sponsor", "request failed: ${t.javaClass.simpleName}")
            noteFailure(t.javaClass.simpleName)
            Attempt.Retryable
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun readCapped(input: InputStream): String? = input.use { ins ->
        val out = ByteArrayOutputStream(8 * 1024)
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = ins.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_BODY_BYTES) {
                Logger.w("sponsor", "body too large, aborted")
                return null
            }
            out.write(buf, 0, n)
        }
        out.toString("UTF-8")
    }

    // ---- 批次3：提交 / 投票 / 用户名 / 贡献数据 ----

    /** 一次变更请求（提交/投票/改名）的结果。 */
    data class MutationResult(val successful: Boolean, val statusCode: Int, val message: String)

    /** 用户贡献数据（getViewsForUser + getSavedTimeForUser）。 */
    data class UserContributionStats(val viewCount: Long, val minutesSaved: Double)

    /**
     * 提交载荷（internal 纯逻辑，JVM 单测）。
     * actionType=skip/source=1 + 外层 videoID/cid/userID/segments/videoDuration/userAgent。
     */
    internal fun createSubmitPayload(
        bvid: String,
        cid: String,
        userId: String,
        category: String,
        startMs: Int,
        endMs: Int,
        durationMs: Int,
    ): JSONObject {
        val segment = JSONObject().apply {
            put("cid", cid)
            put("segment", JSONArray().put(msToSeconds(startMs)).put(msToSeconds(endMs)))
            put("UUID", SponsorIdentity.generate())
            put("category", category)
            put("actionType", "skip")
            put("source", 1)
        }
        return JSONObject().apply {
            put("videoID", bvid)
            put("cid", cid)
            put("userID", userId)
            put("segments", JSONArray().put(segment))
            put("videoDuration", msToSeconds(durationMs))
            put("userAgent", USER_AGENT)
        }
    }

    fun submitSegment(
        bvid: String,
        cid: String,
        userId: String,
        category: String,
        startMs: Int,
        endMs: Int,
        durationMs: Int,
    ): MutationResult {
        val body = createSubmitPayload(bvid, cid, userId, category, startMs, endMs, durationMs)
        return post("${base()}/skipSegments", body.toString())
    }

    fun vote(uuid: String, userId: String, type: Int): MutationResult =
        post("${base()}/voteOnSponsorTime?UUID=${urlEncode(uuid)}&userID=${urlEncode(userId)}&type=$type", null)

    fun setUsername(userId: String, username: String): MutationResult =
        post("${base()}/setUsername?userID=${urlEncode(userId)}&username=${urlEncode(username)}", null)

    /**
     * **记录跳过**（`POST /api/viewedVideoSponsorTime`，2026-10-31 补）。
     *
     * 也直接决定用户的 `viewCount` 贡献值 —— 不调的话「贡献数据」永远涨不上去。
     *
     * 语义要点：
     * - **不需要 userID**（官方参数只有 `UUID`）：这是匿名计数，不关联账号；
     * - 失败**静默**（返回 false 只进日志）：播放路径上的附属动作，绝不能因为它报错。
     */
    fun reportView(uuid: String): Boolean {
        if (uuid.isEmpty()) return false
        val body = JSONObject().put("UUID", uuid).toString()
        val r = post("${base()}/viewedVideoSponsorTime", body)
        if (!r.successful) {
            Logger.d("sponsor", "reportView failed code=${r.statusCode}")
        }
        return r.successful
    }

    /**
     * 用户公开资料（`GET /api/userInfo`，2026-10-31 补）。
     *
     * 比原来的 `getViewsForUser` + `getSavedTimeForUser` 两个接口信息量大得多：
     * 声誉 `reputation`、VIP 等级 `vip`、警告数 `warnings` + 原因 `warningReason`、
     * 片段数 `segmentCount`、被忽略的片段数 `ignoredSegmentCount`。
     *
     * ⚠ `userID` 传**私有 ID**（服务端据此鉴权），返回体里的 `userID` 是**公开 ID** ——
     * 两者不要混：本方法返回的 [UserInfo.publicId] 才可以对外展示。
     */
    data class UserInfo(
        val publicId: String,
        val userName: String,
        val reputation: Double,
        val vip: Int,
        val warnings: Int,
        val warningReason: String,
        val segmentCount: Long,
        val ignoredSegmentCount: Long,
        val viewCount: Long,
        val minutesSaved: Double,
    ) {
        /**
         * 用户名是否**真的设置过**。
         *
         * ★ 2026-11-01 关键细节：官方 API 文档写的是
         * `userName: string, // Public userID if not set`
         * —— **没设用户名时，服务端把公开 ID 当 userName 返回**。
         * 所以「用户资料里有一串字符名字」不等于「用户设过名字」，
         * 那串很可能就是 64 位公开 ID（或其截断）。
         *
         * 判定：`userName` 为空，或它等于 `publicId`（含前缀关系）⇒ 视为**未设置**。
         */
        val hasRealUserName: Boolean
            get() {
                val n = userName.trim()
                val p = publicId.trim()
                if (n.isEmpty()) return false
                if (p.isEmpty()) return true
                return !(n == p || p.startsWith(n) || n.startsWith(p))
            }
    }

    /** 404 = 该 ID 在服务端还没有记录（新用户），按「全 0」返回而不是失败。 */
    fun fetchUserInfo(userId: String): Result<UserInfo> {
        if (userId.isEmpty()) return Result.failure(IllegalStateException("empty userId"))
        val body = get("${base()}/userInfo?userID=${urlEncode(userId)}")
            ?: return Result.failure(IllegalStateException("userInfo unavailable"))
        return runCatching {
            val o = JSONObject(body)
            UserInfo(
                publicId = o.optString("userID", ""),
                userName = o.optString("userName", ""),
                reputation = o.optDouble("reputation", 0.0),
                vip = o.optInt("vip", 0),
                warnings = o.optInt("warnings", 0),
                warningReason = o.optString("warningReason", ""),
                segmentCount = o.optLong("segmentCount", 0L),
                ignoredSegmentCount = o.optLong("ignoredSegmentCount", 0L),
                viewCount = o.optLong("viewCount", 0L),
                minutesSaved = o.optDouble("minutesSaved", 0.0),
            )
        }
    }

    /**
     * **视频标签块**（`GET /api/videoLabels/<hash前4位>`，2026-11-01）。
     *
     * 与 [fetchSegments] 的差别是**极轻**（实测同一视频：82 字节 vs 5724 字节）：
     * 只返回 `videoID` + `segments[0].category`，没有时间点/UUID/投票数。
     * 它是专门为「缩略图上打个分类角标」设计的，也正因如此才能拿来做列表页标记。
     *
     * 响应：`[{"videoID":"BV...","segments":[{"cid":"...","category":"sponsor"}]}]`
     * 404 = 该前缀下没有标签（正常语义）→ 返回空块（**要缓存**，否则会反复重查）。
     */
    internal fun fetchVideoLabels(prefix: String): Map<String, String> {
        if (prefix.isEmpty()) return emptyMap()
        // ★★★ 2026-11-02 修。
        //
        // 上一版我把它改成了 `/api/skipSegments/` —— **错了**，标得太多。
        //
        // 两个接口语义完全不同：
        // - `/api/videoLabels/<prefix>` = **整片标记**：只包含 `actionType == "full"`
        //   （`segment: [0, 0]`）的视频，即「整个视频都是赞助」。**插件缩略图标签就用它**
        //   （`videoLabelRequest.ts` 直接 `GET /api/videoLabels/${prefix}`）。
        // - `/api/skipSegments/<prefix>` = **任何位置有片段**的视频。
        //
        // 真机实证（同一批空间页视频）：
        // ```
        // BV16taJ6qEGx  videoLabels=1  有 full 段 = True    ← 两边都标
        // BV1T4nd6REWN  videoLabels=0  有 full 段 = False   ← 插件不标，我错标了
        // BV1YEnv6zEM9  videoLabels=0  有 full 段 = False   ← 同上
        // ```
        // ⇒ 必须用 `videoLabels`，标签数量才与电脑端一致。
        val body = get("${base()}/videoLabels/${urlEncode(prefix)}")
        val direct = body?.let(::parseVideoLabels).orEmpty()
        if (direct.isNotEmpty()) return direct
        // ★★ 2026-12-13 补救：
        //   新主站 `bsb.prts.cc` 的 `/api/videoLabels/` **数据严重缺失**（实测同一批
        //   prefix：videoLabels=0 条，而 skipSegments=6 条）。
        //   ⇒ 空结果时回退到 `skipSegments`，但**只保留 `actionType == "full"` 的项**
        //   （`segment` 为 `[0,0]`，即「整片都是赞助」）—— 这才是 videoLabels 的语义，
        //   与插件缩略图标签口径一致，不会像 2026-11-02 那次改成 skipSegments 那样「标得太多」。
        val fallback = get("${base()}/skipSegments/${urlEncode(prefix)}") ?: return emptyMap()
        return parseFullOnly(fallback)
    }


    /**
     * 同一视频的多个整片标签里挑一个（对齐新项目 `categoryGroups.pickPreferredFullVideoCategory`）。
     *
     * 规则：**非组内标签优先**；组内标签是 `<组键>_<子项>` 形态（如 `aigc_voiceover`），
     * 只有别无选择时才用 —— 因为组内子项常被用户整体关掉，优先它会导致「明明有标注却不标」。
     */
    private fun pickPreferredCategory(cats: List<String>): String? {
        var fallback: String? = null
        for (c in cats) {
            if (c.isEmpty()) continue
            if (!c.contains('_')) return c
            if (fallback == null) fallback = c
        }
        return fallback
    }
    /** 解析 `/api/videoLabels` 响应（语义：服务端已筛成整片标记）。 */
    private fun parseVideoLabels(body: String): Map<String, String> = runCatching {
        val arr = JSONArray(body)
        val out = LinkedHashMap<String, String>()
        for (i in 0 until arr.length()) {
            val v = arr.optJSONObject(i) ?: continue
            val id = v.optString("videoID", "").trim()
            if (id.isEmpty()) continue
            val segs = v.optJSONArray("segments") ?: continue
            // ★ 2026-12-13 对齐新项目（`categoryGroups.pickPreferredFullVideoCategory`）：
            //   同一视频可能返回**多条**整片标签，旧的「只取 segments[0]」会挑到组内子项
            //   （如 `aigc_voiceover`），而那一项若被用户关掉，整个视频就不标了。
            //   新规则：**非组内标签优先**，组内标签（含 `_` 的 `<组键>_<子项>`）只作兜底。
            val cats = ArrayList<String>(segs.length())
            for (j in 0 until segs.length()) {
                segs.optJSONObject(j)?.optString("category", "").orEmpty().trim()
                    .takeIf { it.isNotEmpty() }?.let { cats.add(it) }
            }
            pickPreferredCategory(cats)?.let { out[id] = it }
        }
        out
    }.getOrElse {
        Logger.w("sponsor", "videoLabels parse failed: ${it.javaClass.simpleName}")
        emptyMap()
    }

    /**
     * 解析 `/api/skipSegments` 响应，**只保留整片标记**（`actionType == "full"`）。
     *
     * 为什么要这道过滤：skipSegments 覆盖「任何位置有片段」的视频，直接拿来当缩略图标签
     * 会把「开头有个 intro」也标成恰饭（2026-11-02 踩过）。
     */
    private fun parseFullOnly(body: String): Map<String, String> = runCatching {
        val arr = JSONArray(body)
        val out = LinkedHashMap<String, String>()
        for (i in 0 until arr.length()) {
            val v = arr.optJSONObject(i) ?: continue
            val id = v.optString("videoID", "").trim()
            if (id.isEmpty()) continue
            val segs = v.optJSONArray("segments") ?: continue
            val cats = ArrayList<String>(segs.length())
            for (j in 0 until segs.length()) {
                val s = segs.optJSONObject(j) ?: continue
                val cat = s.optString("category", "").trim()
                if (cat.isEmpty() || cat == "disabled") continue
                val full = s.optString("actionType", "").equals("full", true) ||
                    (s.optJSONArray("segment")?.let {
                        it.length() == 2 && it.optDouble(0) == 0.0 && it.optDouble(1) == 0.0
                    } ?: false)
                if (full) cats.add(cat)
            }
            pickPreferredCategory(cats)?.let { out[id] = it }
        }
        out
    }.getOrElse {
        Logger.w("sponsor", "skipSegments(full) parse failed: ${it.javaClass.simpleName}")
        emptyMap()
    }

    /**
     * **锁定分类**（`GET /api/lockCategories`，2026-11-01 第二批）。
     *
     * 服务端可以锁定某个视频的某些分类（不接受标注、也不返回片段）。
     * 拿到锁之后要**告诉用户**，否则「明明有标注却不跳」看起来像模块坏了。
     *
     * 404 = 没有锁定（正常语义），返回空列表而不是失败。
     */
    internal fun fetchLockCategories(bvid: String): List<LockCategoryPolicy.Lock> {
        if (bvid.isEmpty()) return emptyList()
        val body = get("${base()}/lockCategories?videoID=${urlEncode(bvid)}") ?: return emptyList()
        return LockCategoryPolicy.parse(body)
    }

    /** 贡献数据：任一请求失败 → Failure；404 = 无记录按 0 处理。 */
    fun fetchUserStats(userId: String): Result<UserContributionStats> {
        val encoded = urlEncode(userId)
        val views = statField("${base()}/getViewsForUser?userID=$encoded", "viewCount")
            ?: return Result.failure(IllegalStateException("views unavailable"))
        val saved = statField("${base()}/getSavedTimeForUser?userID=$encoded", "timeSaved")
            ?: return Result.failure(IllegalStateException("savedTime unavailable"))
        return Result.success(UserContributionStats(views.toLong().coerceAtLeast(0L), saved.coerceAtLeast(0.0)))
    }

    private fun statField(url: String, field: String): Double? {
        val body = get(url) ?: return null
        return runCatching { JSONObject(body).optDouble(field, 0.0) }
            .getOrElse { Logger.w("sponsor", "stat parse failed: ${it.javaClass.simpleName}"); null }
    }

    private fun post(url: String, body: String?): MutationResult {
        var conn: HttpURLConnection? = null
        return try {
            val u = URL(url)
            if (!allowedUrl(u)) {
                Logger.e("sponsor", "refuse non-whitelisted post url host=${u.host}")
                return MutationResult(false, -1, "refused url")
            }
            if (!secureForCredentials(u)) {
                Logger.e("sponsor", "refuse cleartext post host=${u.host}")
                return MutationResult(false, -1, "refused cleartext")
            }
            conn = (u.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("origin", HEADER_ORIGIN)
                setRequestProperty("x-ext-version", HEADER_EXT_VERSION)
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            MutationResult(code in 200..299, code, text.ifBlank { "HTTP $code" })
        } catch (t: Throwable) {
            MutationResult(false, -1, t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    internal fun msToSeconds(value: Int): Double =
        kotlin.math.round(value.coerceAtLeast(0) / 1000.0 * 1000.0) / 1000.0
}
