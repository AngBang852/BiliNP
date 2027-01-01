package com.bilipnp.app.feature.roam

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.io.ByteArrayInputStream

/**
 * **空间头图替换（9.21 H5 版）**。
 *
 * ## 为什么需要这一版
 *
 * 9.21 的 UP 主空间页已改成 H5：`LocalAuthorSpaceActivity` 里嵌 `HiloWebView`，
 * 旧的原生钩子锚点 `SpaceHeaderFragment2` 在 9.21 根本不存在（见 [SpaceCoverImageHook]）。
 * 头图由网页自己渲染，`file://` 在 https 页面里进不去 ⇒ 以前「应用不生效」。
 *
 * ## 做法（两步）
 *
 * 1. **JS 注入**：页面加载后注入脚本，先接管 `XMLHttpRequest` / `fetch` 抓空间接口里的
 *    头图 URL（`data.header.archive.imageUrl` → `imageUrl` → `nightImageUrl`），
 *    再扫描 DOM，把 `background-image` / `<img src>` 里命中该 URL 的元素换成**哨兵 URL**。
 *    - 静图：换背景图（[SENTINEL_IMAGE]）；
 *    - 动图：在头图元素里插一个 `<video>` 覆盖层（[SENTINEL_MOTION]）。
 * 2. **请求拦截**：钩 `HiloClient#shouldInterceptRequest`，命中哨兵 URL 时直接回
 *    **本地文件字节**（`WebResourceResponse`），不走网络。
 *
 * 动图（WebP/GIF/MP4）原样返回字节，WebView 自己就会播 —— 不需要额外解码。
 */
internal object SpaceHeaderWebHook {


    // 2026-12-31 审核修复（P2-2）：基础 Web 拦截/响应子系统整体搬到 SpaceHeaderResponse.kt，下面为入边名字的薄委托 / 别名。
    private const val TAG = SpaceHeaderResponse.TAG
    private const val FEATURE = SpaceHeaderResponse.FEATURE
    private const val SITE = SpaceHeaderResponse.SITE
    private const val SIG = SpaceHeaderResponse.SIG
    internal const val SENTINEL_IMAGE = SpaceHeaderResponse.SENTINEL_IMAGE
    internal const val SENTINEL_MOTION = SpaceHeaderResponse.SENTINEL_MOTION
    internal const val SENTINEL_PENDANT = SpaceHeaderResponse.SENTINEL_PENDANT

    private var ownSpace
        get() = SpaceHeaderResponse.ownSpace
        set(v) { SpaceHeaderResponse.ownSpace = v }

    private fun logIntercept(url: String?) = SpaceHeaderResponse.logIntercept(url)

    private fun updateOwnSpaceFromUrl(url: String?) = SpaceHeaderResponse.updateOwnSpaceFromUrl(url)

    private fun installBaseWebHooks(xp: IHookBridge, cl: ClassLoader) = SpaceHeaderResponse.installBaseWebHooks(xp, cl)

    private fun inject(web: WebView) = SpaceHeaderResponse.inject(web)

    private fun fetch(url: String): String? = SpaceHeaderResponse.fetch(url)

    private fun localResponse(url: String?, ctx: android.content.Context?): WebResourceResponse? =
        SpaceHeaderResponse.localResponse(url, ctx)

    private fun buildJs(motion: Boolean, nameOff: Boolean = false, pendantOn: Boolean = false): String =
        SpaceHeaderResponse.buildJs(motion, nameOff, pendantOn)


    private const val HILO_CLIENT = "com.bilibili.common.hilowebview.client.HiloClient"

    /** `loadUrl` 诊断计数（前 12 条打 URL）。 */
    @Volatile
    private var urlProbe = 0

