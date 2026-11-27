package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

/**
 * 换源播放的**注入层**（2026-11-05，第二版）。
 *
 * ## 第一版为什么「会员番剧还是播不了」
 *
 * 两个硬伤：
 * 1. 只钩了**同步** `playView(PlayViewReq)`，而播放器实际走的是**异步**
 *    `playView(PlayViewReq, MossResponseHandler)` —— 钩子根本没被调用；
 * 2. 会员集在 playurl 阶段就**直接失败**（没有流、甚至抛异常），
 *    第一版是「先拿官方 reply 再改字段」，官方 reply 本身就不存在，自然没得改。
 *
 * ## 第二版的做法
 *
 * ```
 * 同步 playView(PlayViewReq)                          → 用我们自造的 reply 覆盖返回值
 * 异步 playView(PlayViewReq, MossResponseHandler)      → 代理 handler：
 *      成功回调 → 把参数换成自造 reply 再转给原 handler
 *      失败回调 → 吞掉，改为用自造 reply 调一次成功回调
 * ```
 * 自造 reply 不再依赖官方返回值：
 * ```
 * PlayViewReply.getDefaultInstance().toBuilder()
 *   .setVideoInfo(VideoInfo.getDefaultInstance().toBuilder()
 *        .setFormat("flv").setQuality(80).setTimelength(ms)
 *        .addStreamList(Stream{ streamInfo{quality=80,format="flv",needVip=false,needLogin=false,intact=true}
 *                               segmentVideo{ segment=[ResponseUrl{url=m3u8,order=1,length=ms}] } })
 *        .build())
 *   .build()
 * ```
 *
 * v1 / v2 两套 `PlayURLMoss` 都尝试挂（7.4.0 里两个包都在，不同入口用不同版本）。
 * 每一步都 `runCatching`，失败就**原样放行**，绝不影响正常播放。
 *
 * ## 为什么 v1 / v2 必须分开构造（2026-11-06）
 *
 * 两套 moss 是**两套完全独立的 protobuf 类**，不是同一个类换个包名：
 * ```
 * com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss → v2.PlayViewReply / v2.VideoInfo
 * com.bapis.bilibili.pgc.gateway.player.v1.PlayURLMoss → v1.PlayViewReply / v1.VideoInfo
 * ```
 * 上一版 `buildReply` 把包名写死成 v2。hooks 是**按类分别挂**的，所以走 v1 的影视页面
 * 拿到的是 `v1.PlayViewReply`，而我们造出来的却是 v2 的对象；
 * v1 的 `replyBuilder.setVideoInfo(VideoInfo)` 只接受 `v1.VideoInfo`，
 * 塞 v2 实例进去抛 `IllegalArgumentException: argument type mismatch`
 * （`invokeSetter` 找不到匹配重载 → 返回 false）。
 *
 * 致命之处在于**它是静默的**：异常被 `runCatching` 吞掉，`buildFor` 返回 null，
 * 上层 `chain.proceed()` / 原 handler 原样放行 → 表现只有「已注入 0 次」，
 * 播放器照旧走官方（会员集依旧播不了），日志里看不出任何类型不匹配的痕迹。
 *
 * 因此包名必须跟着「当前 hook 到的那一个 moss 类」走：
 * `moss.name.substringBeforeLast('.') + "."`，v1 的入口用 v1 的类造，v2 的入口用 v2 的类造。
 * 默认值保留 v2，是为了不传 pkg 的旧调用点行为不变。
 */
internal object UnlockPlayInject {

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 150
    internal const val SIG = "unlock.swap_play(PlayURLMoss.playView)"

    /** v2（番剧主用）与 v1（老入口）两套都试。 */
    private val MOSS_CLASSES = listOf(
        "com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss",
        "com.bapis.bilibili.pgc.gateway.player.v1.PlayURLMoss",
    )

    private const val QUALITY = 80

    /**
     * 从「当前 hook 到的 moss 类」推出它所属的 protobuf 包名（以 `.` 结尾）。
     *
     * 不能写死 v2：`MOSS_CLASSES` 里挂了 v2 与 v1 两个 `PlayURLMoss`，
     * 两个包的 `PlayViewReply` / `VideoInfo` 是互不兼容的两套类型，
     * 用错包名构造必然 `argument type mismatch`，而异常会被吞成「静默回退官方播放」。
     */
    private fun pkgOf(moss: Class<*>): String = moss.name.substringBeforeLast('.') + "."

