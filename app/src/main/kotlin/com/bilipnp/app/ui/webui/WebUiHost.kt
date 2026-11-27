package com.bilipnp.app.ui.webui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Activity-scoped renderer for the original module-owned settings page. Never pool Activity WebViews. */
internal class WebUiHost(private val ctx: Context) {
    interface Bridge {
        fun status(): JSONObject
        fun nodes(page: String): JSONObject
        fun pickItems(page: String): JSONObject
        fun pickWrite(page: String, values: List<String>)
        fun log(): String
        fun logEntries(kind: String, date: String): JSONObject
        fun systemDark(): Boolean
        fun backupExport(): String
        fun backupImport(): String
        fun backupReset(): String
        fun fontStack(): String
        fun crashLog(): String
        fun clearLog()
        fun clearCrashLog()
        fun saveLog(kind: String): String
        fun shareLog(kind: String)
        fun write(key: String, type: String, value: Any?)
        fun cycle(key: String): JSONObject
        fun appearance(): JSONObject
        fun resetAppearance()
        fun lensParam(param: String, value: Int)
        fun lensParamReset()
        fun wallpaper(): String?
        fun thumbnails(): JSONArray
        fun restartHost()
        fun exitMenu()
    }

    var webView: WebView? = null
        private set
    private val main = Handler(Looper.getMainLooper())
    // Independent reads may run concurrently. Edits and closes keep page order, even on a fast slider.
    private val reads = Executors.newFixedThreadPool(2) { job -> Thread(job, "bilinp-menu-read").apply { isDaemon = true } }
    private val edits = Executors.newSingleThreadExecutor { job -> Thread(job, "bilinp-menu-edit").apply { isDaemon = true } }
    @Volatile private var dispatcher: ((String, JSONObject) -> Any?)? = null
    @Volatile private var closed = false
    private var rendererGone: (() -> Unit)? = null
    private var listenerInstalled = false

    fun build(bridge: Bridge): View = buildPage(
        { method, args -> MenuCommands.call(bridge, method, args) },
        {
            if (ctx is android.app.Activity && !ctx.isFinishing && !ctx.isDestroyed) {
                ctx.setContentView(message("设置页面的渲染进程已退出。请返回后重新打开。"))
            }
        },
    )

    fun buildLocal(bridge: Bridge, onRendererGone: () -> Unit): View =
        buildPage({ method, args -> MenuCommands.call(bridge, method, args) }, onRendererGone)

    private val inHost = ctx.packageName == com.bilipnp.app.core.framework.HOST_PACKAGE
    private fun asset(path: String): java.io.InputStream = if (inHost)
        com.bilipnp.app.ui.nativeui.ModuleAssets.open(ctx, path) else ctx.assets.open(path)

