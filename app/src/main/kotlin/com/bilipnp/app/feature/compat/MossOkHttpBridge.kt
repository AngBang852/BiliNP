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

    /**
     * 原始 wrapper → 代理 wrapper（避免每次调用都新建代理，引发 equals 抖动）。
     *
     * ★★ 2026-12-04 修（审核 P1-42）：原来是 `WeakHashMap<Any, Any>` —— **value 强引用 key**。
     *   代理的 `InvocationHandler` 捕获了 `original`（正是这个 Map 的 key），
     *   于是 `value → original` 形成强引用链 ⇒ key 永远不会被 GC ⇒ **弱引用完全失效**，
     *   条目只增不减。
     *
     *   现在 value 换成 `WeakReference`：key 与 value 互不阻塞回收。
     *   缓存失效只会导致「重建一个 `newProxyInstance`」（微秒级），功能无影响。
     */
    private val proxyCache = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, java.lang.ref.WeakReference<Any>>(),
    )

    /**
     * 原始 client → **已挂拦截器**的 client（弱引用）。
     *
     * `wrapper.get()` 每次都会 `newBuilder().addInterceptor(...).build()`。OkHttp 的
     * `newBuilder()` 会共享连接池 / Dispatcher / cache（只有配置项是复制的），所以这里
     * 不是"每次一套连接池"那种灾难；但同一份 client 反复派生仍然白造对象。
     * 用这张表按原始 client 缓存派生结果。
     */
    private val clientCache = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, java.lang.ref.WeakReference<Any>>(),
    )

    /**
     * **我们派生出来的** client 集合（弱引用）。
     *
     * 幂等闸：如果宿主把 `get()` 的返回值缓存起来、又作为「原始 client」传回来
     * （例如某个中间层把 wrapper 包了一层），`attach()` 会再挂一个拦截器 ⇒
     * 同一请求被 handler 处理两次（净化做两遍、反馈改写两次）。
     * 命中这张表就直接原样返回。
     */
    private val wrappedResults: MutableSet<Any> = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<Any, Boolean>(),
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
                    // ★ 2026-12-04：value 现在是 WeakReference，取值要 .get()
                    proxyCache[original]?.get()?.let { return@intercept it }
                    val proxy = makeWrapperProxy(original, cl, wrapper, iface, clientCls)
                    proxyCache[original] = java.lang.ref.WeakReference(proxy)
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

    /**
     * 给 [client] 挂上拦截器，返回派生出的 client。
     *
     * ★★ 2026-12-04 修（审核 P1-42），两道闸：
     * 1. **幂等**：如果传进来的 client 本身就是我们派生出来的（宿主缓存了 `get()` 的返回值
     *    又传回来），直接原样返回 —— 否则会在已带拦截器的 client 上再叠一个，
     *    同一请求被 handler 处理两次。
     * 2. **复用**：同一个原始 client 只派生一次（`clientCache`）。
     *
     * 注意 OkHttp 的 `newBuilder()` 会共享连接池 / Dispatcher / cache，
     * 所以这里"新建 client"并不是"新建一套连接池"，开销远小于直觉。
     */
    private fun attach(client: Any, cl: ClassLoader, iface: Class<*>): Any {
        if (wrappedResults.contains(client)) return client
        clientCache[client]?.get()?.let { return it }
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
        val built = CompatReflect.callMethod(withInterceptor, "build") ?: client
        if (built !== client) {
            clientCache[client] = java.lang.ref.WeakReference(built)
            wrappedResults.add(built)
        }
        return built
    }
}
