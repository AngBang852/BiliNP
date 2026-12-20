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
import com.bilipnp.app.core.hook.IHookBridge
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

    /** 已触发过标签拉取的 bvid（含失败），防滚动时重复请求（见 refresh 的注释）。 */
    private val requested: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private val probePage = Runnable { probeVisibleCards() }
    private val scroll = android.view.ViewTreeObserver.OnScrollChangedListener {
        main.removeCallbacks(probePage)
        main.postDelayed(probePage, 180L)
    }
    private var scrollTree: android.view.ViewTreeObserver? = null
    @Volatile private var installed = false
    private val whitespace = Regex("\\s+")

    fun install(xp: IHookBridge, cl: ClassLoader) {
        val client = Class.forName("com.bilibili.common.hilowebview.client.HiloClient", false, cl)
        val finished = client.getDeclaredMethod("onPageFinished", WebView::class.java, String::class.java)
        xp.hook(finished).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
            val webId = root.resources.getIdentifier("web_view", "id", root.context.packageName)
            if (webId != 0) root.findViewById<View>(webId)?.let { findWeb(it, 0) } else null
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
            //
            // 根因：这里原来**只读缓存**（`VideoLabelCache.cachedOnly`），而空间页的 bvid
            // 不经过首页的 `prefetchLabels`（那只预热首页前 8 条），所以除少数碰巧命中过
            // 卡之外，其余永远拿不到分类 ⇒ 只标出 1~3 个。
            //
            // 修法：对可见但没缓存的 bvid **主动触发一次异步拉取**，回调里重渲染；
            // `requested` 去重（失败的也记，避免每次滚动都重试造成请求风暴）。
            var miss = 0
            for (id in visibleVideoIds) {
                if (miss >= 12) break
                if (VideoLabelCache.cachedOnly(id) != null) continue
                if (!requested.add(id)) continue
                miss++
                VideoLabelCache.labelOf(id) {
                    main.postDelayed({ refresh(visibleRoot) }, 250L)
                }
            }
            if (miss > 0) {
                Logger.i("sponsor", "9.21 space label prefetch n=$miss")
                // 3 秒后回报一次「缓存里到底有几个、能映射成标签的有几个」——
                // 区分「没拉到」与「拉到了但分类不认识/被开关关掉」。
                main.postDelayed({
                    var cached = 0
                    var mapped = 0
                    for (id in visibleVideoIds) {
                        val k = VideoLabelCache.cachedOnly(id) ?: continue
                        cached++
                        if (SponsorCategory.of(k) != null) mapped++
                    }
                    Logger.i(
                        "sponsor",
                        "9.21 space label check total=" + visibleVideoIds.size +
                            " cached=" + cached + " mapped=" + mapped,
                    )
                }, 3000L)
            }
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
        if (!HomeFeedLabels.enabled() || visibleVideoIds.size >= 240) return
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
                // ★★ 2026-12-13 根因修复。
                //
                // 上面这段只认两种 key：
                // ① DOM 里 `a[href*="/video/"]` / `[data-bvid]` 的 `BV…`；
                // ② 封面图 `/bfs/archive/<hash>.` 里的 hash → 再去 `spaceOrder()` 按 `coverKey` 反查 bvid。
                //
                // 而 9.21 的空间页是 H5：卡片点击走 JS、**没有带 BV 的 a 标签**，
                // 封面 hash 与 `spaceOrder().coverKey` 也未必是同一串
                // ⇒ 反查几乎全 miss，`visibleVideoIds` 只剩零星几个，最终只标出 1 个。
                //
                // 数据面（`/x/v2/space/archive/cursor`，日志 `hilo space cards cards=19`）里
                // **bvid 是齐的**，所以这里直接把 `spaceOrder()` 的 bvid 并进来预热；
                // JS 渲染时只对 DOM 中真实存在的卡贴标，多出来的 id 不会乱标。
                var fromData = 0
                for (card in HomeFeedLabels.spaceOrder()) {
                    if (fromData >= 40 || visibleVideoIds.size >= 240) break
                    val bvid = card.bvid
                    if (bvid.isEmpty() || !bvid.startsWith("BV")) continue
                    if (!com.bilipnp.app.core.util.BvConverter.looksLikeBvid(bvid)) continue
                    if (visibleVideoIds.add(bvid)) {
                        VideoLabelCache.labelOf(bvid)
                        fromData++
                    }
                }
                if (fromData > 0) {
                    Logger.d("sponsor", "9.21 space data ids new=$fromData total=${visibleVideoIds.size}")
                    refresh()
                }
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
