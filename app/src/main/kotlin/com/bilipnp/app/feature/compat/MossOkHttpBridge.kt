package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 9.20.0 的 **moss okhttp 汇聚点**。
 *
 * 7.4.0 时代所有 okhttp 改写项（搜索净化 / 番剧广告 / 弹幕反馈 / PlayerUniteFix）
 * 都挂 `com.bilibili.lib.moss.internal.impl.okhttp.interceptor.a#intercept`。
 * 9.20.0 这个包整包消失（`LIKE 'com.bilibili.lib.moss.internal.impl.okhttp.interceptor.%'` = 0 类）。
 *
 * 9.20.0 的落点：
 * - `OkHttpWrapper` 是**接口**（`get()` 是 abstract），不能直接 hook；
 * - 真正的入口是静态方法 `com.bilibili.lib.moss.utils.RuntimeHelper#getOkhttpWrapper()`，
 *   它返回 OkHttpWrapper 实例。
 * ⇒ 这里 hook `RuntimeHelper#getOkhttpWrapper()`，把返回值包成**动态代理**（实现 OkHttpWrapper），
 *   代理的 `get()` 返回 `newBuilder().addInterceptor(...)` 处理过的 OkHttpClient。
 */
internal object MossOkHttpBridge {

    private const val TAG = "compat"
    private const val F = HookRegistry.FEATURE_COMPAT
    private const val SITE = 90
    private const val SIG = "compat.moss_okhttp_bridge(RuntimeHelper#getOkhttpWrapper)"

    private const val RUNTIME_HELPER = "com.bilibili.lib.moss.utils.RuntimeHelper"
    private const val OKHTTP_WRAPPER = "com.bilibili.lib.moss.utils.di.OkHttpWrapper"
    private const val OKHTTP_INTERCEPTOR = "okhttp3.Interceptor"
    private const val OKHTTP_CLIENT = "okhttp3.OkHttpClient"

    /** key → handler(response) -> response?（null = 不改） */
    private val handlers = java.util.concurrent.CopyOnWriteArrayList<Pair<String, (Any) -> Any?>>()

    /** key → handler(request) -> newRequest?（null = 不改；2026-12-03 直播原画需要改请求 URL）。 */
    private val requestHandlers = java.util.concurrent.CopyOnWriteArrayList<Pair<String, (Any) -> Any?>>()

    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 原始 wrapper → 代理 wrapper（避免每次调用都新建代理，引发 equals 抖动）。 */
    private val proxyCache = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, Any>(),
    )

    fun add(key: String, handler: (Any) -> Any?) {
        handlers.removeAll { it.first == key }
        handlers.add(key to handler)
    }

    /** 请求侧改写（改 URL / header）。在 `proceed` 之前跑，返回 null 表示不改。 */
    fun addRequest(key: String, handler: (Any) -> Any?) {
        requestHandlers.removeAll { it.first == key }
        requestHandlers.add(key to handler)
    }

    fun install(xp: XposedInterface, cl: ClassLoader): Boolean {
        if (installed.get()) return true
        val helper = runCatching { Class.forName(RUNTIME_HELPER, false, cl) }.getOrNull()
        val wrapper = runCatching { Class.forName(OKHTTP_WRAPPER, false, cl) }.getOrNull()
        val iface = runCatching { Class.forName(OKHTTP_INTERCEPTOR, false, cl) }.getOrNull()
        val clientCls = runCatching { Class.forName(OKHTTP_CLIENT, false, cl) }.getOrNull()
        if (helper == null || wrapper == null || iface == null || clientCls == null) {
            Logger.w(
                TAG,
                "moss_okhttp_bridge: missing helper=$helper wrapper=$wrapper iface=$iface client=$clientCls",
            )
            return false
        }
        val getWrapper = CompatReflect.findMethod(helper, "getOkhttpWrapper", 0) ?: run {
            Logger.w(TAG, "moss_okhttp_bridge: getOkhttpWrapper not found")
            return false
        }
        val ok = runCatching {
            xp.hook(getWrapper)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val original = chain.proceed() ?: return@intercept null
                    if (!wrapper.isInstance(original)) return@intercept original
                    val cached = proxyCache[original]
                    if (cached != null) return@intercept cached
                    val proxy = makeWrapperProxy(original, cl, wrapper, iface, clientCls)
                    proxyCache[original] = proxy
                    proxy
                }
            true
        }.onFailure {
            Logger.w(TAG, "moss_okhttp_bridge: hook failed " + it.javaClass.simpleName + ": " + it.message)
        }.getOrDefault(false)
        installed.set(ok)
        Logger.i(TAG, "moss_okhttp_bridge: armed=$ok wrapper=$RUNTIME_HELPER#getOkhttpWrapper")
        return ok
    }

    private fun makeWrapperProxy(
        original: Any,
        cl: ClassLoader,
        wrapperCls: Class<*>,
        iface: Class<*>,
        clientCls: Class<*>,
    ): Any {
        var proxy: Any? = null
        proxy = java.lang.reflect.Proxy.newProxyInstance(cl, arrayOf(wrapperCls)) { _, method, args ->
            when (method.name) {
                "get" -> {
                    val client = CompatReflect.callMethod(original, "get")
                    if (client == null || !clientCls.isInstance(client)) {
                        client
                    } else {
                        runCatching { attach(client, cl, iface) }.getOrDefault(client)
                    }
                }
                "equals" -> args?.getOrNull(0) === proxy
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "BiliNP-MossOkHttpWrapper"
                else -> runCatching { method.invoke(original, *(args ?: emptyArray())) }.getOrNull()
            }
        }
        return proxy
    }

    private fun attach(client: Any, cl: ClassLoader, iface: Class<*>): Any {
        val builder = CompatReflect.callMethod(client, "newBuilder") ?: return client
        var proxy: Any? = null
        proxy = java.lang.reflect.Proxy.newProxyInstance(cl, arrayOf(iface)) { _, method, args ->
            when (method.name) {
                "intercept" -> {
                    val c = args?.getOrNull(0) ?: return@newProxyInstance null
                    var req = CompatReflect.callMethod(c, "request")
                    for ((_, h) in requestHandlers) {
                        val r = runCatching { h(req ?: return@runCatching null) }.getOrNull()
                        if (r != null) req = r
                    }
                    var resp = CompatReflect.callMethod(c, "proceed", req)
                    for ((_, h) in handlers) {
                        val r = runCatching { h(resp ?: return@runCatching null) }.getOrNull()
                        if (r != null) resp = r
                    }
                    resp
                }
                "equals" -> args?.getOrNull(0) === proxy
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "BiliNP-MossOkHttp"
                else -> null
            }
        }
        val withInterceptor = CompatReflect.callMethod(builder, "addInterceptor", proxy) ?: builder
        return CompatReflect.callMethod(withInterceptor, "build") ?: client
    }
}