    fun install(xp: IHookBridge, cl: ClassLoader) {
        SelfMid.install(cl)
        val cls = runCatching { Class.forName(HILO_CLIENT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(FEATURE, SITE, SIG, false, false, "class not found: $HILO_CLIENT")
            Logger.w(TAG, "space_cover_web: HiloClient not found")
            return
        }
        installOwnSpaceProbe(xp, cl)
        installActivityProbe(xp, cl)
        installLoadUrlProbe(xp, cl)
        // ★ 2026-12-07：`HiloClient` 的 onPageFinished 在真机上没触发（页面可能不走它），
        //   改挂**框架基类** —— `WebView.loadUrl` / `WebViewClient` 一定会被调到。
        installBaseWebHooks(xp, cl)

        // 1) 请求拦截：哨兵 URL -> 本地字节 ----
        val interceptOk = runCatching {
            val m = cls.getDeclaredMethod(
                "shouldInterceptRequest",
                WebView::class.java,
                WebResourceRequest::class.java,
            ).also { it.isAccessible = true }
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG))
                .intercept { chain ->
                    val req = chain.getArg(1) as? WebResourceRequest
                    val url = runCatching { req?.url?.toString() }.getOrNull()
                    logIntercept(url)
                    // 哨兵 URL 只会在 JSON 改写命中后出现（别人的空间不会被改写），
                    // 所以这里无条件供给本地字节即可。
                    val web = chain.getArg(0) as? WebView
                    val resp = localResponse(url, web?.context)
                    if (resp != null) return@intercept resp
                    chain.proceed()
                }
        }.isSuccess
        HookRegistry.register(
            FEATURE, SITE, SIG, true, interceptOk,
            if (interceptOk) "armed on $HILO_CLIENT#shouldInterceptRequest" else "hook() failed",
        )

