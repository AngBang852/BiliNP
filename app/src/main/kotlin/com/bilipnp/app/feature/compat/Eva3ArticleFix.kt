package com.bilipnp.app.feature.compat

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * EVA3 / Opus 专栏正文渲染修复（源自 bili-part-fix `Eva3ArticleFix`，独立重写）。
 *
 * 7.4.0 只把 EVA3 专栏 payload 塞进 `__INITIAL_STATE__`，正文区是死跳转；
 * 本修复在四个钩面注入 JS，用 payload 重建 `.eva3-content`：
 * 1. `ColumnWebView$b.onPageFinished(BiliWebView, String)` after；
 * 2. `column.web.y.onPageFinished(BiliWebView, String)` after；
 *    （1/2：url 含 `/read/native` → `evaluateJavascript(SCRIPT, null)`）
 * 3. `BiliWebView.loadUrl(String…)` after → 800/2500/6000ms 重试注入；
 * 4. `Activity.performResume` after，仅 `ColumnDetailActivity` →
 *    500/1800/4500ms 重试遍历 view 树，对每个 BiliWebView 实例注入。
 *
 * 7.4.0 锚点（classes2/classes13 实测，2026-10-14）：
 * - `ColumnWebView$b.onPageFinished(Lcom/bilibili/app/comm/bh/BiliWebView;Ljava/lang/String;)V`
 * - `column.web.y.onPageFinished(同上签名)`、`ColumnDetailActivity`（classes2）
 * - `BiliWebView.evaluateJavascript(String, com.bilibili.app.comm.bh.interfaces.h)V`
 *   + `loadUrl(String)V` / `loadUrl(String, Map)V`（classes13）
 *
 * 进程：只装 :web（上游同款；ColumnWebView 的承载进程）。
 * JS 幂等：`data-bili740-fixed` 守卫，重复注入无副作用。
 */
internal object Eva3ArticleFix {

    private const val F = HookRegistry.FEATURE_COMPAT
    internal const val SITE = 3

    internal const val CLIENT = "com.bilibili.column.web.ColumnWebView\$b"
    internal const val BASE_CLIENT = "com.bilibili.column.web.y"

    /** ★ 9.20.0：`ColumnWebView$b` / `column.web.y` 消失；新的 WebViewClient 实现是 `com.bilibili.column.web.b`。 */
    internal const val CLIENT_920 = "com.bilibili.column.web.b"
    internal const val WEB_VIEW = "com.bilibili.app.comm.bh.BiliWebView"

    /** ★ 9.20.0：`interfaces.h` 改名为 `interfaces.ValueCallback`（另有一个 `bhwebview.api.interfaces.ValueCallback` 重载）。 */
    internal const val CALLBACK = "com.bilibili.app.comm.bh.interfaces.ValueCallback"
    internal const val CALLBACK_920_B = "com.bilibili.app.comm.bhwebview.api.interfaces.ValueCallback"
    internal const val ACTIVITY = "com.bilibili.column.ui.detail.ColumnDetailActivity"
    internal const val URL_MARK = "/read/native"
    internal val LOADURL_DELAYS = longArrayOf(800L, 2500L, 6000L)
    internal val RESUME_DELAYS = longArrayOf(500L, 1800L, 4500L)

    /** 注入脚本（上游逐字移植；无 `$`，模板安全；幂等守卫在 JS 内）。 */
    internal const val SCRIPT = """(function(){try{var s=window.__INITIAL_STATE__,r=s&&s.readInfo;if(!r||r.type!==4||!r.opus||!r.opus.content)return;var root=document.querySelector('.eva3-content');if(!root||root.getAttribute('data-bili740-fixed')==='1')return;var ps=r.opus.content.paragraphs||[];if(!ps.length)return;var dark=(new URLSearchParams(location.search).get('theme')==='2')||(window.matchMedia&&matchMedia('(prefers-color-scheme: dark)').matches);var box=document.createElement('div');box.className='bili740-eva3-body';box.style.cssText='padding:8px 18px 26px;color:'+(dark?'#e3e5e7':'#18191c')+';font-size:17px;line-height:1.75;word-break:break-word;';function words(p){var ns=p&&p.text&&p.text.nodes||[],f=document.createDocumentFragment();ns.forEach(function(n){var w=n.word;if(!w)return;var x=document.createElement('span');x.textContent=w.words||'';var st=w.style||{};if(st.bold)x.style.fontWeight='700';if(st.italic)x.style.fontStyle='italic';if(st.strikethrough)x.style.textDecoration='line-through';if(w.font_size)x.style.fontSize=w.font_size+'px';var c=dark?(w.dark_color||''):(w.color||'');if(c)x.style.color=c;f.appendChild(x);});return f;}ps.forEach(function(p){if(!p)return;var e;if(p.para_type===2&&p.pic&&p.pic.pics){e=document.createElement('div');e.style.cssText='margin:14px 0 18px;';p.pic.pics.forEach(function(pic){var im=document.createElement('img'),u=pic.url||'';if(u.indexOf('http:')===0)u='https:'+u.slice(5);im.src=u;im.loading='lazy';im.style.cssText='display:block;width:100%;height:auto;border-radius:4px;margin:8px 0;';e.appendChild(im);if(pic.comment){var cap=document.createElement('div');cap.textContent=pic.comment;cap.style.cssText='font-size:13px;opacity:.65;text-align:center;';e.appendChild(cap);}});}else if(p.para_type===3){e=document.createElement('hr');e.style.cssText='border:0;border-top:1px solid '+(dark?'#3a3d42':'#e3e5e7')+';margin:22px 0;';}else{e=document.createElement(p.para_type===4?'blockquote':'div');e.appendChild(words(p));e.style.cssText='margin:0 0 14px;white-space:pre-wrap;';if(p.para_type===4)e.style.cssText+='padding-left:12px;border-left:3px solid #fb7299;opacity:.9;';}box.appendChild(e);});root.innerHTML='';root.appendChild(box);root.setAttribute('data-bili740-fixed','1');}catch(e){console.error('BiliPartFix EVA3',e);}})();"""

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "eva3:PAGE$URL_MARK#4-surfaces"
        val webViewCls = runCatching { Class.forName(WEB_VIEW, false, cl) }.getOrNull()
        // 9.20.0 有 `evaluateJavascript(String, interfaces.ValueCallback)` 与
        // `evaluateJavascript(String, bhwebview.api.interfaces.ValueCallback)` 两个重载，依次尝试。
        val evaluate = if (webViewCls != null) {
            listOf(CALLBACK, CALLBACK_920_B).firstNotNullOfOrNull { cb ->
                runCatching {
                    val callbackCls = Class.forName(cb, false, cl)
                    webViewCls.getMethod("evaluateJavascript", String::class.java, callbackCls)
                }.getOrNull()
            }
        } else null
        if (webViewCls == null || evaluate == null) {
            HookRegistry.register(F, SITE, sig, resolved = false, armed = false,
                reason = "BiliWebView/evaluateJavascript(String, ValueCallback) not found in :web")
            return
        }

