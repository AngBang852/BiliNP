package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Bg
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「空降助手」功能装配：把 [SponsorClient]/[SegmentParser]/[SkipController]/[PlayerHook]
 * 接到宿主上。
 *
 * 锚点与装配顺序（`docs/PlayerHook-锚点与实现记录.md`）：
 * - site 0：`PlayURLMoss.playView(PlayViewReq): PlayViewReply` —— 视频身份 + 总时长，
 *   **不依赖 DexKit**（签名级核验过）。
 * - site 1：DexKit `"state change, target state"` 定位的状态方法 —— 充当"节拍"：
 *   每次回调里读位置 → [SkipController.decide] → 命中就 seek。
 * - site 2：DexKit `"[player]seek to"` 定位的 seek 方法 —— 只当**调用目标**，不拦截。
 *
 * 行为红线：
 * - 联网开关 `sponsor.net` 默认**关**（技术方案 S1）：默认状态下本功能只解析身份、
 *   不出站、不跳任何片段。
 * - 任何锚点解析失败 ⇒ 该 site 记 MISSED，其余 site 不受影响。
 * - 不轮询：节拍来自宿主自身的回调；不建线程池、不开服务。
 */
object SponsorFeature {





    // 2026-12-31 审核修复（P2-2）：unite 播放位置/静音/选片簇整体搬到 SponsorUnitePlayback.kt，下面为对外/对内的薄委托。
    internal fun acceptUniteSource(bvid: String, cid: Long, duration: Long) = SponsorUnitePlayback.acceptUniteSource(bvid, cid, duration)
    private fun applyMute(player: Any, mute: Boolean) = SponsorUnitePlayback.applyMute(player, mute)
    internal val controller get() = SponsorUnitePlayback.controller
    internal var currentHost921
        get() = SponsorUnitePlayback.currentHost921
        set(v) { SponsorUnitePlayback.currentHost921 = v }
    internal fun enabled() = SponsorUnitePlayback.enabled()
    internal var lastBvid
        get() = SponsorUnitePlayback.lastBvid
        set(v) { SponsorUnitePlayback.lastBvid = v }
    internal var lastCid
        get() = SponsorUnitePlayback.lastCid
        set(v) { SponsorUnitePlayback.lastCid = v }
    internal val manualDismissed get() = SponsorUnitePlayback.manualDismissed
    internal var manualShownKey
        get() = SponsorUnitePlayback.manualShownKey
        set(v) { SponsorUnitePlayback.manualShownKey = v }
    private var mutedActive
        get() = SponsorUnitePlayback.mutedActive
        set(v) { SponsorUnitePlayback.mutedActive = v }
    private fun onIdentity(bvid: String, cid: Long, durationMs: Long) = SponsorUnitePlayback.onIdentity(bvid, cid, durationMs)
    internal fun onSkipped(segment: SkipSegment, savedMs: Long) = SponsorUnitePlayback.onSkipped(segment, savedMs)
    internal fun onUnitePosition(player: Any, position: Long) = SponsorUnitePlayback.onUnitePosition(player, position)
    internal val playbackMain get() = SponsorUnitePlayback.playbackMain
    internal var playbackWork
        get() = SponsorUnitePlayback.playbackWork
        set(v) { SponsorUnitePlayback.playbackWork = v }
    internal fun postOnPlaybackMain(block: () -> Unit) = SponsorUnitePlayback.postOnPlaybackMain(block)
    internal fun runOnPlaybackMain(block: () -> Unit) = SponsorUnitePlayback.runOnPlaybackMain(block)
    private fun selectVideo(video: PlaybackRequestGate.Video?) = SponsorUnitePlayback.selectVideo(video)
    internal var unitePlayer
        get() = SponsorUnitePlayback.unitePlayer
        set(v) { SponsorUnitePlayback.unitePlayer = v }
    internal fun whitelisted() = SponsorUnitePlayback.whitelisted()

    // 2026-12-31 审核修复（P2-2）：ViewMoss 真实 bvid 来源簇整体搬到 SponsorBvidSource.kt。
    private val aidToBvid get() = SponsorBvidSource.aidToBvid


    internal fun syncSpaceListFromAdapter(adapter: Any?) =
        SponsorSpaceList.syncSpaceListFromAdapter(adapter)

    // 2026-12-31 审核修复（P2-2）：缩略图标签 / 绑定扫描子系统整体搬到 SponsorThumbLabels.kt。
    // 以下为原入口的薄委托，调用方不变。
    private fun installThumbnailLabels(xp: IHookBridge, cl: ClassLoader, currentHost: Boolean = false) =
        SponsorThumbLabels.installThumbnailLabels(xp, cl, currentHost)

