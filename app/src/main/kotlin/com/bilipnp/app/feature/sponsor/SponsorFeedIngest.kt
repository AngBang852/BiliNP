package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.compat.MossOkHttpBridge
import org.json.JSONObject
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **首页 / 热门 / 关注 / 空间页的卡数据面**（2026-12-13 从 `SponsorFeature` 拆出，第六刀）。
 *
 * 链路（真机实证）：`pegasus.api.*.convert(Object)` / `PegasusFeedResponse.onDataSuccess`
 * → 信封里的 `items` → 抽 `(bvid, title)` 写进 [HomeFeedLabels]，视图侧再按标题反查贴角标。
 *
 * 为什么要拆：这一块是「数据进、标签出」的独立管道，与播放心跳、视图扫描、账户网络面零耦合；
 * 原来的 5,203 行单文件里它占近 500 行，读代码时很难和「装钩顺序」区分。
 *
 * ⚠️ 站点号与 sig 字符串**原样保留**（`HookRegistry.makeId` 用 sig 的 hashCode 算 id，
 *   改一个字符就会让面板上的 ARMED/MISSED 对不上历史记录）。
 */
internal object SponsorFeedIngest {

    /** 关注页路径诊断计数（2026-12-13）。 */
    private var followingProbe = 0

    /** 关注页已解析条数（诊断，2026-12-13）。 */
    private var followingParsed = 0