        var hooked = 0

        // 面 1/2：onPageFinished(BiliWebView, String) after（列出版本内所有候选客户端类）。
        for (clsName in listOf(CLIENT, BASE_CLIENT, CLIENT_920)) {
            val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
            for (m in CompatReflect.findMethodsByName(cls, "onPageFinished")) {
                hooked += hookSurface(xp, m, "$clsName#onPageFinished") { chain ->
                    val target = chain.getArg(0)
                    if (target != null && shouldInjectUrl(chain.getArg(1) as? String)) {
                        inject(evaluate, target)
                    }
                }
            }
        }

        // 面 3：loadUrl after → 延迟重试注入（上游对每次 loadUrl 排 800/2500/6000 三档，永不提前停）。
        for (m in CompatReflect.findMethodsByName(webViewCls, "loadUrl")) {
            hooked += hookSurface(xp, m, "$WEB_VIEW#loadUrl") { chain ->
                val url = chain.getArg(0) as? String
                val target = chain.thisObject
                if (target != null && shouldInjectUrl(url)) {
                    PartFixResumeHub.scheduleRetry(target, LOADURL_DELAYS) {
                        inject(evaluate, it)
                        false
                    }
                }
            }
        }

        // 面 4：performResume after → ColumnDetailActivity → 遍历 view 树注入。
        val activityCls = runCatching { Class.forName("android.app.Activity", false, cl) }.getOrNull()
        val performResume = activityCls?.let { runCatching { it.getDeclaredMethod("performResume") }.getOrNull() }
        if (performResume != null) {
            hooked += hookSurface(xp, performResume, "Activity#performResume") { chain ->
                val activity = chain.thisObject
                if (activity != null && activity.javaClass.name == ACTIVITY) {
                    PartFixResumeHub.scheduleRetry(activity, RESUME_DELAYS) {
                        injectTree(evaluate, webViewCls, it)
                        false
                    }
                }
            }
        }

        HookRegistry.register(F, SITE, sig, resolved = true, armed = hooked > 0,
            reason = "surfaces hooked=$hooked/4 (page-b, page-y, loadUrl, performResume); inject on $URL_MARK")
        Logger.i("compat", "eva3 fix armed=${hooked > 0} surfaces=$hooked")
    }

    /** 单面 hook；失败 = 0，不抛。 */
    private fun hookSurface(
        xp: XposedInterface,
        m: Method,
        label: String,
        after: (XposedInterface.Chain) -> Unit,
    ): Int = runCatching {
        val id = HookRegistry.makeId(F, SITE, label)
        xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
            .intercept { chain ->
                val r = chain.proceed()
                runCatching { after(chain) }
                r
            }
        1
    }.getOrElse { 0 }

    /** 纯逻辑：仅 /read/native 页面注入。 */
    internal fun shouldInjectUrl(url: String?): Boolean = url != null && url.contains(URL_MARK)

    private fun inject(evaluate: Method, target: Any) {
        runCatching { evaluate.invoke(target, SCRIPT, null) }
            .onFailure { Logger.w("compat", "eva3 inject failed: ${it.javaClass.simpleName}") }
    }

    private fun injectTree(evaluate: Method, webViewCls: Class<*>, activity: Any) {
        runCatching {
            val act = activity as Activity
            injectTree(evaluate, webViewCls, act.window.decorView)
        }
    }

    private fun injectTree(evaluate: Method, webViewCls: Class<*>, view: View) {
        if (webViewCls.isInstance(view)) inject(evaluate, view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                injectTree(evaluate, webViewCls, view.getChildAt(i))
            }
        }
    }
}