    /** 注入成功次数（诊断）：0 = 钩子没走到；>0 但代理 0 请求 = 播放器没用我们的流。 */
    private val injectCount = java.util.concurrent.atomic.AtomicInteger(0)

    /** 上一次 buildReply 内部失败在哪一步（静默返回 null 时也能写进诊断行）。 */
    @Volatile
    private var lastStepError: String? = null

    /**
     * **按参数类型挑 setter 重载**（2026-11-05，`构造失败` 的根因）。
     *
     * protobuf 的 Builder 对消息字段有**两个同名重载**：
     * ```
     * setVideoInfo(VideoInfo)          ← 传已 build 的实例，要用这个
     * setVideoInfo(VideoInfo.Builder)  ← 传错类型 → IllegalArgumentException: argument type mismatch
     * ```
     * 上一版用 `methods.first { it.name == "setVideoInfo" }`，**返回顺序不保证**，
     * 挑到 Builder 版就抛异常 —— 表现正是「已注入 0 次，构造失败」。
     * 现在按 `parameterTypes[0].isInstance(value)` 精确匹配。
     */
    private fun invokeSetter(builder: Any, name: String, value: Any): Boolean {
        for (m in builder.javaClass.methods) {
            if (m.name != name || m.parameterCount != 1) continue
            if (!m.parameterTypes[0].isInstance(value)) continue
            if (runCatching { m.invoke(builder, value) }.isSuccess) return true
        }
        return false
    }

    internal fun injected(): Int = injectCount.get()

    /**
     * 交给播放器的 `format` 提示。
     *
     * 第一版写 `"flv"`，实测「有流量但卡死」—— ijk 会按 flv 去解 HLS 分片，解不出来。
     * 改成 `"mp4"`（容器提示，ffmpeg 探测仍以内容为准）；若仍不行，下一个候选是空串。
     */
    private const val FORMAT = ""