    fun refreshWallpaper() = eval("if(window.BiliNPApp && BiliNPApp.refreshWallpaper) BiliNPApp.refreshWallpaper()")

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildPage(dispatch: (String, JSONObject) -> Any?, onRendererGone: () -> Unit): View {
        check(Looper.myLooper() === Looper.getMainLooper()) { "Create menu on its UI thread" }
        check(!closed && webView == null) { "WebUiHost owns exactly one page" }
        // The document is always the exact bundled menu, never a network URL or a host page.
        val html = runCatching { asset(PAGE_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() } }
            .getOrNull()?.takeIf { it.contains("<head>") && it.contains("id=\"page-settings\"") }
            ?: return unavailable("页面资源读取失败，请重新打开模块设置。")
        val supported = runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) }
            .getOrDefault(false)
        if (!supported) return unavailable("当前系统 WebView 未提供设置所需的消息接口。请更新系统 WebView 后重新打开。")

        val mode = if (inHost) "<script>window.__bilinpBoundedGpu=true;</script>" else NO_WEBGL
        val laidOut = if (inHost) BudgetedViewport.withLogicalViewport(html, ctx) else html
        val pageBytes = laidOut.replaceFirst("<head>", "<head>" + PAGE_POLICY + mode).toByteArray(Charsets.UTF_8)
        val web = runCatching { WebView(ctx) }.getOrElse { return unavailable("系统 WebView 未能启动，请返回后重试。") }
        webView = web
        dispatcher = dispatch
        rendererGone = onRendererGone
        return runCatching {
            if (inHost) {
                // Inherit the Activity's accelerated renderer. LAYER_TYPE_HARDWARE would allocate a separate
                // texture for the entire View; LAYER_TYPE_NONE uses the existing window compositor instead.
                web.setLayerType(View.LAYER_TYPE_NONE, null)
                web.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) { android.util.Log.i(TAG, "WebView hardware=${v.isHardwareAccelerated}") }
                    override fun onViewDetachedFromWindow(v: View) = Unit
                })
            }
            web.setBackgroundColor(Color.TRANSPARENT)
            web.isVerticalScrollBarEnabled = false
            web.overScrollMode = View.OVER_SCROLL_NEVER
            web.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                // HTTPS is a virtual origin; the client returns an explicit 404 for every unhandled request.
                blockNetworkLoads = false
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = inHost
                loadWithOverviewMode = false
                textZoom = 100
            }
            web.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (request.method != "GET" || !trustedOrigin(request.url)) return blocked()
                    if (request.isForMainFrame) {
                        if (request.url.toString() != PAGE_URL) return blocked()
                        return WebResourceResponse("text/html", "UTF-8", 200, "OK",
                            mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"),
                            ByteArrayInputStream(pageBytes))
                    }
                    val path = request.url.encodedPath?.removePrefix("/assets/") ?: return blocked()
                    val mime = when {
                        path in FONT_ASSETS -> "font/ttf"
                        BACKGROUND.matches(path) -> "image/jpeg"
                        else -> return blocked()
                    }
                    return runCatching {
                        WebResourceResponse(mime, null, asset(path)).apply {
                            responseHeaders = mapOf("X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-cache")
                        }
                    }.getOrElse { blocked() }
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.url.toString() != PAGE_URL
                @Deprecated("Legacy API")
                override fun shouldOverrideUrlLoading(view: WebView, url: String) = url != PAGE_URL
                override fun onPageFinished(view: WebView, url: String) {
                    if (!closed && view === webView && url == PAGE_URL) {
                        view.evaluateJavascript("!!(window.BiliNPApp && window.BiliNP && document.getElementById('page-settings'))") { ready ->
                            android.util.Log.i(TAG, "local menu DOM+bridge ready=$ready")
                        }
                        if (inHost) main.postDelayed({ if (!closed && webView === view) {
                            view.evaluateJavascript("window.LensFX && LensFX.diagnostics && LensFX.diagnostics()") {
                                android.util.Log.i(TAG, "optics=$it web=${view.width}x${view.height} hardware=${view.isHardwareAccelerated}")
                            }
                        } }, 1500)
                    }
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (view !== webView || closed) return true
                    android.util.Log.w(TAG, "menu renderer ended; crash=${detail.didCrash()}")
                    val notify = rendererGone
                    release(rendererDead = true)
                    notify?.invoke() // show an error/finish; no automatic re-open loop
                    return true
                }
            }
            WebViewCompat.addWebMessageListener(web, BRIDGE_NAME, setOf(ORIGIN)) { view, msg, source, isMainFrame, proxy ->
                if (view === webView && !closed && isMainFrame && trustedOrigin(source)) {
                    val text = runCatching { msg.data }.getOrNull()
                    if (text != null) handle(text) { proxy.postMessage(it) }
                }
            }
            listenerInstalled = true
            // Keep the CSS glass fallback. A wallpaper must never be a prerequisite for the settings UI.
            web.loadUrl(PAGE_URL)
            if (inHost) BudgetedViewport(ctx,web) else web
        }.getOrElse { unavailable("设置页面未能载入，请返回后重试。") }
    }

    private fun handle(text: String, reply: (String) -> Unit) {
        val req = runCatching { JSONObject(text) }.getOrNull() ?: return
        val id = req.optString("id")
        if (id.isEmpty() || id.length > 64) return
        val method = req.optString("method")
        val args = req.optJSONObject("args") ?: JSONObject()
        val executor = when (method) {
            "status", "nodes", "pickItems", "log", "logEntries", "crashLog", "systemDark", "fontStack",
            "appearance", "wallpaper", "thumbnails" -> reads
            else -> edits
        }
        try {
            executor.execute {
                val call = dispatcher ?: return@execute
                if (closed) return@execute
                val data = runCatching { if (MenuCommands.accepts(method)) call(method, args) else null }
                    .getOrElse { android.util.Log.w(TAG, "menu request failed: ${it.javaClass.simpleName}"); null }
                val envelope = JSONObject().put("id", id).put("data", data ?: JSONObject.NULL).toString()
                main.post { if (!closed && webView != null) runCatching { reply(envelope) } }
            }
        } catch (_: RejectedExecutionException) { /* Activity already detached. */ }
    }

    private fun eval(script: String) {
        if (!closed) main.post { if (!closed) runCatching { webView?.evaluateJavascript(script, null) } }
    }
    fun pushRefresh() = eval("if(window.__bilinpRefreshSub)window.__bilinpRefreshSub()")
    fun pushWallpaperWithUrl(url: String) = eval("if(window.__bilinpSetWallpaper)window.__bilinpSetWallpaper(${JSONObject.quote(url)})")
    fun refresh(what: String) = eval("if(window.__bilinpRefresh)window.__bilinpRefresh(${JSONObject.quote(what)})")

    private fun message(text: String) = TextView(ctx).apply {
        gravity = android.view.Gravity.CENTER
        val p = (24 * resources.displayMetrics.density).toInt()
        setPadding(p, p, p, p)
        this.text = text
    }
    private fun unavailable(reason: String): View {
        android.util.Log.w(TAG, reason)
        release(rendererDead = false)
        return message(reason)
    }

    /** Call from the owner's onDestroy. Nothing from this Activity is retained for the next open. */
    fun close() {
        if (Looper.myLooper() === Looper.getMainLooper()) release(rendererDead = false)
        else main.post { release(rendererDead = false) }
    }
    private fun release(rendererDead: Boolean) {
        if (closed) return
        closed = true
        dispatcher = null
        rendererGone = null
        reads.shutdownNow()
        edits.shutdownNow()
        main.removeCallbacksAndMessages(null)
        val web = webView
        webView = null
        if (web != null) {
            if (!rendererDead && listenerInstalled) runCatching { WebViewCompat.removeWebMessageListener(web, BRIDGE_NAME) }
            if (!rendererDead) runCatching { web.stopLoading() }
            runCatching { (web.parent as? ViewGroup)?.removeView(web) }
            runCatching { web.destroy() }
        }
        listenerInstalled = false
    }

    private companion object {
        const val TAG = "BiliNP-WebUI"
        const val BRIDGE_NAME = "BiliNP"
        const val DOMAIN = "appassets.androidplatform.net"
        const val ORIGIN = "https://$DOMAIN"
        const val PAGE_ASSET = "webui/index.html"
        const val PAGE_URL = "$ORIGIN/assets/$PAGE_ASSET"
        val FONT_ASSETS = setOf("fonts/LXGWWenKai-Subset-Regular.ttf", "fonts/LXGWWenKai-Subset-Medium.ttf")
        val BACKGROUND = Regex("backgrounds/2233_[1-8]\\.jpg")
        fun trustedOrigin(uri: Uri) = uri.scheme == "https" && uri.host.equals(DOMAIN, ignoreCase = true) &&
            uri.userInfo == null && (uri.port == -1 || uri.port == 443)
        fun blocked() = WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
            mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
        const val PAGE_POLICY = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; " +
            "script-src 'unsafe-inline'; style-src 'unsafe-inline'; font-src 'self'; img-src 'self' data: blob:; " +
            "connect-src 'none'; frame-src 'none'; worker-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'\">"
        const val NO_WEBGL = "<script>(function(){try{document.documentElement.classList.add('no-webgl');" +
            "var old=HTMLCanvasElement.prototype.getContext;HTMLCanvasElement.prototype.getContext=function(t){" +
            "return /webgl/i.test(String(t))?null:old.apply(this,arguments)};}catch(e){}})();</script>"
    }
}
