package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject

/**
 * 9.20 UP 主空间页是 `LocalAuthorSpaceActivity` 里嵌的 **HiloWebView（H5）**，
 * 不是原生 RecyclerView/Compose，所以原生 View / 数据模型角标都覆盖不到。
 * 这里走网页注入：在空间页 `loadUrl` 之后把已知的 `bvid → 分类` 映射成一条 JS，
 * 扫描页面里的视频链接并给卡片加一个角标。
 *
 * 只对空间页 URL 生效（`space.bilibili.com` / `/space/` / `author`）。
 */
internal object SpaceWebLabels {

    private const val HILO_WEBVIEW = "com.bilibili.common.hilowebview.view.HiloWebView"
    private const val F = HookRegistry.FEATURE_SPONSOR
    private const val SITE = 5
    private val delays = longArrayOf(1200L, 3000L, 6000L)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(HILO_WEBVIEW, false, cl) }.getOrNull() ?: run {
            Logger.i("sponsor", "space web: HiloWebView not found")
            return
        }
        var hooked = 0
        val methods = cls.declaredMethods.filter {
            it.name == "loadUrl" && it.parameterCount >= 1 &&
                it.parameterTypes[0] == String::class.java
        }
        for (m in methods) {
            m.isAccessible = true
            runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "space.web#${m.name}${m.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val url = chain.getArg(0) as? String
                        val target = chain.thisObject
                        if (target != null && isSpaceUrl(url)) {
                            Logger.i("sponsor", "space web load u=${url.orEmpty().take(70)}")
                            val h = android.os.Handler(android.os.Looper.getMainLooper())
                            for (d in delays) h.postDelayed({ inject(target) }, d)
                        }
                        r
                    }
                hooked++
            }.onFailure { Logger.d("sponsor", "space web hook: ${it.javaClass.simpleName}") }
        }
        // 有些版本 HiloWebView 只是壳，真正加载发生在内部 WebView —— 再钩一层 WebView.loadUrl
        val wvCls = runCatching { Class.forName("android.webkit.WebView", false, cl) }.getOrNull()
        if (wvCls != null) {
            for (m in wvCls.declaredMethods.filter {
                it.name == "loadUrl" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
            }) {
                m.isAccessible = true
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, "space.web.inner#loadUrl"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            val url = chain.getArg(0) as? String
                            val target = chain.thisObject
                            if (target != null && isSpaceUrl(url) && underHilo(target)) {
                                Logger.i("sponsor", "space web inner load u=${url.orEmpty().take(70)}")
                                val h = android.os.Handler(android.os.Looper.getMainLooper())
                                for (d in delays) h.postDelayed({ inject(target) }, d)
                            }
                            r
                        }
                    hooked++
                }
            }
        }
        // HiloClient = HiloWebView 真正的 WebViewClient；在 onPageStarted 注入捕获脚本，
        // 抢在页面脚本发 XHR 之前接管 XMLHttpRequest/fetch，抓 `bvid + title`。
        val clientCls = runCatching {
            Class.forName("com.bilibili.common.hilowebview.client.HiloClient", false, cl)
        }.getOrNull()
        if (clientCls != null) {
            for (m in clientCls.declaredMethods.filter { it.name == "onPageFinished" && it.parameterCount == 2 }) {
                m.isAccessible = true
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, "space.web#onPageFinished"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            val web = chain.getArg(0) as? android.webkit.WebView
                            if (web != null) inject(web)
                            r
                        }
                    hooked++
                }.onFailure { Logger.d("sponsor", "space web onPageFinished: ${it.javaClass.simpleName}") }
            }
        }
        Logger.i("sponsor", "space web label armed=${hooked > 0} hooks=$hooked")
    }

    /** 在页面脚本执行前接管 XHR/fetch，把空间接口响应里的 bvid+title 存到 window.__bilinpCards。 */
    private const val CAPTURE_JS = """(function(){try{
if(window.__bilinpCap)return;window.__bilinpCap=1;window.__bilinpCards=[];
function walk(o,d){if(!o||d>7)return;if(Array.isArray(o)){for(var i=0;i<o.length;i++)walk(o[i],d+1);return;}if(typeof o!=='object')return;
if(typeof o.bvid==='string'&&o.bvid.indexOf('BV')===0&&typeof o.title==='string'&&o.title){window.__bilinpCards.push({b:o.bvid,t:o.title});}
for(var k in o){try{walk(o[k],d+1)}catch(e){}}}
function parse(s){try{walk(JSON.parse(s),0)}catch(e){}}
var op=XMLHttpRequest.prototype.open,sd=XMLHttpRequest.prototype.send;
XMLHttpRequest.prototype.open=function(m,u){this.__bu=u;return op.apply(this,arguments)};
XMLHttpRequest.prototype.send=function(){var x=this;x.addEventListener('load',function(){try{if(x.__bu&&/space|arc|search|dynamic/i.test(x.__bu))parse(x.responseText)}catch(e){}});return sd.apply(this,arguments)};
var of=window.fetch;if(of){window.fetch=function(){var a=arguments;return of.apply(this,a).then(function(r){try{var u=(a[0]&&a[0].url)||String(a[0]||'');if(/space|arc|search|dynamic/i.test(u))r.clone().text().then(parse)}catch(e){}return r})}}
}catch(e){}})();"""

    private fun underHilo(v: Any): Boolean {
        var p = (v as? android.view.View)?.parent
        var n = 0
        while (p != null && n++ < 8) {
            if (p.javaClass.name.contains("HiloWebView")) return true
            p = p.parent
        }
        return false
    }

    private fun isSpaceUrl(url: String?): Boolean {
        val u = url.orEmpty().lowercase()
        return u.contains("space.bilibili.com") || u.contains("/space/") || u.contains("author")
    }

    private fun probe(web: android.webkit.WebView) {
        val js = """(function(){try{
var as=document.querySelectorAll('a[href*="/video/"]');
var out={url:location.href,anchors:as.length,allA:document.querySelectorAll('a').length,sample:[],cls:[]};
for(var i=0;i<as.length&&i<6;i++){var a=as[i];var p=a.parentElement;out.sample.push((a.getAttribute('href')||'').slice(0,80)+' | '+a.className+' | p='+(p?p.className:''));}
var cards=document.querySelectorAll('[class*="cover"],[class*="video-card"],[class*="small-item"]');
for(var j=0;j<cards.length&&j<8;j++)out.cls.push(cards[j].className);
return JSON.stringify(out);}catch(e){return 'ERR '+(e&&e.message)}})()"""
        fun ev(expr: String, tag: String) {
            runCatching {
                web.evaluateJavascript(expr) { v -> Logger.i("sponsor", "space dom $tag=${v.orEmpty().take(300)}") }
            }.onFailure { Logger.w("sponsor", "space dom $tag: ${it.javaClass.simpleName}") }
        }
        ev("document.querySelectorAll('a').length", "a")
        ev("document.querySelectorAll('a[href*=\"/video/\"]').length", "va")
        ev("(document.querySelector('a[href*=\"/video/\"]')||{}).href||'-'", "first")
        ev("document.body?document.body.children.length:-1", "kids")
        ev("document.querySelectorAll('[data-bvid]').length", "dbv")
        ev("document.querySelectorAll('[class*=\"video\"]').length", "vcls")
        ev("Array.from(document.body.children).map(function(e){return e.tagName+'.'+e.className}).join('|').slice(0,400)", "body")
        ev("Array.from(document.querySelectorAll('[class*=\"cover\"]')).slice(0,4).map(function(e){return e.tagName+'.'+e.className}).join('|').slice(0,400)", "cov")
        ev("(function(){var h=[];document.querySelectorAll('*').forEach(function(e){if(e.shadowRoot)h.push(e.tagName+'.'+e.className)});return h.length+'|'+h.slice(0,20).join(',')})()", "shadow")
        ev("(function(){var t=[];document.querySelectorAll('*').forEach(function(e){if(e.tagName.indexOf('-')>0)t.push(e.tagName)});return Array.from(new Set(t)).slice(0,30).join(',')})()", "custom")
        ev("document.querySelectorAll('*').length", "all")
        ev("(function(){var e=document.querySelector('[class*=\"element-video__cover\"]');if(!e)return '-';var p=e;for(var i=0;i<4&&p;i++){var h=p.outerHTML||'';if(h.indexOf('BV')>=0)return h.replace(/https?:[^\"']+/g,'URL').replace(/BV[0-9A-Za-z]{10}/g,'BVX').slice(0,700);p=p.parentElement;}return (e.parentElement?e.parentElement.outerHTML:'').replace(/https?:[^\"']+/g,'URL').replace(/BV[0-9A-Za-z]{10}/g,'BVX').slice(0,700)})()", "html")
        ev("(function(){var a=document.querySelectorAll('[class*=\"title\"]');return a.length+'|'+Array.from(a).slice(0,8).map(function(e){return (e.className||'')+':'+((e.textContent||'').trim().slice(0,18))}).join('||')})()", "titles")
        ev("document.querySelectorAll('[class*=\"archive\"]').length", "arch")
        ev("(function(){var e=document.querySelector('[class*=\"element-archive\"]');if(!e)return '-';var at=Array.from(e.attributes).map(function(a){return a.name}).join(',');var ks=Object.keys(e).filter(function(k){return k.indexOf('__')===0}).join(',');var h=(e.outerHTML||'').replace(/https?:[^\"']+/g,'URL').replace(/BV[0-9A-Za-z]{10}/g,'BVX').slice(0,500);return at+'|'+ks+'|'+h})()", "archattrs")
        ev("Object.keys(window).filter(function(k){return /INITIAL|STATE|vue|pinia|store/i.test(k)}).slice(0,20).join(',')", "wkeys")
        ev("(function(){var e=document.querySelector('[class*=\"element-archive\"]');if(!e)return'-';for(var p=e;p;p=p.parentElement){if(p.__vueParentComponent){var c=p.__vueParentComponent;return 'v3|'+Object.keys(c).slice(0,20).join(',')+'|p='+(c.props?Object.keys(c.props).join(','):'-')}}if(e.__vue__)return 'v2|'+Object.keys(e.__vue__).slice(0,20).join(',');return'none'})()", "vue")
        ev("(function(){function dig(o,d,s){if(!o||d>4)return'';if(typeof o==='string')return /^BV[1-9A-HJ-NP-Za-km-z]{10}$/.test(o)?o:'';if(typeof o!=='object')return'';if(s.indexOf(o)>=0)return'';s.push(o);try{for(var k in o){if(k==='bvid'&&typeof o[k]==='string')return o[k];var r=dig(o[k],d+1,s);if(r)return r}}catch(e){}return''}var e=document.querySelector('[class*=\"element-archive\"]');if(!e)return'-';var p=e;while(p&&!p.__vueParentComponent&&!p.__vue__)p=p.parentElement;var inst=p?(p.__vueParentComponent||p.__vue__):null;return inst?dig(inst,0,[]):'-'})()", "vuetag")
        ev("(function(){var h=document.documentElement.innerHTML;var m=h.match(/BV[1-9A-HJ-NP-Za-km-z]{10}/g)||[];return m.length+'|'+m.slice(0,6).join(',')})()", "bvhtml")
        ev("Array.from(document.scripts).map(function(s){return s.textContent.length}).join(',')", "scripts")
        ev("window.__bilinpCards?window.__bilinpCards.length:-1", "cards")
    }

    private fun inject(target: Any) {
        // HiloWebView 是 FrameLayout 外壳，真正的 WebView 在字段 `a`。
        val web = (target as? android.webkit.WebView)
            ?: runCatching { CompatReflect.getField(target, "a") as? android.webkit.WebView }
                .getOrNull()
            ?: return
        probe(web)
        val snap = VideoLabelCache.snapshot()
        if (snap.isEmpty()) return
        val map = JSONObject()
        for ((bv, cat) in snap) {
            val label = SponsorCategory.of(cat)?.label ?: continue
            map.put(bv, label)
        }
        if (map.length() == 0) return
        Logger.i("sponsor", "space web inject web=${web.javaClass.name} labels=${map.length()}")
        val titles = JSONObject(HomeFeedLabels.titleLabelSnapshot())
        // 2026-12-13 用户：「不要硬编码了，要随时能更新替换」——
        // 注入脚本里的接口地址改成从 [SponsorServer.active] 取（当前主站 + 用户自定义），
        // 换节点只改 `SponsorServer.OFFICIAL_MAIN` 一处，这里自动跟着变。
        val base = SponsorServer.active()
        val js = """(function(){try{
var M=$map,TM=$titles,C=window.__bilinpCards||[],S={};
function ext(bv){if(!bv||S[bv]||M[bv])return;S[bv]='';try{var e=new TextEncoder().encode(bv);crypto.subtle.digest('SHA-256',e).then(function(h){var a=Array.from(new Uint8Array(h));var x=a.map(function(n){return ('0'+n.toString(16)).slice(-2)}).join('').slice(0,4);fetch('$base/api/skipSegments/'+x).then(function(r){return r.json()}).then(function(arr){for(var i=0;i<arr.length;i++){var v=arr[i];if(v&&v.videoID===bv&&v.segments&&v.segments.length){var c=v.segments[0].category;if(c&&c!=='disabled'){S[bv]='赞助/恰饭';break}}}}).catch(function(e){})}).catch(function(e){})}catch(e){}}
function put(card,l){if(!card||card===document.body)return;if(card.querySelector&&card.querySelector('.bilinp-sponsor-tag'))return;
var d=document.createElement('div');d.className='bilinp-sponsor-tag';d.textContent='● '+l;
d.style.cssText='position:absolute;left:6px;top:6px;z-index:99999;background:#28c76f;color:#fff;font-size:11px;line-height:16px;padding:1px 6px;border-radius:4px;pointer-events:none;';
if(getComputedStyle(card).position==='static')card.style.position='relative';card.appendChild(d);}
function tag(){var as=document.querySelectorAll('a[href*="/video/BV"]');
for(var i=0;i<as.length;i++){var a=as[i];var m=(a.href||'').match(/BV[1-9A-HJ-NP-Za-km-z]{10}/);if(!m)continue;var l=M[m[0]];if(!l)continue;
var card=a;while(card&&card!==document.body){var r=card.getBoundingClientRect();if(r.width>120&&r.height>60)break;card=card.parentElement;}put(card,l);}
var ns=document.querySelectorAll('[class*="title"],[class*="name"]');
for(var j=0;j<ns.length;j++){var el=ns[j];var t=(el.textContent||'').trim();if(!t)continue;var l2=TM[t];if(!l2)continue;
var c=el;for(var k=0;k<5&&c&&c!==document.body;k++){if(c.className&&String(c.className).indexOf('archive')>=0)break;c=c.parentElement;}put(c,l2);}
for(var q=0;q<C.length;q++){var cc=C[q];var l3=M[cc.b]||S[cc.b];if(!l3){ext(cc.b);continue;}var ns2=document.querySelectorAll('[class*="title"],[class*="name"]');for(var z=0;z<ns2.length;z++){var e2=ns2[z];if((e2.textContent||'').trim()!==cc.t)continue;var c2=e2;for(var k2=0;k2<5&&c2&&c2!==document.body;k2++){if(c2.className&&String(c2.className).indexOf('archive')>=0)break;c2=c2.parentElement;}put(c2,l3);break;}}}
tag();if(!window.__bilinp_sponsor_timer){window.__bilinp_sponsor_timer=setInterval(tag,1500);}
}catch(e){}})();"""
        runCatching { web.evaluateJavascript(js, null) }
    }
}
