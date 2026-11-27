package com.bilipnp.app.feature.compat

import android.util.Base64
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.WeakHashMap

/**
 * site7：普通/充电 UGC「升级至最新版本」播放兜底（源自 bili-part-fix `PlayerUniteFix`）。
 *
 * PlayURLMoss.playView 返回 87002（版本过旧）时，用现有凭据直连
 * playerunite.v1 的 PlayViewUnite 通道拿一份可用流；试看流会装上
 * PreviewNotice 横幅并截断时长。grpc 头部需临时改写为 7.70 形态，
 * 用完即还原，只覆盖本方法的调用窗口。
 */
internal object PlayerUniteFix {

    private const val F = HookRegistry.FEATURE_COMPAT
    internal const val SITE = 7

    internal const val PLAY_URL_MOSS = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss"
    internal const val PLAY_VIEW_METHOD = "playView"
    internal const val MOSS_SERVICE = "com.bilibili.lib.moss.api.MossService"
    internal const val GRPC_METHOD_DESCRIPTOR = "io.grpc.MethodDescriptor"
    internal const val PROTOBUF_LITE_MARSHALLER = "io.grpc.protobuf.lite.b"
    internal const val PROTOBUF_EMPTY = "com.google.protobuf.Empty"
    internal const val PLAYURL_PKG = "com.bapis.bilibili.app.playurl.v1."
    /**
     * moss 的 okhttp 拦截器。
     *
     * ★ 2026-11-08 修正：旧值 `com.bilibili.lib.moss.util.a` 在 7.4.0 里**只剩两个字符串工具方法**
     *   （`c(String)` / `d(String)`），根本没有 `intercept` ⇒ 所有基于它的改写项（空间 JSON、
     *   评论审查、皮肤注入）全部 `not resolvable`，静默 MISS。
     *   dex 实证真正实现 `okhttp3.Interceptor#intercept(Chain)` 的是
     *   `com.bilibili.lib.moss.internal.impl.okhttp.interceptor.a`。
     */
    internal const val OKHTTP_INTERCEPTOR = "com.bilibili.lib.moss.internal.impl.okhttp.interceptor.a"
    internal const val GRPC_INTERCEPTOR = "com.bilibili.lib.moss.api.a"
    internal const val GRPC_INNER = "com.bilibili.lib.moss.api.a\$a"
    internal const val HEADERS_KT = "com.bilibili.lib.moss.api.HeadersKt"

    internal const val METHOD = "bilibili.app.playerunite.v1.Player/PlayViewUnite"
    internal const val UPGRADE_LIMIT_CODE = 87002L
    internal const val ADAPTER_BUILD = 7700100
    internal const val ADAPTER_VERSION = "7.70.0"
    internal const val TIMEOUT_SECONDS = 8L

    /** 头部拦截只对 playViewUnite 的 grpc 通道生效。 */
    internal val UNITE_HOSTS = listOf("app.bilibili.com", "grpc.biliapi.net", "grpc.biliapi.com")

    /** HeadersKt 单参静态方法表：d=Metadata encoded / i=Device / n=Metadata raw / j=Device raw。 */
    internal data class HeaderSpec internal constructor(
        internal val method: String,
        internal val message: String,
        internal val device: Boolean,
        internal val encoded: Boolean,
    )

    internal val HEADER_TABLE = listOf(
        HeaderSpec("d", "com.bilibili.lib.moss.api.Metadata", false, true),
        HeaderSpec("i", "com.bilibili.lib.moss.api.Device", true, true),
        HeaderSpec("n", "com.bilibili.lib.moss.api.Metadata", false, false),
        HeaderSpec("j", "com.bilibili.lib.moss.api.Device", true, false),
    )

    @Volatile private var loader: ClassLoader? = null

    /** descriptor 构建失败时保持 null，install 记录 armed=false。 */
    @Volatile private var descriptor: Any? = null

    /** okhttp/grpc 调用窗口标记（playViewUnite 请求期间为 true）。 */
    private val uniteHeaders = ThreadLocal.withInitial { false }