        // 2) JS 注入：页面加载后换头图 ----
        val jsOk = runCatching {
            val m = cls.getDeclaredMethod(
                "onPageFinished",
                WebView::class.java,
                String::class.java,
            ).also { it.isAccessible = true }
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#js"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    val web = chain.getArg(0) as? WebView
                    val url = chain.getArg(1) as? String
                    Logger.i(
                        TAG,
                        "space_cover_web: page_finished own=" + ownSpace +
                            " u=" + url.orEmpty().take(120),
                    )
                    if (web != null && ownSpace && isSpaceUrl(url)) {
                        val motion = SpaceCoverOverride.localMotionFile() != null
                        runCatching { web.evaluateJavascript(buildJs(motion), null) }
                            .onFailure { Logger.w(TAG, "space_cover_web: inject failed ${it.javaClass.simpleName}") }
                    }
                    ret
                }
        }.isSuccess
        HookRegistry.register(
            FEATURE, SITE, SIG + "#js", true, jsOk,
            if (jsOk) "armed on $HILO_CLIENT#onPageFinished" else "hook() failed",
        )
        Logger.i(TAG, "space_cover_web: armed intercept=$interceptOk js=$jsOk")
    }

    /** 只对空间页注入。 */
    private fun isSpaceUrl(url: String?): Boolean {
        val u = url.orEmpty().lowercase()
        return u.contains("space.bilibili.com") || u.contains("/space/") || u.contains("author")
    }

    /**
     * 钩 `LocalAuthorSpaceActivity#onCreate`，从 Intent 的 `mid` extra 判断
     * 这次打开的是不是自己的空间。
     *
     * 宿主源码（9.21，`_scratch/host921-search`）：
     * `long longExtra = intent.getLongExtra("mid", 0L);`
     */
    private fun installOwnSpaceProbe(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity", false, cl)
        }.getOrNull()
        if (cls == null) {
            Logger.w(TAG, "space_cover_web: space activity class not found")
            return
        }
        val m = runCatching {
            cls.getDeclaredMethod("onCreate", android.os.Bundle::class.java)
                .also { it.isAccessible = true }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "space_cover_web: onCreate(Bundle) not found")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#mid"))
                .intercept { chain ->
                    val act = chain.thisObject!!
                    val mid = runCatching {
                        val intent = act.javaClass.getMethod("getIntent").invoke(act)
                            as? android.content.Intent
                        intent?.getLongExtra("mid", 0L) ?: 0L
                    }.getOrDefault(0L)
                    val self = SelfMid.get()
                    ownSpace = mid > 0L && self.isNotBlank() && mid.toString() == self
                    Logger.i(
                        TAG,
                        "space_cover_web: own_space=" + ownSpace +
                            " page_mid=" + mid + " self=" + self,
                    )
                    chain.proceed()
                }
        }.isSuccess
        Logger.i(TAG, "space_cover_web: mid probe armed=" + ok)
    }

    /**
     * 兜底：钩 `HiloWebView#loadUrl`，从 URL 里解析 mid。
     *
     * `onCreate` 的 mid extra 拿不到时（类/方法改名、或 Activity 由别的入口起），
     * 用页面 URL 判定；两者结果都写同一个 [ownSpace]。
     */
    private fun installLoadUrlProbe(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.common.hilowebview.view.HiloWebView", false, cl)
        }.getOrNull() ?: return
        var n = 0
        for (m in cls.declaredMethods.filter {
            it.name == "loadUrl" && it.parameterCount >= 1 &&
                it.parameterTypes[0] == String::class.java
        }) {
            runCatching {
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#url" + m.parameterCount))
                    .intercept { chain ->
                        updateOwnSpaceFromUrl(chain.getArg(0) as? String)
                        chain.proceed()
                    }
                n++
            }.onFailure { Logger.d(TAG, "space_cover_web: loadUrl hook ${it.javaClass.simpleName}") }
        }
        Logger.i(TAG, "space_cover_web: url probe hooks=" + n)
    }

    /**
     * 从 `/x/v2/space` 响应里取空间主人的 mid，判定是不是自己的空间。
     *
     * 真机实证：`space json: hit /x/v2/space` —— 空间数据走宿主 okhttp，
     * 这条比 `onCreate` 的 intent extra 更可靠（9.21 的 mid 在 data URI 里，
     * `getLongExtra("mid")` 拿不到）。
     */
    fun observeSpaceJson(text: String?) {
        if (text == null) return
        runCatching {
            val data = org.json.JSONObject(text).optJSONObject("data") ?: return
            val mid = data.optLong("mid", 0L).takeIf { it > 0L }
                ?: data.optJSONObject("card")?.optLong("mid", 0L)?.takeIf { it > 0L }
                ?: 0L
            if (mid <= 0L) return
            val self = SelfMid.get()
            ownSpace = self.isNotBlank() && mid.toString() == self
            Logger.i(
                TAG,
                "space_cover_web: own_space(json)=" + ownSpace +
                    " midLen=" + mid.toString().length + " selfMatch=" + (mid.toString() == self),
            )
            // 2027-01-02：确认为自己的空间 → 立刻补注入（原来只等延迟队列，首帧会先露出官方图）。
            if (ownSpace) SpaceHeaderResponse.onOwnSpaceConfirmed()
        }
    }

    /**
     * 兜底：钩框架 `Activity#onCreate(Bundle)`。
     *
     * 9.21 的 `LocalAuthorSpaceActivity#onCreate` 钩子没触发（类可能由别的 loader 加载），
     * 但基类 `Activity#onCreate` 一定会被调到（子类 `super.onCreate` 链）。
     * 从 Intent 的 data URI `activity://main/authorspace?mid=<mid>` 取 mid。
     */
    private fun installActivityProbe(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName("android.app.Activity", false, cl) }.getOrNull() ?: return
        val m = runCatching {
            cls.getDeclaredMethod("onCreate", android.os.Bundle::class.java)
                .also { it.isAccessible = true }
        }.getOrNull() ?: return
        runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#act"))
                .intercept { chain ->
                    val act = chain.thisObject!!
                    if (act != null && act.javaClass.name.contains("LocalAuthorSpaceActivity")) {
                        runCatching {
                            val intent = act.javaClass.getMethod("getIntent").invoke(act)
                                as? android.content.Intent
                            val data = intent?.dataString.orEmpty()
                            val mid = Regex("""mid=(\d+)""").find(data)?.groupValues?.get(1)
                                ?: intent?.getLongExtra("mid", 0L)?.takeIf { it > 0L }?.toString()
                            if (mid != null) {
                                val self = SelfMid.get()
                                ownSpace = self.isNotBlank() && mid == self
                                Logger.i(
                                    TAG,
                                    "space_cover_web: own_space(activity)=" + ownSpace +
                                        " mid=" + mid + " self=" + self,
                                )
                            }
                        }
                    }
                    chain.proceed()
                }
        }.onFailure { Logger.w(TAG, "space_cover_web: activity probe failed ${it.javaClass.simpleName}") }
    }

    /**
     * **代理 `/x/v2/space` 请求**：自己发一次（带 WebView 的 cookie），把头图 URL
     * 换成哨兵 URL，再把改好的 JSON 作为响应返回给页面。
     *
     * 为什么必须自己发：`super.shouldInterceptRequest` 默认返回 `null`（表示"走网络"），
     * 拿不到响应体；而页面是 H5，请求走 WebView 自己的网络栈，宿主 okhttp 钩子也管不到。
     *
     * 只在自己的空间生效：`data.mid == SelfMid`。任何一步失败都返回 null，
     * 让页面照常走网络（不能因为我们的问题让空间页白屏）。
     */
    private fun rewriteSpaceJson(url: String): WebResourceResponse? {
        val lf = SpaceCoverOverride.localFile()
        if (lf == null) {
            Logger.i(
                TAG,
                "space_cover_web: json bail no local file on=" +
                    com.bilipnp.app.core.config.Prefs.bool(SpaceCoverOverride.K_ON) +
                    " path=" + com.bilipnp.app.core.config.Prefs
                    .string(SpaceCoverOverride.K_FILE).take(80),
            )
            return null
        }
        val self = SelfMid.get()
        if (self.isBlank()) {
            Logger.i(TAG, "space_cover_web: json bail no self mid")
            return null
        }
        val text = runCatching { fetch(url) }.getOrNull()
        if (text.isNullOrBlank()) {
            Logger.i(TAG, "space_cover_web: json bail fetch empty")
            return null
        }
        Logger.i(TAG, "space_cover_web: json fetched len=" + text.length)

        val rewritten = runCatching {
            val json = org.json.JSONObject(text)
            val data = json.optJSONObject("data") ?: return@runCatching null
            val mid = data.optLong("mid", 0L).takeIf { it > 0L }
                ?: data.optJSONObject("card")?.optLong("mid", 0L)?.takeIf { it > 0L }
                ?: 0L
            if (mid <= 0L || mid.toString() != self) {
                Logger.i(TAG, "space_cover_web: json skip mid=" + mid + " self=" + self)
                return@runCatching null
            }
            var changed = false
            val header = data.optJSONObject("header")
            if (header != null) {
                for (k in listOf("imageUrl", "nightImageUrl")) {
                    if (header.optString(k).startsWith("http")) {
                        header.put(k, SENTINEL_IMAGE)
                        changed = true
                    }
                }
                val archive = header.optJSONObject("archive")
                if (archive != null && archive.optString("imageUrl").startsWith("http")) {
                    archive.put("imageUrl", SENTINEL_IMAGE)
                    changed = true
                }
            }
            data.optJSONObject("images")?.let { imgs ->
                if (imgs.optString("img_url").startsWith("http")) {
                    imgs.put("img_url", SENTINEL_IMAGE)
                    changed = true
                }
            }
            if (!changed) return@runCatching null
            json.toString()
        }.getOrNull() ?: return null

        Logger.i(TAG, "space_cover_web: space json -> sentinel (mid=" + self + ")")
        return WebResourceResponse(
            "application/json",
            "utf-8",
            ByteArrayInputStream(rewritten.toByteArray(Charsets.UTF_8)),
        )
    }
}
