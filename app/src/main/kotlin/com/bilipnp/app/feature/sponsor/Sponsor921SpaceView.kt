package com.bilipnp.app.feature.sponsor

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebView
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.VideoSpaceControls921
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import org.json.JSONObject

/** Renders cached labels only inside the mounted UP space WebView; never makes requests. */
internal object Sponsor921SpaceView {
    private const val ACTIVITY = "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity"
    private const val SITE = 5
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var current: WeakReference<WebView>? = null
    private var lastPayload: String? = null
    private var pageGeneration = 0
    private var probedSpaceGeneration = -1
    private val visibleVideoIds = LinkedHashSet<String>()
    private val probePage = Runnable { probeVisibleCards() }
    private val scroll = android.view.ViewTreeObserver.OnScrollChangedListener {
        main.removeCallbacks(probePage)
        main.postDelayed(probePage, 180L)
    }
    private var scrollTree: android.view.ViewTreeObserver? = null
    @Volatile private var installed = false
    private val whitespace = Regex("\\s+")

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val client = Class.forName("com.bilibili.common.hilowebview.client.HiloClient", false, cl)
        val finished = client.getDeclaredMethod("onPageFinished", WebView::class.java, String::class.java)
        xp.hook(finished).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, SITE, "sponsor.921.space.web"))
            .intercept { chain ->
                val result = chain.proceed()
                val web = chain.getArg(0) as? WebView
                if (web != null && isSpaceView(web)) main.post {
                    bind(web, newPage = true)
                    refresh()
                }
                result
            }
        installed = true
        Logger.i("sponsor", "9.21 space cover renderer armed")
    }

    private fun isSpaceView(web: WebView): Boolean {
        var ctx: Context = web.context
        repeat(8) {
            if (ctx.javaClass.name == ACTIVITY) return true
            val base = (ctx as? ContextWrapper)?.baseContext ?: return false
            if (base === ctx) return false
            ctx = base
        }
        return false
    }

    fun refreshActivity(activity: android.app.Activity) {
        if (activity.javaClass.name != ACTIVITY) return
        val decor = activity.window.peekDecorView() ?: return
        refresh(decor)
        if (current?.get()?.rootView !== decor) decor.postDelayed({
            if (SponsorUi.currentActivityOrNull() === activity) refresh(decor)
        }, 350L)
    }

    fun refresh(visibleRoot: View? = null) {
        if (!installed) return
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { refresh(visibleRoot) }; return }
        val fromRoot = visibleRoot?.let { root ->
            val activity = SponsorUi.currentActivityOrNull()
            if (activity?.javaClass?.name != ACTIVITY || activity.window.peekDecorView() !== root) return
            root.findViewById<View>(0x7f0951b2)?.let { findWeb(it, 0) }
        }
        if (visibleRoot != null && fromRoot == null) return
        if (fromRoot != null && fromRoot !== current?.get()) {
            bind(fromRoot)
        }
        val web = current?.get()?.takeIf { it.isAttachedToWindow && it.isShown } ?: return
        val enabled = HomeFeedLabels.enabled()
        val titleMap = JSONObject()
        val bvidMap = JSONObject()
        val imageMap = JSONObject()
        if (enabled) {
            for (id in visibleVideoIds) {
                val key = VideoLabelCache.cachedOnly(id) ?: continue
                if (ThumbnailLabel.categoryEnabledNow(key)) SponsorCategory.of(key)?.label?.let { bvidMap.put(id, it) }
            }
            fun normalize(title: String) = title.trim().trimEnd('…', '.', ' ').replace(whitespace, "")
            val spaceCards = HomeFeedLabels.spaceOrder()
            val unique = spaceCards.groupBy { normalize(it.title) }
                .filterValues { cards -> cards.map { it.bvid }.distinct().size == 1 }
            val uniqueCovers = spaceCards.filter { it.coverKey.isNotEmpty() }.groupBy { it.coverKey }
                .filterValues { cards -> cards.map { it.bvid }.distinct().size == 1 }
            for (card in spaceCards.takeLast(150)) {
                val category = VideoLabelCache.cachedOnly(card.bvid) ?: continue
                if (!ThumbnailLabel.categoryEnabledNow(category)) continue
                val label = SponsorCategory.of(category)?.label ?: continue
                bvidMap.put(card.bvid, label)
                if (card.coverKey in uniqueCovers) imageMap.put(card.coverKey, label)
                val title = normalize(card.title)
                if (title.length >= 4 && title in unique) titleMap.put(title, label)
            }
        }
        val hideReservation = VideoSpaceControls921.hideSpaceReservation()
        val payload = "[$enabled,$bvidMap,$titleMap,$imageMap,$hideReservation]"
        val spaceGeneration = HomeFeedLabels.spaceGeneration()
        if (enabled && (payload != lastPayload || spaceGeneration != probedSpaceGeneration)) {
            probedSpaceGeneration = spaceGeneration
            main.removeCallbacks(probePage)
            main.postDelayed(probePage, 180L)
        }
        if (payload == lastPayload) return
        runCatching {
            web.evaluateJavascript("($RENDER)($payload)") { if (it != null && it != "null" && it != "0") Logger.i("sponsor", "9.21 space cover rendered n=$it") }
            lastPayload = payload
        }.onFailure { Logger.d("sponsor", "9.21 space cover view: ${it.javaClass.simpleName}") }
    }

    fun detach(root: View?) {
        val web = current?.get() ?: return
        if (root !== web.rootView) return
        scrollTree?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scroll)
        scrollTree = null
        main.removeCallbacks(probePage)
        pageGeneration++
        current = null
        lastPayload = null
        visibleVideoIds.clear()
    }

    private fun bind(web: WebView, newPage: Boolean = false) {
        val changed = current?.get() !== web
        if (changed) {
            scrollTree?.takeIf { it.isAlive }?.removeOnScrollChangedListener(scroll)
            scrollTree = web.viewTreeObserver.takeIf { it.isAlive }?.also { it.addOnScrollChangedListener(scroll) }
        }
        if (changed || newPage) {
            pageGeneration++
            current = WeakReference(web)
            lastPayload = null
            visibleVideoIds.clear()
            main.removeCallbacks(probePage)
            main.postDelayed(probePage, 350L)
        }
    }

    private fun probeVisibleCards() {
        val web = current?.get()?.takeIf { it.isAttachedToWindow && it.isShown && it.hasWindowFocus() } ?: return
        if (!HomeFeedLabels.enabled() || visibleVideoIds.size >= 160) return
        val generation = pageGeneration
        runCatching {
            web.evaluateJavascript("($VISIBLE_IDS)()") { raw ->
                if (pageGeneration != generation || current?.get() !== web || !HomeFeedLabels.enabled()) return@evaluateJavascript
                val ids = runCatching { org.json.JSONArray(raw.orEmpty()) }.getOrNull() ?: return@evaluateJavascript
                val covers = HomeFeedLabels.spaceOrder().filter { it.coverKey.isNotEmpty() }.groupBy { it.coverKey }
                var added = 0
                for (i in 0 until minOf(ids.length(), 24)) {
                    val key = ids.optString(i)
                    val id = if (key.startsWith("BV")) key else covers[key]?.map { it.bvid }?.distinct()?.singleOrNull() ?: continue
                    if (com.bilipnp.app.core.util.BvConverter.looksLikeBvid(id) && visibleVideoIds.size < 160 && visibleVideoIds.add(id)) {
                        VideoLabelCache.labelOf(id)
                        added++
                    }
                }
                if (added > 0) { Logger.d("sponsor", "9.21 space visible videos new=$added"); refresh() }
            }
        }
    }

    private const val VISIBLE_IDS = """function(){
      var found=[], nodes=document.querySelectorAll('a[href*="/video/"], [data-bvid]');
      for(var i=0;i<Math.min(nodes.length,320)&&found.length<20;i++){
        var e=nodes[i],r=e.getBoundingClientRect();
        if(!r.width||!r.height||r.bottom<0||r.top>innerHeight)continue;
        var m=((e.getAttribute('data-bvid')||'')+' '+(e.getAttribute('href')||'')).match(/BV[1-9A-HJ-NP-Za-km-z]{10}/);
        if(m&&found.indexOf(m[0])<0)found.push(m[0]);
      }
      var imgs=document.images;
      for(var j=0;j<Math.min(imgs.length,320)&&found.length<24;j++){
        var img=imgs[j], q=img.getBoundingClientRect();
        if(q.width<64||q.height<36||q.bottom<0||q.top>innerHeight)continue;
        var hash=(img.getAttribute('data-src')||img.currentSrc||img.getAttribute('src')||'').match(/[/]bfs[/]archive[/]([0-9a-f]{32,64})[.]/);
        if(hash&&found.indexOf(hash[1])<0)found.push(hash[1]);
      }
      return found;
    }"""

    private fun findWeb(view: View, depth: Int): WebView? {
        if (depth > 8 || !view.isShown) return null
        if (view is WebView) return view
        val group = view as? android.view.ViewGroup ?: return null
        for (i in 0 until group.childCount) findWeb(group.getChildAt(i), depth + 1)?.let { return it }
        return null
    }

    private const val RENDER = """function(input){
      var key='__bilinpSponsor921', s=window[key];
      var cls='bilinp-sponsor921-tag', styleId='bilinp-space-reservation-style';
      var style=document.getElementById(styleId);
      if(input[4]&&!style){
        style=document.createElement('style');style.id=styleId;
        style.textContent='.reservation-button,.reservation-popover,.reservation-popover-wrap,.reservations-drawer,.reservations-drawer__content{display:none!important}';
        (document.head||document.documentElement).appendChild(style);
      }else if(!input[4]&&style){style.remove();}
      if(!input[0]){if(s){s.observer.disconnect();window[key]=null;}document.querySelectorAll('.'+cls).forEach(function(v){v.remove()});return 0;}
      if(!s){
        s=window[key]={data:input,pending:false};
        s.paint=function(){
          if(window[key]!==s)return 0;
          var b=s.data[1], t=s.data[2], images=s.data[3], hits=new Set();
          var cards=document.querySelectorAll('.video-card-wrap, [class*="element-archive"], [class*="element-video__cover"], a[href*="/video/"], [data-bvid]');
          for(var i=0;i<Math.min(cards.length,240);i++){
            var el=cards[i], card=el.closest('.video-card-wrap, [class*="element-archive"]')||el;
            var cover=card.querySelector('.video-card__cover__container')||(card.matches('[class*="__cover"]')?card:card.querySelector('[class*="__cover"], [class*="video-cover"]'));
            if(!cover && card.matches('a[href*="/video/"]') && card.querySelector('img')) cover=card;
            if(!cover)continue;
            var link=card.matches('a[href]')?card:card.querySelector('a[href*="/video/"]');
            var id=((link&&link.getAttribute('href'))||card.getAttribute('data-bvid')||'').match(/BV[1-9A-HJ-NP-Za-km-z]{10}/);
            var title=(card.querySelector('.video-card__title__text')||card.querySelector('[class*="__title"], [class*="video-title"]'));
            var name=title?(title.textContent||'').trim().replace(/[…. ]+$/,'').replace(/\s+/g,''):'';
            var label=id?(Object.prototype.hasOwnProperty.call(b,id[0])?b[id[0]]:''):(Object.prototype.hasOwnProperty.call(t,name)?t[name]:'');
            if(!id){
              var img=cover.querySelector("img");
              var src=img?(img.currentSrc||img.getAttribute("src")||img.getAttribute("data-src")||""):getComputedStyle(cover).backgroundImage;
              var hash=src.match(/[/]bfs[/]archive[/]([0-9a-f]{32,64})[.]/);
              if(hash&&Object.prototype.hasOwnProperty.call(images,hash[1]))label=images[hash[1]];
            }
            if(!label||hits.has(cover))continue;
            hits.add(cover);
            var badge=cover.querySelector('.'+cls);
            if(!badge){
              badge=document.createElement('span');badge.className=cls;
              badge.style.cssText='position:absolute;left:6px;top:6px;z-index:2;color:white;background:#187e43;border-radius:4px;padding:1px 5px;font-size:11px;line-height:16px;pointer-events:none;';
              if(getComputedStyle(cover).position==='static')cover.style.position='relative';
              cover.appendChild(badge);
            }
            if(badge.textContent!==label) badge.textContent=label;
          }
          // Some Hilo layouts do not expose a video link or known card class. The archive image itself
          // still carries the original filename, even when Bilibili adds a thumbnail suffix.
          if(Object.keys(images).length){
            var imgs=document.querySelectorAll('img');
            for(var j=0;j<Math.min(imgs.length,320);j++){
              var img=imgs[j], src=img.getAttribute('data-src')||img.currentSrc||img.getAttribute('src')||'';
              var coverHash=src.match(/[/]bfs[/]archive[/]([0-9a-f]{32,64})[.]/);
              if(!coverHash||!Object.prototype.hasOwnProperty.call(images,coverHash[1]))continue;
              var slot=(img.closest('.video-card__cover__container')||img.parentElement?.closest('[class*="__cover"], [class*="video-cover"]'))||img.parentElement;
              if(!slot||slot===document.body||hits.has(slot)||!img.getClientRects().length)continue;
              var explicit=img.closest('[data-bvid], a[href*="/video/"]');
              var bv=explicit&&((explicit.getAttribute('data-bvid')||'')+' '+(explicit.getAttribute('href')||'')).match(/BV[1-9A-HJ-NP-Za-km-z]{10}/);
              if(bv&&!Object.prototype.hasOwnProperty.call(b,bv[0]))continue;
              hits.add(slot);
              var tag=slot.querySelector('.'+cls);
              if(!tag){
                tag=document.createElement('span');tag.className=cls;
                tag.style.cssText='position:absolute;left:6px;top:6px;z-index:2;color:white;background:#187e43;border-radius:4px;padding:1px 5px;font-size:11px;line-height:16px;pointer-events:none;';
                if(getComputedStyle(slot).position==='static')slot.style.position='relative';
                slot.appendChild(tag);
              }
              var text=bv?b[bv[0]]:images[coverHash[1]];
              if(tag.textContent!==text)tag.textContent=text;
            }
          }
          document.querySelectorAll('.'+cls).forEach(function(badge){
            if(!hits.has(badge.parentElement))badge.remove();
          });
          return hits.size;
        };
        s.observer=new MutationObserver(function(){if(s.pending)return;s.pending=true;setTimeout(function(){s.pending=false;s.paint()},100)});
        s.observer.observe(document.body||document.documentElement,{childList:true,characterData:true,subtree:true,attributes:true,attributeFilter:['href','data-bvid','src','srcset']});
      }
      s.data=input;return s.paint();
    }"""
}
