package com.bilipnp.app.feature.roam

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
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

    private const val TAG = "roam"
    private const val FEATURE = "roam.space_cover_img"
    private const val SITE = 174
    private const val SIG = "roam.space_cover(HiloClient#shouldInterceptRequest)"

    private const val HILO_CLIENT = "com.bilibili.common.hilowebview.client.HiloClient"

    /** 拉接口用的 UA（与宿主 WebView 一致，避免风控差异）。 */
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 静图哨兵 URL。 */
    internal const val SENTINEL_IMAGE = "https://i0.hdslb.com/bfs/garb/item/bilipnp_space_header.webp"

    /** 动图（mp4）哨兵 URL。 */
    internal const val SENTINEL_MOTION = "https://i0.hdslb.com/bfs/garb/item/bilipnp_space_header.mp4"

    /**
     * **头像挂件**哨兵 URL（2026-12-07）。
     *
     * 空间页头像挂件在 `card.avatar...PENDENT_LAYER` 层里，把 `remote.url`
     * 换成这个哨兵，页面请求时由 [localResponse] 回**配置的挂件图**字节。
     */
    internal const val SENTINEL_PENDANT = "https://i0.hdslb.com/bfs/garb/item/bilipnp_space_pendant.webp"

    /** 静图哨兵的**路径特征**（域名轮转 + 追加参数后仍能匹配）。 */
    private const val SENTINEL_IMAGE_FILE = "bilipnp_space_header.webp"

    /** 动图哨兵的**路径特征**。 */
    private const val SENTINEL_MOTION_FILE = "bilipnp_space_header.mp4"

    /** 挂件哨兵的**路径特征**。 */
    private const val SENTINEL_PENDANT_FILE = "bilipnp_space_pendant.webp"

    /** 挂件字节缓存（URL → bytes），避免每帧重下。 */
    private val pendantCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    /**
     * 当前打开的**是不是自己的空间**。
     *
     * 用户 2026-12-07：「替换是替换自己的，又不是替换别人的」——
     * 由 `LocalAuthorSpaceActivity#onCreate` 里的 `mid` extra 与 [SelfMid] 比对得出。
     */
    @Volatile
    private var ownSpace = false

    /** `shouldInterceptRequest` 诊断计数（前 40 条打 URL）。 */
    @Volatile
    private var interceptProbe = 0

    /** `loadUrl` 诊断计数（前 12 条打 URL）。 */
    @Volatile
    private var urlProbe = 0

    fun install(xp: XposedInterface, cl: ClassLoader) {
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

        // ---- 1) 请求拦截：哨兵 URL -> 本地字节 ----
        val interceptOk = runCatching {
            val m = cls.getDeclaredMethod(
                "shouldInterceptRequest",
                WebView::class.java,
                WebResourceRequest::class.java,
            ).also { it.isAccessible = true }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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

        // ---- 2) JS 注入：页面加载后换头图 ----
        val jsOk = runCatching {
            val m = cls.getDeclaredMethod(
                "onPageFinished",
                WebView::class.java,
                String::class.java,
            ).also { it.isAccessible = true }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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

    /** 诊断：只打和头图相关的请求（空间接口 / bfs 图片），确认钩子有没有被调到。 */
    private fun logIntercept(url: String?) {
        val u = url.orEmpty()
        // ★ 2026-12-07：加上动态/评论相关接口 —— 空间页「动态」tab 的头像也是 H5 渲染，
        //   必须知道它走哪个接口才能改挂件。
        val api = u.contains("/x/v2/space") || u.contains("/dynamic") ||
            u.contains("/feed") || u.contains("/reply") || u.contains("/x/v2/reply")
        if (!api && !u.contains("/bfs/")) return
        if (interceptProbe >= 200) return
        interceptProbe += 1
        Logger.i(TAG, "space_cover_web: intercept u=" + u.take(160))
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
    private fun installOwnSpaceProbe(xp: XposedInterface, cl: ClassLoader) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#mid"))
                .intercept { chain ->
                    val act = chain.thisObject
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
    private fun installLoadUrlProbe(xp: XposedInterface, cl: ClassLoader) {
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
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
                "space_cover_web: own_space(json)=" + ownSpace + " mid=" + mid + " self=" + self,
            )
        }
    }

    /** 从 URL 里取 mid 并与自己的比对。 */
    private fun updateOwnSpaceFromUrl(url: String?) {
        val u = url.orEmpty()
        if (u.contains("space", true) || u.contains("author", true) || u.contains("hilo", true)) {
            Logger.i(TAG, "space_cover_web: load_url u=" + u.take(160))
        }
        val m = Regex("""(?:space\.bilibili\.com|/space/|/author/)(\d+)""").find(u)
        val mid = m?.groupValues?.get(1)
        if (mid == null) return
        val self = SelfMid.get()
        ownSpace = self.isNotBlank() && mid == self
        Logger.i(TAG, "space_cover_web: own_space=" + ownSpace + " url_mid=" + mid + " self=" + self)
    }

    /**
     * 兜底：钩框架 `Activity#onCreate(Bundle)`。
     *
     * 9.21 的 `LocalAuthorSpaceActivity#onCreate` 钩子没触发（类可能由别的 loader 加载），
     * 但基类 `Activity#onCreate` 一定会被调到（子类 `super.onCreate` 链）。
     * 从 Intent 的 data URI `activity://main/authorspace?mid=<mid>` 取 mid。
     */
    private fun installActivityProbe(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName("android.app.Activity", false, cl) }.getOrNull() ?: return
        val m = runCatching {
            cls.getDeclaredMethod("onCreate", android.os.Bundle::class.java)
                .also { it.isAccessible = true }
        }.getOrNull() ?: return
        runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#act"))
                .intercept { chain ->
                    val act = chain.thisObject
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
     * **框架基类兜底**：`WebView.loadUrl` + `WebViewClient`。
     *
     * 9.21 的空间 H5 页面不走 `HiloClient.onPageFinished`（真机实证：无日志），
     * 但 `WebView.loadUrl` 与 `WebViewClient.onPageFinished/shouldInterceptRequest`
     * 一定会被调到。注入与本地供给都走这条路。
     */
    private fun installBaseWebHooks(xp: XposedInterface, cl: ClassLoader) {
        // 1) WebView.loadUrl：记录 URL + 延迟注入（页面可能是 SPA，渲染晚于 load）
        val wv = runCatching { Class.forName("android.webkit.WebView", false, cl) }.getOrNull()
        if (wv != null) {
            for (m in wv.declaredMethods.filter {
                it.name == "loadUrl" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == String::class.java
            }) {
                runCatching {
                    m.isAccessible = true
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#wvload"))
                        .intercept { chain ->
                            val url = chain.getArg(0) as? String
                            updateOwnSpaceFromUrl(url)
                            val ret = chain.proceed()
                            val web = chain.thisObject as? WebView
                            if (web != null && isSpacePage(url)) {
                                val h = android.os.Handler(android.os.Looper.getMainLooper())
                                for (d in longArrayOf(1200L, 3000L, 6000L)) {
                                    h.postDelayed({ inject(web) }, d)
                                }
                            }
                            ret
                        }
                }.onFailure { Logger.d(TAG, "space_cover_web: wv loadUrl ${it.javaClass.simpleName}") }
            }
        }
        // 2) WebViewClient：onPageFinished 注入 + shouldInterceptRequest 供给
        val wc = runCatching { Class.forName("android.webkit.WebViewClient", false, cl) }.getOrNull()
        if (wc == null) {
            Logger.w(TAG, "space_cover_web: WebViewClient not found")
            return
        }
        // ★ 2026-12-07：`onPageStarted` 在页面脚本之前触发 —— 早注入才能抢在
        //   H5 的 XHR/fetch 之前接管，抓到头图 URL。onPageFinished 只做兜底。
        runCatching {
            val m = wc.getDeclaredMethod(
                "onPageStarted", WebView::class.java, String::class.java,
                android.graphics.Bitmap::class.java,
            ).also { it.isAccessible = true }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#wcstart"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    val web = chain.getArg(0) as? WebView
                    val url = chain.getArg(1) as? String
                    Logger.i(
                        TAG,
                        "space_cover_web: base_started u=" + url.orEmpty().take(120),
                    )
                    if (web != null && isSpacePage(url)) {
                        val h = android.os.Handler(android.os.Looper.getMainLooper())
                        // ★★ 2026-12-07 用户：「关闭装扮名称编号后，进空间页皮肤按钮
                        //   还是会先显示再才消失」——**根因**：隐藏是在页面渲染完之后
                        //   由 JS 补的，所以必然先看到一帧。
                        //   修法：`onPageStarted` 立刻注入一条**极简 CSS**（只藏那一块），
                        //   并在 0/60/150/300ms 反复重试，抢在首帧之前生效。
                        if (com.bilipnp.app.core.config.Prefs
                                .bool(SpaceCoverImageHook.K_NAME_OFF)
                        ) {
                            for (d in longArrayOf(0L, 60L, 150L, 300L, 600L)) {
                                h.postDelayed({ earlyHideNameInfo(web) }, d)
                            }
                        }
                        for (d in longArrayOf(800L, 2000L, 5000L, 9000L)) {
                            h.postDelayed({ inject(web) }, d)
                        }
                    }
                    ret
                }
        }.onFailure {
            Logger.w(TAG, "space_cover_web: base onPageStarted hook failed ${it.javaClass.simpleName}")
        }
        runCatching {
            val m = wc.getDeclaredMethod("onPageFinished", WebView::class.java, String::class.java)
                .also { it.isAccessible = true }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#wcfin"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    val web = chain.getArg(0) as? WebView
                    val url = chain.getArg(1) as? String
                    Logger.i(
                        TAG,
                        "space_cover_web: base_finished u=" + url.orEmpty().take(120),
                    )
                    if (web != null && isSpacePage(url)) inject(web)
                    ret
                }
        }.onFailure {
            Logger.w(TAG, "space_cover_web: base onPageFinished hook failed ${it.javaClass.simpleName}")
        }
        runCatching {
            val m = wc.getDeclaredMethod(
                "shouldInterceptRequest", WebView::class.java, WebResourceRequest::class.java,
            ).also { it.isAccessible = true }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(FEATURE, SITE, SIG + "#wcint"))
                .intercept { chain ->
                    val req = chain.getArg(1) as? WebResourceRequest
                    val url = runCatching { req?.url?.toString() }.getOrNull()
                    logIntercept(url)

                    // ---- 1) 哨兵 URL：回本地文件字节 ----
                    val web = chain.getArg(0) as? WebView
                    val resp = localResponse(url, web?.context)
                    if (resp != null) return@intercept resp

                    // ---- 2) 空间接口的改写由 okhttp 侧完成 ----
                    //   真机实证（2026-12-07）：H5 页面的 `/x/v2/space` 也走宿主 okhttp，
                    //   `SpaceJsonPolicy.rewrite` 里 `SpaceCoverOverride.applyForWeb`
                    //   已把头图 URL 换成哨兵 —— 这里不需要再代理请求
                    //   （`super.shouldInterceptRequest` 返回 null，本来就拿不到响应体）。
                    chain.proceed()
                }
        }.onFailure {
            Logger.w(TAG, "space_cover_web: base shouldInterceptRequest hook failed ${it.javaClass.simpleName}")
        }
        Logger.i(TAG, "space_cover_web: base web hooks armed")
    }

    /** 只对**空间页**注入（`hilo.bilibili.com/author_space`）。 */
    private fun isSpacePage(url: String?): Boolean {
        val u = url.orEmpty().lowercase()
        return u.contains("author_space") ||
            (u.contains("hilo.bilibili.com") && u.contains("space"))
    }

    /**
     * **极早隐藏**「装扮名称 + 编号 + T 恤按钮」那一块。
     *
     * 用户 2026-12-07：「关闭装扮名称编号后，进空间页皮肤按钮还是会先显示再才消失」。
     * 隐藏是 JS 在渲染后补的，必然先看到一帧。这里在 `onPageStarted` 起就反复注入
     * 一条**只做隐藏**的 CSS（不做别的），抢在首帧之前生效。
     *
     * 用 `visibility:hidden` 而不是 `display:none`：前者不改变布局，
     * 不会因为隐藏导致头部塌陷、页面跳动。
     */
    private fun earlyHideNameInfo(web: WebView) {
        runCatching {
            web.evaluateJavascript(
                "(function(){try{" +
                    "if(document.getElementById('bilinp-nameoff'))return;" +
                    "var st=document.createElement('style');" +
                    "st.id='bilinp-nameoff';" +
                    "st.textContent='.header-garb__info-wrap,.header-garb__setting-entry," +
                    ".header-garb__info-content{visibility:hidden!important}';" +
                    "(document.head||document.documentElement).appendChild(st);" +
                    "}catch(e){}})()",
                null,
            )
        }
    }

    /** 注入脚本（静/动图由 [SpaceCoverOverride.localMotionFile] 决定）。 */
    private fun inject(web: WebView) {
        // ★ 开关关掉就**撤销**注入：撤掉几何修正样式、移除动图覆盖层、
        //   让页面回到官方渲染（用户：「我开关关了怎么还替换头图呢？」）。
        val on = com.bilipnp.app.core.config.Prefs.bool(SpaceCoverOverride.K_ON) &&
            com.bilipnp.app.core.config.Prefs.bool(SpaceCoverOverride.K_PAGE_ON)
        if (!on) {
            runCatching {
                web.evaluateJavascript(
                    "(function(){try{" +
                        "var st=document.getElementById('bilinp-space-fix');" +
                        "if(st)st.remove();" +
                        "var no=document.getElementById('bilinp-nameoff');" +
                        "if(no)no.remove();" +
                        "var vs=document.querySelectorAll('video.bilinp-space-motion');" +
                        "for(var i=0;i<vs.length;i++)vs[i].remove();" +
                        "}catch(e){}})()",
                    null,
                )
            }
            return
        }
        val motion = SpaceCoverOverride.localMotionFile() != null
        val nameOff = com.bilipnp.app.core.config.Prefs
            .bool(SpaceCoverImageHook.K_NAME_OFF)
        val pendantOn = PendantFeature.enabled()
        Logger.i(
            TAG,
            "space_cover_web: inject self=" + SelfMid.get() + " motion=" + motion +
                " nameOff=" + nameOff + " pendant=" + pendantOn,
        )
        runCatching { web.evaluateJavascript(buildJs(motion, nameOff, pendantOn), null) }
            .onFailure { Logger.w(TAG, "space_cover_web: inject failed ${it.javaClass.simpleName}") }
        // ★ 2026-12-07 诊断：把空间页头图容器的真实 DOM 结构落文件。
        //   （日志会被脱敏，含 URL/长数字的 JSON 走文件）
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        h.postDelayed({
            runCatching {
                web.evaluateJavascript(
                    "(function(){try{" +
                        // ★ 2026-12-07：动态卡片头像的完整层级 —— 看清 PENDENT_LAYER 层
                        //   到底装什么、与头像层谁盖谁。
                        "var card=document.querySelector('.dyn-card__module-author__avatar');" +
                        "if(!card)return 'NOCARD';" +
                        "var av=card.querySelector('.b-avatar')||card;" +
                        "var out=[];var all=av.querySelectorAll('*');" +
                        "for(var i=0;i<all.length&&i<20;i++){" +
                        "var e=all[i];var r=e.getBoundingClientRect();" +
                        "var tag=e.getAttribute('data-layer-tag')||'';" +
                        "var cs=getComputedStyle(e);" +
                        "out.push(e.tagName+'.'+String(e.className||'').slice(0,32)+" +
                        "'|tag='+tag+'|'+Math.round(r.width)+'x'+Math.round(r.height)+" +
                        "'|z='+cs.zIndex+'|op='+cs.opacity+'|bg='+(cs.backgroundImage||'').slice(0,30));}" +
                        "return JSON.stringify({html:(av.outerHTML||'').replace(/\\s+/g,' ').slice(0,1500),nodes:out});" +
                        "}catch(e){return 'ERR '+(e&&e.message)}})()",
                ) { v ->
                    runCatching {
                        val dir = web.context.getExternalFilesDir("space") ?: return@runCatching
                        java.io.File(dir, "dyn.json").writeText(v.orEmpty())
                    }
                }
            }
        }, 7000)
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

    /** 用 WebView 的 cookie 发一次 GET，返回响应体文本。 */
    private fun fetch(url: String): String? {
        val cookie = runCatching { android.webkit.CookieManager.getInstance().getCookie(url) }
            .getOrNull()
        val conn = runCatching {
            (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", "https://space.bilibili.com/")
                if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
            }
        }.getOrNull() ?: return null
        return runCatching {
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /** 取远端字节（带 UA + Referer），用于「关掉开关后还原官方原图」。 */
    private fun fetchBytes(url: String): ByteArray? {
        val conn = runCatching {
            (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", "https://space.bilibili.com/")
            }
        }.getOrNull() ?: return null
        return runCatching {
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /**
     * 读本地文件，按请求的哨兵 URL 返回对应内容。
     *
     * ★★ **不能依赖 [SpaceCoverOverride.localFile]**：哨兵请求发生在 `:web` 进程
     * （H5 的 WebView 在子进程），而配置是主进程写的 —— 子进程的 SharedPreferences
     * 是旧快照，`localFile()` 在那里恒为 null，表现就是「头图变空白」。
     * 所以这里**直接按固定文件名**在宿主外部目录里找（同一 uid，可读）。
     *
     * - [SENTINEL_IMAGE] → `space/space_bg.img`（静图/动图 WebP/GIF），MIME 按魔数判；
     * - [SENTINEL_MOTION] → `space/space_bg.motion.mp4`，`video/mp4`。
     */
    private fun localResponse(url: String?, ctx: android.content.Context?): WebResourceResponse? {
        if (url == null) return null
        // ★★ 这里**不能**按开关拦截！
        //   开关控制的是「要不要改写 JSON」，不是「要不要响应哨兵请求」。
        //   页面/图片加载器会**缓存**上一次改写后的哨兵 URL；关掉开关后它仍会来请求，
        //   此时若返回 null（= 走网络）就会 404 → 头图加载失败（用户 2026-12-07 实测）。
        //   所以只要收到哨兵请求就照常给字节，本地文件不在时再自然回落。
        // ★★ 不能用完整 URL 相等判断！真机实证（2026-12-07）：
        //   页面/图片加载器会做两件事 ——
        //   ① 域名轮转（`i0.hdslb.com` → `i1.hdslb.com`）；
        //   ② 追加图片处理参数（`@1c_!space-header-bg.webp`）。
        //   所以只认**路径里的特征文件名**。
        val name = when {
            url.contains(SENTINEL_IMAGE_FILE) -> "space_bg.img"
            url.contains(SENTINEL_MOTION_FILE) -> "space_bg.motion.mp4"
            url.contains(SENTINEL_PENDANT_FILE) -> "pendant"
            else -> return null
        }

        // ★ 挂件：来源是配置里的 http URL，需要现取（带内存缓存）。
        if (name == "pendant") {
            val src = com.bilipnp.app.core.config.Prefs
                .string(PendantFeature.K_PENDANT_URL)
            if (!src.startsWith("http")) return null
            val bytes = pendantCache[src] ?: run {
                val b = runCatching { fetchBytes(src) }.getOrNull() ?: return null
                if (b.isEmpty()) return null
                pendantCache.clear()
                pendantCache[src] = b
                b
            }
            Logger.i(TAG, "space_cover_web: serve pendant " + bytes.size + "B")
            // ★★ 2026-12-07 **关键**：H5 头像挂件层的 `<img>` 带 `crossorigin="anonymous"`，
            //   浏览器会按 CORS 校验响应；没有 `Access-Control-Allow-Origin` 就直接
            //   拒绝加载 ⇒ 表现是**破图 + 白块盖住头像**（真机实测）。
            //   这里必须带上 CORS 头。
            return runCatching {
                WebResourceResponse(
                    mimeOf(bytes), null, 200, "OK",
                    mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Access-Control-Allow-Methods" to "GET,OPTIONS",
                        "Access-Control-Allow-Headers" to "*",
                        "Cache-Control" to "public,max-age=86400",
                    ),
                    ByteArrayInputStream(bytes),
                )
            }.getOrNull()
        }
        // ★★ 开关关掉时**代理官方原图**（2026-12-07 用户：「关掉后头图加载失败」）：
        //   页面缓存着哨兵 URL 还会来请求，返回 null 会 404、返回本地字节又还是本地图。
        //   正确做法是拿当初被替换掉的官方 URL 去取字节返回，页面就恢复官方头图。
        val on = com.bilipnp.app.core.config.Prefs.bool(SpaceCoverOverride.K_ON) &&
            com.bilipnp.app.core.config.Prefs.bool(SpaceCoverOverride.K_PAGE_ON)
        if (!on) {
            val origin = SpaceCoverOverride.originUrl()
            if (origin != null) {
                val bytes = runCatching { fetchBytes(origin) }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    Logger.i(TAG, "space_cover_web: restore origin " + bytes.size + "B")
                    return runCatching {
                        WebResourceResponse(mimeOf(bytes), null, ByteArrayInputStream(bytes))
                    }.getOrNull()
                }
            }
            // 没有原图可还原：返回 404，让页面回落到它自己的默认头图（比空白好）。
            Logger.i(TAG, "space_cover_web: no origin to restore")
            return WebResourceResponse(
                "image/png", null, 404, "Not Found",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0)),
            )
        }
        val dir = runCatching { ctx?.getExternalFilesDir("space") }.getOrNull()
        val file = dir?.let { java.io.File(it, name) }
        if (file == null || !file.isFile || file.length() == 0L) {
            Logger.i(TAG, "space_cover_web: no local file " + name + " dir=" + (dir?.absolutePath ?: "-"))
            return null
        }
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val mime = if (name.endsWith(".mp4")) "video/mp4" else mimeOf(bytes)
        Logger.i(TAG, "space_cover_web: serve " + name + " " + bytes.size + "B " + mime)
        return runCatching {
            WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
        }.onFailure { Logger.w(TAG, "space_cover_web: response failed ${it.javaClass.simpleName}") }
            .getOrNull()
    }

    /** 按文件头判图片类型（本地文件常被存成 `.img`，不能靠扩展名）。 */
    private fun mimeOf(b: ByteArray): String {
        if (b.size >= 12 &&
            b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() &&
            b[10] == 'B'.code.toByte() && b[11] == 'P'.code.toByte()
        ) return "image/webp"
        if (b.size >= 3 &&
            b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte()
        ) return "image/png"
        if (b.size >= 3 &&
            b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte()
        ) return "image/gif"
        if (b.size >= 3 &&
            b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()
        ) return "image/jpeg"
        return "image/*"
    }

    /**
     * 注入脚本（幂等）。
     *
     * - 抓 `XMLHttpRequest` / `fetch` 的空间接口响应，取头图 URL；
     * - 找不到就退化为「页面顶部面积最大的 `/bfs/` 背景图」；
     * - 静图：把命中 URL 的 `background-image` / `<img src>` 换成 [SENTINEL_IMAGE]；
     * - 动图：在头图元素里插一个 `<video>`，`src` = [SENTINEL_MOTION]；
     * - `MutationObserver` + 定时器持续兜底（H5 是异步渲染）。
     */
    private fun buildJs(motion: Boolean, nameOff: Boolean = false, pendantOn: Boolean = false): String {
        val img = SENTINEL_IMAGE
        val mov = SENTINEL_MOTION
        // ★ 2026-12-07：把「自己的 mid」传进脚本 —— 只有空间接口返回的 data.mid
        //   等于它，才认定这是自己的空间并替换。别人的空间一律不动
        //   （用户：「替换是替换自己的，又不是替换别人的」）。
        val selfMid = SelfMid.get()
        return """
(function(){
try{
 if(window.__bilinpSpaceHeader)return; window.__bilinpSpaceHeader=1;
 var SENT='$img';
 var SENTM='$mov';
 var MOTION=${if (motion) "true" else "false"};
 var NAMEOFF=${if (nameOff) "true" else "false"};
 var SENTP='$SENTINEL_PENDANT';
 var PENDON=${if (pendantOn) "true" else "false"};
 var AVPROBE=0,PATCHED=0;
 window.__bilinpPatch=function(){return PATCHED;};
 var SELF='$selfMid';
 var HURL='';
 window.__bilinpSelf=SELF;
 /**
  * 「关闭装扮名称编号」时隐藏**整块**头部信息区。
  *
  * 真机 dump 实证（2026-12-07）：名称/编号/T 恤按钮都在
  * ```
  * .header-garb__info-wrap           73 × 40  @(338,212)
  *   .header-garb__info-content      （名称 + 编号）
  *   .header-garb__setting-entry     （T 恤「更换头图装扮」按钮，28×20）
  *     svg.header-garb__setting-icon
  * ```
  * 只清 JSON 里的 title 只能去掉文字，按钮仍在 —— 所以这里直接隐藏整块。
  */
 function applyNameOff(){
   try{
     if(!NAMEOFF)return;
     var ws=document.querySelectorAll('.header-garb__info-wrap,.header-garb__setting-entry,.header-garb__info-content');
     for(var i=0;i<ws.length;i++){
       ws[i].style.setProperty('display','none','important');
       ws[i].style.setProperty('visibility','hidden','important');
     }
   }catch(e){}
 }
 function cap(o){
   try{
     var d=(o&&o.data)||o||{};
     var mid=d.mid||(d.card&&d.card.mid)||0;
     window.__bilinpMid=String(mid);
     if(!SELF||String(mid)!==String(SELF))return;
     var h=d.header||{};
     var a=h.archive||{};
     var u=a.imageUrl||h.imageUrl||h.nightImageUrl;
     if(!u&&d.images)u=d.images.img_url;
     if(u&&String(u).indexOf('http')===0){HURL=String(u);window.__bilinpHURL=HURL;}
   }catch(e){}
 }
 function capText(t){try{cap(JSON.parse(t))}catch(e){}}
 try{
   var op=XMLHttpRequest.prototype.open,sd=XMLHttpRequest.prototype.send;
   XMLHttpRequest.prototype.open=function(m,u){this.__bu=u;return op.apply(this,arguments)};
   XMLHttpRequest.prototype.send=function(){var x=this;x.addEventListener('load',function(){try{if(x.__bu&&/space|acc|card/i.test(x.__bu))capText(x.responseText)}catch(e){}});return sd.apply(this,arguments)};
 }catch(e){}
 try{
   var of=window.fetch;if(of){window.fetch=function(){var a=arguments;return of.apply(this,a).then(function(r){try{var u=(a[0]&&a[0].url)||String(a[0]||'');if(/space|acc|card/i.test(u))r.clone().text().then(capText)}catch(e){}return r})}}
 }catch(e){}
 function guess(){
   try{
     var best='',bestArea=0,all=document.querySelectorAll('*');
     for(var i=0;i<all.length;i++){
       var el=all[i];var r=el.getBoundingClientRect();
       if(r.width<200||r.height<100||r.top>500)continue;
       var area=r.width*r.height;
       var bg=getComputedStyle(el).backgroundImage||'';
       var m=bg.match(/url\(["']?([^"')]+)["']?\)/);
       if(m&&m[1].indexOf('/bfs/')>=0&&area>bestArea){bestArea=area;best=m[1];}
       if(el.tagName==='IMG'){
         var s=el.src||'';
         if(s.indexOf('/bfs/')>=0&&area>bestArea){bestArea=area;best=s;}
       }
     }
     if(best)HURL=best;
   }catch(e){}
 }
 function repImage(){
   var all=document.querySelectorAll('*');
   for(var i=0;i<all.length;i++){
     var el=all[i];
     try{
       var bg=getComputedStyle(el).backgroundImage||'';
       if(bg&&bg.indexOf(HURL)>=0){el.style.backgroundImage='url("'+SENT+'")';}
     }catch(e){}
     try{
       if(el.tagName==='IMG'&&(el.src||'').indexOf(HURL)>=0){el.src=SENT;}
     }catch(e){}
   }
   fixGeometry();
 }
 /**
  * 几何修正已**整体移除**（2026-12-07 用户：
  * 「把那个图片从顶部开始显示删了吧，我看官方原来也不是从顶部开始的，按官方的来」）。
  *
  * 之前这里强写 `object-position:50% 0%` 并补偿容器 `transform` 的 Y 平移，
  * 把图片顶到窗口顶部。用户确认官方**不是**顶部对齐，所以现在完全不干预几何 ——
  * 容器高度、`top`、`transform`、`object-position` 全部保持宿主原值。
  *
  * 只保留「清理历史注入」：老版本可能已往页面注入过 `bilinp-space-fix` 样式，
  * 这里把它删掉，确保回到官方渲染。
  */
 function fixGeometry(){
   try{
     var st=document.getElementById('bilinp-space-fix');
     if(st)st.remove();
   }catch(e){}
 }
 /**
  * 动图：在头图容器里插一个 `<video>` 覆盖层。
  *
  * ★ 不依赖 [HURL]：JSON 改写已经把 `long_image` 换成哨兵，DOM 里的 `<img src>`
  *   从一开始就是哨兵 URL，原来的「按原图 URL 匹配」逻辑永远命中不了。
  *   这里直接定位 `.header-garb__content` 里的 `<img>`，在它上面盖一层 video。
  *
  * ★ 几何按官方：`object-fit:cover` + `object-position:50% 50%`（与官方 `<img>`
  *   完全一致），不做顶部对齐 —— 用户 2026-12-07 明确「按官方的来」。
  */
 function repMotion(){
   try{
     var box=document.querySelector('.header-garb__content');
     if(!box)return;
     if(box.querySelector('video.bilinp-space-motion'))return;
     var im=box.querySelector('img');
     if(!im)return;
     var parent=im.parentElement||box;
     var pos=getComputedStyle(parent).position;
     if(pos==='static')parent.style.position='relative';
     var v=document.createElement('video');
     v.className='bilinp-space-motion';
     v.src=SENTM;
     // ★ 2026-12-07 用户：「点进空间页，头图首先是显示黑色播放器画面一闪而过」——
     //   原因是 <video> 在拿到首帧之前是**黑底**，一插进去就盖住了静图。
     //   修法：① 用静图当 poster；② 先 opacity:0 隐藏，`playing` 事件后才淡入。
     v.poster=SENT;
     v.autoplay=true;v.muted=true;v.loop=true;v.playsInline=true;
     v.setAttribute('muted','');v.setAttribute('playsinline','');v.setAttribute('autoplay','');
     v.style.cssText='position:absolute;left:0;top:0;width:100%;height:100%;' +
       'object-fit:cover;object-position:50% 50%;z-index:2;pointer-events:none;' +
       'opacity:0;transition:opacity .25s ease;background:transparent;';
     v.addEventListener('playing',function(){v.style.opacity='1';});
     v.addEventListener('loadeddata',function(){v.style.opacity='1';});
     parent.appendChild(v);
     var p=v.play();if(p&&p.catch)p.catch(function(){});
   }catch(e){}
 }
 /**
  * **替换 H5 头像的挂件层**（2026-12-07）。
  *
  * ★★ 真机 dump 实证（2026-12-07 13:03）：H5 头像的挂件层有**明确标签**：
  * ```html
  * <div class="b-avatar__layer" data-layer-tag="PENDENT_LAYER" style="width:110px;...">
  *   <div class="b-avatar__layer__res">
  *     <picture><source srcset="//i0.hdslb.com/bfs/garb/item/xxx.webp@220w_220h_1c_1s.webp">
  *     <img src="//i0.hdslb.com/bfs/garb/item/xxx.webp@220w_220h_1c_1s.webp"
  *          data-onload="onAvtSrcLoad" data-onerror="onAvtSrcError"></picture>
  *   </div>
  * </div>
  * ```
  * 所以不用「挑最大层」的启发式，**直接按 `data-layer-tag="PENDENT_LAYER"` 选**。
  *
  * 替换分两步（都要做，页面两个都认）：
  * 1. `.b-avatar__layer__res` 的 `background-image` → 哨兵；
  * 2. 里面 `<img>` / `<source>` 的 `src` / `srcset` → 哨兵（页面用它自己的 onload 回调）。
  *
  * 幂等：用 `data-bilinp-pendant` 标记，已处理过就跳过。
  */
 function repAvatarPendant(){
   try{
     if(!PENDON)return;
     var layers=document.querySelectorAll('[data-layer-tag="PENDENT_LAYER"]');
     for(var i=0;i<layers.length;i++){
       var best=layers[i];
       var res=best.querySelector('.b-avatar__layer__res')||best;
       // ★★ 2026-12-07：**只改 `<img>` / `<source>`，不改 background-image**。
       //   真机实测：两个都改会**两图叠加** —— 背景铺一层、img 再画一层，
       //   表现是「头像被一个白底方块盖住」。页面本来就用 `<img>` 渲染这一层，
       //   只改 img 就够了。
       var imgs=res.querySelectorAll('img');
       for(var k=0;k<imgs.length;k++){
         if(imgs[k].src!==SENTP)imgs[k].src=SENTP;
       }
       var srcs=res.querySelectorAll('source');
       for(var m=0;m<srcs.length;m++){
         if(srcs[m].srcset!==SENTP)srcs[m].srcset=SENTP;
       }
       // 清掉历史版本可能残留的背景（幂等）
       if(res.style.backgroundImage){
         res.style.removeProperty('background-image');
       }
     }
   }catch(e){}
 }
 function rep(){
   // ★ 不再依赖 HURL：JSON 改写已把头图 URL 换成哨兵，DOM 里直接就是哨兵。
   //   几何完全不干预（只清理历史注入的样式）。
   fixGeometry();
   applyNameOff();
   repAvatarPendant();
   if(MOTION)repMotion();
 }
 try{setInterval(rep,800);}catch(e){}
 try{
   if(window.MutationObserver){new MutationObserver(rep).observe(document.documentElement,{subtree:true,childList:true,attributes:true,attributeFilter:['style','src']});}
 }catch(e){}
 rep();
}catch(e){}
})();
""".trimIndent()
    }
}