    /** grpc interceptor 返回的 ClientCall → 属于本请求。 */
    private val grpcCalls = WeakHashMap<Any, Boolean>()

    /** playView 命中 87002 且正在进行兜底调用（窗口内才放行头部改写）。 */
    private val unitCallActive = AtomicBoolean(false)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$PLAY_URL_MOSS#$PLAY_VIEW_METHOD+unite-fallback"
        if (!Prefs.bool(Prefs.K_COMPAT_PLAYER_UNITE)) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false, reason = "toggle off (compat.player_unite)")
            return
        }
        loader = cl
        val descriptorBuilt = runCatching { buildDescriptor(cl) }.getOrNull()
        if (descriptorBuilt == null) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false, reason = "grpc MethodDescriptor build failed")
            return
        }
        descriptor = descriptorBuilt
        val mossCls = runCatching { Class.forName(PLAY_URL_MOSS, false, cl) }.getOrNull()
        val playView = mossCls?.let { CompatReflect.findMethod(it, PLAY_VIEW_METHOD, 1) }
        if (playView == null) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false, reason = "playView(PlayViewReq) not found")
            return
        }
        val id = HookRegistry.makeId(F, SITE, sig)
        xp.hook(playView)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(id)
            .intercept { chain ->
                val reply = chain.proceed()
                val moss = chain.thisObject ?: return@intercept reply
                val request = chain.getArg(0)
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return@intercept reply
                runCatching {
                    if (shouldFallback(reply, request)) fallback(moss, request, reply) else null
                }.getOrNull() ?: reply
            }
        val surfaces = installHeaders(xp, cl)
        HookRegistry.register(F, SITE, sig, resolved = true, armed = true, reason = "playView hooked; header surfaces=$surfaces/5")
        Logger.i("compat", "player-unite fallback armed (surfaces=$surfaces)")
    }

    /** 上游条件：无 videoInfo、无 playLimit、命中 87002、非下载、非青少年模式。 */
    private fun shouldFallback(reply: Any, request: Any): Boolean {
        if (CompatReflect.callMethod(reply, "hasVideoInfo") == true) return false
        if (CompatReflect.callMethod(reply, "hasPlayLimit") == true) return false
        if (!isUpgradeLimited(reply)) return false
        if ((CompatReflect.callMethod(request, "getDownload") as? Long)?.let { it != 0L } ?: true) return false
        if ((CompatReflect.callMethod(request, "getTeenagersMode") as? Long)?.let { it != 0L } ?: true) return false
        return true
    }

    /** 87002 判定：upgrade_limit.code == 87002。 */
    private fun isUpgradeLimited(reply: Any): Boolean {
        if (CompatReflect.callMethod(reply, "hasUpgradeLimit") != true) return false
        val limit = CompatReflect.callMethod(reply, "getUpgradeLimit") ?: return false
        return (CompatReflect.callMethod(limit, "getCode") as? Long) == UPGRADE_LIMIT_CODE
    }

    /** io.grpc.MethodDescriptor.i().b(METHOD).f(UNARY).c(m).d(m).a()。 */
    private fun buildDescriptor(cl: ClassLoader): Any {
        val empty = CompatReflect.callStatic(Class.forName(PROTOBUF_EMPTY, false, cl), "getDefaultInstance")
            ?: throw IllegalStateException("Empty.getDefaultInstance unavailable")
        val marshaller = CompatReflect.callStatic(Class.forName(PROTOBUF_LITE_MARSHALLER, false, cl), "b", empty)
            ?: throw IllegalStateException("lite marshaller unavailable")
        val builder = CompatReflect.callStatic(Class.forName(GRPC_METHOD_DESCRIPTOR, false, cl), "i")
            ?: throw IllegalStateException("MethodDescriptor.i() unavailable")
        val mdCls = Class.forName("$GRPC_METHOD_DESCRIPTOR\$MethodType", false, cl)
        val unary = mdCls.enumConstants?.firstOrNull { (it as Enum<*>).name == "UNARY" }
            ?: throw IllegalStateException("UNARY method type unavailable")
        var b = CompatReflect.callMethod(builder, "b", METHOD)
            ?: throw IllegalStateException("builder.b(fullMethodName) unavailable")
        b = CompatReflect.callMethod(b, "f", unary) ?: throw IllegalStateException("builder.f(type) unavailable")
        b = CompatReflect.callMethod(b, "c", marshaller) ?: throw IllegalStateException("builder.c(m) unavailable")
        b = CompatReflect.callMethod(b, "d", marshaller) ?: throw IllegalStateException("builder.d(m) unavailable")
        return CompatReflect.callMethod(b, "a") ?: throw IllegalStateException("builder.a() unavailable")
    }

    /**
     * 9.20.0：`com.bilibili.lib.moss.internal.impl.okhttp.interceptor.a` 整包消失。
     * 改为向 `com.bilibili.lib.moss.utils.di.OkHttpWrapper#get()` 返回的 OkHttpClient
     * 追加一个动态 `okhttp3.Interceptor`，在 playViewUnite 请求期间打开头部改写窗口。
     */
    private fun installOkHttpWrapper(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val wrapper = Class.forName("com.bilibili.lib.moss.utils.di.OkHttpWrapper", false, cl)
        val get = CompatReflect.findMethod(wrapper, "get", 0) ?: return@runCatching false
        val interceptorIface = Class.forName("okhttp3.Interceptor", false, cl)
        val id = HookRegistry.makeId(F, SITE, "OkHttpWrapper#get+interceptor")
        xp.hook(get).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
            .intercept { chain ->
                val result = chain.proceed()
                runCatching {
                    val builder = CompatReflect.callMethod(result, "newBuilder")
                        ?: return@runCatching result
                    var proxy: Any? = null
                    proxy = java.lang.reflect.Proxy.newProxyInstance(
                        cl, arrayOf(interceptorIface),
                    ) { _, method, args ->
                        when (method.name) {
                            "intercept" -> {
                                val c = args?.getOrNull(0)
                                val req = CompatReflect.callMethod(c, "request")
                                val url = CompatReflect.callMethod(req, "url")
                                val host = url?.let { CompatReflect.callMethod(it, "host") as? String }
                                val path = url?.let { CompatReflect.callMethod(it, "encodedPath") as? String }
                                val marked = unitCallActive.get() && host != null &&
                                    path == "/$METHOD" && host in UNITE_HOSTS
                                if (marked) uniteHeaders.set(true)
                                try {
                                    CompatReflect.callMethod(c, "proceed", req)
                                } finally {
                                    if (marked) uniteHeaders.set(false)
                                }
                            }
                            "equals" -> args?.getOrNull(0) === proxy
                            "hashCode" -> System.identityHashCode(proxy)
                            "toString" -> "BiliNP-UniteInterceptor"
                            else -> null
                        }
                    }
                    val added = CompatReflect.callMethod(builder, "addInterceptor", proxy)
                        ?: builder
                    CompatReflect.callMethod(added, "build") ?: result
                }.getOrDefault(result)
            }
        Logger.i("compat", "okhttp wrapper surface armed (OkHttpWrapper#get)")
        true
    }.getOrDefault(false)

    /** 头部四钩面：okhttp 标记 → grpc ClientCall 标记 → 内层发射标记 → HeadersKt 改写。 */
    private fun installHeaders(xp: XposedInterface, cl: ClassLoader): Int {
        var hooked = 0
        // ①' 9.20.0：旧 interceptor 整包消失 → 向 OkHttpWrapper#get() 的 OkHttpClient 追加动态拦截器。
        if (installOkHttpWrapper(xp, cl)) hooked++
        // ① okhttp interceptor：识别 playViewUnite 的 HTTP 通道并标记窗口。
        runCatching {
            val cls = Class.forName(OKHTTP_INTERCEPTOR, false, cl)
            val m = CompatReflect.findMethod(cls, "intercept", 1) ?: return@runCatching
            val id = HookRegistry.makeId(F, SITE, "$OKHTTP_INTERCEPTOR#intercept")
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val arg = chain.getArg(0)
                    val url = runCatching {
                        CompatReflect.callMethod(CompatReflect.callMethod(arg, "request"), "url")
                    }.getOrNull()
                    val host = url?.let { CompatReflect.callMethod(it, "host") as? String }
                    val path = url?.let { CompatReflect.callMethod(it, "encodedPath") as? String }
                    val marked = unitCallActive.get() && host != null && path == "/$METHOD" && host in UNITE_HOSTS
                    if (marked) uniteHeaders.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        if (marked) uniteHeaders.set(false)
                    }
                }
            hooked++
        }
        // ② grpc interceptor：MethodDescriptor 匹配即记录 ClientCall。
        val desc = descriptor
        runCatching {
            val cls = Class.forName(GRPC_INTERCEPTOR, false, cl)
            val m = CompatReflect.findMethod(cls, "a", 3) ?: return@runCatching
            val id = HookRegistry.makeId(F, SITE, "$GRPC_INTERCEPTOR#a")
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val result = chain.proceed()
                    if (desc != null && chain.getArg(0) === desc && result != null) {
                        synchronized(grpcCalls) { grpcCalls[result] = true }
                    }
                    result
                }
            hooked++
        }
        // ③ 内层发射：ClientCall 出场时若属于本请求则进入改写窗口。
        runCatching {
            val cls = Class.forName(GRPC_INNER, false, cl)
            val m = CompatReflect.findMethod(cls, "e", 2) ?: return@runCatching
            val id = HookRegistry.makeId(F, SITE, "$GRPC_INNER#e")
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val owned = synchronized(grpcCalls) { grpcCalls.remove(chain.thisObject) } ?: false
                    if (owned) uniteHeaders.set(true)
                    try {
                        chain.proceed()
                    } finally {
                        if (owned) uniteHeaders.set(false)
                    }
                }
            hooked++
        }
        // ④ HeadersKt d/i/n/j：窗口内把 build/versionName 临时换成 7.70 形态。
        for (spec in HEADER_TABLE) {
            runCatching {
                val cls = Class.forName(HEADERS_KT, false, cl)
                val m = CompatReflect.findMethod(cls, spec.method, 0) ?: return@runCatching
                val id = HookRegistry.makeId(F, SITE, "$HEADERS_KT#${spec.method}")
                xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                    .intercept { chain ->
                        val result = chain.proceed()
                        if (uniteHeaders.get() != true || result == null) return@intercept result
                        runCatching { adaptHeader(cl, result, spec) }.getOrDefault(result)
                    }
                hooked++
            }
        }
        return hooked
    }

    /** 按 encoded/raw 两种形态把 build=7700100、device.versionName=7.70.0 写回头。 */
    private fun adaptHeader(cl: ClassLoader, result: Any, spec: HeaderSpec): Any {
        val raw: ByteArray = if (spec.encoded) {
            Base64.decode(result as String, Base64.NO_WRAP)
        } else {
            result as ByteArray
        }
        val original = CompatReflect.callStatic(Class.forName(spec.message, false, cl), "parseFrom", raw)
            ?: return result
        val builder = CompatReflect.callMethod(original, "toBuilder") ?: return result
        if (CompatReflect.callMethod(builder, "setBuild", ADAPTER_BUILD) == null) return result
        if (spec.device && CompatReflect.callMethod(builder, "setVersionName", ADAPTER_VERSION) == null) return result
        val built = CompatReflect.callMethod(builder, "build") ?: return result
        val adapted = CompatReflect.callMethod(built, "toByteArray") as? ByteArray ?: return result
        return if (spec.encoded) Base64.encodeToString(adapted, Base64.NO_WRAP) else adapted
    }

    /** 手拼 PlayViewUnite 请求；任何一步不满足都返回 null（保留原 reply）。 */
    private fun fallback(moss: Any, request: Any, original: Any): Any? {
        val cl = loader ?: return null
        val aid = CompatReflect.callMethod(request, "getAid") as? Long ?: return null
        val cid = CompatReflect.callMethod(request, "getCid") as? Long ?: return null
        if (aid <= 0L || cid <= 0L) return null
        val vod = ProtoWire.Writer()
            .number(1, aid)
            .number(2, cid)
            .number(3, (CompatReflect.callMethod(request, "getQn") as? Long) ?: 0L)
            .number(4, (CompatReflect.callMethod(request, "getFnver") as? Int)?.toLong() ?: 0L)
            .number(5, (CompatReflect.callMethod(request, "getFnval") as? Int)?.toLong() ?: 0L)
            .number(7, (CompatReflect.callMethod(request, "getForceHost") as? Int)?.toLong() ?: 0L)
            .number(8, if (CompatReflect.callMethod(request, "getFourk") == true) 1L else 0L)
            .number(9, (CompatReflect.callMethod(request, "getPreferCodecTypeValue") as? Int)?.toLong() ?: 0L)
            .number(10, (CompatReflect.callMethod(request, "getVoiceBalance") as? Long) ?: 0L)
            .number(11, 1L) // 只允许返回当前账号可见的试看部分
        val wire = ProtoWire.Writer()
            .message(1, vod.bytes())
            .text(2, (CompatReflect.callMethod(request, "getSpmid") as? String) ?: "")
            .text(3, (CompatReflect.callMethod(request, "getFromSpmid") as? String) ?: "")
            .bytes()
        val req = CompatReflect.callStatic(Class.forName(PROTOBUF_EMPTY, false, cl), "parseFrom", wire) ?: return null
        val service = CompatReflect.getField(moss, "service") ?: return null
        val host = CompatReflect.getField(service, "host") as? String ?: return null
        val port = CompatReflect.getField(service, "port") as? Int ?: return null
        val options = CompatReflect.getField(service, "options")?.let {
            CompatReflect.callMethod(it, "withTimeout", TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } ?: return null
        val bounded = CompatReflect.newInstance(Class.forName(MOSS_SERVICE, false, cl), host, port, options)
            ?: return null
        val desc = descriptor ?: return null
        unitCallActive.set(true)
        try {
            val result = CompatReflect.callMethod(bounded, "blockingUnaryCall", desc, req, null) ?: return null
            val bytes = CompatReflect.callMethod(result, "toByteArray") as? ByteArray ?: return null
            return assembleReply(cl, original, aid, cid, bytes)
        } finally {
            unitCallActive.set(false)
        }
    }

    /** 解析 unite 回包 → 组装旧版 PlayViewReply；纯逻辑拆给测试。 */
    private fun assembleReply(cl: ClassLoader, original: Any, aid: Long, cid: Long, bytes: ByteArray): Any? {
        val response = ProtoWire.read(bytes)
        val video = ProtoWire.message(response, 1)
        if (video.isEmpty()) return null
        val arc = ProtoWire.read(ProtoWire.message(response, 6))
        // PGC、互动/DRM 内容或视频身份不匹配一律不翻译。
        if (ProtoWire.number(arc, 1) != 1L || ProtoWire.number(arc, 2) != aid || ProtoWire.number(arc, 3) != cid ||
            ProtoWire.number(arc, 4) != 0L || ProtoWire.message(arc, 6).isNotEmpty() || ProtoWire.number(arc, 6) != 0L
        ) {
            return null
        }
        var info = CompatReflect.callStatic(Class.forName("${PLAYURL_PKG}VideoInfo"), "parseFrom", video)
            ?: return null
        val selected = selectedStream(info) ?: return null
        val preview = ProtoWire.number(arc, 9) != 0L
        if (preview) {
            val allowed = ProtoWire.number(arc, 10)
            if (allowed <= 0L || CompatReflect.callMethod(selected, "hasSegmentVideo") != true) return null
            var mediaLength = 0L
            val segmentVideo = CompatReflect.callMethod(selected, "getSegmentVideo") ?: return null
            val segments = CompatReflect.callMethod(segmentVideo, "getSegmentList") as? List<*> ?: return null
            for (segment in segments) {
                val length = (segment?.let { CompatReflect.callMethod(it, "getLength") } as? Long) ?: return null
                if (length <= 0L || length > allowed - mediaLength) return null
                mediaLength += length
            }
            if (mediaLength <= 0L) return null
            val infoBuilder = CompatReflect.callMethod(info, "toBuilder") ?: return null
            // 旧播放器没有试看闸门：进度条必须终止于服务端试看边界。
            if (CompatReflect.callMethod(
                    infoBuilder, "setTimelength",
                    minOf(allowed, (CompatReflect.callMethod(info, "getTimelength") as? Long) ?: 0L),
                ) == null
            ) {
                return null
            }
            info = CompatReflect.callMethod(infoBuilder, "build") ?: return null
        }
        val builder = CompatReflect.callMethod(original, "toBuilder") ?: return null
        if (CompatReflect.callMethod(builder, "setVideoInfo", info) == null) return null
        val arcConf = mapArcConf(ProtoWire.message(response, 2))
        if (arcConf.isNotEmpty()) {
            val playArc = CompatReflect.callStatic(Class.forName("${PLAYURL_PKG}PlayArcConf"), "parseFrom", arcConf)
            if (playArc != null && CompatReflect.callMethod(builder, "setPlayArc", playArc) == null) return null
        }
        if (CompatReflect.callMethod(builder, "clearUpgradeLimit") == null) return null
        PreviewNotice.update(aid, if (preview) ProtoWire.message(response, 9) else null)
        Logger.i("compat", "player-unite resolved; preview=$preview")
        return CompatReflect.callMethod(builder, "build")
    }

    /** 与主播放画质一致、无错误码、可播（dash 无 pssh 或分段可下载）的流。 */
    private fun selectedStream(info: Any): Any? {
        val quality = (CompatReflect.callMethod(info, "getQuality") as? Int) ?: return null
        val streams = CompatReflect.callMethod(info, "getStreamListList") as? List<*> ?: return null
        for (stream in streams) {
            stream ?: continue
            val streamInfo = CompatReflect.callMethod(stream, "getStreamInfo") ?: continue
            if ((CompatReflect.callMethod(streamInfo, "getQuality") as? Int) != quality) continue
            if ((CompatReflect.callMethod(streamInfo, "getErrCodeValue") as? Int) != 0) continue
            if (CompatReflect.callMethod(stream, "hasDashVideo") == true) {
                val dash = CompatReflect.callMethod(stream, "getDashVideo") ?: continue
                val pssh = CompatReflect.callMethod(dash, "getWidevinePssh") as? String
                if (!pssh.isNullOrEmpty()) return null
                val baseUrl = CompatReflect.callMethod(dash, "getBaseUrl") as? String
                if (!baseUrl.isNullOrEmpty()) return stream
            }
            if (CompatReflect.callMethod(stream, "hasSegmentVideo") == true) {
                val segmentVideo = CompatReflect.callMethod(stream, "getSegmentVideo") ?: continue
                val segments = CompatReflect.callMethod(segmentVideo, "getSegmentList") as? List<*> ?: continue
                if (segments.isEmpty()) continue
                for (segment in segments) {
                    if (segment == null) return null
                    val url = CompatReflect.callMethod(segment, "getUrl") as? String
                    if (url.isNullOrEmpty()) return null
                }
                return stream
            }
        }
        return null
    }

    /** unite 播放开关号 → 旧版 PlayArcConf 字段号（上游逐条映射）。 */
    internal fun mapArcConf(source: ByteArray): ByteArray {
        val result = ProtoWire.Writer()
        for (f in ProtoWire.read(source)) {
            if (f.number != 1 || f.wire != 2) continue
            val entry = ProtoWire.read(f.bytes)
            val modern = ProtoWire.number(entry, 1).toInt()
            val legacy = when (modern) {
                in 1..8 -> modern + 1
                9 -> 1
                in 10..28 -> modern
                29 -> 30
                30 -> 31
                34 -> 29
                else -> 0
            }
            if (legacy == 0) continue
            result.message(legacy, ProtoWire.message(entry, 2))
        }
        return result.bytes()
    }
}
