package com.bilipnp.app.feature.roam

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import com.bilipnp.app.BuildConfig
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **装扮页自动抓取（2026-11-08 第四版：钩 WebView 主框架 URL）**。
 *
 * 前面几条路都不通（okhttp 拦截器看不到请求、MWebActivity 不命中、JS 桥不回调、
 * addJavascriptInterface 零日志），说明装扮页是 h5 且数据由页面自己取。
 *
 * 但**页面 URL 本身**一定带 `item_id`（分享链接就是 `…/h5/garb/detail?item_id=33346`），
 * 而 h5 页面在 App 里必然经过 `WebView.loadUrl(String)` 或 `loadUrl(String, Map)`。
 * 钩这两个方法，从 URL 里提 id → 调公开接口抓取 → 入库 + 应用。
 *
 * 同时打开 WebView 远程调试开关，方便以后用 `chrome://inspect` 直接看页面。
 */
internal object GarbPageFeature {

    private const val TAG = "roam"
    private const val F = "roam.garb_page"
    private const val SITE = 149
    private const val SIG = "roam.garb_page(WebView#loadUrl)"

    private val ID_RE = Regex("""(?:item_id=|/detail/|itemId=)(\d{2,12})""")

    fun install(xp: XposedInterface, cl: ClassLoader) {
        // ★ 2026-12-04 安全批1：调试开关绝不进发布包。
        //   原实现在生产路径**无条件** `setWebContentsDebuggingEnabled(true)`，
        //   等于把宿主进程所有 WebView（含带登录态的 H5 页面）交给 chrome://inspect 接管。
        if (BuildConfig.DEBUG) enableWebViewDebugging()

        val wv = runCatching { Class.forName("android.webkit.WebView", false, cl) }.getOrNull()
        if (wv == null) {
            Logger.w(TAG, "garb_page: WebView class missing")
            return
        }
        var armed = 0
        for (name in listOf("loadUrl", "postUrl")) {
            val m = runCatching {
                wv.declaredMethods.firstOrNull {
                    it.name == name && it.parameterCount >= 1 &&
                        it.parameterTypes[0] == String::class.java
                }
            }.getOrNull() ?: continue
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG + "/" + name))
                    .intercept { chain ->
                        runCatching { onUrl(chain.getArg(0) as? String) }
                        chain.proceed()
                    }
            }.isSuccess
            if (ok) armed++
        }
        HookRegistry.register(F, SITE, SIG, resolved = armed > 0, armed = armed > 0,
            reason = if (armed > 0) "armed on WebView#loadUrl" else "loadUrl not found")
        Logger.i(TAG, "garb_page: armed=$armed")
    }

    /**
     * 打开 WebView 远程调试（chrome://inspect 可见）。
     *
     * 注意：必须在**主线程**且 WebView 类可用之后调用，否则会抛
     * `InvocationTargetException`（真机实测：在 hook 安装线程直接调用会失败）。
     */
    private fun enableWebViewDebugging() {
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val m = WebView::class.java.getMethod(
                    "setWebContentsDebuggingEnabled", Boolean::class.javaPrimitiveType,
                )
                m.invoke(null, true)
                Logger.i(TAG, "garb_page: webview debugging enabled")
            }.onFailure {
                Logger.w(
                    TAG,
                    "garb_page: debug flag failed " + it.javaClass.simpleName +
                        " cause=" + (it.cause?.javaClass?.simpleName ?: "-"),
                )
            }
        }
    }

    private fun onUrl(url: String?) {
        val u = url ?: return
        if (!u.contains("garb", ignoreCase = true)) return
        val id = ID_RE.find(u)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return
        Logger.i(TAG, "garb_page: url hit id=" + id)
        Thread({
            val body = GarbCrawler.fetch(id)
            val name = if (body != null) ThemeLibrary.save(body, "item_$id") else null
            Handler(Looper.getMainLooper()).post {
                if (name == null) {
                    Logger.w(TAG, "garb_page: fetch failed id=" + id)
                    return@post
                }
                val item = ThemeLibrary.items().firstOrNull { it.name == name }
                val ctx = Prefs.appContext
                if (item != null && ctx != null) {
                    ThemeApplyFeature.apply(ctx, item.json) { msg ->
                        Handler(Looper.getMainLooper()).post { toast(msg) }
                    }
                } else {
                    toast("已获取「$name」，去 美化→本地装扮 应用")
                }
            }
        }, "garb-page-fetch").apply { isDaemon = true }.start()
    }

    private fun toast(msg: String) {
        runCatching {
            android.widget.Toast.makeText(Prefs.appContext, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