    /**
     * 是否启用「注入宿主播放器」这条路。
     *
     * ★ 2026-11-06 紧急关闭（用户反馈「官方播放器不能正常播放」）：
     *   宿主 ijk 没有 HLS demuxer，我们拼的 TS 一直被它的 HTTP/缓冲策略否掉，
     *   而且注入失败时会把官方播放一起带崩。所以这里加一道**硬开关**，
     *   默认 false —— 不注入，官方播放器完全按原样工作。
     *
     * 换源改走「解析按钮 + 自带播放器（WebView + hls.js）」那条路。
     * 想再试注入时把 `unlock.inject` 置 true 即可（不提供菜单入口，避免误触）。
     */
    fun enabled(): Boolean =
        Prefs.bool(Prefs.K_UNLOCK_ON) &&
            Prefs.bool(Prefs.K_UNLOCK_SWAP) &&
            Prefs.bool("unlock.inject", false)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeatureOn() || !enabled()) {
            HookRegistry.register(
                F, SITE, SIG, resolved = true, armed = false,
                reason = "toggle off (unlock.on / unlock.swap_play)",
            )
            return
        }
        var armed = 0
        var resolved = false
        for (name in MOSS_CLASSES) {
            val cls = runCatching { cl.loadClass(name) }.getOrNull() ?: continue
            resolved = true
            armed += hookSync(xp, cls, cl)
            armed += hookAsync(xp, cls, cl)
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = resolved, armed = armed > 0,
            reason = if (armed > 0) {
                "playView 已挂 $armed 处（同步+异步，v1/v2 都试）；失败时用自造 reply 兜底"
            } else {
                "PlayURLMoss.playView 未找到（v1/v2 都 miss）"
            },
        )
        Logger.i("unlock", "swap_play armed=$armed resolved=$resolved")
        // 覆盖上一轮的诊断行：看到「等待播放触发」说明这次钩子**没被调用**；
        // 看到「playView 已被调用」才说明钩子生效、问题在后面。
        UnlockSources.saveLastResult("等待播放触发（armed=$armed / resolved=$resolved）…")
    }

    private fun RoamFeatureOn(): Boolean =
        runCatching { com.bilipnp.app.feature.roam.RoamFeature.enabled() }
            .getOrDefault(true)

    // ---------------------------------------------------------------- 同步

    private fun hookSync(xp: XposedInterface, moss: Class<*>, cl: ClassLoader): Int {
        val m = moss.declaredMethods.firstOrNull {
            it.name == "playView" && it.parameterCount == 1 &&
                it.returnType.simpleName == "PlayViewReply"
        } ?: return 0
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG/sync/${moss.simpleName}"))
                .intercept { chain ->
                    val req = chain.getArg(0)
                    val official = runCatching { chain.proceed() }.getOrNull()
                    buildFor(req, cl, official, pkgOf(moss)) ?: official
                }
        }.isSuccess
        if (ok) Logger.i("unlock", "sync playView hooked on ${moss.simpleName}")
        return if (ok) 1 else 0
    }

    // ---------------------------------------------------------------- 异步

    private fun hookAsync(xp: XposedInterface, moss: Class<*>, cl: ClassLoader): Int {
        val m = moss.declaredMethods.firstOrNull {
            it.name == "playView" && it.parameterCount == 2 &&
                it.parameterTypes[1].isInterface
        } ?: return 0
        val handlerCls = m.parameterTypes[1]
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG/async/${moss.simpleName}"))
                .intercept { chain ->
                    val req = chain.getArg(0)
                    val original = chain.getArg(1)
                    val wrapped = wrapHandler(original, handlerCls, req, cl, moss)
                    if (wrapped == null) chain.proceed() else chain.proceed(arrayOf(req, wrapped))
                }
        }.isSuccess
        if (ok) Logger.i("unlock", "async playView hooked on ${moss.simpleName}")
        return if (ok) 1 else 0
    }

    /**
     * 代理 `MossResponseHandler`：
     * - 成功类回调（名字含 next/response/success）→ 把「reply 类型」的参数换成自造 reply；
     * - 失败类回调（名字含 error/fail/throw）→ **吞掉**，改为用自造 reply 走一次成功回调。
     */
    private fun wrapHandler(
        original: Any?,
        iface: Class<*>,
        req: Any?,
        cl: ClassLoader,
        moss: Class<*>,
    ): Any? {
        if (original == null) return null
        // ★ 2026-11-05 修：之前按 `iface` 的包名推 PlayViewReply —— 但 iface 是
        //   `com.bilibili.lib.moss.api.MossResponseHandler`，那个包里根本没有 PlayViewReply，
        //   于是 replyType 恒为 null、`replaceReplyArg` 原样放行 ⇒ 播放器拿到的还是官方 reply
        //   ⇒ 表现就是「代理 0 请求、播放还是官方的」。现在按 **moss 类**的包名推。
        val replyType = runCatching {
            cl.loadClass(moss.name.substringBeforeLast('.') + ".PlayViewReply")
        }.getOrNull()
        // 造 reply 也必须用**这个 moss 类自己的包**：v1 的 handler 只认 v1.PlayViewReply，
        // 塞 v2 的对象进去是类型不匹配（静默失败，见文件头注释）。
        val pkg = pkgOf(moss)
        val handler = InvocationHandler { proxy, method, args ->
            val name = method.name.lowercase()
            val isError = name.contains("error") || name.contains("fail") || name.contains("throw")
            val isSuccess = name.contains("next") || name.contains("response") || name.contains("success")

            if (isSuccess) {
                val replaced = replaceReplyArg(args, replyType, req, cl, pkg)
                return@InvocationHandler runCatching {
                    method.invoke(original, *(replaced ?: args ?: emptyArray()))
                }.getOrNull()
            }
            if (isError) {
                // 官方失败了（会员集常见）：用自造 reply 走一次成功回调
                val fabricated = buildFor(req, cl, null, pkg)
                if (fabricated != null) {
                    val delivered = deliverSuccess(original, iface, fabricated)
                    if (delivered) {
                        Logger.i("unlock", "官方 playView 失败 → 已用换源 reply 顶替")
                        return@InvocationHandler null
                    }
                }
                return@InvocationHandler runCatching {
                    method.invoke(original, *(args ?: emptyArray()))
                }.getOrNull()
            }
            runCatching { method.invoke(original, *(args ?: emptyArray())) }.getOrNull()
        }
        return runCatching {
            Proxy.newProxyInstance(iface.classLoader ?: cl, arrayOf(iface), handler)
        }.getOrNull()
    }

    /** 把参数里那个 reply 对象换成自造的。 */
    private fun replaceReplyArg(
        args: Array<Any?>?,
        replyType: Class<*>?,
        req: Any?,
        cl: ClassLoader,
        pkg: String,
    ): Array<Any?>? {
        if (args == null || args.isEmpty() || replyType == null) return args
        val idx = args.indexOfFirst { it != null && replyType.isInstance(it) }
        if (idx < 0) return args
        val fabricated = buildFor(req, cl, args[idx], pkg) ?: return args
        val copy = args.copyOf()
        copy[idx] = fabricated
        return copy
    }

    /** 在 handler 上找一个「只收一个 reply 参数」的方法，用它投递自造 reply。 */
    private fun deliverSuccess(original: Any, iface: Class<*>, reply: Any): Boolean {
        for (m in iface.methods) {
            if (m.parameterCount != 1) continue
            if (!m.parameterTypes[0].isInstance(reply)) continue
            val n = m.name.lowercase()
            if (!(n.contains("next") || n.contains("response") || n.contains("success"))) continue
            if (runCatching { m.invoke(original, reply) }.isSuccess) return true
        }
        return false
    }

    // ---------------------------------------------------------------- 造 reply

    /**
     * 从 req 取 epId → 查番剧名/集号 → 找源 → 造一个只含我们这条 m3u8 的 PlayViewReply。
     *
     * [pkg] 是**当前这个 moss 类**所属的 protobuf 包（v1 或 v2，以 `.` 结尾）：
     * 两个包的 reply/video 类型互不兼容，默认值仅为兼容旧调用点。
     */
    private fun buildFor(
        req: Any?,
        cl: ClassLoader,
        base: Any?,
        pkg: String = "com.bapis.bilibili.pgc.gateway.player.v2.",
    ): Any? {
        if (req == null) return null
        val epId = runCatching { req.javaClass.getMethod("getEpId").invoke(req) as Long }
            .getOrNull() ?: return null
        if (epId <= 0L) return null
        // 本模块的 Logger 会把较长内容脱敏成 <redacted>，所以关键进度同时写进「上次解析」行，
        // 用户在菜单里就能看到卡在哪一步。
        UnlockSources.saveLastResult("① playView 已触发（ep=$epId），正在查番剧名…")

        val info = UnlockSeasonApi.fetch(epId) ?: run {
            UnlockSources.saveLastResult("✗ 查番剧名失败（ep=$epId）：season 接口没返回，检查网络")
            return null
        }
        if (info.episodeIndex <= 0) {
            UnlockSources.saveLastResult("✗ 拿到「${info.seasonTitle}」但集号解析失败，跳过换源")
            return null
        }
        UnlockSources.saveLastResult("② ${info.seasonTitle} 第${info.episodeIndex}集，正在搜源…")
        val hit = UnlockResolver.resolve(info.seasonTitle, info.episodeIndex) ?: run {
            UnlockSources.saveLastResult("✗ 没搜到可用源（${info.seasonTitle} 第${info.episodeIndex}集）")
            return null
        }
        UnlockProxy.resetStats()
        val durationMs = probeDurationMs(hit.url)
        // 走本地回环代理：采集站 CDN 普遍校验 Referer，播放器自己拉会 403 卡在「正在缓冲」
        //
        // ★ 2026-11-06：HLS 源改走「拼成一条连续 TS」，原因见 UnlockTsStream 的注释 ——
        //   B 站定制版 libijkffmpeg.so 里没有 `hls,applehttp` demuxer（只有 mpegts /
        //   mov,mp4 / flv），往 segmentVideo 里塞 m3u8 地址必然「一直加载 / 黑屏」。
        // Context 兜底：Prefs.init 未必先于这次 hook 执行，直接问 ActivityThread
        val cacheDir = Prefs.appContext?.cacheDir ?: runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? android.content.Context
            app?.cacheDir
        }.getOrNull()
        // 判定 HLS 不能只看后缀：实测「乐子」把播放列表挂在**无后缀**地址上（tail 是一串 hash），
        // 只有读内容看到 `#EXTM3U` 才认得出来。
        // 分享页要先解包一层：乐子给的 /share/<hash> 是 HTML，真 m3u8 写在内联脚本的
        // `var main = "..."` 里（见 UnlockShareResolver 的注释）。
        val playUrl = UnlockShareResolver.unwrap(hit.url, hit.referer) ?: hit.url
        // 记下来给内置播放器用（WebView + hls.js 那条路不需要宿主解码器）
        UnlockSources.saveLastHit(playUrl, hit.referer, info.seasonTitle + " 第" + info.episodeIndex + "集")
        val isHls = UnlockProbe.looksLikeHls(playUrl, hit.referer)
        // 把 URL 分段打出来（Logger 会对含 `?x=` / 长 hex 的整行脱敏，只能切碎并替换分隔符）
        val sig = hit.url.replace('?', '_').replace('=', '-').replace('&', '+')
            .chunked(20).joinToString(" ")
        Logger.i(
            "unlock",
            "src hls=" + isHls + " cd=" + (cacheDir != null) + " rule=" + hit.ruleName + " uw=" + (playUrl != hit.url) + " url[" + sig + "]",
        )
        // 三条路，按可靠性从高到低：
        // 1) HLS → 拼成连续 TS 文件再由本地代理喂（B 站 ijk 没有 HLS demuxer）
        // 2) 非 HLS（mp4/flv 直链）→ **直接给播放器原始地址**，不再走代理
        //    实测这些 CDN 不校验 Referer（m3u8 与 mp4 都验过），多一层代理只会多一处失败点；
        //    之前 `stream: SocketException` 就是代理转发这一段自己挂掉。
        // 3) HLS 但拿不到 cacheDir → 退回代理（兜底）
        val localUrl = when {
            isHls && cacheDir != null -> UnlockProxy.localizeTs(playUrl, hit.referer, cacheDir) ?: playUrl
            isHls -> UnlockProxy.localize(playUrl, hit.referer) ?: playUrl
            else -> playUrl
        }
        lastStepError = null
        var failReason: String? = null
        val reply = runCatching { buildReply(cl, localUrl, durationMs, base, pkg) }
            .onSuccess { injectCount.incrementAndGet() }
            .onFailure {
                failReason = it.javaClass.simpleName + ":" + (it.message ?: "")
                Logger.w("unlock", "buildReply failed: $failReason")
            }
            .getOrNull()
        UnlockSources.saveLastResult(
            "③ ${hit.ruleName}（相似度 ${"%.2f".format(hit.similarity)}，${hit.latencyMs}ms）第${info.episodeIndex}集，" +
                (if (isHls) "ts拼流" else "直连") + "，" + UnlockProxy.stats() +
                "，已注入 " + injected() + " 次" +
                ((failReason ?: lastStepError)?.let { "，构造失败 " + it } ?: ""),
        )
        return reply
    }

    /**
     * 造 reply。[pkg] 必须是**调用方那个 moss 类**的包（v1 / v2 各一套 protobuf 类型），
     * 写死 v2 会让 v1 入口的 `setVideoInfo` 类型不匹配 → 静默回退官方播放。
     */
    private fun buildReply(
        cl: ClassLoader,
        url: String,
        durationMs: Long,
        base: Any?,
        pkg: String = "com.bapis.bilibili.pgc.gateway.player.v2.",
    ): Any? {
        val replyCls = cl.loadClass("${pkg}PlayViewReply")
        val videoInfoCls = cl.loadClass("${pkg}VideoInfo")
        val urlCls = cl.loadClass("${pkg}ResponseUrl")
        val segCls = cl.loadClass("${pkg}SegmentVideo")
        val infoCls = cl.loadClass("${pkg}StreamInfo")
        val streamCls = cl.loadClass("${pkg}Stream")

        val respUrl = urlCls.getMethod("newBuilder").invoke(null).let { b ->
            b.javaClass.getMethod("setUrl", String::class.java).invoke(b, url)
            b.javaClass.getMethod("setOrder", Int::class.javaPrimitiveType).invoke(b, 1)
            if (durationMs > 0) {
                b.javaClass.getMethod("setLength", Long::class.javaPrimitiveType).invoke(b, durationMs)
            }
            b.javaClass.getMethod("build").invoke(b)
        }
        val segVideo = segCls.getMethod("newBuilder").invoke(null).let { b ->
            b.javaClass.getMethod("addSegment", urlCls).invoke(b, respUrl)
            b.javaClass.getMethod("build").invoke(b)
        }
        val streamInfo = infoCls.getMethod("newBuilder").invoke(null).let { b ->
            b.javaClass.getMethod("setQuality", Int::class.javaPrimitiveType).invoke(b, QUALITY)
            b.javaClass.getMethod("setFormat", String::class.java).invoke(b, FORMAT)
            b.javaClass.getMethod("setNeedVip", Boolean::class.javaPrimitiveType).invoke(b, false)
            b.javaClass.getMethod("setNeedLogin", Boolean::class.javaPrimitiveType).invoke(b, false)
            b.javaClass.getMethod("setIntact", Boolean::class.javaPrimitiveType).invoke(b, true)
            b.javaClass.getMethod("build").invoke(b)
        }
        val stream = streamCls.getMethod("newBuilder").invoke(null).let { b ->
            b.javaClass.getMethod("setSegmentVideo", segCls).invoke(b, segVideo)
            b.javaClass.getMethod("setStreamInfo", infoCls).invoke(b, streamInfo)
            b.javaClass.getMethod("build").invoke(b)
        }

        // 基底：有官方 reply 就以它为底（保留 playConf / viewInfo / event 等玩家 UI 依赖的字段），
        // 官方失败（会员集）时才从 DEFAULT_INSTANCE 起造。
        val replyBase = base ?: replyCls.getMethod("getDefaultInstance").invoke(null)
        val videoInfoBase = runCatching {
            replyBase.javaClass.getMethod("getVideoInfo").invoke(replyBase)
        }.getOrNull() ?: videoInfoCls.getMethod("getDefaultInstance").invoke(null)

        val viBuilder = videoInfoBase.javaClass.getMethod("toBuilder").invoke(videoInfoBase)
        // 每一步都单独兜底：任一反射签名对不上，也要把「哪一步失败」带出去，
        // 而不是整个 buildReply 抛异常、被上层吞成「已注入 0 次」。
        runCatching { viBuilder.javaClass.getMethod("clearStreamList").invoke(viBuilder) }
            .onFailure { Logger.w("unlock", "clearStreamList: ${it.javaClass.simpleName}") }
        val added = runCatching {
            viBuilder.javaClass.getMethod("addStreamList", streamCls).invoke(viBuilder, stream)
        }.isSuccess || runCatching {
            viBuilder.javaClass.getMethod("addAllStreamList", Iterable::class.java)
                .invoke(viBuilder, listOf(stream))
        }.isSuccess
        if (!added) {
            Logger.w("unlock", "addStreamList 不可用，换源失败")
            return null
        }
        runCatching { viBuilder.javaClass.getMethod("setFormat", String::class.java).invoke(viBuilder, FORMAT) }
        runCatching {
            viBuilder.javaClass.getMethod("setQuality", Int::class.javaPrimitiveType).invoke(viBuilder, QUALITY)
        }
        if (durationMs > 0) {
            runCatching {
                viBuilder.javaClass.getMethod("setTimelength", Long::class.javaPrimitiveType)
                    .invoke(viBuilder, durationMs)
            }
        }
        // HLS 自带音轨，留着 dashAudio 会变成双音轨/静音
        runCatching { viBuilder.javaClass.getMethod("clearDashAudioList").invoke(viBuilder) }
        val videoInfo = viBuilder.javaClass.getMethod("build").invoke(viBuilder)

        val replyBuilder = replyBase.javaClass.getMethod("toBuilder").invoke(replyBase)
        // ★ 必须按参数类型挑重载：Builder 上有 setVideoInfo(VideoInfo) 与
        //   setVideoInfo(VideoInfo.Builder) 两个同名方法，传错就抛
        //   IllegalArgumentException: argument type mismatch —— 这就是「构造失败」的来源。
        if (!invokeSetter(replyBuilder, "setVideoInfo", videoInfo)) {
            lastStepError = "setVideoInfo 无匹配重载"
            return null
        }
        clearVipPrompts(replyBuilder)
        return replyBuilder.javaClass.getMethod("build").invoke(replyBuilder)
    }

    /**
     * **清掉「开通大会员 / 试看」那套 UI 数据**（2026-11-05）。
     *
     * 真机现象：换源后画面确实是我们这条流（字幕比例不对 = 片源换了），但界面上仍有
     * 「开通会员」「试看」提示，拖到一半弹会员框。
     *
     * 根因：`PlayViewReply.viewInfo` 是**官方 reply 带过来的**（我们只换了 `videoInfo`），
     * 里面这些字段全是给会员门槛用的：
     *
     * ```
     * ViewInfo.dialog / extDialog / toast / extToast / popWin   ← 各种会员弹窗
     * ViewInfo.payTip                                            ← 付费提示
     * ViewInfo.tryWatchPromptBar                                 ← 「试看中」提示条
     * ViewInfo.highDefinitionTrialInfo                           ← 清晰度试看（含试看时长）
     * ViewInfo.endPage                                           ← 试看结束页
     * ViewInfo.demandNoPayEpids                                  ← 未付费集列表
     * ```
     *
     * 全部 `clearXxx()` 掉：我们放的是自己的整集流，不存在「试看」这回事。
     */
    private fun clearVipPrompts(replyBuilder: Any) {
        val viewInfo = runCatching {
            replyBuilder.javaClass.getMethod("getViewInfo").invoke(replyBuilder)
        }.getOrNull() ?: return
        val viBuilder = runCatching {
            viewInfo.javaClass.getMethod("toBuilder").invoke(viewInfo)
        }.getOrNull() ?: return
        for (name in VIP_VIEW_FIELDS) {
            runCatching {
                viBuilder.javaClass.getMethod("clear" + name).invoke(viBuilder)
            }
        }
        val newViewInfo = runCatching {
            viBuilder.javaClass.getMethod("build").invoke(viBuilder)
        }.getOrNull() ?: return
        if (!invokeSetter(replyBuilder, "setViewInfo", newViewInfo)) {
            lastStepError = "setViewInfo 无匹配重载"
        }
        // 播放能力里的各种 disable 标志一并放开（清晰度/选集/倍速/投屏…）
        enableAbilities(replyBuilder, "getPlayConf", "setPlayConf")
        enableAbilities(replyBuilder, "getPlayExtConf", "setPlayExtConf")
        // 关掉「试看」语义：business.isPreview 是播放器判断「拖到一半弹会员」的依据
        clearTrialFlag(replyBuilder)
    }

    /**
     * 关掉 `PlayViewBusinessInfo` 里的试看语义（2026-11-05，dex 实测字段）。
     *
     * ```
     * PlayViewBusinessInfo.isPreview_       ← true 时播放器按「试看」处理：限时长、到点弹会员
     * PlayViewBusinessInfo.limitActionType_ ← 限制动作类型（0 = 无限制）
     * ```
     * 我们放的是自己搜来的整集流，不存在试看，两个都清掉。
     */
    private fun clearTrialFlag(replyBuilder: Any) {
        val business = runCatching {
            replyBuilder.javaClass.getMethod("getBusiness").invoke(replyBuilder)
        }.getOrNull() ?: return
        val builder = runCatching {
            business.javaClass.getMethod("toBuilder").invoke(business)
        }.getOrNull() ?: return
        runCatching {
            builder.javaClass.getMethod("setIsPreview", Boolean::class.javaPrimitiveType).invoke(builder, false)
        }
        runCatching {
            builder.javaClass.getMethod("setLimitActionType", Int::class.javaPrimitiveType).invoke(builder, 0)
        }
        val rebuilt = runCatching {
            builder.javaClass.getMethod("build").invoke(builder)
        }.getOrNull() ?: return
        runCatching {
        if (!invokeSetter(replyBuilder, "setBusiness", rebuilt)) lastStepError = "setBusiness 无匹配重载"
        }
    }

    /**
     * 把 `PlayAbilityConf` / `PlayAbilityExtConf` 里所有 `*Disable` 布尔字段清掉。
     *
     * 这些字段是宿主播放器用来**禁用**功能的（`definitionDisable` 禁清晰度、
     * `selectionsDisable` 禁选集、`playbackSpeedDisable` 禁倍速…）。会员集里它们往往被置 true，
     * 于是「拖到一半弹会员」「选不了清晰度」。
     *
     * 不逐个写死字段名：遍历 builder 的 `clearXxxDisable()` 直接调用 ——
     * protobuf builder 对每个字段都有 `clearXxx()`，布尔字段清掉即为 false。
     */
    private fun enableAbilities(replyBuilder: Any, getter: String, setter: String) {
        val conf = runCatching {
            replyBuilder.javaClass.getMethod(getter).invoke(replyBuilder)
        }.getOrNull() ?: return
        val builder = runCatching {
            conf.javaClass.getMethod("toBuilder").invoke(conf)
        }.getOrNull() ?: return
        var cleared = 0
        for (m in builder.javaClass.methods) {
            if (m.parameterCount != 0) continue
            if (!m.name.startsWith("clear") || !m.name.endsWith("Disable")) continue
            if (runCatching { m.invoke(builder) }.isSuccess) cleared++
        }
        if (cleared == 0) return
        val rebuilt = runCatching {
            builder.javaClass.getMethod("build").invoke(builder)
        }.getOrNull() ?: return
        runCatching {
        if (!invokeSetter(replyBuilder, setter, rebuilt)) lastStepError = setter + " 无匹配重载"
        }
    }

    /** 要清掉的 `ViewInfo` 子消息（名字取自 dex 实测字段）。 */
    private val VIP_VIEW_FIELDS = listOf(
        "Dialog", "ExtDialog", "Toast", "ExtToast", "PopWin",
        "PayTip", "TryWatchPromptBar", "HighDefinitionTrialInfo",
        "EndPage", "DemandNoPayEpids", "CouponInfo",
    )

    /** 拉一次 m3u8 算总时长（`#EXTINF:` 累加），给进度条用；失败返回 0。 */
    /**
     * 探时长。
     *
     * - `.m3u8`：累加 `#EXTINF:`；
     * - **直链 mp4/mkv 等**：`HEAD` 拿 `Content-Length` 不可靠（那是文件大小），
     *   所以这里**不猜**，直接返回 0，由播放器自己按实际流算进度。
     *   上一版对 mp4 也去读全文，295 MB 的文件会被整读一遍 —— 这是「有流量但卡死」的另一半原因。
     */
    private fun probeDurationMs(url: String): Long = runCatching {
        if (!url.substringBefore('?').lowercase().endsWith(".m3u8")) return 0L
        val text = readText(url) ?: return 0L
        if (!text.contains("#EXTINF:")) return 0L
        var sum = 0.0
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (!t.startsWith("#EXTINF:")) continue
            val num = t.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: continue
            sum += num
        }
        (sum * 1000).toLong()
    }.getOrDefault(0L)

    /** 只读前 1 MB 且只认 m3u8（超限/非列表都返回 null）。 */
    private fun readText(url: String): String? = runCatching {
        val u = java.net.URL(url)
        val conn = (u.openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 3000
            readTimeout = 5000
            setRequestProperty("Referer", "${u.protocol}://${u.host}/")
            setRequestProperty("User-Agent", System.getProperty("http.agent") ?: "Mozilla/5.0")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val sb = StringBuilder()
            var total = 0
            conn.inputStream.bufferedReader().use { r ->
                val buf = CharArray(8192)
                while (total < 1024 * 1024) {
                    val n = r.read(buf)
                    if (n <= 0) break
                    total += n
                    sb.appendRange(buf, 0, n)
                }
            }
            val text = sb.toString()
            if (!text.contains("#EXTM3U")) null else text
        } finally {
            runCatching { conn.disconnect() }
        }
    }.getOrNull()
}