    internal fun scheduleRescan() = SponsorThumbLabels.scheduleRescan()

    internal fun looksLikeCardData(o: Any): Boolean = SponsorThumbLabels.looksLikeCardData(o)

    internal fun dumpObjFields(tag: String, obj: Any?, depth: Int) =
        SponsorThumbLabels.dumpObjFields(tag, obj, depth)


    /** UI 快照（进度条标记/标题标签/提交面板渲染输入）。 */
    data class UiSnapshot(
        val segments: List<SkipSegment>,
        val durationMs: Long,
        val positionMs: Long,
    )

    internal var manualSegment921: SkipSegment? = null
    internal var manualDisplayVersion = 0
    internal fun hasPlaybackWork(): Boolean = playbackWork || Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)

    internal fun clearUniteSource() {
        val player = PlayerHook.lastPlayer
        if (player != null && mutedActive) applyMute(player, false)
        PlayerHook.lastPlayer = null
        selectVideo(null)
    }

    /**
     * 「跳过」按钮的**墙钟截止时刻**（`elapsedRealtime`）。
     *
     * ★ 2026-11-02：撤除改为只看这个时刻，**完全不依赖播放位置**。
     * 原因：位置读取会失败（控制栏隐藏 / 暂停），旧逻辑「位置离开片段才撤」
     * 在那种情况下永远不撤（真机 `pos=0 held=23945` 实证）。
     */
    @Volatile
    internal var manualHideAt = 0L

    /**
     * 「跳过」按钮的最短显示时长。
     *
     * ★ 2026-11-02：`intro` 片段常常只有 3-6 秒，而轮询 500ms 一次，
     * 用户来不及看到就被撤掉了。给 5 秒保底，让按钮「出现得稳」。
     */
    internal const val MANUAL_MIN_VISIBLE_MS = 5_000L

    internal fun install921(xp: IHookBridge, cl: ClassLoader, context: android.content.Context) {
        currentHost921 = true
        SponsorThumbScan.hookApi = xp
        SponsorThumbScan.hostClassLoader = cl
        runCatching { installThumbnailLabels(xp, cl, currentHost = true) }
            .onFailure { Logger.w("sponsor", "9.21 covers: ${it.javaClass.simpleName}") }
        unitePlayer = UniteSponsorPlayer.install(xp, cl, currentHost = true)
        HookRegistry.register(HookRegistry.FEATURE_SPONSOR, 7, "unite.media.921", unitePlayer, unitePlayer,
            if (unitePlayer) "9.21 player media source, progress and seek" else "verified 9.21 bridge unavailable")
        if (unitePlayer) runCatching { SponsorNotice.install(xp, cl) }
        SponsorUi.install(context, { playbackSnapshot() }, { "" }, { },
            { Prefs.bool(Prefs.K_SPONSOR_PROGRESS_MARKERS) }, enablePlayback = unitePlayer, currentHost = true)
    }

    private fun playbackSnapshot(): UiSnapshot? =
        if (enabled() && !whitelisted()) uiSnapshot() else null

    internal fun hasCurrentVideo(): Boolean = enabled() && lastBvid.isNotEmpty() && lastCid > 0L && controller.durationMs > 0L

    internal fun submissionAllowed(): Boolean = hasCurrentVideo() && !whitelisted()

    internal fun currentSubmissionVideo(): Pair<String, Long>? = if (submissionAllowed()) lastBvid to lastCid else null

    internal fun currentDraftPositionMs(): Long? {
        val player = PlayerHook.lastPlayer ?: return null
        if (!submissionAllowed() || (unitePlayer && !UniteSponsorPlayer.isCurrent(player, lastBvid, lastCid))) return null
        return currentPosition(player)?.coerceIn(0L, controller.durationMs)
    }

    internal fun observe921SpaceResponse(response: Any) {
        if (!HomeFeedLabels.enabled()) return
        runCatching {
            val request = CompatReflect.callMethod(response, "request") ?: return
            val url = CompatReflect.callMethod(request, "url") ?: return
            if (!Sponsor921CoverPolicy.isSpaceHost(CompatReflect.callMethod(url, "host") as? String)) return
            val path = CompatReflect.callMethod(url, "encodedPath") as? String ?: return
            if (!Sponsor921CoverPolicy.isSpacePath(path)) return
            if (CompatReflect.callMethod(response, "code") != 200) return
            val limit = 512L * 1024
            val peek = CompatReflect.callMethod(response, "peekBody", limit + 1) ?: return
            val text = try {
                // peek 的 contentLength 在 gzip/chunked 响应上可能是 -1（未知）——旧代码据此直接丢弃整条响应，
                // 于是同一接口有时能采到 14/17 条、有时 0 条。未知长度也读（peekBody 已按 limit+1 截断）。
                val size = (CompatReflect.callMethod(peek, "contentLength") as? Number)?.toLong() ?: -1L
                if (size > limit) return
                val s = CompatReflect.callMethod(peek, "string") as? String
                if (s == null || s.length > limit) null else s
            } finally { runCatching { CompatReflect.callMethod(peek, "close") } }
            if (text != null) onSpaceSearchJson(text)
        }.onFailure { Logger.d("sponsor", "9.21 space response: ${it.javaClass.simpleName}") }
    }

    /** 片段数据版本（给 `SponsorUi.poke` 判「要不要重绘」）。 */
    fun dataGeneration(): Int = controller.dataGeneration

    /** 热门页诊断计数。 */
    @Volatile
    internal var popularProbe = 0

    /**
     * 从 `Card` 挖 bvid：`getSmallCoverV5/getLargeCoverV1/...` → `getBase()` → `getUri()`
     * 里的 `aid`，再用 [BvConverter] 换算；`getBase().getArgs()` 里也可能直接有 bvid。
     */
    internal fun digCardBvid(card: Any): String? {
        val base = cardBase(card) ?: return null
        // ① base.bvid / args.bvid
        for (src in listOf(base, runCatching { CompatReflect.callMethod(base, "getArgs") }.getOrNull())) {
            src ?: continue
            (runCatching { CompatReflect.callMethod(src, "getBvid") as? String }.getOrNull())
                ?.takeIf { it.isNotBlank() }?.let { return it }
            (runCatching { CompatReflect.getField(src, "bvid") as? String }.getOrNull())
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        // ② uri 里的 aid → bvid
        val args = CompatReflect.callMethod(base, "getArgs")
        val aidInArgs = (CompatReflect.callMethod(args, "getAid") as? Number)?.toLong() ?: 0L
        val uri = (CompatReflect.callMethod(base, "getUri") as? String)
            ?: (CompatReflect.getField(base, "uri") as? String).orEmpty()
        if (uri.contains("BV")) {
            SponsorUtil.BVID_IN_VIEW.find(uri)?.let { return it.value }
        }
        val aid = SponsorUtil.AID_IN_URI.find(uri)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: aidInArgs
        return com.bilipnp.app.core.util.BvConverter.toBvid(aid).orEmpty()
            .takeIf { it.isNotBlank() }
    }

    /** 从 `Card` 挖标题：`base.title` / `SmallCoverV5.getTitle()`。 */
    internal fun digCardTitle(card: Any): String? {
        val base = cardBase(card)
        if (base != null) {
            (runCatching { CompatReflect.callMethod(base, "getTitle") as? String }.getOrNull())
                ?.takeIf { it.isNotBlank() }?.let { return it }
            (runCatching { CompatReflect.getField(base, "title") as? String }.getOrNull())
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        // 兜底：卡片里任意返回 String 的 getTitle
        for (m in card.javaClass.methods) {
            if (m.parameterCount != 0 || m.returnType != String::class.java) continue
            if (m.name != "getTitle") continue
            (runCatching { m.invoke(card) as? String }.getOrNull())
                ?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    /**
     * 取 `Card` 的 `Base`（不同版式方法名不同，逐个试）。
     *
     * `Card` 里 `getLargeCoverV1/getSmallCoverV5/getThreeItemV1/...` 每个版式对象
     * 都有 `getBase()`。
     */
    private fun cardBase(card: Any): Any? {
        for (n in listOf(
            "getSmallCoverV5", "getLargeCoverV1", "getLargeCoverV4",
            "getThreeItemV1", "getThreeItemAllV2", "getMiddleCoverV3",
            "getSmallCoverV5Ad", "getRcmdOneItem",
        )) {
            if (CompatReflect.callMethod(card, "has${n.substring(3)}") == false) continue
            val sub = CompatReflect.callMethod(card, n) ?: continue
            if (CompatReflect.callMethod(sub, "hasBase") == false) continue
            val base = CompatReflect.callMethod(sub, "getBase") ?: continue
            if (!(CompatReflect.callMethod(base, "getTitle") as? String).isNullOrBlank() ||
                !(CompatReflect.callMethod(base, "getUri") as? String).isNullOrBlank()) return base
        }
        return null
    }

    internal const val POPULAR_MOSS = "com.bapis.bilibili.app.show.popular.v1.PopularMoss"
    internal const val POPULAR_REQ = "com.bapis.bilibili.app.show.popular.v1.PopularResultReq"

    internal fun observe921SpaceJson(text: String?) = SponsorSpaceArchive.observe921SpaceJson(text)

    private fun onSpaceSearchJson(text: String?) = SponsorSpaceArchive.onSpaceSearchJson(text)

    internal fun bvidOfCard(item: Any): String = SponsorSpaceArchive.bvidOfCard(item)



    /** 卡片扫描诊断计数。 */
    @Volatile
    internal var cardScanProbe = 0

    /**
     * 7.4.0 全部 `convert(Object)` 解析器（dexsql 实证，共 16 个）。
     *
     *   真机实测：**推荐**走 `pegasus.api.b0`，但点「热门」后 `b0` 不再触发
     *   ⇒ 热门/关注走的是别的 parser。这里把 dexsql 查到的 16 个全部挂上，
     *   谁被调用就记谁的顺序表（`parserSeen` 会打出实际命中）。
     */
    internal val PEGASUS_PARSERS = listOf(
        "com.bilibili.pegasus.api.b0",
        "com.bilibili.pegasus.api.c0",
        "com.bilibili.pegasus.api.e",
        "com.bilibili.pegasus.api.h",
        "com.bilibili.pegasus.api.BaseListApiParser",
        "com.bilibili.pegasus.api.TMChannelInfoParser",
        "com.bilibili.pegasus.api.TMChannelInfoParserV2",
        // 热门 / 频道 / 垂类 tab（dexsql 实证在位）
        "com.bilibili.pegasus.verticaltab.api.VerticalTabApiParse",
        "com.bilibili.pegasus.channelv2.home.parser.ChannelHomeV2Parser",
        "com.bilibili.pegasus.channelv2.home.parser.a",
        "com.bilibili.pegasus.channelv2.home.parser.b",
        "com.bilibili.pegasus.channelv2.home.parser.c",
        "com.bilibili.pegasus.channelv2.home.parser.d",
        "com.bilibili.pegasus.card.l4",
        "com.bilibili.pegasus.channel.search.e",
    )

    /**
     * 搜索页诊断日志总闸（2026-11-04）。
     *
     * 探针（`search scan` / `search miss` / `CARD TAGS` / `SEARCH TAG OBJ`）在定位
     * 「搜索卡为什么解析不出 bvid」时是必需的，但它们都要遍历卡片子树 ——
     * 平时留着就是白烧主线程。默认**关**，要排查时改成 true 重新装包即可。
     *
     * 2026-12-13：搜索**数据面**已拆到 `SponsorSearchLabels`，但这条开关与下面两个常量
     * 服务于**扫描侧**（SponsorThumbScan.labelCard / SponsorThumbScan.scanRecyclerChildren），所以留在这里。
     */
    internal const val SEARCH_DIAG = false

    /**
     * **验收用**：不管服务端有没有标注，每张卡都画一个 `sponsor` 角标。
     *
     * 只用于「各页面能不能正常贴标」的逐页验收（默认 **false**，发布前必须是 false）。
     */
    internal const val FORCE_LABEL_ALL = false

    internal const val FORCE_LABEL_CATEGORY = "sponsor"

    internal fun wrapMossHandler(original: Any, peek: (Any?) -> Unit): Any? = runCatching {
        val ifaces = original.javaClass.interfaces
            .filter { it.name != "java.io.Serializable" }
        if (ifaces.isEmpty()) return null
        java.lang.reflect.Proxy.newProxyInstance(
            original.javaClass.classLoader,
            ifaces.toTypedArray(),
        ) { _, method, args ->
            val callArgs = args ?: emptyArray()
            val n = method.name
            if ((n == "onNext" || n == "onResponse" || n == "onSuccess") && callArgs.isNotEmpty()) {
                runCatching { peek(callArgs[0]) }
            }
            runCatching { method.invoke(original, *callArgs) }.getOrNull()
        }
    }.getOrNull()


    /** 首页容器 Activity（推荐 / 热门 / 关注 都是它的 tab）。 */
    internal const val HOME_ACTIVITY = "tv.danmaku.bili.MainActivityV2"

    /**
     * 搜索页 Activity（真机实测：`am start -d 'bilibili://search?keyword=…'` 后
     * `dumpsys activity activities` 的 topResumedActivity）。
     *
     * ★ 别按名字猜成 `ui.search.SearchActivity` —— 7.4.0 的实际类名是
     * `com.bilibili.search.main.BiliMainSearchActivity`。
     * 搜索结果（综合 / 投稿视频 / 番剧 …）都在这一个 Activity 里，靠内部 Fragment 切换。
     *
     * ⚠ 声明位置必须在 [SponsorThumbScan.LIST_ACTIVITIES] **之前**：两者都是 object 的成员，
     * 初始化按声明顺序走，`const val` 在后面会被当成「尚未初始化」而编译失败
     * （2026-11-04 实际踩到：`Variable 'SEARCH_ACTIVITY' must be initialized`）。
     */
    /**
     * ★ 9.18.0 适配（2026-11-10 dexsql E1 精确复核）：搜索模块整体迁包
     * `com.bilibili.search.*` → `com.bilibili.search2.*`，Activity 类名保留。
     */
    internal const val SEARCH_ACTIVITY = "com.bilibili.search2.main.BiliMainSearchActivity"

    // ---- 列表页扫描触发（2026-11-02）------------------------------------------
    //
    // 空间页的启动时机：`PartFixResumeHub` 收不到（hook 的是 Activity#onResume 基类，
    // 而 `AuthorSpaceActivity` 重写了它）。⇒ 改用 **`RecyclerView.onLayout`**：
    // RecyclerView 自己实现了 onLayout（非抽象），列表每次布局完就能扫一遍可见卡片。
    //
    // 先用一次诊断把「空间页卡片 View 上有什么可用于定位 bvid 的信息」打出来，
    // 拿到事实再决定映射方式 —— 不猜。

    @Volatile
    private var listScanArmed = false

    fun installListScan() {
        if (listScanArmed) return
        val xp = SponsorThumbScan.hookApi ?: return
        val cl = SponsorThumbScan.hostClassLoader ?: return
        val ok = runCatching blk@{
            val rv = Class.forName("androidx.recyclerview.widget.RecyclerView", false, cl)
            val m = rv.getDeclaredMethod(
                "onLayout",
                java.lang.Boolean.TYPE,
                Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
            )
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 9, "sponsor.list_scan(RecyclerView.onLayout)"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching { onListLayout(chain.thisObject as? android.view.View) }
                    r
                }
            true
        }.getOrElse {
            Logger.w("sponsor", "list scan hook failed: ${it.javaClass.simpleName}")
            false
        }
        listScanArmed = ok
        Logger.i("sponsor", "list scan(RecyclerView.onLayout) armed=$ok")
        // ★ 同时挂滚动钩子（滚动时 onLayout 不触发，必须单独监听）
        runCatching { SponsorThumbScan.installScrollScan(xp, cl) }
            .onFailure { Logger.w("sponsor", "scroll scan: ${it.javaClass.simpleName}") }
    }

    /**
     * 列表布局完：扫可见卡片的封面标签。
     *
     * ★★ 2026-11-03 性能重写。
     *
     * 旧版每次 `RecyclerView.onLayout` 都做：8 次 `getMethod` 反射查找 +
     * 逐 child 反射 + `bvidFromAdapter` 递归反射 + 诊断日志。
     * RecyclerView 布局是**滚动每帧都触发**的 ⇒ 卡顿主因。
     *
     * 现在：
     * 1. **反射 Method 全部缓存**（按 RecyclerView 实现类缓存一次，后续零查找）；
     * 2. **节流**：同一 `(数据代次, 首个子 View 身份, childCount)` 在 250ms 内不重扫；
     * 3. **诊断日志全部移出热路径**；
     * 4. 卡片级的 bvid 解析结果按 `itemView` tag 缓存（`annotateHomeThumb` 内），
     *    复用时不重算。
     */
    private fun onListLayout(rv: android.view.View?) {
        rv ?: return
        val act = SponsorThumbScan.currentActivityName() ?: return
        if (act !in SponsorThumbScan.LIST_ACTIVITIES) return
        if (!HomeFeedLabels.enabled()) return
        val isSpace = act in SponsorThumbScan.SPACE_ONLY_ACTIVITIES
        SponsorThumbScan.lastScanAct = act

        val kids = runCatching { SponsorThumbScan.RvAccess.childCount(rv) }.getOrDefault(0)
        if (kids <= 0) return

        // ★★★ 2026-11-03 修：
        //
        // 根因：`RecyclerView.onLayout` **只在布局变化时触发**，滚动过程中
        // RecyclerView 只是把已有子 View 平移（`offsetChildrenVertical`），
        // **不会重新 onLayout** ⇒ 滚进屏幕的新卡片从来没被扫过 ⇒ 没标签；
        // 而滚出去的旧标签还挂在原来的卡片上 ⇒ 「跑到别的地方」。
        //
        // ⇒ 必须监听**滚动**，不能只靠布局。滚动钩子已由 `SponsorThumbScan.installScrollScan()` 挂好。

        // 登记这个 RecyclerView（重扫时只扫登记过的，避免遍历整棵树）
        SponsorSpaceArchive.trackRecycler(rv)

        // ---- 节流：同一屏不重复扫 ----
        val firstChild = runCatching { SponsorThumbScan.RvAccess.childAt(rv, 0) }.getOrNull()
        val gen = HomeFeedLabels.generation() + HomeFeedLabels.spaceGeneration()
        val stamp = (gen.toLong() shl 40) xor
            (kids.toLong() shl 32) xor
            (System.identityHashCode(firstChild).toLong() and 0xFFFFFFFFL)
        val now = System.currentTimeMillis()
        if (stamp == SponsorThumbScan.lastListStamp && now - SponsorThumbScan.lastListAtMs < 120L) return
        SponsorThumbScan.lastListStamp = stamp
        SponsorThumbScan.lastListAtMs = now
        SponsorThumbScan.scanRecyclerChildren(rv, kids, isSpace)
    }

    /** 真正扫一遍 RecyclerView 的可见子项。 */
    /** 从首页卡对象列表抽 `(bvid, title)`（aid → bvid 用本地换算，卡上没有 bvid）。 */
    internal fun cardsOf(items: List<*>): List<HomeFeedLabels.FeedCard> {
        val out = ArrayList<HomeFeedLabels.FeedCard>(items.size)
        for (item in items) {
            if (item == null) continue
            val title = runCatching {
                CompatReflect.getField(item, "title") as? String
                    ?: (CompatReflect.callMethod(item, "getTitle") as? String)
            }.getOrNull().orEmpty()
            val bvid = runCatching { bvidOfCard(item) }.getOrNull().orEmpty()
            out.add(HomeFeedLabels.FeedCard(bvid, title))
        }
        return out
    }



    /**
     * 当前播放位置（毫秒）；拿不到返回 0。
     *
     * 给播放器底部按钮的「开始/结束标记」用 —— 它需要在**点击那一刻**读位置，
     * 而 tick 里的位置是上一个状态回调的值（可能差几百毫秒）。
     */
    fun currentPositionMs(): Long {
        val player = PlayerHook.lastPlayer ?: return controller.lastPositionMs.coerceAtLeast(0L)
        return currentPosition(player) ?: controller.lastPositionMs.coerceAtLeast(0L)
    }

    /**
     * 读播放位置（毫秒），拿不到返回 null。
     *
     * 真机实测 7.4.0 的 `tv.danmaku.biliplayerimpl.core.r0` **没有无参 `getCurrentPosition()`**
     * （日志 `position getter MISSED`），所以这里除了 [PlayerHook.positionGetter] 还要兜底：
     * 1. 先试 [PlayerHook.positionGetter]；
     * 2. 再试缓存过的方法；
     * 3. 最后在实例方法里找「无参 + 返回 long/int + 名字含 position/progress/currenttime」的，
     *    找到就缓存（避免每次 tick 扫方法表）。
     *
     * ⚠ 找不到就返回 null —— 调用方据此**不做跳转判定**，但 UI 仍然要挂（见 tick 里的 poke）。
     */
    internal fun currentPosition(player: Any): Long? {
        // ★ 2026-11-01：`getCurrentPosition()` 返回的是 **int**，原来只 `as? Long`
        //   会把每次取值都变成 null ⇒ 判定永远不成立 ⇒「有标记但不跳过」。统一走 toLongSafe。
        PlayerHook.positionGetter?.let { g ->
            (runCatching { SponsorUtil.toLongSafe(g.invoke(player)) }.getOrNull())?.let { return it }
        }
        cachedPositionGetter?.let { g ->
            (runCatching { SponsorUtil.toLongSafe(g.invoke(player)) }.getOrNull())?.let { return it }
        }
        val cand = runCatching {
            player.javaClass.methods.firstOrNull { m ->
                m.parameterCount == 0 &&
                    (m.returnType == Long::class.javaPrimitiveType ||
                        m.returnType == Int::class.javaPrimitiveType) &&
                    m.name.lowercase().let {
                        (it.contains("position") || it.contains("progress") || it.contains("currenttime")) &&
                            !it.startsWith("set")
                    }
            }
        }.getOrNull() ?: return null
        cachedPositionGetter = cand
        return runCatching {
            when (val v = cand.invoke(player)) {
                is Long -> v
                is Int -> v.toLong()
                else -> null
            }
        }.getOrNull()
    }

    @Volatile
    private var cachedPositionGetter: Method? = null


    /** 当前视频总时长（毫秒）；未知返回 0。 */
    fun currentDurationMs(): Long = controller.durationMs

    /**
     * **用官方 API 查真实 bvid**（2026-11-01，修「只有 intent 打开才有标记」）。
     *
     * ## 为什么必须这么做
     *
     * 用户从 App 里点进视频时，`PlayViewReq` 只有 `aid`，intent 里也没有 bvid，
     * 于是只能 `aid → BvConverter.toBvid`。而**新式 bvid 换算会算错**
     * （实测 `BV1rCxe6wEN9 → aid=7113310173 → BV1rC4e1w7N9`，一个字符都不对）。
     * 算错的 bvid ⇒ sha256 前 4 位错 ⇒ 查到别人的块 ⇒ 永远 0 段 ⇒ 没标记、不跳过。
     *
     * `ViewMoss.view` 在 7.4.0 走 `(ViewReq, MossResponseHandler)` 异步重载，
     * 我们拿不到回包（已试过代理 observer，无效）。
     *
     * `GET https://api.bilibili.com/x/web-interface/view?aid=<aid>` 的 `data.bvid`
     * 就是服务端权威值，直接可用。
     *
     * ## 开销
     *
     * 每个 aid **只查一次**（[bvidQueried] 去重），后台线程，失败静默。
     */
    private fun requestRealBvid(aid: Long, cid: Long, durationMs: Long) {
        if (!bvidQueried.add(aid)) return
        Bg.io {
            val json = runCatching {
                HttpText.getText(
                    "https://api.bilibili.com/x/web-interface/view?aid=$aid",
                    headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Linux; Android 12)",
                        "Referer" to "https://www.bilibili.com/",
                    ),
                    readTimeoutMs = 6_000,
                    maxBytes = 256 * 1024,
                )
            }.getOrNull()
            val real = json?.let { extractBvid(it) }
            if (real.isNullOrEmpty()) {
                Logger.d("sponsor", "real bvid query miss for aid (len=${json?.length ?: 0})")
                return@io
            }
            aidToBvid[aid] = real
            Logger.i("sponsor", "real bvid resolved from API aid=${if (aid > 0) "ok" else "0"}")
            // ★★ 用 **cid** 匹配，不用 aid —— 真机实证：`PlayViewReq.getAid()` 拿到的
            //   与 API 返回的 aid 不一致（7.4.0 那个字段的含义和网页端 aid 不是一回事），
            //   所以 `aidToBvid[aid]` 永远命中不了。而 **cid 是稳定且两边一致的**
            //   （日志里 `cid=43180295092` 全程不变），用它做键最可靠。
            if (cid > 0L) cidToBvid[cid] = real
            lastRealBvid = real
            lastRealCid = cid
            // 纠正：当前正在播的就是这个 cid ⇒ 用它重拉一次片段
            runOnPlaybackMain {
                if (cid > 0L && cid == lastCid) onIdentity(real, cid, durationMs)
            }
        }
    }

    /** `cid → 真实 bvid`（官方 API 查到的；cid 比 aid 可靠）。 */
    private val cidToBvid = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /** 最近一次由 API 确认的真实 bvid 与它的 cid。 */
    @Volatile
    private var lastRealBvid: String = ""

    @Volatile
    private var lastRealCid: Long = 0L

    /** 已查过官方 API 的 aid（避免重复请求）。 */
    private val bvidQueried = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** 从官方 API 的 JSON 里抠 `data.bvid`（不用 org.json，避免大对象）。 */
    internal fun extractBvid(json: String): String? = SponsorUtil.BVID_RE.find(
        json.substringAfter("\"bvid\":", "").take(32),
    )?.value

    fun noteBvidFromActivity(activity: Any?) {
        val act = activity as? android.app.Activity ?: return
        val found = runCatching { bvidFromIntent(act) }.getOrNull()
            ?: runCatching { bvidFromFields(act) }.getOrNull()
            ?: return
        if (found == lastBvid) return
        BvConverter.toAid(found)?.let { aidToBvid.putIfAbsent(it, found) }
    }


    private fun bvidFromIntent(act: android.app.Activity): String? {
        val intent = act.intent ?: return null
        // dataString / data / extras 都扫一遍：不同入口的形态不同
        val texts = ArrayList<String>(4)
        intent.dataString?.let { texts.add(it) }
        intent.data?.toString()?.let { texts.add(it) }
        runCatching {
            val bundle = intent.extras
            if (bundle != null) {
                for (k in bundle.keySet()) {
                    (bundle.get(k) as? String)?.let { texts.add(it) }
                }
            }
        }
        for (t in texts) {
            SponsorUtil.BVID_RE.find(t)?.let { return it.value }
        }
        return null
    }

    private fun bvidFromFields(act: android.app.Activity): String? {
        var c: Class<*>? = act.javaClass
        var depth = 0
        while (c != null && depth++ < 6) {
            for (f in c.declaredFields) {
                if (!f.name.contains("vid", ignoreCase = true)) continue
                val v = runCatching { f.isAccessible = true; f.get(act) as? String }.getOrNull() ?: continue
                SponsorUtil.BVID_RE.find(v)?.let { return it.value }
            }
            c = c.superclass
        }
        return null
    }

    /**
     * 启动**独立轮询**（2026-11-01，解决「不自动跳过」）。
     *
     * ## 为什么不能只靠 tick
     *
     * 真机日志：`tick#1` 之后**再也没有 tick#2**。
     * 原因是 tick 挂在播放器**状态变化回调**上（`r0` 那个状态机的 setter），
     * 只有「播放 ⇄ 暂停」这类切换才触发 —— 播放中途位置推进**不会**触发它。
     * 而跳过需要**持续**拿到位置来判断「现在进没进广告段」。
     *
     * ## 做法
     *
     * 一个守护线程，每 500ms：
     * 1. 从进度条 View 读位置（`currentPositionFromSeekBar`，已在主线程之外安全读取）；
     * 2. 走 `decide` 判定是否要跳；要跳就在**主线程**执行 `seek`。
     *
     * 开销：每 500ms 一次 reflect 调用 + 一次纯算术判定，可忽略。
     */

    // 2026-12-30 审核修复（P2-2）：进度源子系统（原 installProgressFeed + 6 个诊断计数 +
    // PLAYER_SERVICE / PROGRESS_TEXT_WIDGET / PROGRESS_WIDGET_METHODS，约 480 行）整体搬到
    // SponsorProgressFeed.kt（internal object SponsorProgressFeed，入口 internal fun install(xp, cl)）。
    // 原 installProgressFeed 已无调用点（旧非 921 装配路径遗留），故搬家未改任何调用方。


    /**
     * 两道门与并发文案的**单一来源**（`SponsorAccountAction` 的常量直接引用这里，
     * 免得两处各写一份字符串后悄悄漂移）。
     */
    const val MSG_NET_OFF = "空降网络未开启"
    const val MSG_NO_ID = "未配置有效的私有 ID"
    const val MSG_BUSY = "上一个请求还在进行，请稍候"
    // ---- 账户面：实现已迁到 SponsorAccountApi（2026-12-12 拆分）-------------------
    //
    // 这里只留薄转发，`SponsorAccountAction` / `SponsorMenu` / `SponsorUi` 与单测一行都不用改。
    // 新代码请直接用 `SponsorAccountApi`；等调用点全部切过去后，这批转发可以删掉。

    fun localStatsText(): String = SponsorAccountApi.localStatsText()

    fun resetLocalStats() = SponsorAccountApi.resetLocalStats()

    fun setUsername(username: String, onResult: (String) -> Unit) =
        SponsorAccountApi.setUsername(username, onResult)

    fun contributionGate(): String? = SponsorAccountApi.contributionGate()

    fun fetchContribution(onResult: (String) -> Unit) = SponsorAccountApi.fetchContribution(onResult)

    internal fun failureText(e: Throwable): String = SponsorAccountApi.failureText(e)

    fun fetchUserInfo(onResult: (String) -> Unit) = SponsorAccountApi.fetchUserInfo(onResult)

    internal fun userInfoText(info: SponsorClient.UserInfo): String = SponsorAccountApi.userInfoText(info)

    fun submitSegment(
        category: String,
        startMs: Int,
        endMs: Int,
        durationMs: Int,
        onResult: (String) -> Unit,
    ) = SponsorAccountApi.submitSegment(category, startMs, endMs, durationMs, onResult)

    fun vote(uuid: String, up: Boolean, onResult: (String) -> Unit) =
        SponsorAccountApi.vote(uuid, up, onResult)


    fun uiSnapshot(): UiSnapshot =
        UiSnapshot(controller.overlaySegments(), controller.durationMs, controller.lastPositionMs)


}