    /**
     * **首页/热门/关注 的卡数据面**（2026-11-02 修）。
     *
     * 真机实证的真实链路（来自 `roam: feed_convert first call`）：
     * ```
     * com.bilibili.pegasus.api.b0.convert(Object) → com.bilibili.okretro.GeneralResponse
     *   → .data → PegasusFeedResponse.items : ArrayList
     * ```
     * 所以钩 `pegasus.api.*` 的 `convert(Object)`，从**信封**里取 items。
     * 候选清单与 `HomeFeedConvertFeature.CANDIDATES` 保持一致（那边已验证在位）。
     *
     * 顺带解决「热门/关注」：这三个 tab 都走 pegasus 同一套 parser，
     * 只是 service 不同 ⇒ 同一个钩子就能覆盖。
     */
    internal fun installPegasusFeedData(xp: IHookBridge, cl: ClassLoader): Boolean {
        val sig = "sponsor.thumb_label(pegasus.convert)"
        var armed = 0
        for (clsName in SponsorFeature.PEGASUS_PARSERS) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                var hooked = false
                for (m in cls.declaredMethods) {
                    if (m.name != "convert") continue
                    if (m.parameterCount != 1) continue
                    runCatching {
                        xp.hook(m)
                            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(
                                HookRegistry.makeId(
                                    HookRegistry.FEATURE_SPONSOR, 4,
                                    "$sig#${cls.simpleName}.${m.name}",
                                ),
                            )
                            .intercept { chain ->
                                val r = chain.proceed()
                                // 诊断：每个 parser 首次命中留痕（确认热门/关注走哪个类）
                                if (parserSeen.add(clsName)) {
                                    Logger.i(
                                        "sponsor",
                                        "pegasus fired: $clsName " +
                                            "ret=${r?.javaClass?.simpleName}",
                                    )
                                }
                                runCatching { takeFeedEnvelope(r, clsName) }
                                r
                            }
                        hooked = true
                    }
                }
                if (hooked) armed++
            }.onFailure { Logger.d("sponsor", "pegasus $clsName: ${it.javaClass.simpleName}") }
        }
        return armed > 0
    }

    /**
     * 9.20 首页数据面：`com.bilibili.pegasus.data.base.PegasusResponse`。
     *
     * 旧锚点 `pegasus.api.b0#convert` 在 9.20 已不存在（`thumb label data armed=false`）。
     * 新模型是 Kotlin data class，`items` 是 `List<PegasusHolderData>`；
     * 钩 `getItems()`（以及带 List 的构造器兜底），拿到列表后走统一的
     * [ingestFeedItems] 入库。
     */
    // ---- 9.20 动态/空间页：数据模型角标注入 ------------------------------------
    //
    // 这两页是 Compose 渲染，RecyclerView 的 View overlay 覆盖不到；但卡片模型本身
    // 带封面角标字段：动态 `MdlDynArchive.setCoverLeftText1`、空间 `BiliSpaceVideo.cover_left_text`。
    private val modelLabelRefs =
        java.util.concurrent.ConcurrentHashMap<String, MutableList<java.lang.ref.WeakReference<Any>>>()

    private fun rememberModelLabel(obj: Any, bvid: String) {
        if (!HomeFeedLabels.enabled() || bvid.isBlank()) return
        VideoLabelCache.cachedOnly(bvid)?.let { applyModelLabel(obj, it); return }
        if (modelLabelRefs.size >= 256 && bvid !in modelLabelRefs.keys) modelLabelRefs.keys.firstOrNull()?.let(modelLabelRefs::remove)
        val list = modelLabelRefs.computeIfAbsent(bvid) { java.util.concurrent.CopyOnWriteArrayList() }
        if (list.size < 16 && list.none { it.get() === obj }) list.add(java.lang.ref.WeakReference(obj))
        VideoLabelCache.labelOf(bvid) { SponsorFeature.postOnPlaybackMain { applyModelLabels(bvid) } }
            ?.let { applyModelLabels(bvid) }
    }

    private fun applyModelLabels(bvid: String) {
        val list = modelLabelRefs.remove(bvid) ?: return
        if (!HomeFeedLabels.enabled()) return
        val cat = VideoLabelCache.cachedOnly(bvid) ?: return
        for (ref in list) ref.get()?.let { applyModelLabel(it, cat) }
    }

    private fun applyModelLabel(obj: Any, cat: String) {
        val label = SponsorCategory.of(cat)?.label ?: return
        // 动态卡（protobuf generated）：setCoverLeftText1(String)
        runCatching {
            obj.javaClass.getMethod("setCoverLeftText1", String::class.java).invoke(obj, label)
        }
        // 空间卡（fastjson bean）：public String cover_left_text
        runCatching {
            var c: Class<*>? = obj.javaClass
            while (c != null && c != Any::class.java) {
                val f = c.declaredFields.firstOrNull { it.name == "cover_left_text" }
                if (f != null) {
                    f.isAccessible = true
                    f.set(obj, label)
                    break
                }
                c = c.superclass
            }
        }
    }

    /** 空间页 `BiliSpaceVideo.displayedTitle()` 是渲染必经点：在这里补封面角标字段。 */
    internal fun installSpaceModelLabel(xp: IHookBridge, cl: ClassLoader): Boolean {
        val cls = runCatching {
            Class.forName("com.bilibili.app.authorspace.api.BiliSpaceVideo", false, cl)
        }.getOrNull() ?: return false
        val m = cls.declaredMethods.firstOrNull { it.name == "displayedTitle" && it.parameterCount == 0 }
            ?: return false
        m.isAccessible = true
        return runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(space.model)"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val self = chain.thisObject!!
                        val bv = CompatReflect.getField(self, "bvid") as? String
                        if (!bv.isNullOrBlank()) rememberModelLabel(self, bv)
                    }
                    r
                }
            // 空间页 Compose 可能完全不调用 displayedTitle（直接读字段）：
            // 在模型构造后延迟一帧读 bvid 并写 cover_left_text。
            val ctor = runCatching { cls.getDeclaredConstructor() }.getOrNull()
            if (ctor != null) {
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(space.ctor)"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val self = chain.thisObject!!
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            runCatching {
                                val bv = CompatReflect.getField(self, "bvid") as? String
                                if (!bv.isNullOrBlank()) rememberModelLabel(self, bv)
                            }
                        }, 80L)
                        r
                    }
            }
            true
        }.getOrDefault(false)
    }

    /**
     * 空间页列表容器（`BiliSpaceVideoList` / `BiliSpaceArchiveVideo`）构造后，
     * fastjson 才把 `videos` 字段灌进去；延迟 200ms 统一给每个卡片补角标字段。
     */
    internal fun installSpaceListHook(xp: IHookBridge, cl: ClassLoader): Boolean {
        var ok = false
        for (clsName in listOf(
            "com.bilibili.app.authorspace.api.BiliSpaceVideoList",
            "com.bilibili.app.authorspace.api.BiliSpaceArchiveVideo",
        )) {
            val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
            val ctor = runCatching { cls.getDeclaredConstructor() }.getOrNull() ?: continue
            ctor.isAccessible = true
            runCatching {
                xp.hook(ctor)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(${cls.simpleName}.ctor)"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val self = chain.thisObject!!
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            runCatching {
                                val videos = CompatReflect.getField(self, "videos") as? List<*> ?: return@runCatching
                                var hit = 0
                                for (v in videos) {
                                    val bv = v?.let { CompatReflect.getField(it, "bvid") as? String } ?: continue
                                    if (bv.isNotBlank()) {
                                        rememberModelLabel(v, bv)
                                        hit++
                                    }
                                }
                                if (hit > 0) Logger.i("sponsor", "space list model cards=$hit")
                            }
                        }, 200L)
                        r
                    }
                ok = true
            }.onFailure { Logger.d("sponsor", "space list hook ${cls.simpleName}: ${it.javaClass.simpleName}") }
        }
        return ok
    }

    internal fun installPegasusResponseHook(xp: IHookBridge, cl: ClassLoader): Boolean {
        var ok = false
        for (clsName in listOf(
            "com.bilibili.pegasus.data.base.PegasusResponse",
            "com.bilibili.pegasus.data.request.PegasusResponseWrapper",
            "com.bilibili.pegasus.api.modelv2.PegasusHotFeedResponse",
        )) {
            val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
            val getter = cls.declaredMethods.firstOrNull {
                it.name == "getItems" && it.parameterCount == 0 &&
                    java.util.List::class.java.isAssignableFrom(it.returnType)
            }
            if (getter != null) {
                runCatching {
                    getter.isAccessible = true
                    xp.hook(getter)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(${cls.simpleName}.getItems)"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching { (r as? List<*>)?.let { ingestFeedItems(it, clsName) } }
                            r
                        }
                    ok = true
                    Logger.i("sponsor", "thumb label data hook: $clsName#getItems")
                }.onFailure { Logger.w("sponsor", "thumb label getItems: ${it.javaClass.simpleName}") }
            }
            for (c in cls.declaredConstructors) {
                if (c.parameterTypes.firstOrNull() != java.util.List::class.java) continue
                runCatching {
                    c.isAccessible = true
                    xp.hook(c)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(${cls.simpleName}.ctor${c.parameterCount})"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching { (chain.getArg(0) as? List<*>)?.let { ingestFeedItems(it, "$clsName#ctor") } }
                            r
                        }
                    ok = true
                }.onFailure { Logger.d("sponsor", "thumb label ctor: ${it.javaClass.simpleName}") }
            }
        }
        return ok
    }

    /** 从 `GeneralResponse` 信封里取 items，转成顺序表。 */
    private fun takeFeedEnvelope(envelope: Any?, via: String) {
        envelope ?: return
        if (!HomeFeedLabels.enabled()) return
        // ① 信封.data（公有字段，无 getter —— 与 roam 那边同一结论）
        val data = runCatching { CompatReflect.callMethod(envelope, "getData") }.getOrNull()
            ?: runCatching { CompatReflect.getField(envelope, "data") }.getOrNull()
            ?: return
        // ② data.items（公有字段）
        val items = findFeedItems(data) ?: return
        ingestFeedItems(items, via)
    }

    /**
     * 把一批首页卡（`PegasusHolderData` 等）转成顺序表并更新标签缓存。
     *
     * 9.20 的首页数据模型换成了 `com.bilibili.pegasus.data.base.PegasusResponse`，
     * 老 `pegasus.api.b0#convert` 已不存在；这里作为统一入口，供多条数据源复用。
     */
    private fun ingestFeedItems(items: List<*>, via: String) {
        if (items.isEmpty()) return
        if (!HomeFeedLabels.enabled()) return
        val cards = SponsorFeature.cardsOf(items)
        val hot = via.contains("PegasusHotFeedResponse")
        if (cards == (if (hot) HomeFeedLabels.popularOrder() else HomeFeedLabels.order())) return
        val hit = cards.count { it.bvid.isNotEmpty() }
        if (feedDataProbe < 6) {
            feedDataProbe++
            Logger.i(
                "sponsor",
                "home feed n=${items.size} bvidHit=$hit titleHit=${cards.count { it.title.isNotEmpty() }} " +
                    "via=$via elem=${items.firstOrNull()?.javaClass?.simpleName}",
            )
            // ★ 2026-11-03 诊断：dump 第一个 item 的所有字段名 + String 值，
            //   找真正的 bvid / uri 来源（真机实证 aid→bvid 换算出来的号是 -404）。
            // ★ 2026-11-03 诊断：逐个 item 单独 try，只打类名 + goto，
            //   确认「视频卡到底是哪个类」（banner/live 卡混在前面，之前 dump 被它们占满）。
            // ★ 2026-11-03 诊断：cardsOf 出来的前 4 条 (bvid, title) —— 判断 bvid 真假
            for (c in cards.take(4)) {
                Logger.i("sponsor", "cardsOf bvid=${c.bvid.ifEmpty { "-" }} t=${c.title.take(14)}")
            }
            // ★ 2026-11-03 诊断：把**全部** item 的 (cls, goto, param, uri) 打成**一行**，
            //   避免多行日志被去重/截断（真机实证多行只留下 2 条）。
            runCatching {
                val sb = StringBuilder()
                for ((idx, it0) in items.withIndex()) {
                    if (it0 == null) {
                        sb.append("#").append(idx).append("=null ")
                        continue
                    }
                    val go = runCatching {
                        (CompatReflect.getField(it0, "cardGoto") as? String)
                            ?: (CompatReflect.getField(it0, "goTo") as? String) ?: ""
                    }.getOrDefault("")
                    val prm = runCatching {
                        CompatReflect.getField(it0, "param") as? String ?: ""
                    }.getOrDefault("")
                    val aid = runCatching {
                        CompatReflect.getField(it0, "args")
                            ?.let { CompatReflect.getField(it, "aid") as? Number }?.toLong() ?: 0L
                    }.getOrDefault(0L)
                    sb.append("#").append(idx).append(":").append(it0.javaClass.simpleName)
                        .append("/").append(go).append("/p=").append(prm.take(16))
                        .append("/aid=").append(aid).append(" ")
                }
                Logger.i("sponsor", "ITEMS(${items.size}): ${sb.toString().take(1200)}")
            }
        }
        dumpFeedTitles("home feed", cards)
        if (hit > 0) {
            if (via.contains("PegasusHotFeedResponse")) HomeFeedLabels.updatePopular(cards)
            else HomeFeedLabels.update(cards)
        }
        // ★★★ 2026-11-03：
        //   一次把**这一批**卡片的标签前缀**预先拉好**（后台线程、去重、限流），
        //   等卡片滚到屏幕时分类已在缓存里 ⇒ 立刻出标签，不再等网络。
        prefetchLabels(cards)
    }

    /** Only warm roughly the first screen; off-screen cards request on bind. */
    internal fun prefetchLabels(cards: List<HomeFeedLabels.FeedCard>) {
        VideoLabelCache.warmDisk()
        var remaining = 8
        for (card in cards) {
            if (card.bvid.isEmpty()) continue
            VideoLabelCache.labelOf(card.bvid)
            if (--remaining == 0) break
        }
    }

    /** 诊断：把首页顺序表里的标题打出来（对比视图层实际标题）。 */
    private fun dumpFeedTitles(tag: String, cards: List<HomeFeedLabels.FeedCard>) {
        if (feedTitleProbe >= 6) return
        feedTitleProbe++
        Logger.i(
            "sponsor",
            "$tag titles: " + cards.take(10).joinToString(" | ") {
                "${it.bvid.take(6)}=${it.title.take(14)}"
            },
        )
    }

    /** 标题 dump 计数。 */
    @Volatile
    private var feedTitleProbe = 0

    /** 在 `data` 上找条目 List（先字段 `items`，再任意 List 字段，最后 getter）。 */
    private fun findFeedItems(data: Any): List<*>? {
        for (n in listOf("items", "item", "itemList", "cards", "cardList", "list")) {
            val v = runCatching { data.javaClass.getField(n).get(data) }.getOrNull()
            if (v is List<*> && v.isNotEmpty()) return v
        }
        var cls: Class<*>? = data.javaClass
        while (cls != null && cls != Any::class.java) {
            for (f in cls.declaredFields) {
                if (!List::class.java.isAssignableFrom(f.type)) continue
                val v = runCatching { f.isAccessible = true; f.get(data) }.getOrNull()
                if (v is List<*> && v.isNotEmpty()) return v
            }
            cls = cls.superclass
        }
        for (n in listOf("getItems", "getItemList", "getItemsList", "getCardList", "getCards")) {
            val v = runCatching {
                data.javaClass.getMethod(n).invoke(data)
            }.getOrNull()
            if (v is List<*> && v.isNotEmpty()) return v
        }
        return null
    }

    /** 首页数据面诊断计数。 */
    @Volatile
    private var feedDataProbe = 0

    /** 已留痕的 parser（诊断）。 */
    private val parserSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * **热门页数据面**（2026-11-02）。
     *
     * `PopularMoss.index(PopularResultReq) → PopularReply`，`PopularReply.items`
     * 是 `List<Card>`，每张 `Card` 里 `getSmallCoverV5()/getLargeCoverV1()/...`
     * → `.getBase()` → `getUri()`（`bilibili://video/<aid>`）/`getArgs()`。
     *
     * 真机实测：点「热门」后 `pegasus.api.b0` 不再触发，说明热门是独立链路。
     */
    internal fun installPopularData(xp: IHookBridge, cl: ClassLoader): Boolean {
        val sig = "sponsor.thumb_label(PopularMoss.index)"
        var armed = 0
        runCatching {
            val moss = Class.forName(SponsorFeature.POPULAR_MOSS, false, cl)
            for (m in moss.declaredMethods) {
                if (m.name !in setOf("index", "executeIndex")) continue
                if (m.parameterCount != 1 || m.parameterTypes[0].name != SponsorFeature.POPULAR_REQ) continue
                if (m.returnType == Void.TYPE) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "$sig/1"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching { takePopularReply(r) }
                            r
                        }
                    armed++
                }
            }
        }.onFailure { Logger.d("sponsor", "PopularMoss hook: ${it.javaClass.simpleName}") }

        // 双参异步版：包一层 handler 偷看回包
        runCatching {
            val moss = Class.forName(SponsorFeature.POPULAR_MOSS, false, cl)
            val req = Class.forName(SponsorFeature.POPULAR_REQ, false, cl)
            for (m in moss.declaredMethods) {
                if (m.name != "index") continue
                if (m.parameterCount != 2) continue
                if (m.parameterTypes[0] != req) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "$sig/2"))
                        .intercept { chain ->
                            val orig = chain.args.getOrNull(1)
                            if (orig != null) {
                                val wrapped = SponsorFeature.wrapMossHandler(orig) { reply ->
                                    runCatching { takePopularReply(reply) }
                                }
                                if (wrapped != null) {
                                    return@intercept chain.proceed(
                                        arrayOf(chain.args[0], wrapped),
                                    )
                                }
                            }
                            chain.proceed()
                        }
                    armed++
                }
            }
        }.onFailure { Logger.d("sponsor", "PopularMoss async hook: ${it.javaClass.simpleName}") }
        return armed > 0
    }

    /** Observe actual lists, including cached/coroutine responses, without replacing the reply. */
    internal fun install921FollowingData(xp: IHookBridge, cl: ClassLoader) {
        val seen = java.util.WeakHashMap<Any, Boolean>()
        for (name in listOf("DynamicList", "CardVideoDynList")) runCatching {
            val type = Class.forName("com.bapis.bilibili.app.dynamic.v2.$name", false, cl)
            val getter = type.getDeclaredMethod("getListList")
            xp.hook(getter).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "sponsor.following.$name"))
                .intercept { chain ->
                    val result = chain.proceed()
                    val owner = chain.thisObject
                    if (owner != null && HomeFeedLabels.enabled() && result is List<*> && result.isNotEmpty() &&
                        synchronized(seen) { seen.put(owner, true) == null }) {
                        runCatching {
                            var parsed = 0
                            for (item in result.take(64)) {
                                val modules = CompatReflect.callMethod(item, "getModulesList") as? List<*> ?: continue
                                for (module in modules.take(24)) {
                                    if (CompatReflect.callMethod(module, "hasModuleDynamic") != true) continue
                                    val dynamic = CompatReflect.callMethod(module, "getModuleDynamic") ?: continue
                                    if (CompatReflect.callMethod(dynamic, "hasDynArchive") != true) continue
                                    val video = CompatReflect.callMethod(dynamic, "getDynArchive") ?: continue
                                    val title = (CompatReflect.callMethod(video, "getTitle") as? String).orEmpty()
                                    val bvid = (CompatReflect.callMethod(video, "getBvid") as? String)?.takeIf(BvConverter::looksLikeBvid)
                                        ?: (CompatReflect.callMethod(video, "getAvid") as? Number)?.toLong()?.let(BvConverter::toBvid)
                                    if (bvid != null && title.isNotBlank()) {
                                        HomeFeedLabels.rememberTitle(title, bvid)
                                        parsed++
                                        // 2026-12-13 诊断：关注页到底解析出多少条（`hit=0` 时用它定位）。
                                        if (followingParsed++ < 20) {
                                            Logger.d("ui", "following hit bvid=" + bvid +
                                                    " title=" + title.take(12),
                                            )
                                        }
                                    }
                                }
                            }
                            SponsorFeature.scheduleRescan()
                        }.onFailure {
                            Logger.d("sponsor", "following dyn parse: ${it.javaClass.simpleName}")
                        }
                    }
                    result
                }
        }.onFailure { Logger.d("sponsor", "following labels $name: ${it.javaClass.simpleName}") }
    }

    /**
     * **关注页数据面**（2026-12-13 补，。
     *
     * 9.21 的关注 tab 走 **`/x/v2/feed`**（dex 里 classes16.dex 有这个路径串），
     * 返回 `data.items[].args{ aid, bvid, title }`。
     *
     * 而原来的 [install921FollowingData] 钩的是 `dynamic.v2.DynamicList#getListList` ——
     * 那是**动态页**的 protobuf，关注页根本走不到。真机日志的 `hit=0`（一个都没命中标题表）
     * 就是它没数据面的直接表现。
     *
     * 这里用 9.20+ 可用的 `MossOkHttpBridge`（`RuntimeHelper#getOkhttpWrapper`）旁听，
     * **只读不改**（rewrite 恒返回 null），把 `(title, bvid)` 补进标题表。
     */
    internal fun installFollowingFeed(xp: IHookBridge, cl: ClassLoader) {
        val bridge = runCatching { MossOkHttpBridge.install(xp, cl) }.getOrDefault(false)
        if (!bridge) {
            Logger.w("sponsor", "following feed: moss bridge unavailable")
            return
        }
        MossOkHttpBridge.add("following_feed") { response ->
            OkHttpJsonRewrite.rewriteResponse(
                response, cl,
                isTarget = { p ->
                    // ★ 2026-12-13 诊断：`/x/v2/feed` 没被命中，先看清关注页**实际**请求了哪些路径。
                    //   只打含 feed / follow 的（用 android.util.Log 绕开 Logger 的过滤），上限 40 条。
                    if (p != null && followingProbe < 40 &&
                        (p.contains("feed", true) || p.contains("follow", true))
                    ) {
                        followingProbe++
                        Logger.d("ui", "feed path=$p")
                    }
                    p != null && (p.contains("/x/v2/feed") || p.contains("/x/feed/index"))
                },
                rewrite = ::ingestFollowingFeed,
                tag = "following feed",
            )
        }
        Logger.i("sponsor", "following feed armed (via moss bridge)")
    }

    /** 只读旁听：把 `data.items[].args` 的 (title, bvid) 记进标题表，返回值恒 null（不改响应）。 */
    private fun ingestFollowingFeed(text: String?): String? {
        text ?: return null
        if (!HomeFeedLabels.enabled()) return null
        runCatching {
            val data = JSONObject(text).optJSONObject("data") ?: return null
            val items = data.optJSONArray("items") ?: return null
            var n = 0
            for (i in 0 until minOf(items.length(), 40)) {
                val args = items.optJSONObject(i)?.optJSONObject("args") ?: continue
                val title = args.optString("title", "").trim()
                if (title.isEmpty()) continue
                val bvid = args.optString("bvid", "").trim()
                    .takeIf { BvConverter.looksLikeBvid(it) }
                    ?: args.optLong("aid", 0L).takeIf { it > 0L }?.let { BvConverter.toBvid(it) }
                    ?: continue
                HomeFeedLabels.rememberTitle(title, bvid)
                n++
            }
            if (n > 0) {
                Logger.i("sponsor", "following feed items=$n")
                SponsorFeature.scheduleRescan()
            }
        }
        return null
    }

    /**
     * 从 `PopularReply` 取 `items: List<Card>`，逐张挖 bvid + 标题。
     */
    private fun takePopularReply(reply: Any?) {
        reply ?: return
        if (!HomeFeedLabels.enabled()) return
        val items = runCatching {
            CompatReflect.callMethod(reply, "getItemsList") as? List<*>
        }.getOrNull() ?: return
        if (items.isEmpty()) return
        val cards = ArrayList<HomeFeedLabels.FeedCard>(items.size)
        for (card in items) {
            if (card == null) continue
            val bvid = SponsorFeature.digCardBvid(card).orEmpty()
            val title = SponsorFeature.digCardTitle(card).orEmpty()
            cards.add(HomeFeedLabels.FeedCard(bvid, title))
        }
        val hit = cards.count { it.bvid.isNotEmpty() }
        if (SponsorFeature.popularProbe < 6) {
            SponsorFeature.popularProbe++
            Logger.i(
                "sponsor",
                "popular feed n=${items.size} bvidHit=$hit titleHit=${cards.count { it.title.isNotEmpty() }}",
            )
        }
        if (hit > 0) {
            HomeFeedLabels.updatePopular(cards)
            prefetchLabels(cards)
        }
    }
}


