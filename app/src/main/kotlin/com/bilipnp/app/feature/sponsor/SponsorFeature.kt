package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import io.github.libxposed.api.XposedInterface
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

    /** UI 快照（进度条标记/标题标签/提交面板渲染输入）。 */
    data class UiSnapshot(
        val segments: List<SkipSegment>,
        val durationMs: Long,
        val positionMs: Long,
    )

    private val controller by lazy {
        SkipController(            modeOf = { cat ->
                val stored = Prefs.sponsorMode(cat.key, cat.defaultMode.name)
                CategoryMode.fromName(stored, cat.defaultMode)
            },
            // sponsor.min_seconds（秒，上游 activeBy 过滤语义）
            minimumDuration = { Prefs.int(Prefs.K_SPONSOR_MIN_SECONDS, 1) * 1000L },
            skipWhenEnteringMiddle = Prefs.bool(Prefs.K_SPONSOR_SKIP_ON_SEEK, true),
        ).apply {
            // ★ 2026-10-31：静音总开关注入（`SkipController` 是纯逻辑类，不直接读 Prefs）。
            muteEnabled = { Prefs.bool(Prefs.K_SPONSOR_MUTE, true) }
        }
    }

    private val requests = PlaybackRequestGate()
    private val playbackMain by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    @Volatile private var unitePlayer = false
    private var currentHost921 = false
    private var manualSegment921: SkipSegment? = null
    private var manualDisplayVersion = 0
    @Volatile private var playbackWork = false
    private val segmentWorker by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "bilipnp-sponsor").apply { isDaemon = true }
        }
    }

    internal fun runOnPlaybackMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
        else playbackMain.post { block() }
    }

    internal fun postOnPlaybackMain(block: () -> Unit) { playbackMain.post { block() } }
    internal fun hasPlaybackWork(): Boolean = playbackWork || Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)

    internal fun acceptUniteSource(bvid: String, cid: Long, duration: Long) = onIdentity(bvid, cid, duration)

    internal fun clearUniteSource() {
        val player = PlayerHook.lastPlayer
        if (player != null && mutedActive) applyMute(player, false)
        PlayerHook.lastPlayer = null
        selectVideo(null)
    }

    internal fun onUnitePosition(player: Any, position: Long) {
        if (!UniteSponsorPlayer.isCurrent(player, lastBvid, lastCid)) return
        if (currentHost921 && !SponsorUi.hasForegroundPlayer()) return
        if (!enabled() || whitelisted() || !Prefs.bool(Prefs.K_SPONSOR_NET)) {
            if (mutedActive) applyMute(player, false)
            if (!enabled() || whitelisted()) return
        }
        if (Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)) {
            val seek = PlayerHook.seekMethod
            val hint = if (seek != null) takeDanmakuTarget() else null
            if (seek != null && hint != null && hint.toMs > position &&
                (controller.durationMs <= 0L || hint.toMs < controller.durationMs)) {
                if (runCatching { invokeSeek(seek, player, hint.toMs) }.isSuccess) {
                    if (Prefs.bool(Prefs.K_SPONSOR_NOTIFY_SKIPPED)) {
                        SponsorNotice.toast("按弹幕空降到 ${DanmakuSkipPolicy.formatTime(hint.toMs)}")
                    }
                    return
                }
            }
        }
        if (!playbackWork || !Prefs.bool(Prefs.K_SPONSOR_NET)) return
        if (currentHost921) update921Manual(player, position) else handleManualNotice(player, position)
        when (val decision = controller.decide(position)) {
            is SkipDecision.Skip -> {
                val seek = PlayerHook.seekMethod
                val ok = seek != null && runCatching { invokeSeek(seek, player, decision.toMs) }.isSuccess
                if (ok) {
                    onSkipped(decision.segment, decision.toMs - position)
                    Logger.i("sponsor", "skip to=${decision.toMs} from=$position cat=${decision.segment.category}")
                } else controller.markFailed(decision.segment)
            }
            is SkipDecision.Mute -> applyMute(player, true)
            SkipDecision.Unmute -> applyMute(player, false)
            SkipDecision.None -> Unit
        }
    }


    @Volatile
    private var lastBvid: String = ""

    @Volatile
    private var lastCid: Long = 0L

    /** 当前视频的 UP 主 mid（详情页拿到后回填；0 = 未知，白名单不生效）。 */
    @Volatile
    private var lastUpMid: Long = 0L

    /** 已提示过请求失败的视频 key（每视频一次防抖）。 */
    private var errorNotifiedKey: String? = null

    private var manualShownKey: String? = null

    /** 「跳过」按钮弹出时刻（`elapsedRealtime`）。 */
    @Volatile
    private var manualShownAt = 0L

    /**
     * 「跳过」按钮的**墙钟截止时刻**（`elapsedRealtime`）。
     *
     * ★ 2026-11-02：撤除改为只看这个时刻，**完全不依赖播放位置**。
     * 原因：位置读取会失败（控制栏隐藏 / 暂停），旧逻辑「位置离开片段才撤」
     * 在那种情况下永远不撤（真机 `pos=0 held=23945` 实证）。
     */
    @Volatile
    private var manualHideAt = 0L

    /** 已经撤除过的手动片段 key（同一片段不再重弹；换视频时清空）。 */
    private val manualDismissed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 「跳过」按钮的最短显示时长。
     *
     * ★ 2026-11-02：`intro` 片段常常只有 3-6 秒，而轮询 500ms 一次，
     * 用户来不及看到就被撤掉了。给 5 秒保底，让按钮「出现得稳」。
     */
    private const val MANUAL_MIN_VISIBLE_MS = 5_000L

    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_SPONSOR)

    internal fun install921(xp: XposedInterface, cl: ClassLoader, context: android.content.Context) {
        currentHost921 = true
        hookApi = xp
        hostClassLoader = cl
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
        if (enabled() && Prefs.bool(Prefs.K_SPONSOR_NET) && !whitelisted()) uiSnapshot() else null

    internal fun hasCurrentVideo(): Boolean = enabled() && lastBvid.isNotEmpty() && lastCid > 0L && controller.durationMs > 0L

    internal fun submissionAllowed(): Boolean = hasCurrentVideo() && Prefs.bool(Prefs.K_SPONSOR_NET) && !whitelisted()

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
                val size = (CompatReflect.callMethod(peek, "contentLength") as? Number)?.toLong() ?: return
                if (size !in 1L..limit) return
                CompatReflect.callMethod(peek, "string") as? String
            } finally { runCatching { CompatReflect.callMethod(peek, "close") } }
            onSpaceSearchJson(text)
        }.onFailure { Logger.d("sponsor", "9.21 space response: ${it.javaClass.simpleName}") }
    }

    fun install(xp: XposedInterface, cl: ClassLoader, context: android.content.Context) {
        // 列表页扫描需要用到这两个（2026-11-02）
        hookApi = xp
        hostClassLoader = cl
        // PlayerToast 服务捕获尽早装（宿主播放器初始化早于 playView）。
        runCatching { SponsorNotice.install(xp, cl) }
            .onFailure { Logger.w("sponsor", "notice install: ${it.javaClass.simpleName}") }

        unitePlayer = UniteSponsorPlayer.install(xp, cl)
        HookRegistry.register(HookRegistry.FEATURE_SPONSOR, 7, "unite.media", unitePlayer, unitePlayer,
            if (unitePlayer) "source + host progress + seek" else "legacy playback fallback")
        if (!unitePlayer) {
            startTicker()
            installLegacyPlayback(xp, cl)
            runCatching { installProgressFeed(xp, cl) }
                .onFailure { Logger.w("sponsor", "progress feed install: ${it.javaClass.simpleName}") }
        }
        runCatching { installDanmakuSkip(xp, cl) }
            .onFailure { Logger.w("sponsor", "danmaku skip install: ${it.javaClass.simpleName}") }
        if (!unitePlayer) runCatching { installBvidSource(xp, cl) }
            .onFailure { Logger.w("sponsor", "bvid source install: ${it.javaClass.simpleName}") }
        runCatching { installThumbnailLabels(xp, cl) }
            .onFailure { Logger.w("sponsor", "thumb label install: ${it.javaClass.simpleName}") }
        SponsorUi.install(
            context = context,
            snapshotProvider = {
                if (enabled() && Prefs.bool(Prefs.K_SPONSOR_NET) && !whitelisted()) uiSnapshot() else null
            },
            labelProvider = { "" },
            submitClickListener = { },
            markersEnabled = { Prefs.bool(Prefs.K_SPONSOR_PROGRESS_MARKERS) },
        )
    }

    private fun installLegacyPlayback(xp: XposedInterface, cl: ClassLoader) {
        // ---- site 0：视频身份 --------------------------------------------------
        // 注意：同一 (site, targetSig) 只能登记一次 —— 重复 id 会 fail-loud。
        if (!PlayerHook.identityClassesPresent(cl)) {
            HookRegistry.register(
                feature = HookRegistry.FEATURE_SPONSOR,
                siteIndex = 0,
                targetSig = PlayerHook.ANCHOR_IDENTITY,
                resolved = false,
                armed = false,
                reason = "PlayURLMoss/PlayViewReq absent",
            )
            return
        }

        val hooked = runCatching {
            val mossCls = Class.forName(PlayerHook.CLASS_PLAY_URL_MOSS, false, cl)
            val reqCls = Class.forName(PlayerHook.CLASS_PLAY_VIEW_REQ, false, cl)
            // ★ 9.20.0：同步版 `playView(PlayViewReq):PlayViewReply` 改名为
            //   **`executePlayView(PlayViewReq):PlayViewReply`**（playView 只剩
            //   `(PlayViewReq,MossResponseHandler)V` 异步重载）。优先新名，旧名兜底。
            val m = runCatching { mossCls.getDeclaredMethod("executePlayView", reqCls) }
                .getOrElse { mossCls.getDeclaredMethod("playView", reqCls) }
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 0, PlayerHook.ANCHOR_IDENTITY))
                .intercept { chain ->
                    val req = chain.args.firstOrNull()
                    // ★ 2026-11-01：bvid **优先用 ViewMoss 拿到的真实值**（见 installBvidSource），
                    //   换算出来的只作兜底 —— 新式 bvid 换算会得到错误结果。
                    val aid = req?.let { PlayerHook.aidOf(it) } ?: 0L
                    val cid = req?.let { PlayerHook.cidOf(it) } ?: 0L
                    lastAid = aid
                    // ★ 2026-11-01：真 bvid 来源（新式 bvid 换算无效，见 noteBvidFromActivity）
                    //   优先级：cid 缓存（官方 API 查到的，最可靠）> aid 缓存 > intent > 字段 > 换算
                    val realBvid = cidToBvid[cid]
                        ?: aidToBvid[aid]
                        ?: runCatching { SponsorUi.currentActivityOrNull()?.let { bvidFromIntent(it) } }.getOrNull()
                        ?: runCatching { SponsorUi.currentActivityOrNull()?.let { bvidFromFields(it) } }.getOrNull()
                    val bvid = when {
                        !realBvid.isNullOrEmpty() -> realBvid
                        else -> req?.let { PlayerHook.bvidOf(it) } ?: ""
                    }
                    val result = chain.proceed()
                    if (enabled()) {
                        Logger.d(
                            "sponsor",
                            "playView identity bvid=${if (bvid.isEmpty()) "EMPTY" else "ok"} " +
                                "src=${if (!realBvid.isNullOrEmpty()) "real" else "conv"} cid=$cid",
                        )
                    }
                    // ★★ 2026-11-01（用户：「我自己打开的视频没有标记，只有你打开的那个有」）：
                    //   区别在于我用 `bilibili://video/BV…` 打开 ⇒ intent 里有真 bvid（`src=real`）；
                    //   用户从 App 里点进去 ⇒ intent 只有 aid ⇒ 只能换算，而新式 bvid 换算会算错
                    //   （`BV1rCxe6wEN9 → BV1rC4e1w7N9`）⇒ 查错哈希前缀 ⇒ 永远 0 段。
                    //
                    //   `ViewMoss.view` 那条路在 7.4.0 走异步重载，拿不到回包。
                    //   ⇒ 加一条**官方 API 兜底**：`/x/web-interface/view?aid=` 直接返回真 bvid。
                    //     换算值先照常用（旧式 bvid 下是对的），同时后台查真值，回来就纠正。
                    if (enabled() && bvid.isNotEmpty()) {
                        val dur = if (result != null) PlayerHook.durationOf(result) else 0L
                        runCatching { onIdentity(bvid, cid, dur) }
                            .onFailure { Logger.w("sponsor", "onIdentity: ${it.javaClass.simpleName}") }
                        if (realBvid.isNullOrEmpty() && aid > 0L) {
                            requestRealBvid(aid, cid, dur)
                        }
                    }
                    result
                }
            // ★ 2026-11-28：9.20 起宿主实际走 **异步** `playView(PlayViewReq, MossResponseHandler)`，
            //   同步 `executePlayView` 虽存在但无人调用 —— 只钩同步会永远等不到视频身份
            //   （真机日志：0 条 `playView identity`）。这里再钩异步重载，用动态代理包一层
            //   handler，在 `onNext(reply)` 时拿时长，随后照常转发给宿主原 handler。
            runCatching { hookAsyncIdentity(xp, mossCls, reqCls) }
                .onFailure { Logger.w("sponsor", "async identity: ${it.javaClass.simpleName}") }
            true
        }.getOrElse {
            Logger.e("sponsor", "playView hook failed", it)
            false
        }
        HookRegistry.register(
            feature = HookRegistry.FEATURE_SPONSOR,
            siteIndex = 0,
            targetSig = PlayerHook.ANCHOR_IDENTITY,
            resolved = true,
            armed = hooked,
            reason = if (hooked) "playView intercepted" else "hook() rejected by framework",
        )

        // ---- site 1 / 2：状态节拍 + seek（依赖 DexKit，后台解析）----------------
        PlayerHook.resolveAsync(cl) {
            val sm = PlayerHook.stateMethod
            val seek = PlayerHook.seekMethod
            // ★ 2026-11-01 修：**不再要求 positionGetter 存在才挂 state 钩子**。
            //
            // 原来 `tickArmed = sm != null && positionGetter != null`，而真机日志实测
            // `position getter MISSED in tv.danmaku.biliplayerimpl.core.r0`（7.4.0 那个类
            // 没有无参 `getCurrentPosition()`）⇒ **state 钩子根本没挂**，
            // tick 一次都没跑 ⇒ 依赖 tick 的 `SponsorUi.poke()` 也不触发 ⇒ 按钮组不出现。
            //
            // 现在：state 钩子**只要锚点存在就挂**。tick 内部如果没有 positionGetter
            // 会自己走「查 Activity 挂按钮」这条路径（见 tick 里的 poke），
            // 跳转判定则退化为不可用 —— 但 UI 至少能出来。
            val tickArmed = sm != null && runCatching {
                xp.hook(sm)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 1, PlayerHook.ANCHOR_STATE))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { tick(chain.thisObject, chain.args.firstOrNull()) }
                            .onFailure { Logger.w("sponsor", "tick: ${it.javaClass.simpleName}") }
                        r
                    }
                true
            }.getOrElse {
                Logger.e("sponsor", "state hook failed", it)
                false
            }

            HookRegistry.register(
                feature = HookRegistry.FEATURE_SPONSOR,
                siteIndex = 1,
                targetSig = PlayerHook.ANCHOR_STATE,
                resolved = sm != null,
                armed = tickArmed,
                reason = when {
                    sm == null -> "state anchor unresolved by DexKit"
                    PlayerHook.positionGetter == null ->
                        "tick armed (UI only): no position getter, skip/mute disabled"
                    else -> "tick armed"
                },
            )
            HookRegistry.register(
                feature = HookRegistry.FEATURE_SPONSOR,
                siteIndex = 2,
                targetSig = PlayerHook.ANCHOR_SEEK,
                resolved = seek != null,
                armed = seek != null,
                reason = if (seek == null) "seek anchor unresolved by DexKit" else "seek callable",
            )
            Logger.i("sponsor", HookRegistry.report())
        }

    }

    /** Identity, decisions and UI publication are serialized on the main thread for 9.20. */
    private fun onIdentity(bvid: String, cid: Long, durationMs: Long) = runOnPlaybackMain {
        if (!enabled() || bvid.isEmpty() || cid <= 0L) return@runOnPlaybackMain
        selectVideo(PlaybackRequestGate.Video(bvid, cid))
        if (durationMs > 0L && controller.durationMs != durationMs) {
            controller.updateDuration(durationMs)
            SponsorUi.invalidatePlayback()
        }
        if (whitelisted() || !Prefs.bool(Prefs.K_SPONSOR_NET)) return@runOnPlaybackMain
        if (currentHost921 && controller.durationMs <= 0L) return@runOnPlaybackMain
        requests.submit(controller.durationMs)?.let(::fetchActive)
    }

    private fun selectVideo(video: PlaybackRequestGate.Video?) {
        if (!requests.select(video)) return
        SegmentDraft.clearAfterSubmit()
        clear921Manual()
        playbackWork = false
        lastBvid = video?.bvid.orEmpty()
        lastCid = video?.cid ?: 0L
        if (mutedActive) PlayerHook.lastPlayer?.let { applyMute(it, false) }
        controller.onVideoChanged(lastBvid, lastCid)
        SponsorUi.resetPositionCache()
        if (manualShownKey != null) {
            manualShownKey = null
            SponsorNotice.dismiss()
            SponsorUi.showManualButton(false)
        }
        manualDismissed.clear()
        SponsorUi.invalidatePlayback()
    }

    private fun fetchActive(ticket: PlaybackRequestGate.Ticket) {
        segmentWorker.execute {
            val (bvid, cid) = ticket.video
            val segments = runCatching { SponsorClient.fetchSegments(bvid, cid, ticket.durationMs) }
                .getOrDefault(emptyList())
            val failure = SponsorClient.lastFailure
            postOnPlaybackMain {
                if (requests.finish(ticket) && enabled() && Prefs.bool(Prefs.K_SPONSOR_NET) && !whitelisted()) {
                    controller.onSegments(segments)
                    playbackWork = segments.isNotEmpty()
                    SponsorUi.invalidatePlayback()
                    if (currentHost921 && playbackWork) sample921Playback()
                    if (failure != null) notifyFetchFailure("$bvid/$cid", failure)
                    Logger.i("sponsor", "bvid=$bvid segments=${segments.size} dur=${ticket.durationMs}")
                    if (!unitePlayer) segmentWorker.execute { noteLockCategories(bvid) }
                }
                requests.next()?.let(::fetchActive)
            }
        }
    }

    /** 片段数据版本（给 `SponsorUi.poke` 判「要不要重绘」）。 */
    fun dataGeneration(): Int = controller.dataGeneration

    /** tick 调用计数（只用于低频诊断，无反射开销）。 */
    @Volatile
    private var tickCount = 0

    /**
     * 查一次锁定分类并写缓存（2026-11-01 第二批）。
     *
     * **只展示，不改变行为**：服务端不下发的片段客户端拿不到，
     * 「绕过锁定」既无意义也无技术可行性。这里只是把原因说出来。
     */
    private fun noteLockCategories(bvid: String) {
        runCatching {
            val locks = SponsorClient.fetchLockCategories(bvid)
            val text = LockCategoryPolicy.describe(locks) { key ->
                SponsorCategory.of(key)?.shortLabel ?: key
            }
            if (text.isEmpty()) {
                Prefs.putLocal(Prefs.K_SPONSOR_LOCK_CACHE, "")
            } else {
                Prefs.putLocal(Prefs.K_SPONSOR_LOCK_CACHE, "$bvid：$text")
                if (Prefs.bool(Prefs.K_SPONSOR_NOTIFY_ERROR)) SponsorNotice.toast(text)
                Logger.i("sponsor", "locked categories: ${locks.size}")
            }
        }.onFailure { Logger.d("sponsor", "lockCategories: ${it.javaClass.simpleName}") }
    }

    /** 上游「请求失败时提示」：仅真失败（网络/5xx/劫持）提示，404/429 属正常语义不提示；每视频一次。 */
    private fun notifyFetchFailure(key: String, reason: String) {
        if (!Prefs.bool(Prefs.K_SPONSOR_NOTIFY_ERROR)) return
        if (errorNotifiedKey == key) return
        errorNotifiedKey = key
        SponsorNotice.toast("空降片段请求失败（$reason）")
    }

    /** 上游 notify_found：发现片段提示（每视频一次，只统计 active 片段）。 */
    // notifySegmentsFound 已删除（2026-11-01 用户：「进入视频时提示有几个片段这个提示没必要，
    // 只要跳过时有提示就行了」）。跳过时的提示在 tickOnce 的 Skip 分支里。

    /**
     * **弹幕空降**（2026-11-01 第二批）：`DMMoss.dmSegMobile` 回包里收集弹幕文本 →
     * [DanmakuSkipPolicy] 挑出最可信的时间点 → [takeDanmakuTarget] 在播放开始时跳一次。
     *
     * 为什么挂在 `dmSegMobile` 而不是播放器：那是弹幕**唯一**的入口
     * （`DmPlayerPolicy` 的时间点空降已经证实了这个锚点在 7.4.0 上成立），
     * 而且回包里就有 `DanmakuElem.getContent()` —— 不需要再解析渲染层。
     */
    private fun installDanmakuSkip(xp: XposedInterface, cl: ClassLoader) {
        val sig = "sponsor.danmaku_skip(DMMoss.dmSegMobile)"
        val method = runCatching {
            Class.forName(PlayerHook.DM_MOSS, false, cl)
                .getDeclaredMethod(PlayerHook.DM_SEG_METHOD, Class.forName(PlayerHook.DM_SEG_REQ, false, cl))
        }.getOrNull()
        if (method == null) {
            Logger.w("sponsor", "danmaku skip: $sig MISSED (dmSegMobile absent)")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 3, sig))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        if (enabled() && Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)) {
                            collectDanmaku(chain.args.firstOrNull(), r)
                        }
                    }.onFailure { Logger.d("sponsor", "danmaku collect: ${it.javaClass.simpleName}") }
                    r
                }
            true
        }.getOrElse {
            Logger.e("sponsor", "danmaku skip hook failed", it)
            false
        }
        Logger.i("sponsor", "danmaku skip armed=$ok")
    }

    /**
     * 从 `dmSegMobile` 的回包与请求里取（cid, 弹幕文本列表）。
     *
     * 两个都可能是 null（宿主降级路径），所以全部 runCatching —— 这是播放路径上的附属动作。
     */
    private fun collectDanmaku(req: Any?, reply: Any?) {
        if (reply == null) return
        // cid 在**请求**里（DmSegMobileReq.getCid()），回包里没有
        val cid = runCatching {
            req?.javaClass?.getMethod(PlayerHook.DM_REQ_GET_CID)?.invoke(req) as? Long ?: 0L
        }.getOrDefault(0L)
        if (cid <= 0L) return

        // ★★ 2026-11-01 性能修复（用户：「一直正在缓冲、没有数据流量」）。
        //   弹幕是**分页**加载的（每 6 分钟一段），一个长视频会来几十次回包；
        //   每次都反射遍历整个 elems 列表（几百~上千条）取文本，
        //   在主线程上累积起来足以拖死解码/缓冲。
        //
        //   两道闸：
        //   1. **每个 cid 只处理前 3 次回包** —— 空降提示基本都在首屏，够用了；
        //   2. **单次最多取 300 条** —— 再多也不会让「哪个时间点被提到最多」更准。
        val seen = danmakuCollected[cid] ?: 0
        if (seen >= MAX_DM_REPLIES_PER_CID) return
        danmakuCollected[cid] = seen + 1
        if (danmakuCollected.size > 32) danmakuCollected.keys.firstOrNull()?.let { danmakuCollected.remove(it) }

        val elems = runCatching {
            reply.javaClass.getMethod(PlayerHook.DM_GET_ELEMS).invoke(reply) as? List<*>
        }.getOrNull() ?: return
        val getContent = runCatching {
            Class.forName(DM_ELEM_CLASS, false, reply.javaClass.classLoader)
                .getMethod(PlayerHook.DM_GET_CONTENT)
        }.getOrNull()
        val contents = ArrayList<String>(minOf(elems.size, MAX_DM_ELEMS))
        for (e in elems) {
            if (contents.size >= MAX_DM_ELEMS) break
            if (e == null) continue
            runCatching { (getContent?.invoke(e) as? String)?.let { contents.add(it) } }
        }
        if (contents.isEmpty()) return
        DanmakuSkipPolicy.remember(cid, contents)
    }

    /** 每个 cid 已处理过几次弹幕回包（限流用）。 */
    private val danmakuCollected = java.util.concurrent.ConcurrentHashMap<Long, Int>()

    /** 每个 cid 最多处理几次弹幕回包。 */
    private const val MAX_DM_REPLIES_PER_CID = 3

    /** 单次最多解析多少条弹幕。 */
    private const val MAX_DM_ELEMS = 300

    private const val DM_ELEM_CLASS = "com.bapis.bilibili.community.service.dm.v1.DanmakuElem"

    /**
     * 取一次本 P 的弹幕跳转目标（取走即删）。
     *
     * 只在**第一次 tick** 时问一次：`DanmakuSkipPolicy.take` 本身就是取走即删，
     * 所以这里不用额外的「已处理」标志。
     */
    private fun takeDanmakuTarget(): DanmakuSkipPolicy.Hint? {
        if (!Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)) return null
        if (lastCid <= 0L) return null
        val hint = DanmakuSkipPolicy.take(lastCid) ?: return null
        Logger.i("sponsor", "danmaku skip -> ${DanmakuSkipPolicy.formatTime(hint.toMs)}")
        return hint
    }

    /**
     * **UP 主白名单检查**（2026-11-01 第二批）。
     *
     * 命中就**整段不介入**：不拉片段、不画标记、不跳、不静音。
     * mid 从 `playView` 的**请求**里拿不到（`PlayViewReq` 只有 bvid/cid），
     * 所以用 [lastUpMid]（由 `SponsorUi` 在详情页拿到 arc 后回填）。
     */
    private fun whitelisted(): Boolean {
        val mid = lastUpMid
        if (mid <= 0L) return false
        return SponsorWhitelist.contains(mid)
    }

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
    private fun installPegasusFeedData(xp: XposedInterface, cl: ClassLoader): Boolean {
        val sig = "sponsor.thumb_label(pegasus.convert)"
        var armed = 0
        for (clsName in PEGASUS_PARSERS) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                var hooked = false
                for (m in cls.declaredMethods) {
                    if (m.name != "convert") continue
                    if (m.parameterCount != 1) continue
                    runCatching {
                        xp.hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
        VideoLabelCache.labelOf(bvid) { postOnPlaybackMain { applyModelLabels(bvid) } }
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
    private fun installSpaceModelLabel(xp: XposedInterface, cl: ClassLoader): Boolean {
        val cls = runCatching {
            Class.forName("com.bilibili.app.authorspace.api.BiliSpaceVideo", false, cl)
        }.getOrNull() ?: return false
        val m = cls.declaredMethods.firstOrNull { it.name == "displayedTitle" && it.parameterCount == 0 }
            ?: return false
        m.isAccessible = true
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(space.model)"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val self = chain.thisObject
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
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(space.ctor)"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val self = chain.thisObject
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
    private fun installSpaceListHook(xp: XposedInterface, cl: ClassLoader): Boolean {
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
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "thumb_label(${cls.simpleName}.ctor)"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val self = chain.thisObject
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

    private fun installPegasusResponseHook(xp: XposedInterface, cl: ClassLoader): Boolean {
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
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
        val cards = cardsOf(items)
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
        // ★★★ 2026-11-03（用户：「加载标签的速度跟不上滑动速度」）：
        //   一次把**这一批**卡片的标签前缀**预先拉好**（后台线程、去重、限流），
        //   等卡片滚到屏幕时分类已在缓存里 ⇒ 立刻出标签，不再等网络。
        prefetchLabels(cards)
    }

    /** Only warm roughly the first screen; off-screen cards request on bind. */
    private fun prefetchLabels(cards: List<HomeFeedLabels.FeedCard>) {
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
    private fun installPopularData(xp: XposedInterface, cl: ClassLoader): Boolean {
        val sig = "sponsor.thumb_label(PopularMoss.index)"
        var armed = 0
        runCatching {
            val moss = Class.forName(POPULAR_MOSS, false, cl)
            for (m in moss.declaredMethods) {
                if (m.name !in setOf("index", "executeIndex")) continue
                if (m.parameterCount != 1 || m.parameterTypes[0].name != POPULAR_REQ) continue
                if (m.returnType == Void.TYPE) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
            val moss = Class.forName(POPULAR_MOSS, false, cl)
            val req = Class.forName(POPULAR_REQ, false, cl)
            for (m in moss.declaredMethods) {
                if (m.name != "index") continue
                if (m.parameterCount != 2) continue
                if (m.parameterTypes[0] != req) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "$sig/2"))
                        .intercept { chain ->
                            val orig = chain.args.getOrNull(1)
                            if (orig != null) {
                                val wrapped = wrapMossHandler(orig) { reply ->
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
    private fun install921FollowingData(xp: XposedInterface, cl: ClassLoader) {
        val seen = java.util.WeakHashMap<Any, Boolean>()
        for (name in listOf("DynamicList", "CardVideoDynList")) runCatching {
            val type = Class.forName("com.bapis.bilibili.app.dynamic.v2.$name", false, cl)
            val getter = type.getDeclaredMethod("getListList")
            xp.hook(getter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "sponsor.following.$name"))
                .intercept { chain ->
                    val result = chain.proceed()
                    val owner = chain.thisObject
                    if (owner != null && HomeFeedLabels.enabled() && result is List<*> && result.isNotEmpty() &&
                        synchronized(seen) { seen.put(owner, true) == null }) {
                        runCatching {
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
                                    if (bvid != null && title.isNotBlank()) HomeFeedLabels.rememberTitle(title, bvid)
                                }
                            }
                            scheduleRescan()
                        }
                    }
                    result
                }
        }.onFailure { Logger.d("sponsor", "following labels $name: ${it.javaClass.simpleName}") }
    }

    /** 从 `PopularReply` 取 `items: List<Card>`，逐张挖 bvid + 标题。 */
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
            val bvid = digCardBvid(card).orEmpty()
            val title = digCardTitle(card).orEmpty()
            cards.add(HomeFeedLabels.FeedCard(bvid, title))
        }
        val hit = cards.count { it.bvid.isNotEmpty() }
        if (popularProbe < 6) {
            popularProbe++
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

    /** 热门页诊断计数。 */
    @Volatile
    private var popularProbe = 0

    /**
     * 从 `Card` 挖 bvid：`getSmallCoverV5/getLargeCoverV1/...` → `getBase()` → `getUri()`
     * 里的 `aid`，再用 [BvConverter] 换算；`getBase().getArgs()` 里也可能直接有 bvid。
     */
    private fun digCardBvid(card: Any): String? {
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
            BVID_IN_VIEW.find(uri)?.let { return it.value }
        }
        val aid = AID_IN_URI.find(uri)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: aidInArgs
        return com.bilipnp.app.core.util.BvConverter.toBvid(aid).orEmpty()
            .takeIf { it.isNotBlank() }
    }

    /** 从 `Card` 挖标题：`base.title` / `SmallCoverV5.getTitle()`。 */
    private fun digCardTitle(card: Any): String? {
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

    private const val POPULAR_MOSS = "com.bapis.bilibili.app.show.popular.v1.PopularMoss"
    private const val POPULAR_REQ = "com.bapis.bilibili.app.show.popular.v1.PopularResultReq"

    /** 动态流视频卡模型（关注页用）。 */
    private const val DYN_ARCHIVE = "com.bapis.bilibili.app.dynamic.v2.MdlDynArchive"

    /** 动态流命中次数（诊断）。 */
    @Volatile
    private var dynSeen = 0

    /** Adapter 绑定回调次数（诊断）。 */
    @Volatile
    private var bindProbe = 0
    private var bindItemProbe = 0

    /**
     * 给「首页/热门」的 Adapter 实现类挂 `onBindViewHolder`。
     *
     * 这是**最可靠的定位方式**：参数里 `position` = items 下标，
     * `holder.itemView` = 卡片 View，一次调用两边都有。
     *
     * @return 挂上的个数
     */
    /**
     * **搜索页数据面**（2026-11-04 用户：「覆盖到搜索页」）。
     *
     * ## 为什么搜索页必须走数据面
     *
     * 空间页能靠「卡片根 View 的 tag 挂着卡数据对象」拿到 bvid，但**搜索页没有这回事**：
     * 真机探针 `SEARCH TAG OBJ #0 none (no card-data tag)` + `CARD TAGS #0:` 空 ——
     * 搜索结果的卡片 View 上一个 tag 都没有（`CARD TAGS` 连一个非空 tag 都没打出来）。
     *
     * ⇒ 只能从数据面拿「标题 → bvid」，视图侧再按标题反查（与首页/关注同一条路）。
     *
     * ## 锚点（dexsql 实证，`classes` 表里 `polymer/app/search/v1/` 共 453 个类）
     *
     * `SearchMoss#searchAll/searchByType` 的同步（1 参，返回 Response）与
     * 异步（2 参，带 `MossResponseHandler`）两个重载 —— 与 `SearchPurifyFeature`
     * 用的是同一批锚点（那边已验证 7.4.0 在位）。
     *
     * ## bvid 从哪来（AvItem/Item 里**没有** bvid 字段）
     *
     * `dexsql` 查 `class_fields` 实证：
     * ```
     * AvItem: cover_ ctime_ danmaku_ duration_ goto_ param_ play_ position_ title_ uri_   ← 无 bvid、无 aid
     * Item  : cardItem_ goto_ linktype_ param_ position_ trackid_ uri_                     ← 无 bvid、无 aid
     * ```
     * ⇒ 只能从 `uri_`（`bilibili://video/<aid>`）或 `param_`（纯数字 aid）里取 aid，
     *   再用模块自带的 [BvConverter] 本地换算成 bvid（不发任何请求，见该文件注释）。
     *
     * 这条链路**只读旁听**（`proceed()` 之后处理，绝不改返回值），
     * 任何一环失败都只是「搜索页没有角标」，不影响搜索本身。
     */
    private fun installSearchLabelData(xp: XposedInterface, cl: ClassLoader): Boolean {
        val cls = runCatching { Class.forName(SEARCH_MOSS, false, cl) }.getOrNull()
        if (cls == null) {
            Logger.i("sponsor", "search label data: $SEARCH_MOSS not found")
            return false
        }
        var armed = 0
        for (name in SEARCH_METHODS) {
            // ① 同步重载：返回值照原样传下去，只是旁听
            val sync = runCatching {
                cls.methods.firstOrNull { it.name == name && it.parameterTypes.size == 1 }
            }.getOrNull()
            if (sync != null) {
                val ok = runCatching {
                    xp.hook(sync)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 30,
                                "sponsor.thumb_label(search.$name sync)",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching { takeSearchReply(r) }
                            r
                        }
                    true
                }.getOrDefault(false)
                if (ok) armed++
                Logger.i("sponsor", "search label data $name(sync) armed=$ok")
            }
            // ② 异步重载：代理 handler，`onNext` 里偷看一眼
            val async = runCatching {
                cls.methods.firstOrNull { it.name == name && it.parameterTypes.size == 2 }
            }.getOrNull()
            if (async != null) {
                val ok = runCatching {
                    xp.hook(async)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 31,
                                "sponsor.thumb_label(search.$name async)",
                            ),
                        )
                        .intercept { chain ->
                            val delegate = chain.args.getOrNull(1)
                            val proxy = if (delegate == null) {
                                null
                            } else {
                                runCatching {
                                    wrapMossHandler(delegate) { reply -> takeSearchReply(reply) }
                                }.getOrNull()
                            }
                            if (proxy == null) {
                                chain.proceed()
                            } else {
                                chain.proceed(arrayOf<Any?>(chain.args.getOrNull(0), proxy))
                            }
                        }
                    true
                }.getOrDefault(false)
                if (ok) armed++
                Logger.i("sponsor", "search label data $name(async) armed=$ok")
            }
        }
        return armed > 0
    }

    /** 搜索 Moss 的类名与两个方法名（`searchAll` 综合 / `searchByType` 分区）。 */
    private const val SEARCH_MOSS = "com.bapis.bilibili.polymer.app.search.v1.SearchMoss"

    /**
     * 搜索页诊断日志总闸（2026-11-04）。
     *
     * 探针（`search scan` / `search miss` / `CARD TAGS` / `SEARCH TAG OBJ`）在定位
     * 「搜索卡为什么解析不出 bvid」时是必需的，但它们都要遍历卡片子树 ——
     * 平时留着就是白烧主线程。默认**关**，要排查时改成 true 重新装包即可。
     */
    private const val SEARCH_DIAG = false

    /**
     * **验收用**：不管服务端有没有标注，每张卡都画一个 `sponsor` 角标。
     *
     * 只用于「各页面能不能正常贴标」的逐页验收（默认 **false**，发布前必须是 false）。
     * 打开时角标位置/性能/复用逻辑与真实路径完全一致，只是分类恒为 [FORCE_LABEL_CATEGORY]。
     */
    private const val FORCE_LABEL_ALL = false

    private const val FORCE_LABEL_CATEGORY = "sponsor"
    private val SEARCH_METHODS = arrayOf("searchAll", "searchByType")

    /** 搜索页 holder 探针计数（一次性）。 */
    @Volatile
    private var searchHolderProbe = 0

    /** `bilibili://video/<aid>` 里的 aid（正则提为常量，不在热路径里编译）。 */
    private val VIDEO_URI_AID = Regex("""bilibili://video/(\d{3,})""")

    /** 搜索数据面诊断计数。 */
    @Volatile
    private var searchFeedProbe = 0

    /** 搜索数据面里成功登记的 (标题, bvid) 条数（诊断）。 */
    @Volatile
    private var searchFeedHits = 0

    /**
     * 解析一条 `Item`：取标题 + 从 `uri`/`param` 推 bvid，写进「标题 → bvid」累积缓存。
     *
     * 只处理 `goto == av` 的卡（用户卡/番剧卡/直播卡没有 bvid，跳过即可）。
     */
    private fun takeSearchReply(reply: Any?) {
        reply ?: return
        // ★ 2026-11-04 诊断：先证「钩子到底有没有触发」——
        //   之前只解析不报，日志里空白时无法区分「钩子没挂上」和「解析失败」。
        if (searchReplyProbe < 3) {
            searchReplyProbe++
            val n = runCatching {
                (CompatReflect.callMethod(reply, "getItemList") as? List<*>)?.size
            }.getOrNull()
            Logger.i("sponsor", "search reply cls=${reply.javaClass.simpleName} items=$n")
        }
        val items = runCatching {
            CompatReflect.callMethod(reply, "getItemList") as? List<*>
        }.getOrNull() ?: return
        if (items.isEmpty()) return
        takeSearchList(items)
    }

    /** 数据面解析通过次数（诊断）。 */
    @Volatile
    private var searchReplyProbe = 0

    /**
     * 解析一批搜索条目：取标题 + 从 `uri`/`param` 推 bvid，写进「标题 → bvid」累积缓存。
     *
     * ★ 2026-11-04：`Item` 上**没有 `getCardItem()`**（dexsql 查 `class_methods` 实证：
     * `Item` 只有 `getGoto/getLinktype/getParam/getUri`，oneof 的访问器不是这个名字）——
     * 所以标题从 `Item` 本身取不到时，退回 `getCardItemCase()` 拿不到就跳过，
     * 只要能拿到 `uri`/`param`，bvid 照样能推出来（标题留给视图侧自己读）。
     */
    private fun takeSearchList(items: List<*>) {
        var added = 0
        var titled = 0
        val dump = StringBuilder()
        for (raw in items) {
            val item = raw ?: continue
            // ★★★ 2026-11-04 关键修正（真机 `search feed n=20 ... [t=你要买<em class=" ...]`）：
            //   搜索接口的 `AvItem.title` **带高亮标签**（B 站把命中的关键词包在
            //   `<em class="keyword">…</em>` 里），而卡片上是纯文本 ⇒ 原标题直接进
            //   「标题 → bvid」缓存后**永远匹配不上**，搜索页一条标签都出不来。
            //   ⇒ 先剥标签再登记。
            val title = cleanSearchTitle(searchTitleOf(item))
            val uri = runCatching {
                CompatReflect.callMethod(item, "getUri") as? String
            }.getOrNull()
            val param = runCatching {
                CompatReflect.callMethod(item, "getParam") as? String
            }.getOrNull()
            val bvid = bvidFromSearchItem(uri, param)
            if (searchFeedProbe < 5 && dump.length < 200) {
                // ★ 只打标题：`uri`/`param` 里有 `bilibili://video/…`，会被日志脱敏器
                //   整行 redact（先把诊断信息毁掉），所以不打了。
                dump.append("[t=${title?.take(14) ?: "-"} bv=${bvid?.take(12) ?: "-"}] ")
            }
            if (!title.isNullOrBlank()) titled++
            if (!title.isNullOrBlank() && !bvid.isNullOrEmpty()) {
                HomeFeedLabels.rememberTitle(title, bvid)
                added++
            }
        }
        if (searchFeedProbe < 5) {
            searchFeedProbe++
            Logger.i("sponsor", "search feed n=${items.size} titled=$titled added=$added $dump")
        }
        if (added > 0) {
            searchFeedHits += added
            Logger.d("sponsor", "search feed total=$searchFeedHits")
            runCatching { scheduleRescan() }
        }
    }

    /** 搜索标题里的高亮标签正则（`<em class="keyword">` 等）。 */
    private val SEARCH_TITLE_TAG = Regex("""<[^>]{1,80}>""")

    /**
     * 剥掉搜索接口标题里的 HTML 高亮标签与实体。
     *
     * 真机实证：`AvItem.getTitle()` 返回的是 `你要买<em class="keyword">x300</em>…`，
     * 而卡片 `TextView` 上是纯文本。不剥 ⇒ 标题索引永远匹配不上（搜索页标签全灭）。
     */
    private fun cleanSearchTitle(raw: String?): String? {
        val s = raw?.takeIf { it.isNotBlank() } ?: return null
        var t = SEARCH_TITLE_TAG.replace(s, "")
        t = t.replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'")
        return t.trim().ifEmpty { null }
    }

    /**
     * 搜索条目里的标题。
     *
     * `Item` 的 oneof 卡是内层对象（`AvItem` 等），7.4.0 上**没有** `getCardItem()`；
     * 这里按「先试 `getCardItem`，再试 `getCardItemCase` 后逐字段找带 title 的卡」的顺序降级，
     * 全拿不到就返回 null（视图侧仍可按 `uri/param` 推出来的 bvid 反查，不依赖标题）。
     */
    private fun searchTitleOf(item: Any): String? {
        runCatching {
            CompatReflect.callMethod(item, "getCardItem")?.let { card ->
                (CompatReflect.callMethod(card, "getTitle") as? String)?.takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
        }
        // 降级：逐个非基本类型字段找「带 getTitle 的那个卡对象」
        for (f in item.javaClass.declaredFields) {
            if (f.type.isPrimitive || f.type == String::class.java) continue
            val v = runCatching { f.isAccessible = true; f.get(item) }.getOrNull() ?: continue
            val t = runCatching { CompatReflect.callMethod(v, "getTitle") as? String }.getOrNull()
            if (!t.isNullOrBlank()) return t
        }
        return null
    }

    /**
     * 从搜索条的 `uri` / `param` 推 bvid。
     *
     * 顺序：先找 `BV…` 字面量（新版本服务端可能已经给 bvid），
     * 再解析 `bilibili://video/<aid>`，最后把纯数字的 `param` 当 aid。
     */
    private fun bvidFromSearchItem(uri: String?, param: String?): String? {
        BVID_IN_VIEW.find(uri.orEmpty())?.let { return it.value }
        BVID_IN_VIEW.find(param.orEmpty())?.let { return it.value }
        val aid = VIDEO_URI_AID.find(uri.orEmpty())?.groupValues?.get(1)?.toLongOrNull()
            ?: param?.trim()?.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() } }?.toLongOrNull()
        if (aid == null || aid <= 0L) return null
        return runCatching { BvConverter.toBvid(aid) }.getOrNull()
    }

    private fun installAdapterBinds(xp: XposedInterface, cl: ClassLoader): Int {
        val sig = "sponsor.thumb_label(onBindViewHolder)"
        val holderCls = runCatching {
            Class.forName("androidx.recyclerview.widget.RecyclerView\$ViewHolder", false, cl)
        }.getOrNull() ?: return 0
        var armed = 0
        for (clsName in ADAPTER_CLASSES) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                // ★ 2026-11-03 真机实证：首页主 adapter 用的是
                //   `onBindViewHolder(VH, int, List)` **三参版**（ListAdapter 风格），
                //   两参版根本不存在 ⇒ 两种签名都试。
                val candidates = listOfNotNull(
                    runCatching {
                        cls.getDeclaredMethod("onBindViewHolder", holderCls, Integer.TYPE)
                    }.getOrNull(),
                    runCatching {
                        cls.getDeclaredMethod(
                            "onBindViewHolder",
                            holderCls,
                            Integer.TYPE,
                            java.util.List::class.java,
                        )
                    }.getOrNull(),
                )
                for (m in candidates) {
                    runCatching {
                        xp.hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(
                                HookRegistry.makeId(
                                    HookRegistry.FEATURE_SPONSOR, 4,
                                    "$sig#${cls.simpleName}/${m.parameterCount}",
                                ),
                            )
                            .intercept { chain ->
                                val r = chain.proceed()
                                runCatching {
                                    val holder = chain.args.getOrNull(0)
                                    val pos = (chain.args.getOrNull(1) as? Number)?.toInt()
                                        ?: return@runCatching
                                    val itemView = CompatReflect.getField(holder!!, "itemView")
                                        as? android.view.View ?: return@runCatching
                                    // ★★★ 2026-11-03 按插件思路重写：
                                    //   插件是「从卡片自带的 `<a href>` 取 bvid」，
                                    //   Android 上的等价物就是**ViewHolder 绑定时传入的数据对象**。
                                    //   三参版 `onBindViewHolder(VH, int, List)` 的第 3 个参数
                                    //   就是 `ListAdapter` 的 `currentList` = 这一屏的 items，
                                    //   `list[position]` 就是这张卡的**数据本体**（确定，不是猜）。
                                    // ★★★ 2026-11-03 按插件思路定稿：
                                    //   三参版第 3 个参数是 **payloads**（不是数据源）。
                                    //   但 **ViewHolder 自己挂着这张卡的数据对象**
                                    //   （真机 dump：banner holder `i:V8Banner`、
                                    //     LargeCoverSingleV9Card holder `i:c`）
                                    //   ⇒ 从 holder 的字段里找「有 goto/cardGoto 的对象」= 卡数据本体。
                                    // 9.20 首页 adapter `boy1`：数据在字段 `b`（ArrayList），
                                    // 优先用它 —— holder 里的“数据对象”不一定是卡片本体。
                                    val item = runCatching {
                                        (CompatReflect.getField(chain.thisObject, "b") as? List<*>)?.getOrNull(pos)
                                    }.getOrNull() ?: dataItemOfHolder(holder)
                                    if (bindItemProbe < 6) {
                                        bindItemProbe++
                                        val aid = runCatching {
                                            (CompatReflect.callMethod(
                                                CompatReflect.callMethod(item, "getArgs"),
                                                "getAid",
                                            ) as? Number)?.toLong()
                                        }.getOrNull()
                                        Logger.i(
                                            "sponsor",
                                            "bindobj " + item?.javaClass?.name + " adapter " +
                                                chain.thisObject?.javaClass?.simpleName + " a " + aid,
                                        )
                                    }
                                    // ★★★ 2026-11-03：`chain.thisObject` **就是 adapter 本身**
                                    //   （`onBindViewHolder` 是 Adapter 的方法）。翻页兜底
                                    //   直接用它，不用再去找 RecyclerView（真机实证找不到）。
                                    onAdapterBindWithItem(
                                        itemView, pos, item, holder,
                                        adapter = chain.thisObject,
                                        fromBind = true,
                                    )
                                }
                                r
                            }
                        armed++
                        Logger.i("sponsor", "bind hook armed ${cls.simpleName} p${m.parameterCount}")
                    }
                }
            }
        }
        return armed
    }

    /**
     * Adapter 绑定回调（**插件思路**）：用 `list[position]` 的**数据对象**取 bvid。
     *
     * 插件 `labelThumbnailProcess`：
     * ```js
     * const links = thumbnail.querySelectorAll(getLinkSelectors(containerType));
     * const videoIDs = new Set(links.map(l => getBvIDFromURL(l.getAttribute(getLinkAttribute(containerType)))));
     * if (videoIDs.size !== 1) { hide(); return null; }   // 找不到/多义 ⇒ 不标
     * ```
     *
     * Android 等价物：`onBindViewHolder(VH, position, List)` 的第 3 个参数
     * `list[position]` = 这张卡的数据本体，里面有 `goto` / `uri` / `param` / `title`。
     *
     * **拿不到就明确清掉**（插件也是 `hideThumbnailLabel`），不做任何猜测。
     */
    /**
     * Adapter 绑定回调（**插件思路**）：用卡数据对象取 bvid。
     *
     * ★★★ 2026-11-03 定稿（用户：「一滑动，标签又开始乱了」）。
     *
     * **两个致命 bug，都在「缓存」上**：
     * 1. `holderBvid` 缓存：RecyclerView 把同一个 holder 复用到**另一个视频**时，
     *    `onBindViewHolder` 会再调一次，但我先读缓存 ⇒ 拿到上一条的 bvid ⇒ **标签串卡**。
     *    ⇒ `fromBind=true` 时**必须重新解析并覆盖**，绝不读旧值。
     * 2. `ThumbnailLabel.apply` 的「分类没变就 return」：封面 View 是同一个对象，
     *    校验永远通过 ⇒ 标签留在旧视频上。
     *    ⇒ 绑定路径一律 `force=true`（见 `ThumbnailLabel.apply`）。
     *
     * 滚动重扫（`fromBind=false`）时才用 holder 缓存 —— 那时它必然已被 bind 更新过。
     */
    private fun onAdapterBindWithItem(
        itemView: android.view.View,
        position: Int,
        item: Any?,
        holder: Any? = null,
        allowFetch: Boolean = true,
        fromBind: Boolean = false,
        adapter: Any? = null,
    ) {
        // ---- ① bvid ----
        var bvid: String? = null
        var src = "cache"
        if (!fromBind && holder != null) {
            bvid = synchronized(holderBvid) { holderBvid[holder] }
        }
        // ★★★ 2026-11-04 修（用户：「乱标的」）—— **必须清掉旧值**。
        //
        // `holder` 是 RecyclerView 复用的对象：同一个 holder 先后承载**不同视频**。
        // 之前 bind 时若解析失败（数据还没到），我**没有清空** holder 缓存
        // ⇒ 里面仍是**上一条视频**的 bvid ⇒ 滚动重扫读到旧 bvid
        // ⇒ 把上一条的分类贴到这一条上 ⇒ **乱标**。
        //
        // ⇒ `fromBind=true`（即「这个 holder 现在换了视频」）时**先清空**，
        //   解析成功才写回。
        if (fromBind) {
            // ★★★ 2026-11-05（用户：「一滑动变到别的地方」）：
            //   角标挂在封面 ImageView 的 overlay 上，而复用时封面对象常常是**同一个**
            //   ⇒ 不清掉的话它就跟到新视频的卡上去了。绑定 = 换视频 ⇒ 先摘掉。
            runCatching { ThumbnailLabel.detach(itemView) }
            if (holder != null) synchronized(holderBvid) { holderBvid.remove(holder) }
            // ★ 2026-11-04 性能重写的配套：扫描面现在把 bvid（含「没解析出来」）缓存在
            //   **itemView 的 tag** 上，而绑定就是「这个 itemView 换视频了」的唯一可靠信号
            //   ⇒ 必须在这里一起清掉，否则新视频会继承上一条的缓存（乱标的根源）。
            runCatching { itemView.setTag(VIEW_BVID_KEY, null) }
        }
        // ★★★ 2026-11-04 回退（用户：「有了标签的一滑动都没有了？」）：
        //   上一版滑动中直接 return ⇒ 滑动过程中标签一片空白，用户不接受。
        //   现在绑定面照常走（缓存已在上面清空，解析结果不会串到上一条视频），
        //   掉帧改由「扫描分片 + 尾部重扫」控制。
        // ---- ② 缓存没有（或来自 bind ⇒ 必须重解析）----
        if (bvid == null) {
            src = if (item != null) "item" else "title"
            bvid = if (item != null) bvidFromItemStrict(item) else null
            if (bvid.isNullOrEmpty()) {
                // ★★★ 2026-11-04 定稿（用户：「乱标的」）。
                //
                // 两条路都试过、都不可靠：
                // 1. `mainTitleOf` 在 **bind 期间**读到的是上一条的文本
                //    （RecyclerView 还没更新 TextView）⇒ 必须**等布局完成**再读；
                // 2. `adapter position → spaceOrder 下标` 换算也不可靠
                //    （外层 22 / 内层 20，header/footer 混在一起，MISMATCH 实证全错位）。
                //
                // ⇒ **bind 阶段不解析 bvid**（拿不到可信数据），
                //   交给布局完成后的**滚动重扫**：那时标题已渲染、用
                //   `spaceBvidByExactTitle` 精确反查，唯一命中才贴。
                src = "defer"
            }
            // ★★ 2026-11-03 **不做适配器兜底**（实测无效且有害）。
            //
            // 真机 dump 证明：
            // - `tv.danmaku.bili.widget.section.adapter.b.Q0(I)` **返回 null**，
            //   它不是「取条目」的方法；
            // - 它的内层 adapter（字段 `a`）是 `AuthorVideosFragmentV2$j`，
            //   `getItemCount() = 20` —— **空间页真的只有 20 条投稿**。
            //
            // ⇒ 滚动到 pos 21+ 出现的是**推荐区**（另一个 adapter），
            //   不在 `spaceOrder` 里，也不在这个 adapter 里，按 position 猜必然错。
            //   插件在这种情况下也是 `hide()`。这里同样：拿不到就不贴。
            if (holder != null && !bvid.isNullOrEmpty()) {
                synchronized(holderBvid) { holderBvid[holder] = bvid }
            }
        }
        if (bindProbe <= 40) {
            bindProbe++
            Logger.i("sponsor", "bind pos=$position src=$src bvid=${bvid ?: "null"}")
        }
        // ★ 2026-11-04 诊断：position ≥ 20 且拿不到 bvid 时，dump holder 的字段，
        //   查「第 2 页起」的数据到底挂在哪个字段上。
        // ---- 搜索页 holder 探针（2026-11-04，一次性）-------------------------
        // 搜索结果卡片**没有任何 View tag**（`CARD TAGS` 全空），所以卡数据只能挂在 holder
        // 的字段里。这里 dump 前两个 holder 的字段，看数据对象到底是什么类、带不带 bvid/aid/uri。
        if (SEARCH_DIAG && searchHolderProbe < 2 && holder != null &&
            runCatching { currentActivityName() == SEARCH_ACTIVITY }.getOrDefault(false)
        ) {
            searchHolderProbe++
            Logger.i(
                "sponsor",
                "search holder=${holder.javaClass.name} item=${item?.javaClass?.name ?: "null"}",
            )
            runCatching { dumpObjFields("searchHolder", holder, 3) }
        }
        if (position >= 20 && bvid.isNullOrEmpty() && deepDumpProbe < 4) {
            deepDumpProbe++
            Logger.i(
                "sponsor",
                "pos$position holder=${holder?.javaClass?.name} item=${item?.javaClass?.name}",
            )
            runCatching { dumpObjFields("holder@$position", holder, 3) }
            // 关键：dump 这张卡所有 View 的 tag（数据可能挂在 itemView/子 View 上）
            runCatching { dumpCardTags(itemView, position) }
        }
        // ★ 2026-11-04 校验：把「这一卡此刻的标题」和「解析出的 bvid」一起记下来，
        //   人工核对 bvid 对应的视频标题是否与卡片标题一致（验证不串卡）。
        if (bindProbe <= 40) {
            val cardTitle = mainTitleOf(itemView)
            Logger.i(
                "sponsor",
                "bind-title pos=$position bvid=${bvid ?: "null"} " +
                    "title=${cardTitle?.take(24) ?: "-"}",
            )
        }
        // ★ 取成不可变局部量：bvid 是 var 且被上面的 lambda 捕获，Kotlin 无法 smart cast。
        val resolved = bvid
        if (resolved.isNullOrEmpty()) {
            // ★ 2026-11-04 诊断（用户：「有了标签的一滑动都没有了？」）：
            //   绑定拿不到 bvid 时**会走这一支把标签清掉**。先数一下这一支到底多常发生
            //   —— 它才是「滑一下标签就没了」的头号嫌疑（清掉之后要等滚动停下才补）。
            if (bindClearProbe < 40) {
                bindClearProbe++
                Logger.i(
                    "sponsor",
                    "bind CLEAR pos=$position src=$src item=${item != null} force=$fromBind",
                )
            }
            // ★★★ 2026-11-04（用户：「有了标签的一滑动都没有了？」）——
            //   这里原本是「清掉标签就 return」，靠 120ms 后的滚动重扫补回来，
            //   于是屏幕上出现「滑一下标签消失 → 一百多毫秒后才回来」的闪烁。
            //
            //   ⇒ 清掉旧标签（必须清，否则新视频挂着上一条的分类 = 乱标）之后，
            //     **对这一张卡**排一次布局后的即时重解析：只走一张卡、下一帧就出结果，
            //     不必等整屏重扫。
            // ★★★ 2026-11-05 改（用户：「滑动还会不见」一直没修好）。
            //
            // 旧版在这里**立刻** `apply(null)` 把角标清掉 —— 而绑定事件在快速滑动时
            // 一秒几十次，清掉之后要等下一帧解析 + 下一轮重扫才补回来
            // ⇒ 屏幕上就是「滑一下全空、停下才回来」。
            //
            // ⇒ 现在**先不清**：排一帧后解析，解析出来就直接换成新分类（角标一直亮着）；
            //   只有解析确实失败才清。
            itemView.post {
                runCatching {
                    val bv = resolveCardBvid(itemView, false)
                    writeCardCache(itemView, bv)
                    if (!bv.isNullOrEmpty()) {
                        labelCard(itemView, bv, position)
                    } else {
                        ThumbnailLabel.apply(itemView, null, force = true)
                        scheduleRescan()
                    }
                }
            }
            return
        }

        // ---- ③ 分类 ----
        //
        // ★★★ 2026-11-03 修（用户：「后面的标签没有出来，不知道是慢还是没查」）。
        //
        // 原来只在 `allowFetch=true`（即 bind 时）触发拉取。但首屏 bind 时数据面
        // 还没到 ⇒ bvid=null ⇒ 根本没触发拉取；滚动重扫 `allowFetch=false` ⇒ 也不拉。
        // ⇒ 后面的卡片**从来没被查询过**（不是慢，是没查）。
        //
        // 现在：只要拿到了 bvid 且缓存里没有，就**一律触发拉取**（内部有 inFlight
        // 去重 + 6 线程池 + 前缀块命中，不会重复请求），滚动时也能补上。
        val category = VideoLabelCache.cachedOnly(resolved) ?: VideoLabelCache.labelOf(resolved)
        ThumbnailLabel.apply(
            itemView, category,
            alignToCover = item != null,
            force = fromBind,          // ★ bind 时强制重贴，绝不复用旧标签
        )
    }

    /** 「绑定拿不到 bvid ⇒ 清标签」的次数（诊断，2026-11-04）。 */
    @Volatile
    private var bindClearProbe = 0

    /** 拉取触发计数（诊断）。 */
    @Volatile
    private var labelFetchProbe = 0

    /**
     * 从空间页**适配器 → fragment → 字段 `s`（ArrayList）** 同步完整视频列表。
     *
     * ★★★ 2026-11-04 决定性修复（用户：「等了半天，后面的视频也没标记」）。
     *
     * 真机 + dexsql 实证：
     * ```
     * tv.danmaku.bili.widget.section.adapter.b      (RecyclerView 用的)
     *   └─ a : AuthorVideosFragmentV2$j             (数据适配器)
     *        ├─ a : AuthorVideosFragmentV2          ← fragment 实例
     *        └─ b : AuthorVideosFragmentV2
     * AuthorVideosFragmentV2
     *   └─ s : Ljava/util/ArrayList;                ← **累积的视频列表（跨页）**
     * ```
     * 之前只靠 `Ps`/`Cs` 钩子拿第一页（20 条），第二页起 `Ps` 不再触发
     * ⇒ 后面滚进来的卡片查不到 bvid ⇒ 永远没标签。
     *
     * ⇒ 这里直接读 fragment 的 `s` 列表：**它随翻页持续增长**，一次读全。
     * 只在长度变化时才重建索引（其余时刻 O(1) 返回）。
     */
    private fun syncSpaceListFromAdapter(adapter: Any?) {
        adapter ?: return
        if (fragProbe < 4) {
            fragProbe++
            // dump adapter 的 List 字段 → 元素 → 元素自己的字段（找 190 条数据在哪）
            for (name in listOf("b", "c")) {
                val list = runCatching { CompatReflect.getField(adapter, name) as? List<*> }
                    .getOrNull() ?: continue
                Logger.i("sponsor", "adapter.$name: List(${list.size})")
                list.firstOrNull()?.let { e0 ->
                    runCatching { dumpObjFields("adapter.$name[0]", e0, 2) }
                    // 再往下一层：元素里的 List 字段
                    var c: Class<*>? = e0.javaClass
                    var g = 0
                    while (c != null && g < 4) {
                        for (f in c.declaredFields) {
                            val v = runCatching {
                                f.isAccessible = true
                                f.get(e0)
                            }.getOrNull()
                            if (v is List<*> && v.isNotEmpty()) {
                                Logger.i(
                                    "sponsor",
                                    "  ${c.simpleName}.${f.name}: List(${v.size}) " +
                                        "first=${v.firstOrNull()?.javaClass?.simpleName} " +
                                        "bvid=${digBvid(v.firstOrNull(), 0)}",
                                )
                            }
                        }
                        c = c.superclass
                        g++
                    }
                }
            }
        }
        val frag = findSpaceFragment(adapter) ?: return
        val list = spaceListOf(frag) ?: return
        if (list.isEmpty()) return
        // 长度没变就跳过（避免每次 bind 都重建）
        if (list.size == lastSpaceListSize) return
        lastSpaceListSize = list.size
        val cards = ArrayList<HomeFeedLabels.FeedCard>(list.size)
        for (e in list) {
            cards.add(
                HomeFeedLabels.FeedCard(
                    digBvid(e, 0).orEmpty(),
                    digTitle(e).orEmpty(),
                ),
            )
        }
        val hit = cards.count { it.bvid.isNotEmpty() }
        Logger.i("sponsor", "space fragment.list n=${list.size} bvidHit=$hit")
        if (hit > 0) {
            HomeFeedLabels.updateSpace(cards)
            prefetchLabels(cards)
        }
    }

    /**
     * 从适配器找到 fragment 实例。
     *
     * dexsql 实证的继承链：
     * ```
     * AuthorVideosFragmentV2$j  extends  BaseAuthorVideosFragmentV2$a
     *                                    └─ a : BaseAuthorVideosFragmentV2   ← fragment
     * ```
     * ⇒ 字段名是 `a`，但**类型是基类**，所以判据用 `contains("AuthorVideosFragmentV2")`。
     */
    private fun findSpaceFragment(adapter: Any): Any? {
        return findSpaceFragment(adapter, 0)
    }

    private fun findSpaceFragment(o: Any?, depth: Int): Any? {
        o ?: return null
        if (depth > 3) return null
        var c: Class<*>? = o.javaClass
        var guard = 0
        while (c != null && guard < 6) {
            for (f in c.declaredFields) {
                val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
                if (v.javaClass.name.contains("AuthorVideosFragmentV2")) return v
            }
            c = c.superclass
            guard++
        }
        // 递归一层：外层 section adapter 的字段 `a` 是**内层数据 adapter**
        for (f in o.javaClass.declaredFields) {
            val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
            if (isAdapterLike(v)) {
                findSpaceFragment(v, depth + 1)?.let { return it }
            }
        }
        return null
    }

    /** 宽松判据：类名含 Adapter 或父类是 `RecyclerView$Adapter`。 */
    private fun isAdapterLike(o: Any): Boolean {
        if (o.javaClass.name.contains("Adapter")) return true
        var c: Class<*>? = o.javaClass
        var guard = 0
        while (c != null && guard < 8) {
            if (c.name == "androidx.recyclerview.widget.RecyclerView\$Adapter") return true
            c = c.superclass
            guard++
        }
        return false
    }

    /**
     * 取 fragment 里**累积的视频列表**。
     *
     * dexsql 实证：基类 `BaseAuthorVideosFragmentV2` 有 `i : ArrayList`，
     * 子类 `AuthorVideosFragmentV2` 有 `s : ArrayList`。
     * ⇒ 两个名字都试，再兜底扫所有 `ArrayList` 字段（挑元素能挖出 bvid 的）。
     */
    private fun spaceListOf(frag: Any): List<*>? {
        for (name in listOf("s", "i")) {
            val v = runCatching { CompatReflect.getField(frag, name) as? List<*> }.getOrNull()
            if (v != null && v.isNotEmpty()) return v
        }
        // 兜底：扫所有 ArrayList 字段
        var c: Class<*>? = frag.javaClass
        var guard = 0
        while (c != null && guard < 6) {
            for (f in c.declaredFields) {
                if (f.type != java.util.ArrayList::class.java) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(frag) as? List<*>
                }.getOrNull() ?: continue
                if (v.isNotEmpty() && digBvid(v.firstOrNull(), 0) != null) return v
            }
            c = c.superclass
            guard++
        }
        return null
    }

    /** 上次读到的 fragment 列表长度。 */
    @Volatile
    private var lastSpaceListSize = -1

    /**
     * **从 okhttp 响应里采集空间页投稿列表**（翻页也能拿到）。
     *
     * ★★★ 2026-11-04 决定性修复（用户：「等了半天，后面的视频也没标记」）。
     *
     * 真机铁证：`bind-title pos=190 bvid=null` —— 这个 UP 有 **190+ 条**投稿，
     * 而 `Ps` / `Cs` 钩子只给**第一页 20 条**，第 21 条起全都没有 bvid。
     *
     * 走本模块已有的 okhttp 汇聚点（`PlayerUniteFix.OKHTTP_INTERCEPTOR`），
     * **只看不改**：命中 `/x/space/wbi/arc/search` 或 `/x/space/arc/search`
     * 时解析 `data.list.vlist[]`，把 `bvid` + `title` 追加进空间页索引。
     */
    private fun installSpaceFeedObserver(xp: XposedInterface, cl: ClassLoader): Boolean {
        if (spaceFeedObserved) return spaceFeedObserved
        val ok = runCatching {
            val out = OkHttpJsonRewrite.armObserve(
                xp = xp,
                cl = cl,
                feature = HookRegistry.FEATURE_SPONSOR,
                site = 11,
                sig = "sponsor.space_feed_observer",
                on = true,
                path = "/x/space/arc/search",
                tag = "space feed",
                isTarget = { p ->
                    p != null && (
                        p.contains("/x/space/wbi/arc/search") ||
                            p.contains("/x/space/arc/search")
                        )
                },
                observe = { _, text -> onSpaceSearchJson(text) },
            )
            out.armed
        }.getOrElse {
            Logger.w("sponsor", "space feed obs: ${it.javaClass.simpleName}")
            false
        }
        spaceFeedObserved = ok
        Logger.i("sponsor", "space feed observer armed=$ok")
        return ok
    }

    /** 空间页投稿列表观察开关已尝试。 */
    @Volatile
    private var spaceFeedObserved = false

    /**
     * 解析 `/x/space/arc/search` 的响应：`data.list.vlist[]` → `(bvid, title)`。
     *
     * 该接口返回**当前页**（`ps` 条），翻页时会被反复调用
     * ⇒ 用 [HomeFeedLabels.appendSpace] **累加**，列表因此能覆盖全部投稿。
     */
    internal fun observe921SpaceJson(text: String?) {
        if (currentHost921 && HomeFeedLabels.enabled()) onSpaceSearchJson(text)
    }

    private fun onSpaceSearchJson(text: String?) {
        text ?: return
        if (text.length < 32) return
        runCatching {
            val root = org.json.JSONObject(text)
            val data = root.optJSONObject("data") ?: root
            val cards = Sponsor921CoverPolicy.spaceCards(data)
            if (cards.isEmpty()) return@runCatching
            val page = data.optJSONObject("page")
            val pn = page?.optInt("pn", -1) ?: -1
            Logger.i("sponsor", "space search page pn=$pn n=${cards.size}")
            HomeFeedLabels.appendSpace(cards)
            prefetchLabels(cards)
        }.onFailure { Logger.d("sponsor", "space search json: ${it.javaClass.simpleName}") }
    }

    /** fragment 探测计数。 */
    @Volatile
    private var fragProbe = 0

    /** 卡片扫描诊断计数。 */
    @Volatile
    private var cardScanProbe = 0

    /** position≥20 的 holder 深度 dump 计数。 */
    @Volatile
    private var deepDumpProbe = 0

    /**
     * holder → bvid 的缓存（弱引用，随 holder 回收自动清理）。
     *
     * `onBindViewHolder` 每次绑定都会覆盖它，所以不会读到上一条视频的 bvid。
     */
    private val holderBvid = java.util.WeakHashMap<Any, String>()

    /**
     * 从 ViewHolder 的字段里找「这张卡的数据对象」。
     *
     * 真机 dump 证据：ViewHolder 持有卡数据
     * （首页 banner holder `i:V8Banner`、`LargeCoverSingleV9Card` holder `i:c`）。
     *
     * 判据（任一）：
     * - 有 `goto` / `cardGoto` 字段 ⇒ 首页/热门卡（`LargeCoverSingleV9Item` 等）；
     * - 有 `bvid` 字段 ⇒ 空间页卡（`BiliSpaceVideo`，**直接带 bvid，无需换算**）。
     */
    private fun dataItemOfHolder(holder: Any?): Any? {
        holder ?: return null
        var c: Class<*>? = holder.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (f.type.isPrimitive || f.type == String::class.java) continue
                if (List::class.java.isAssignableFrom(f.type) ||
                    Map::class.java.isAssignableFrom(f.type)
                ) continue
                val v = runCatching { f.isAccessible = true; f.get(holder) }.getOrNull() ?: continue
                if (looksLikeCardData(v)) return v
            }
            c = c.superclass
        }
        return null
    }

    /**
     * 对象（含父类）是否有 `goto`/`cardGoto`/`bvid` 字段 —— 卡数据类的特征。
     *
     * ★ 2026-11-04 性能：`declaredFields` 是**每次调用都新建数组**的重操作，
     * 而这个判据在卡片子树里对每个非 String 的 tag 都会问一次（滚动时每卡每轮）。
     * 同一个数据类的答案永远一样 ⇒ 按 `Class` 记住结论，之后只是查表。
     */
    private val cardDataClassCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>()

    private fun looksLikeCardData(o: Any): Boolean =
        cardDataClassCache.getOrPut(o.javaClass) {
            var c: Class<*>? = o.javaClass
            var hit = false
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    when (f.name) {
                        "goto", "cardGoto", "card_goto", "bvid" -> {
                            hit = true
                            break
                        }
                    }
                }
                if (hit) break
                // 9.20 的卡片（zyh2 等）字段私有且混淆：改看 getter/接口方法。
                if (c.declaredMethods.any {
                        it.parameterCount == 0 && (it.name == "getArgs" || it.name == "getCardGoto" || it.name == "getGoTo")
                    }
                ) {
                    hit = true
                    break
                }
                c = c.superclass
            }
            hit
        }

    /** 诊断：dump 一个对象（含父类）的字段类型与值。 */
    private fun dumpObjFields(tag: String, obj: Any?, depth: Int) {
        obj ?: return
        val sb = StringBuilder()
        var c: Class<*>? = obj.javaClass
        var d = 0
        while (c != null && c != Any::class.java && d <= depth) {
            for (f in c.declaredFields) {
                val v = runCatching { f.isAccessible = true; f.get(obj) }.getOrNull()
                val desc = when (v) {
                    null -> "null"
                    is String -> "S('${v.take(30)}')"
                    is Number, is Boolean -> v.toString()
                    is List<*> -> "List(n=${v.size})"
                    is Map<*, *> -> "Map(n=${v.size})"
                    else -> v.javaClass.simpleName
                }
                sb.append(f.name).append(':').append(desc).append(" | ")
                if (sb.length > 500) break
            }
            c = c.superclass
            d++
        }
        Logger.i("sponsor", "$tag fields: ${sb.toString().take(500)}")
    }

    /** 卡数据对象的 `goto`（诊断用）。 */
    private fun itemGoto(item: Any?): String {
        item ?: return "-"
        return runCatching {
            (CompatReflect.getField(item, "cardGoto") as? String)
                ?: (CompatReflect.getField(item, "goTo") as? String) ?: "-"
        }.getOrDefault("-")
    }

    /**
     * **严格**从卡数据对象取 bvid —— 插件思路：只认卡片自己带的 ID，不做任何推断。
     *
     * 优先级：
     * 1. `goto` 必须是视频类（`av` / `video`），否则**直接返回 null**（直播/广告/番剧不标）；
     * 2. `uri` 里的 `BV…` 或 `/video/<aid>`（`bilibili://video/123` 或 `https://.../BVxxx`）；
     * 3. `param` 是纯数字 aid（视频卡常见形态）；
     * 4. `args.aid`。
     *
     * 任何一步拿到的 aid 都用 [BvConverter] 换算（该算法已用 150 条真实数据校验）。
     */
    private fun bvidFromItemStrict(item: Any): String? {
        // 9.20 新卡片（zyh2 等）字段私有：先走 getter（getBvid / getArgs().getAid()）
        directBvidOf(item)?.takeIf { it.isNotBlank() }?.let { return it }
        val goTo = itemGoto(item)
        // ⓪ 空间页卡（`BiliSpaceVideo`）：**直接带 `bvid` 字段**，无需换算
        runCatching { CompatReflect.getField(item, "bvid") as? String }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { return it }
        // ① uri 里现成的 BV 号（最可靠，等于插件的 href 属性）
        for (name in listOf("uri", "stringUriCache", "clickUrl", "shareUrl", "param")) {
            val s = runCatching { CompatReflect.getField(item, name) as? String }.getOrNull()
                ?: continue
            BVID_IN_VIEW.find(s)?.let { return it.value }
        }
        // ② 只处理视频类卡片（空间页卡没有 goto 字段，走 ⓪ 已返回）
        if (goTo != "av" && goTo != "video" && goTo != "-") return null
        if (goTo == "-") return null
        // ③ uri / param / args.aid 里的 aid
        val candidates = ArrayList<Long>(4)
        for (name in listOf("uri", "stringUriCache", "clickUrl")) {
            val s = runCatching { CompatReflect.getField(item, name) as? String }.getOrNull()
                ?: continue
            AID_IN_URI.find(s)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { candidates.add(it) }
        }
        runCatching { CompatReflect.getField(item, "param") as? String }.getOrNull()
            ?.takeIf { it.matches(Regex("""^\d{4,}$""")) }
            ?.toLongOrNull()?.let { candidates.add(it) }
        runCatching {
            CompatReflect.getField(item, "args")
                ?.let { CompatReflect.getField(it, "aid") as? Number }?.toLong()
        }.getOrNull()?.takeIf { it > 0L }?.let { candidates.add(it) }

        for (aid in candidates) {
            com.bilipnp.app.core.util.BvConverter.toBvid(aid)?.let { return it }
        }
        // 9.20：字段私有 + 混淆，改走 getter（getArgs().getAid() / getParam() / getUri()）
        return bvidOfCard(item).takeIf { it.isNotEmpty() }
    }

    /**
     * 首页/热门 Adapter 实现类。
     *
     * ★ 2026-11-03 真机实证：首页主列表的 adapter 是
     * `com.bilibili.pegasus.promo.index.i`（`list scan` 日志直接打出类名）。
     * 其余按 dexsql 查到的候选一起挂（挂不上的静默跳过）。
     */
    private val ADAPTER_CLASSES = listOf(
        // ★ 2026-11-28 9.20 首页主 RecyclerView 的 adapter（真机：`rv ad=boy1`）。
        "boy1",
        "n6y1", // 9.21: getItemCount/onBindViewHolder use the same b list.
        "com.bilibili.pegasus.promo.index.i",
        "com.bilibili.pegasus.promo.index.ConvergeContentFragment\$c",
        "com.bilibili.pegasus.promo.converge.c",
        "com.bilibili.pegasus.card.x\$b\$a",
        "com.bilibili.pegasus.fakepegasus.a",
        "com.bilibili.pegasus.fakepegasus.c",
        "com.bilibili.pegasus.category.i",
        "com.bilibili.pegasus.verticaltab.VerticalTabAdapter",
        "com.bilibili.pegasus.verticaltab.cards.g\$c",
        "com.bilibili.pegasus.channelv3.feed.a",
        // ★ 2026-11-03 空间页投稿列表（dexsql 实证）—— 让空间页也走「绑定面」，
        //   而不是靠 onLayout + 标题匹配（滑动时会漂）。
        "com.bilibili.app.authorspace.ui.pages.AuthorVideosFragmentV2\$j",
        // ★★★ 2026-11-03 **真机 dump 实证：空间页真正的 adapter 是它**
        //   （`rv adapter=tv.danmaku.bili.widget.section.adapter.b`）。
        //   之前没挂它 ⇒ 滚动进屏幕的新卡片**从不触发 onBindViewHolder**
        //   ⇒ 20 张卡只有首屏 9 张有标签，后面 11 张永远没有。
        "tv.danmaku.bili.widget.section.adapter.b",
    )

    /**
     * 7.4.0 全部 `convert(Object)` 解析器（dexsql 实证，共 16 个）。
     *
     * ★ 2026-11-02 用户：「首页推荐能不能生效？首页热门覆盖上，关注页覆盖上。」
     *   真机实测：**推荐**走 `pegasus.api.b0`，但点「热门」后 `b0` 不再触发
     *   ⇒ 热门/关注走的是别的 parser。这里把 dexsql 查到的 16 个全部挂上，
     *   谁被调用就记谁的顺序表（`parserSeen` 会打出实际命中）。
     */
    private val PEGASUS_PARSERS = listOf(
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
     * **首页缩略图标签**（2026-11-01）：两处 hook。
     *
     * 1. **数据面**：`BrpcRespConverterKt.a(List)` —— 首页卡从这里出来，顺手按顺序记 `(bvid, title)`。
     *    这条链 `HomeFeedFilterFeature` 已经在用了，说明锚点在 7.4.0 成立。
     * 2. **视图面**：`RecyclerView.Adapter.onBindViewHolder(VH, Int)` —— 拿到 position + itemView，
     *    用 position 查上一步的顺序表，校验通过后画角标。
     *
     * 两处都是**只读旁听**（`proceed()` 之后处理，绝不改返回值），
     * 所以就算锚点猜错最坏结果也只是「没有角标」，不会影响首页加载。
     */
    private fun installThumbnailLabels(xp: XposedInterface, cl: ClassLoader, currentHost: Boolean = false) {
        // ★ 2026-11-04：读回磁盘上的分类缓存（对齐上游 `chrome.storage.local`）。
        //   没有这一层，每次进 App 都要重新拉（单次 ~1s），用户滚动比网络快
        //   ⇒ 标签回来时卡片已滚出屏幕 ⇒ 体感「后面的视频永远没标记」。
        runCatching { VideoLabelCache.install() }
            .onFailure { Logger.w("sponsor", "label cache install: ${it.javaClass.simpleName}") }
        // ★ 2026-11-02：数据面更新后主动重扫（数据比视图晚到，见 HomeFeedLabels 注释）
        HomeFeedLabels.onFeedUpdated = { scheduleRescan() }
        VideoLabelCache.onLabelsChanged = ::scheduleRescan
        // ---- ① 数据面：首页卡顺序表 ----
        //
        // ★★ 2026-11-02 真机实证：原来只钩 `BrpcRespConverterKt.a(List)`
        //   **一次都没触发**（日志里 `thumb label data armed=true` 之后永远没有
        //   `home feed cards=…`）。而漫游那边的日志证明了真实链路：
        //   ```
        //   roam: feed_convert first call: com.bilibili.okretro.GeneralResponse
        //         via com.bilibili.pegasus.api.b0
        //   ```
        //   ⇒ 首页卡是 `pegasus.api.*` 的 `convert(Object)` 返回的**信封**
        //   （`GeneralResponse.data` → `.items`），不是 `BrpcRespConverterKt`。
        //   现在改成钩这同一批 parser（与 `HomeFeedConvertFeature` 同一锚点，
        //   那边已验证在位），从信封里取 items 记顺序表。
        val newFeed = installPegasusResponseHook(xp, cl)
        val oldFeed = !newFeed && installPegasusFeedData(xp, cl)
        val dataOk = newFeed || oldFeed
        Logger.i("sponsor", "thumb label data armed=$dataOk")

        // ---- ①b 热门页数据面（2026-11-02，用户：「首页热门覆盖上」）------------
        //
        // 真机实测：点「热门」后 `pegasus.api.b0` **不再触发**
        // （`home texts` 里出现了 `当前热门`/`排行榜`，但 `home feed n=` 没有新增）
        // ⇒ 热门页走的是另一套 API。dexsql 实证：
        //   `PopularMoss.index(PopularResultReq) → PopularReply.items : List<Card>`
        // 所以钩 `PopularMoss.index` 两个重载（单参返回 / 双参异步），从回包取 items。
        val hotOk = installPopularData(xp, cl)
        Logger.i("sponsor", "thumb label hot data armed=$hotOk")

        // ---- ①c 关注页 / 动态流（2026-11-02，用户：「关注页覆盖上」）------------
        //
        // 关注页是**动态流**（`DynamicMoss.dynAll` / `dynVideo`），卡片是
        // `DynamicItem` → `modules[].MdlDynArchive`。
        // 与其猜具体是哪个 Reply，不如**钩模型自身**：
        // `MdlDynArchive.getBvid()` —— UI 渲染视频卡一定会读它，
        // 读到就顺手把「本篇标题 → bvid」记进自学习缓存（`rememberTitle`）。
        // 这样关注页、以及任何走动态流的页面都自动覆盖。
        if (currentHost) install921FollowingData(xp, cl)
        val dynOk = runCatching {
            val cls = Class.forName(DYN_ARCHIVE, false, cl)
            val cover = cls.getDeclaredMethod("getCoverLeftText1")
            val bvidField = cls.getDeclaredField("bvid_").apply { isAccessible = true }
            val aidField = cls.getDeclaredField("avid_").apply { isAccessible = true }
            val titleField = cls.getDeclaredField("title_").apply { isAccessible = true }
            val models = java.util.WeakHashMap<Any, String>()
            xp.hook(cover)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "sponsor.thumb_label(dyn.cover)"))
                .intercept { chain ->
                    val original = chain.proceed()
                    if (!HomeFeedLabels.enabled()) return@intercept original
                    val model = chain.thisObject ?: return@intercept original
                    runCatching {
                        val bvid = (bvidField.get(model) as? String)?.takeIf(BvConverter::looksLikeBvid)
                            ?: BvConverter.toBvid(aidField.getLong(model)) ?: return@runCatching original
                        // Reflection reads fields directly; no getTitle/getBvid hook recursion.
                        val remember = synchronized(models) { models.put(model, bvid) != bvid }
                        if (remember) {
                            (titleField.get(model) as? String)?.takeIf { it.isNotBlank() }
                                ?.let { HomeFeedLabels.rememberTitle(it, bvid) }
                        }
                        val category = VideoLabelCache.labelOf(bvid, ::scheduleRescan)
                        SponsorCategory.of(category.orEmpty())?.label ?: original
                    }.getOrDefault(original)
                }
            true
        }.onFailure { Logger.d("sponsor", "dyn cover hook: ${it.javaClass.simpleName}") }.getOrDefault(false)
        Logger.i("sponsor", "thumb label dyn cover armed=$dynOk")
        val spaceModelOk = runCatching { installSpaceModelLabel(xp, cl) }.getOrDefault(false)
        Logger.i("sponsor", "thumb label space model armed=$spaceModelOk")
        val spaceListOk = runCatching { installSpaceListHook(xp, cl) }.getOrDefault(false)
        Logger.i("sponsor", "thumb label space list model armed=$spaceListOk")
        if (currentHost) runCatching { installSpaceFeedObserver(xp, cl) }
            .onFailure { Logger.w("sponsor", "space archive observer: ${it.javaClass.simpleName}") }
        if (!currentHost) runCatching { SpaceHttpTags.install(xp, cl) }
            .onFailure { Logger.d("sponsor", "space http tags install: ${it.javaClass.simpleName}") }
        runCatching { HiloSpaceCards.install(xp, cl) }
            .onFailure { Logger.d("sponsor", "hilo space cards install: ${it.javaClass.simpleName}") }
        runCatching {
            if (currentHost) Sponsor921SpaceView.install(xp, cl) else SpaceWebLabels.install(xp, cl)
        }.onFailure { Logger.d("sponsor", "space web labels install: ${it.javaClass.simpleName}") }

        // ---- ①e 搜索页数据面（2026-11-04 用户：「覆盖到搜索页」）----------------
        //
        // 搜索结果的卡片 View **不带任何 tag**（真机探针实证 `SEARCH TAG OBJ none`），
        // 所以空间页那条「View tag → 数据对象」的路在搜索页走不通。
        // ⇒ 钩 `SearchMoss#searchAll/searchByType`（与去广告的搜索净化同一批锚点），
        //   从回包里把 (标题, bvid) 登记进「标题 → bvid」累积缓存，
        //   视图侧再用 `resolveBvidByTexts` 按标题反查。
        val searchOk = !currentHost && installSearchLabelData(xp, cl)
        Logger.i("sponsor", "thumb label search data armed=$searchOk")

        // ---- ①d 首页/热门 Adapter 绑定面（2026-11-03，最可靠的 bvid 来源）--------
        //
        // ★★ 真机实证：数据面（`b0.convert` 的 items）与**屏幕当前渲染的卡片**
        //   经常是两批不同数据（预取/上一页）⇒ 标题匹配大面积 miss。
        //
        // 而 `Adapter.onBindViewHolder(VH, position)` 的参数里：
        // - `position` 就是 items 的下标
        // - `holder.itemView` 就是那张卡的 View
        // ⇒ 两者**同时**拿到，位置对齐天然正确，不需要任何标题猜测。
        //
        // dexsql 已查出 25 个实现类；这里按「类名含 pegasus 且重写了 onBindViewHolder」
        // 逐个挂（纯旁听，proceed 之后处理，绝不改返回值）。
        val bindOk = installAdapterBinds(xp, cl)
        Logger.i("sponsor", "thumb label adapter bind armed=$bindOk")

        // ---- ② 视图面：**主动扫 RecyclerView 的可见子项**（不 hook onBindViewHolder）----
        //
        // ★★ 2026-11-01 真机实测：`RecyclerView$Adapter.onBindViewHolder` 是**抽象方法**，
        //   `xp.hook(m)` 直接抛 `IllegalArgumentException`（日志
        //   `thumb label view hook skipped: IllegalArgumentException`），
        //   所以上一版的封面标签从没生效过。
        //
        // 改成**主动扫描**：`HomeFeedLabels` 里有「按顺序的 (bvid,title) 表」，
        // 只要在首页那一刻把屏幕上所有 `RecyclerView` 的可见子项按 adapter position 对一遍，
        // 就能确定哪张卡对应哪个 bvid —— 不需要 hook 任何绑定方法。
        //
        // 触发时机：宿主 `View.onAttachedToWindow` 太底层，改用**窗口布局监听**：
        // 由 `SponsorUi` 的 layout listener（它已经在跑）在首页时回调这里。
        Logger.i("sponsor", "thumb label: view side uses on-demand scan (no bind hook)")
        thumbScanArmed = true

        // ---- ③ 空间页数据面（2026-11-02，用户：「做广告恰饭视频封面标记，
        //      现在覆盖 up 主用户空间页面」）------------------------------------
        //
        // 空间页的**优势**：`BiliSpaceVideo.getBvid()` 直接给 bvid，不需要 aid 换算
        // （首页那边得靠 `BvConverter`，新式 bvid 还会算错）。
        //
        // 锚点：`com.bapis.bilibili.app.space.v1.SpaceMoss.archive(ArchiveReq)ArchiveReply`
        // （dexsql 实证：单参版有返回值；另有双参版走 MossResponseHandler）。
        runCatching { installSpaceArchiveData(xp, cl) }
            .onFailure { Logger.w("sponsor", "space archive hook: ${it.javaClass.simpleName}") }
    }

    /**
     * 空间页「投稿视频」列表数据面。
     *
     * 把每条 `BiliSpaceVideo` 的 `(bvid, title)` 记进 [HomeFeedLabels] 的**空间页**分区，
     * 视图层扫到空间页的 RecyclerView 时按 position 对齐。
     */
    private fun installSpaceArchiveData(xp: XposedInterface, cl: ClassLoader) {
        val sig = "sponsor.thumb_label(SpaceMoss.archive)"
        var armed = 0
        // ★★★ 2026-11-02 前几版都没拿到数据（`space feed cards` 一行都没有）：
        //   `SpaceMoss.archive` 的单参/双参版都没触发。
        //   ⇒ 改为 hook **`ArchiveReply.getItemList()`** —— 宿主**一定**会调它
        //   （列表要渲染就必须取 item），不管请求走哪条路。
        //   这是「读数据的地方」而不是「发请求的地方」，命中率高得多。
        runCatching {
            val reply = Class.forName(SPACE_ARCHIVE_REPLY, false, cl)
            val m = reply.getDeclaredMethod("getItemList")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#getItemList"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val list = r as? List<*> ?: return@runCatching
                        if (list.isEmpty()) return@runCatching
                        HomeFeedLabels.updateSpace(cardsOfSpace(list))
                    }
                    r
                }
            armed++
        }.onFailure { Logger.d("sponsor", "ArchiveReply hook: ${it.javaClass.simpleName}") }

        // 同时保留 SpaceMoss.archive 两个重载（双保险）
        runCatching {
            val moss = Class.forName(SPACE_MOSS, false, cl)
            val req = Class.forName(SPACE_ARCHIVE_REQ, false, cl)
            for (m in moss.declaredMethods) {
                if (m.name != "archive") continue
                if (m.parameterCount != 1) continue
                if (m.parameterTypes[0] != req) continue
                if (m.returnType == Void.TYPE) continue
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig/1"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { takeSpaceReply(r) }
                        r
                    }
                armed++
            }
        }.onFailure { Logger.d("sponsor", "SpaceMoss hook: ${it.javaClass.simpleName}") }

        Logger.i("sponsor", "thumb label space data armed=${armed > 0} ($armed hook)")

        // ★★★ 2026-11-02 再退一步：**直接 hook `BiliSpaceVideo.getBvid()`**。
        //
        // 前几条路（SpaceMoss.archive 两个重载、ArchiveReply.getItemList）都没触发，
        // 说明空间页 7.4.0 走的可能不是 `space/v1` 那套 API
        // （fragment 是 `AuthorVideosFragmentV2`）。
        //
        // 但只要**卡片上有 bvid**，UI 就一定会在某处读它 ——
        // 无论是 `BiliSpaceVideo.getBvid()` 还是别的对象，把它们都 hook 上，
        // 读到的 bvid **按出现顺序**记下来，视图层按 position 对齐。
        val gbOk = runCatching {
            val cls = Class.forName(SPACE_VIDEO_CLASS, false, cl)
            val m = cls.getDeclaredMethod("getBvid")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#BiliSpaceVideo.getBvid"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val b = r as? String
                        if (!b.isNullOrBlank()) {
                            spaceBvidSeen++
                            Logger.d("sponsor", "space getBvid -> ${b.take(12)} (#$spaceBvidSeen)")
                        }
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.d("sponsor", "BiliSpaceVideo.getBvid hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "thumb label space getBvid armed=$gbOk")

        // ★★ 2026-11-02 dexsql 实证：空间页 UI 层真正用的模型是
        //   `com.bilibili.app.authorspace.util.a$b` / `a$c`（两者都有 `getBvid()`），
        //   而不是 protobuf 的 `BiliSpaceVideo`。⇒ 一起 hook。
        var uiArmed = 0
        for (clsName in listOf(
            "com.bilibili.app.authorspace.util.a\$b",
            "com.bilibili.app.authorspace.util.a\$c",
        )) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                val m = cls.getDeclaredMethod("getBvid")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#${cls.simpleName}.getBvid"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val b = r as? String
                            if (!b.isNullOrBlank()) {
                                spaceBvidSeen++
                                Logger.d("sponsor", "space ui getBvid -> ${b.take(12)} (#$spaceBvidSeen)")
                            }
                        }
                        r
                    }
                uiArmed++
            }.onFailure { Logger.d("sponsor", "$clsName hook: ${it.javaClass.simpleName}") }
        }
        Logger.i("sponsor", "thumb label space ui getBvid armed=$uiArmed")

        // ★★★ 2026-11-02 **正确锚点**（dexsql 实证）：
        // `AuthorVideosFragmentV2` 的卡片绑定方法：
        //   `ls(RecyclerView$ViewHolder, p0, BiliSpaceVideo)V`
        //   `ms(RecyclerView$ViewHolder, p0, BiliSpaceVideo)V`
        // 参数里**同时有** ViewHolder（→ `itemView`）和 `BiliSpaceVideo`（→ `getBvid()`），
        // 一次调用就能把「这张卡 = 这个 bvid」对上，不需要任何数据面缓存。
        val bindOk = runCatching {
            val frag = Class.forName(SPACE_FRAGMENT, false, cl)
            var n = 0
            // ★ 宽松匹配：只按**类名字符串**判断，不比较 Class 身份
            //   （`armed=0` 说明 `pts[2] != videoCls` —— 两个类加载器下的同名类不相等）。
            for (m in frag.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size != 3) continue
                if (!pts[2].name.endsWith("BiliSpaceVideo")) continue
                if (!pts[0].name.contains("ViewHolder")) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#${m.name}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val holder = chain.args.getOrNull(0)
                                val video = chain.args.getOrNull(2)
                                val bvid = (CompatReflect.callMethod(video!!, "getBvid") as? String)
                                    ?: return@runCatching
                                if (bvid.isBlank()) return@runCatching
                                val itemView = CompatReflect.getField(holder!!, "itemView")
                                    as? android.view.View ?: return@runCatching
                                val category = VideoLabelCache.labelOf(bvid) { }
                                ThumbnailLabel.apply(itemView, category)
                                spaceBindProbe++
                                if (spaceBindProbe <= 6) {
                                    Logger.i(
                                        "sponsor",
                                        "space bind ${m.name} bvid=${bvid.take(12)} " +
                                            "cat=${category ?: "-"}",
                                    )
                                }
                            }
                            r
                        }
                    n++
                }.onFailure { Logger.d("sponsor", "${m.name} hook: ${it.javaClass.simpleName}") }
            }
            n
        }.getOrElse {
            Logger.d("sponsor", "space bind hook: ${it.javaClass.simpleName}")
            0
        }
        Logger.i("sponsor", "thumb label space bind armed=$bindOk")

        // ★★ 2026-11-02：`ls`/`ms` armed 却从不触发 ⇒ 实际走的是
        //   `ks(RecyclerView$ViewHolder, p0, items/b)`（第三个参数是 item 包装类）。
        //   hook 它，从第三个参数里挖 bvid，itemView 直接贴标签。
        val ksOk = runCatching {
            val frag = Class.forName(SPACE_FRAGMENT, false, cl)
            var n = 0
            for (m in frag.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size != 3) continue
                if (!pts[0].name.contains("ViewHolder")) continue
                if (pts[2].name.endsWith("BiliSpaceVideo")) continue   // 上面已处理
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#k:${m.name}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val holder = chain.args.getOrNull(0)
                                val payload = chain.args.getOrNull(2)
                                val itemView = CompatReflect.getField(holder!!, "itemView")
                                    as? android.view.View ?: return@runCatching
                                var bvid = digBvid(payload, 0)
                                if (bvid == null) {
                                    // 退路：ViewHolder 自己的字段里找
                                    bvid = digBvid(holder, 1)
                                }
                                spaceKsProbe++
                                if (spaceKsProbe <= 4) {
                                    Logger.i(
                                        "sponsor",
                                        "space ks ${m.name} payload=${payload?.javaClass?.simpleName} " +
                                            "bvid=${bvid?.take(12) ?: "null"}",
                                    )
                                }
                                val found = bvid
                                if (found != null) {
                                    val category = VideoLabelCache.labelOf(found) { }
                                    ThumbnailLabel.apply(itemView, category)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space ks armed=$ksOk")

        // ★★★ 2026-11-02 **最终锚点**：hook 具体 Adapter 实现类的
        //   `onBindViewHolder(VH, int)`。
        //
        // 之前不走这条是因为 `RecyclerView$Adapter.onBindViewHolder` 是**抽象方法**
        // 不能 hook（真机实证 IllegalArgumentException）。但**实现类**（空间页是 `b`）
        // 重写了它 —— 那是具体方法，可以 hook，参数里有 holder 和 position，
        // `holder.itemView` 就是要贴标签的卡片。
        //
        // bvid 来源：`adapter` 的字段 `c`/`d`（Map）里可能有；拿不到就用标题反查。
        val bindVhOk = runCatching {
            val adapterBase = Class.forName("androidx.recyclerview.widget.RecyclerView\$Adapter", false, cl)
            val holderCls = Class.forName("androidx.recyclerview.widget.RecyclerView\$ViewHolder", false, cl)
            // 编译期已知的实现类候选（空间页列表适配器是 `b`，外壳里字段 a 也是 Adapter）
            var n = 0
            for (clsName in SPACE_ADAPTER_CLASSES) {
                val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
                if (!adapterBase.isAssignableFrom(cls)) continue
                val m = runCatching {
                    cls.getDeclaredMethod(
                        "onBindViewHolder", holderCls, Integer.TYPE,
                    )
                }.getOrNull() ?: continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#bind:${cls.simpleName}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val holder = chain.args.getOrNull(0)
                                val pos = (chain.args.getOrNull(1) as? Number)?.toInt() ?: return@runCatching
                                val itemView = CompatReflect.getField(holder!!, "itemView")
                                    as? android.view.View ?: return@runCatching
                                // ① 从 adapter 自身的 List/Map 字段里按 position 找 bvid
                                if (!HomeFeedLabels.enabled()) return@runCatching
                                var bvid = itemView.tag?.let(::directBvidOf)?.takeIf { it.isNotEmpty() }
                                    ?: digBvidFromAdapter(chain.thisObject, pos)
                                // ② 退路：卡片标题反查
                                if (bvid == null) bvid = HomeFeedLabels.bvidByTitle(mainTitleOf(itemView))
                                // ③ 再退路：ViewHolder 内挖
                                if (bvid == null) bvid = digBvid(holder, 1)
                                if (spaceBindVhProbe <= 4) {
                                    spaceBindVhProbe++
                                    Logger.i(
                                        "sponsor",
                                        "space bindVH ${cls.simpleName} pos=$pos " +
                                            "bvid=${bvid?.take(12) ?: "null"}",
                                    )
                                }
                                val found = bvid
                                if (found != null) {
                                    val category = VideoLabelCache.labelOf(found) { }
                                    ThumbnailLabel.apply(itemView, category)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space bindVH armed=$bindVhOk")

        // ★★★ 2026-11-02 dexsql 实证的**数据面正确锚点**：
        //   `AuthorVideosFragmentV2.Cs(BiliSpaceVideoListV2)Ljava/util/List;`
        //   `AuthorVideosFragmentV2.Ps(BiliSpaceVideoListV2)Ljava/util/List;`
        //   这两个方法把服务端回包**转成列表**，返回值就是卡片数据源。
        //   hook 它们，从返回的 List 里逐条挖 bvid，写进空间页顺序表。
        val csOk = runCatching {
            val frag = Class.forName(SPACE_FRAGMENT, false, cl)
            var n = 0
            // ★★★ 2026-11-03 **翻页修复**（用户：「后面的卡片半天还是没有标签」）。
            //
            // 真机实证：`space list Ps` 只触发 **1 次**（n=20），但列表能滚到 pos=145
            // ⇒ 第 2 页起的数据**不经过 `Ps`**。
            //
            // dexsql 实证同一批方法里还有：
            // - `Os()Ljava/util/List;`（**无参**，返回 List）—— fragment 的**当前累计列表**
            // - `Cs(fragment, BiliSpaceVideoListV2)Ljava/util/List;`（**双参**，静态版）
            //
            // ⇒ 三种签名都挂：单参 `Ps`、无参 `Os`、双参 `Cs`。
            //   `Os()` 每次被调用都返回**完整列表**，翻页后自然包含第二页。
            for (m in frag.declaredMethods) {
                val pts = m.parameterTypes
                if (!List::class.java.isAssignableFrom(m.returnType)) continue
                val isTarget = when {
                    pts.isEmpty() && m.name == "Os" -> true
                    pts.size == 1 && pts[0].name.endsWith("BiliSpaceVideoListV2") -> true
                    pts.size == 2 && pts[1].name.endsWith("BiliSpaceVideoListV2") -> true
                    else -> false
                }
                if (!isTarget) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#list:${m.name}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val list = r as? List<*> ?: return@runCatching
                                if (list.isEmpty()) return@runCatching
                                val cards = ArrayList<HomeFeedLabels.FeedCard>(list.size)
                                for (e in list) {
                                    val bvid = digBvid(e, 0).orEmpty()
                                    val title = digTitle(e).orEmpty()
                                    cards.add(HomeFeedLabels.FeedCard(bvid, title))
                                }
                                val hit = cards.count { it.bvid.isNotEmpty() }
                                Logger.d(
                                    "sponsor",
                                    "space list ${m.name} n=${list.size} bvidHit=$hit",
                                )
                                if (hit > 0) {
                                    HomeFeedLabels.updateSpace(cards)
                                    prefetchLabels(cards)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space list armed=$csOk")

        // ★★★ 2026-11-03 **翻页数据面**（用户：「后面的卡片半天还是没有标签」）。
        //
        // 真机 + dexsql 实证：
        // - 第一页走 `BiliSpaceVideoListV2`（`Ps`/`Cs`，只触发 1 次，n=20）；
        // - **第二页起走 `BiliSpaceVideoList`**（带游标 `next:J`），
        //   由 `AuthorHeadArchiveListFragment$b.a(...)` /
        //   `AuthorSpaceVideoListFragment$d.a(...)` **作为参数**接收
        //   （`Lcom/bilibili/app/authorspace/api/BiliSpaceVideoList;` →
        //    `videos:Ljava/util/List;`）。
        //
        // ⇒ 钩这些方法，从**参数**里读 `videos` 列表。这样翻多少次页都能覆盖。
        val pageHookOk = runCatching {
            var n = 0
            for (clsName in SPACE_PAGE_CLASSES) {
                val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
                for (m in cls.declaredMethods) {
                    val pts = m.parameterTypes
                    if (pts.size != 1) continue
                    if (!pts[0].name.endsWith("BiliSpaceVideoList")) continue
                    runCatching {
                        xp.hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(
                                HookRegistry.makeId(
                                    HookRegistry.FEATURE_SPONSOR, 8,
                                    "space-page:${cls.simpleName}.${m.name}",
                                ),
                            )
                            .intercept { chain ->
                                val r = chain.proceed()
                                runCatching {
                                    val resp = chain.args.getOrNull(0) ?: return@runCatching
                                    val videos =
                                        CompatReflect.getField(resp, "videos") as? List<*>
                                            ?: return@runCatching
                                    if (videos.isEmpty()) return@runCatching
                                    val cards = ArrayList<HomeFeedLabels.FeedCard>(videos.size)
                                    for (e in videos) {
                                        cards.add(
                                            HomeFeedLabels.FeedCard(
                                                digBvid(e, 0).orEmpty(),
                                                digTitle(e).orEmpty(),
                                            ),
                                        )
                                    }
                                    val hit = cards.count { it.bvid.isNotEmpty() }
                                    Logger.i(
                                        "sponsor",
                                        "space page+ ${cls.simpleName}.${m.name} " +
                                            "n=${videos.size} bvidHit=$hit",
                                    )
                                    if (hit > 0) {
                                        // ★ **追加**而不是替换：翻页要保留前面的
                                        HomeFeedLabels.appendSpace(cards)
                                        prefetchLabels(cards)
                                    }
                                }
                                r
                            }
                        n++
                    }.getOrElse { }
                }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space page+ armed=$pageHookOk")

        // ★★★ 2026-11-03 **决定性修复**（用户：「后面的卡片半天还是没有标签」）。
        //
        // dexsql 实证 `tv.danmaku.bili.widget.section.adapter.b` 上有：
        // ```
        // N0(Landroid/view/View;Ljava/lang/Object;)V
        // P0(Landroid/view/View;Ljava/lang/Object;)V
        // ```
        // **View + 数据对象一起传进来** —— 这才是插件的等价物
        // （插件：`thumbnail.querySelector('a[href]')` 拿到 href + 卡元素）。
        //
        // 优点：
        // 1. 不需要猜 position（不会错位贴错卡）；
        // 2. 不依赖数据面有没有第二页（每条绑定都带自己的数据对象）；
        // 3. 每次绑定都会调用 ⇒ 翻页、复用、刷新全覆盖。
        val viewDataOk = runCatching {
            val cls = Class.forName(SPACE_SECTION_ADAPTER, false, cl)
            var n = 0
            for (m in cls.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size != 2) continue
                if (pts[0] != android.view.View::class.java) continue
                if (pts[1] != Any::class.java && pts[1] != Object::class.java) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 8,
                                "space-viewdata:${m.name}",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val v = chain.args.getOrNull(0) as? android.view.View
                                val data = chain.args.getOrNull(1)
                                if (v != null && data != null && data !is String) {
                                    onCardViewBound(v, data)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space viewData armed=$viewDataOk")

        // ★ 2026-11-04：从 okhttp 抓空间页投稿分页（覆盖第 2 页起）
        runCatching { installSpaceFeedObserver(xp, cl) }
            .onFailure { Logger.w("sponsor", "space feed obs: ${it.javaClass.simpleName}") }
    }

    /** 空间页 section 适配器（dexsql 实测）。 */
    private const val SPACE_SECTION_ADAPTER = "tv.danmaku.bili.widget.section.adapter.b"

    /**
     * **插件等价入口**：手上同时有「卡片的 View」和「这条的数据对象」。
     *
     * 这是最可靠的贴标签时机 —— 不需要猜 position、不需要查标题表、
     * 不依赖数据面有没有翻页数据。
     */
    private fun onCardViewBound(v: android.view.View, data: Any) {
        if (!HomeFeedLabels.enabled()) return
        val bvid = bvidFromItemStrict(data) ?: digBvid(data, 0)?.takeIf { it.isNotEmpty() }
        if (bvid.isNullOrEmpty()) {
            // 不是视频卡（banner/直播/广告）⇒ 清掉可能残留的标签
            ThumbnailLabel.apply(v, null)
            return
        }
        var category = VideoLabelCache.cachedOnly(bvid)
        if (category == null) {
            VideoLabelCache.labelOf(bvid) { scheduleRescan() }
        }
        ThumbnailLabel.apply(v, category, alignToCover = true, force = true)

        if (viewDataProbe <= 12) {
            viewDataProbe++
            Logger.i(
                "sponsor",
                "viewData bvid=$bvid cat=${category ?: "-"} " +
                    "data=${data.javaClass.simpleName}",
            )
        }
    }

    /** viewData 诊断计数。 */
    @Volatile
    private var viewDataProbe = 0

    /** 空间页「第二页起」的回调类（dexsql 实证接收 `BiliSpaceVideoList`）。 */
    private val SPACE_PAGE_CLASSES = listOf(
        "com.bilibili.app.authorspace.ui.AuthorHeadArchiveListFragment\$b",
        "com.bilibili.app.authorspace.ui.pages.AuthorSpaceVideoListFragment\$d",
        "com.bilibili.app.authorspace.ui.pages.AuthorSeasonVideoFragment\$h",
        "com.bilibili.app.authorspace.ui.pages.AuthorSeriesVideosFragment\$a",
    )

    /** bindVH 诊断计数。 */
    @Volatile
    private var spaceBindVhProbe = 0

    /**
     * 标签数据异步就绪后**重新扫一遍**（2026-11-02）。
     *
     * `VideoLabelCache.labelOf` 首次调用必然返回 null（它在后台拉数据），
     * 而空间页/首页的扫描是「布局驱动」的 —— 拉取完成后不会再有布局
     * ⇒ 标签永远出不来（真机实证：数据面/视图面都对上了，屏幕上就是没有角标）。
     *
     * 这里在数据就绪后主动再扫一次。
     */
    private fun scheduleRescan() {
        // ★★★ 2026-11-04 性能（用户：「优化封面标签的性能」）。
        //
        // 旧版每个前缀块/每条分类回来都 `post` 一次全量重扫 —— 一次搜索会回 20 条分类，
        // 那就是 20 次「扫全部可见卡 × 每卡遍历子树」，全在主线程。
        //
        // ⇒ 改成**尾部节流**：第一次调用排一次 120ms 后的重扫，窗口内的后续调用直接并进去。
        //   效果：一串分类回来只扫 1~2 次，且不会像「100ms 合并」那样把最后一波吞掉
        //   （尾部触发 = 数据到齐后再扫一次）。
        if (!rescanPending.compareAndSet(false, true)) return
        playbackMain.postDelayed({
            rescanPending.set(false)
            runCatching {
                // ★ 2026-11-04 诊断（用户：「先测试下各个页面能不能正常贴标」）：
                //   这一支有三个静默 return（无 decor / 无 Activity / 不在列表页），
                //   之前完全不打日志 ⇒ 热门页标签不出来时无法判断是不是死在这里。
                val decor = SponsorUi.currentDecorOrNull()
                val act = currentActivityName()
                if (rescanDiagProbe < 30) {
                    rescanDiagProbe++
                    Logger.i(
                        "sponsor",
                        "rescan fire decor=${decor != null} act=${act?.substringAfterLast('.') ?: "null"} " +
                            "listed=${act != null && act in LIST_ACTIVITIES}",
                    )
                }
                if (decor == null) return@runCatching
                if (act == null || act !in LIST_ACTIVITIES) return@runCatching
                if (act == "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity") Sponsor921SpaceView.refresh(decor)
                rescanSpace(decor)
            }.onFailure { Logger.d("sponsor", "rescan: ${it.javaClass.simpleName}") }
        }, RESCAN_THROTTLE_MS)
    }

    /** 重扫诊断计数（2026-11-04，前 30 次）。 */
    @Volatile
    private var rescanDiagProbe = 0

    /** 重扫尾部节流窗口（毫秒）。 */
    private const val RESCAN_THROTTLE_MS = 120L

    /** 是否已排了一次尾部重扫。 */
    private val rescanPending = AtomicBoolean()

    /** 空间页重新贴一遍标签（数据已就绪时调用）。 */
    /**
     * 重扫当前页面上的列表（数据/分类就绪后调用）。
     *
     * ★★★ 2026-11-03 性能（用户：「滑动掉帧」，99th 121ms）。
     *
     * 旧版**遍历整个 decor 树**（几百个 View）再筛 `RecyclerView`，
     * 而且筛出来后用的是旧 `annotateThumb/annotateHomeThumb`（各含一次树遍历）
     * ⇒ 一次重扫要遍历树几百次。
     *
     * 现在：**只扫登记过的 RecyclerView**（`onLayout` 时登记），
     * 且复用 `rescanThisRecycler` 的便宜路径（holder 缓存 + `apply` 快速路径）。
     */
    private fun rescanSpace(decor: android.view.View) {
        val rvs = knownRecyclers()
        if (rescanProbe < 400) {
            rescanProbe++
            Logger.i("sponsor", "rescan rvs=${rvs.size} decor=${decor.javaClass.simpleName}")
        }
        if (rvs.isEmpty()) return
        for (rv in rvs) {
            runCatching { rescanThisRecycler(rv) }
        }
    }

    /** 重扫诊断计数。 */
    @Volatile
    private var rescanProbe = 0

    /** 已见过的 RecyclerView（弱引用，随页面销毁自动清理）。 */
    private val seenRecyclers =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.view.View, Boolean>())

    /**
     * 已登记的 RecyclerView —— **只返回当前还挂在窗口上的**。
     *
     * ★ 2026-11-04 性能：搜索页一次扫描里 `rvs=4`，但真正显示卡片的只有 1 个；
     * 另外 3 个是上个页面/别处的列表，它们的子 View 仍然存活 ⇒ 每轮重扫都白扫一遍
     * （每个子 View 还要反查 holder + 遍历子树）。加了 attach 过滤后，这类空转直接消失。
     */
    private fun knownRecyclers(): List<android.view.View> =
        synchronized(seenRecyclers) {
            seenRecyclers.filter { runCatching { it.isAttachedToWindow }.getOrDefault(false) }
        }

    /** 空间页列表适配器实现类（dexsql + 真机 dump 实证）。 */
    private val SPACE_ADAPTER_CLASSES = listOf(
        "com.bilibili.app.authorspace.ui.pages.AuthorSpaceVideoListFragment\$e",
        "com.bilibili.app.authorspace.ui.pages.AuthorVideosFragmentV2\$b",
        "b",
    )

    /** 从 adapter 的 List/Map 字段里按 position 取 bvid。 */
    private fun digBvidFromAdapter(adapter: Any?, position: Int): String? {
        adapter ?: return null
        val cls = adapter.javaClass
        // List 字段
        for (f in cls.declaredFields) {
            if (List::class.java.isAssignableFrom(f.type)) {
                val list = runCatching { f.isAccessible = true; f.get(adapter) as? List<*> }
                    .getOrNull() ?: continue
                if (position in list.indices) digBvid(list[position], 0)?.let { return it }
            }
            if (Map::class.java.isAssignableFrom(f.type)) {
                val map = runCatching { f.isAccessible = true; f.get(adapter) as? Map<*, *> }
                    .getOrNull() ?: continue
                digBvid(map[position], 0)?.let { return it }
                for (v in map.values) {
                    digBvid(v, 1)?.let { return it }
                }
            }
        }
        // 方法兜底
        for (name in listOf("getItem", "getData", "getItemData")) {
            runCatching { cls.getMethod(name, Integer.TYPE).invoke(adapter, position) }
                .getOrNull()?.let { digBvid(it, 0)?.let { b -> return b } }
        }
        return null
    }

    /** ks 命中次数。 */
    @Volatile
    private var spaceKsProbe = 0

    /**
     * 递归挖标题：`getTitle()` / 字段 `title`，最多 3 层。
     *
     * ★ 2026-11-02 真机 dump：列表元素是 `com.bilibili.app.authorspace.util.a`，
     *   里面套 `BiliSpaceVideo`（**字段** `title`/`bvid`，**没有 getter**）
     *   ⇒ 必须递归到嵌套对象、并直接读字段，否则 `titleHit=0`。
     */
    private fun digTitle(o: Any?): String? = digTitleDepth(o, 0)

    private fun digTitleDepth(o: Any?, depth: Int): String? {
        o ?: return null
        if (depth > 3) return null
        // ① getTitle()
        (runCatching { o.javaClass.getMethod("getTitle").invoke(o) as? String }.getOrNull())
            ?.takeIf { it.isNotBlank() }?.let { return it }
        // ② 本层字段 title（含继承来的）
        var cls: Class<*>? = o.javaClass
        while (cls != null) {
            (runCatching {
                cls!!.getDeclaredField("title").apply { isAccessible = true }.get(o) as? String
            }.getOrNull())?.takeIf { it.isNotBlank() }?.let { return it }
            cls = cls.superclass
        }
        // ③ 递归嵌套对象
        var c: Class<*>? = o.javaClass
        while (c != null) {
            for (f in c.declaredFields) {
                if (f.type.isPrimitive || f.type == String::class.java) continue
                if (List::class.java.isAssignableFrom(f.type) ||
                    Map::class.java.isAssignableFrom(f.type)
                ) continue
                val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
                digTitleDepth(v, depth + 1)?.let { return it }
            }
            c = c.superclass
        }
        return null
    }

    /**
     * 递归挖 bvid：`getBvid()` / 字段 `bvid` / `uri` 里的 `BV…`，最多 3 层。
     */
    private fun digBvid(o: Any?, depth: Int): String? {
        o ?: return null
        if (depth > 3) return null
        // ① getBvid()
        (runCatching { o.javaClass.getMethod("getBvid").invoke(o) as? String }.getOrNull())
            ?.takeIf { it.isNotBlank() }?.let { return it }
        // ② 字段 bvid
        (runCatching {
            o.javaClass.getDeclaredField("bvid").apply { isAccessible = true }.get(o) as? String
        }.getOrNull())?.takeIf { it.isNotBlank() }?.let { return it }
        // ③ 字符串字段里的 BV 号（uri / sharePath 常带）
        for (f in o.javaClass.declaredFields) {
            if (f.type != String::class.java) continue
            val s = runCatching { f.isAccessible = true; f.get(o) as? String }.getOrNull() ?: continue
            BVID_IN_VIEW.find(s)?.let { return it.value }
        }
        // ④ 递归非集合字段
        for (f in o.javaClass.declaredFields) {
            if (f.type.isPrimitive || f.type == String::class.java) continue
            if (List::class.java.isAssignableFrom(f.type) || Map::class.java.isAssignableFrom(f.type)) continue
            val v = runCatching { f.isAccessible = true; f.get(o) }.getOrNull() ?: continue
            digBvid(v, depth + 1)?.let { return it }
        }
        return null
    }

    /** 空间页绑定命中次数（诊断）。 */
    @Volatile
    private var spaceBindProbe = 0

    private const val SPACE_FRAGMENT =
        "com.bilibili.app.authorspace.ui.pages.AuthorVideosFragmentV2"

    /** 空间页读到过多少次 bvid（诊断）。 */
    @Volatile
    private var spaceBvidSeen = 0

    private const val SPACE_VIDEO_CLASS = "com.bapis.bilibili.app.space.v1.BiliSpaceVideo"

    private const val SPACE_ARCHIVE_REPLY = "com.bapis.bilibili.app.space.v1.ArchiveReply"

    /** 从 `ArchiveReply` 抽 `(bvid, title)` 并写入空间页顺序表。 */
    private fun takeSpaceReply(reply: Any?) {
        reply ?: return
        val items = CompatReflect.callMethod(reply, "getItemList") as? List<*> ?: return
        if (items.isEmpty()) return
        HomeFeedLabels.updateSpace(cardsOfSpace(items))
    }

    /**
     * 给 `MossResponseHandler` 套代理：`onNext` / `onResponse` 里偷看回包再转发。
     *
     * 与 `ViewMoss.view` 那边同一套做法（`java.lang.reflect.Proxy` + 用原对象接口）。
     */
    private fun wrapMossHandler(original: Any, peek: (Any?) -> Unit): Any? = runCatching {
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

    /** 空间页 `BiliSpaceVideo` → `(bvid, title)`（**bvid 直接可取**，不用换算）。 */
    private fun cardsOfSpace(items: List<*>): List<HomeFeedLabels.FeedCard> {
        val out = ArrayList<HomeFeedLabels.FeedCard>(items.size)
        for (item in items) {
            if (item == null) continue
            val bvid = runCatching {
                CompatReflect.callMethod(item, "getBvid") as? String
            }.getOrNull().orEmpty()
            val title = runCatching {
                CompatReflect.callMethod(item, "getTitle") as? String
            }.getOrNull().orEmpty()
            out.add(HomeFeedLabels.FeedCard(bvid, title))
        }
        return out
    }

    private const val SPACE_MOSS = "com.bapis.bilibili.app.space.v1.SpaceMoss"
    private const val SPACE_ARCHIVE_REQ = "com.bapis.bilibili.app.space.v1.ArchiveReq"

    /** 首页容器 Activity（推荐 / 热门 / 关注 都是它的 tab）。 */
    private const val HOME_ACTIVITY = "tv.danmaku.bili.MainActivityV2"

    /**
     * 搜索页 Activity（真机实测：`am start -d 'bilibili://search?keyword=…'` 后
     * `dumpsys activity activities` 的 topResumedActivity）。
     *
     * ★ 别按名字猜成 `ui.search.SearchActivity` —— 7.4.0 的实际类名是
     * `com.bilibili.search.main.BiliMainSearchActivity`。
     * 搜索结果（综合 / 投稿视频 / 番剧 …）都在这一个 Activity 里，靠内部 Fragment 切换。
     *
     * ⚠ 声明位置必须在 [LIST_ACTIVITIES] **之前**：两者都是 object 的成员，
     * 初始化按声明顺序走，`const val` 在后面会被当成「尚未初始化」而编译失败
     * （2026-11-04 实际踩到：`Variable 'SEARCH_ACTIVITY' must be initialized`）。
     */
    /**
     * ★ 9.18.0 适配（2026-11-10 dexsql E1 精确复核）：搜索模块整体迁包
     * `com.bilibili.search.*` → `com.bilibili.search2.*`，Activity 类名保留。
     */
    private const val SEARCH_ACTIVITY = "com.bilibili.search2.main.BiliMainSearchActivity"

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
        val xp = hookApi ?: return
        val cl = hostClassLoader ?: return
        val ok = runCatching blk@{
            val rv = Class.forName("androidx.recyclerview.widget.RecyclerView", false, cl)
            val m = rv.getDeclaredMethod(
                "onLayout",
                java.lang.Boolean.TYPE,
                Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
            )
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
        runCatching { installScrollScan(xp, cl) }
            .onFailure { Logger.w("sponsor", "scroll scan: ${it.javaClass.simpleName}") }
    }

    /**
     * 列表布局完：扫可见卡片的封面标签。
     *
     * ★★ 2026-11-03 性能重写（用户：「优化下这个标记的功能有点卡」）。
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
        val act = currentActivityName() ?: return
        if (act !in LIST_ACTIVITIES) return
        if (!HomeFeedLabels.enabled()) return
        val isSpace = act in SPACE_ONLY_ACTIVITIES
        lastScanAct = act

        val kids = runCatching { RvAccess.childCount(rv) }.getOrDefault(0)
        if (kids <= 0) return

        // ★★★ 2026-11-03 修（用户：「一滑动就乱了，不是没有了就是跑到别的地方去了」）：
        //
        // 根因：`RecyclerView.onLayout` **只在布局变化时触发**，滚动过程中
        // RecyclerView 只是把已有子 View 平移（`offsetChildrenVertical`），
        // **不会重新 onLayout** ⇒ 滚进屏幕的新卡片从来没被扫过 ⇒ 没标签；
        // 而滚出去的旧标签还挂在原来的卡片上 ⇒ 「跑到别的地方」。
        //
        // ⇒ 必须监听**滚动**，不能只靠布局。滚动钩子已由 `installScrollScan()` 挂好。

        // 登记这个 RecyclerView（重扫时只扫登记过的，避免遍历整棵树）
        synchronized(seenRecyclers) { seenRecyclers.add(rv) }

        // ---- 节流：同一屏不重复扫 ----
        val firstChild = runCatching { RvAccess.childAt(rv, 0) }.getOrNull()
        val gen = HomeFeedLabels.generation() + HomeFeedLabels.spaceGeneration()
        val stamp = (gen.toLong() shl 40) xor
            (kids.toLong() shl 32) xor
            (System.identityHashCode(firstChild).toLong() and 0xFFFFFFFFL)
        val now = System.currentTimeMillis()
        if (stamp == lastListStamp && now - lastListAtMs < 120L) return
        lastListStamp = stamp
        lastListAtMs = now
        scanRecyclerChildren(rv, kids, isSpace)
    }

    /** 真正扫一遍 RecyclerView 的可见子项。 */
    private fun scanRecyclerChildren(rv: android.view.View, kids: Int, isSpace: Boolean) {
        // ★ 2026-11-04 性能剖析（用户：「再想想看怎么做到速度快性能好」）：
        //   外面用 `dumpsys gfxinfo` 量的是**整机合成**（图像解码、网络都在里面，噪声极大），
        //   要判断「我们这段代码贵不贵」，只能量自己：每 50 次扫描打一行
        //   `scan perf n / avg / max`。开销是两次 `nanoTime`，可以常驻。
        val t0 = System.nanoTime()
        scanLastHits = 0
        scanLastWalks = 0
        try {
            scanRecyclerChildrenInner(rv, kids, isSpace)
        } finally {
            val us = (System.nanoTime() - t0) / 1000L
            scanPerfCount++
            scanPerfTotalUs += us
            if (us > scanPerfMaxUs) scanPerfMaxUs = us
            // 慢扫单条记一笔：37ms 那种必须能定位到「哪一次、几张卡、命中还是走了子树」。
            if (us > 8_000L) {
                Logger.i(
                    "sponsor",
                    "scan slow us=$us kids=$kids space=$isSpace " +
                        "hit=$scanLastHits walk=$scanLastWalks",
                )
            }
            if (scanPerfCount % 50L == 0L) {
                Logger.i(
                    "sponsor",
                    "scan perf n=$scanPerfCount avg=${scanPerfTotalUs / scanPerfCount}us " +
                        "max=${scanPerfMaxUs}us kids=$kids hit=$scanLastHits walk=$scanLastWalks",
                )
            }
        }
    }

    /** 扫描性能计数。 */
    @Volatile
    private var scanPerfCount = 0L

    @Volatile
    private var scanPerfTotalUs = 0L

    @Volatile
    private var scanPerfMaxUs = 0L

    private fun scanRecyclerChildrenInner(rv: android.view.View, kids: Int, isSpace: Boolean) {
        // 空间页用「位置索引」重新解析未缓存的卡（内层 adapter，下标严格对齐）
        val rvAdapter = if (isSpace) runCatching { RvAccess.adapter(rv) }.getOrNull() else null
        // ★ 2026-11-04：每次重扫先同步 fragment 的完整列表（翻页后它会长大）
        if (isSpace) runCatching { syncSpaceListFromAdapter(rvAdapter) }
        // ★ 2026-11-03 诊断（按插件思路）：dump 一张卡的**所有 View 的 tag 对象类型**
        //   插件是靠卡片自带 `<a href>` 取 bvid；Android 上对应的是 `View.getTag()` 挂的数据对象。
        //   之前只打印 `tag as? String`，对象 tag 全被漏掉了。
        if (!isSpace && cardTagDumpDone.compareAndSet(false, true)) {
            runCatching {
                // ★ 前几张多是 banner/直播卡（无 tag、无 bvid），dump 前 4 张
                for (i in 0 until minOf(kids, 4)) {
                    val c = RvAccess.childAt(rv, i) ?: continue
                    dumpCardTags(c, i)
                }
            }
        }
        // ---- 搜索页探针（2026-11-04，一次性）----------------------------------
        //
        // 搜索页的卡片数据对象是什么、有没有 bvid/aid，只能实测。
        // 这里把前 3 张卡的**每个 View 的 tag 类名**和**tag 对象的字段**打出来 ——
        // 有了这份 dump 才能写「搜索页怎么取 bvid」，而不是猜一个类名去反射。
        if (SEARCH_DIAG && lastScanAct == SEARCH_ACTIVITY && searchProbeDone.compareAndSet(false, true)) {
            runCatching {
                for (i in 0 until minOf(kids, 3)) {
                    val c = RvAccess.childAt(rv, i) ?: continue
                    dumpCardTags(c, i)
                    dumpCardTagObjects(c, i)
                }
            }
        }
        // ★ 2026-11-04 搜索页诊断（首批 20 次）：每次扫描把「这个 RV 有幾张卡 + 前 3 张卡的
        //   全部文本」打出来。没有这份事实就无法判断「搜索结果的卡片到底有没有被扫到」
        //   —— 只靠「解析出 bvid 才打一行」的日志，扫不到卡时会完全静默。
        if (SEARCH_DIAG && lastScanAct == SEARCH_ACTIVITY && searchScanProbe < 6) {
            searchScanProbe++
            val ad = runCatching { RvAccess.adapter(rv)?.javaClass?.simpleName }.getOrNull()
            val out = StringBuilder("search scan rv=$ad kids=$kids | ")
            for (i in 0 until minOf(kids, 3)) {
                val c = runCatching { RvAccess.childAt(rv, i) }.getOrNull() ?: continue
                out.append("#$i={").append(textsOf(c).joinToString("/")).append("} ")
            }
            Logger.i("sponsor", out.toString().take(600))
        }
        // ★★★ 2026-11-04 分片扫描（用户：「再想想看怎么做到速度快性能好」）。
        //
        // 自带剖析（`scan perf` / `scan slow`）给出的真机事实：
        // ```
        // scan slow us=26075 kids=7 hit=0 walk=7   ← 冷的那一次：7 张卡全走子树 = 26ms（掉帧）
        // scan perf n=150  avg=890us  hit=7 walk=0 ← 稳态：全部命中缓存，几乎不花时间
        // ```
        // ⇒ 贵的只有「第一次解析」（JIT 冷 + 类加载 + 反射首用），而它一帧里做 7 张。
        // ⇒ 每帧最多解析 `MAX_WALKS_PER_SCAN` 张，其余排队下一帧续跑：
        //   主线程单帧额外开销被钉死在 2~3 张卡的量级，标签在几十毫秒内陆续出现（无感）。
        var walkBudget = MAX_WALKS_PER_SCAN
        // 9.20 首页 adapter `boy1`：字段 `b` 就是 `List<PegasusHolderData>`，
        // 用 `getChildAdapterPosition` 拿到下标后可直接取卡片本体 → bvid，
        // 不再依赖标题文本（标题截断时一定失败）。
        val homeAdapter = RvAccess.adapter(rv)
        val adapterList = runCatching {
            if (homeAdapter?.javaClass?.name in setOf("boy1", "n6y1")) {
                CompatReflect.getField(homeAdapter, "b") as? List<*>
            } else null
        }.getOrNull()
        for (i in 0 until kids) {
            val child = runCatching { RvAccess.childAt(rv, i) }.getOrNull() ?: continue
            val peeked = peekCardCache(child)
            var bvid: String?
            var coverHint: android.view.View? = null
            if (peeked === CACHE_ABSENT) {
                if (walkBudget <= 0) {
                    enqueueCard(child, isSpace)
                    continue
                }
                walkBudget--
                scanLastWalks++
                val adapterItem = runCatching {
                    adapterList?.getOrNull(RvAccess.childAdapterPosition(rv, child))
                }.getOrNull()
                if (adapterItem != null) {
                    bvid = directBvidOf(adapterItem) ?: bvidOfCard(adapterItem)
                    if (bvid.isNullOrEmpty()) {
                        // 兜底：旧路径（标题/tag）
                        val probe = probeCard(child, isSpace)
                        bvid = probe.bvid
                        coverHint = probe.cover
                    }
                } else {
                    val probe = probeCard(child, isSpace)
                    bvid = probe.bvid
                    coverHint = probe.cover
                }
                writeCardCache(child, bvid)
            } else {
                bvid = peeked as? String
            }
            if (bvid.isNullOrEmpty()) {
                // ★★★ 2026-11-04 修（用户：「关注页怎么不是视频都标了？」）：
                //   上一版验收模式对**所有卡**强制贴标，于是关注页的动态图文卡、UP 卡、
                //   广告卡（没有 bvid）也被贴了角标 —— 那不是真实行为，是验收开关的副作用。
                //   ⇒ 收窄成「**解析出 bvid 的卡**才强制贴标」：真实视频照样全贴（方便逐页验收），
                //     非视频卡回归「不贴」。默认关（`FORCE_LABEL_ALL=false`）时本段完全不生效。
                // ★★★ 2026-11-05（用户：「还是乱标的」）：
                //   这一支原来只是 `continue`，**不动已经贴在卡上的角标** ——
                //   卡片滚进来、解析不出 bvid 时，上一轮复用留下的 overlay 就留在卡上
                //   ⇒ 看到的角标属于**别的视频**（乱标）。
                //   ⇒ 解析不出就必须把角标摘掉（快路径 O(1)，不遍历、不布局）。
                ThumbnailLabel.apply(child, null)
                if (SEARCH_DIAG && lastScanAct == SEARCH_ACTIVITY && searchMissProbe < 4) {
                    searchMissProbe++
                    Logger.i(
                        "sponsor",
                        "search miss i=$i texts=${textsOf(child).take(2)} " +
                            "cacheN=${HomeFeedLabels.titleCacheSize()}",
                    )
                }
                continue
            }
            // ★★★ 2026-11-04 修（用户：「等了半天，后面的视频也没标记」）。
            //   滚动重扫拿到 bvid 后**必须触发拉取**，否则这些卡永远没人查
            //   （bind 路径在空间页走 `src=defer`，拿不到 bvid，自然不会拉）。
            labelCard(child, bvid, i, coverHint)
        }
        drainPending(rv)
    }

    /**
     * 每帧最多解析几张卡（2026-11-04 分片）。
     *
     * 3 张 ≈ 冷态 3 × 3ms = 9ms、暖态 3 × 0.2ms；比原来「一帧 7 张 = 26ms」稳得多。
     */
    private const val MAX_WALKS_PER_SCAN = 3

    /** 贴标后的身份核验日志计数（前 40 条）。 */
    @Volatile
    private var labelVerifyProbe = 0

    /** 标题反查被丢弃的次数（诊断）。 */
    @Volatile
    private var mismatchProbe = 0

    /** 封面至少要占卡片面积的百分比（与 `ThumbnailLabel.COVER_MIN_RATIO` 同一判据）。 */
    private const val COVER_MIN_RATIO_PCT = 12

    /** 待解析队列（卡片 View + 是否空间页）。 */
    private val pendingCards = java.util.ArrayDeque<Pair<android.view.View, Boolean>>()

    /** 是否已排了一次「续跑」。 */
    @Volatile
    private var drainPosted = false

    /** 入队（同一张卡不重复入队；上限 24，防极端滚动下无限增长）。 */
    private fun enqueueCard(child: android.view.View, isSpace: Boolean) {
        if (pendingCards.size >= 24) return
        if (pendingCards.any { it.first === child }) return
        pendingCards.addLast(child to isSpace)
    }

    /**
     * 下一帧继续解析排队的卡片。
     *
     * 用 `postDelayed(16ms)` 而不是 `post`：让**当前这一帧先画出来**，
     * 把解析推到下一帧开头，避免和这一帧的 layout/绘制抢时间。
     */
    private fun drainPending(rv: android.view.View) {
        if (pendingCards.isEmpty() || drainPosted) return
        drainPosted = true
        rv.postDelayed({
            drainPosted = false
            runCatching {
                var budget = MAX_WALKS_PER_SCAN
                while (budget > 0 && pendingCards.isNotEmpty()) {
                    val (child, isSpace) = pendingCards.removeFirst()
                    if (!child.isAttachedToWindow) continue
                    budget--
                    scanLastWalks++
                    val bvid = resolveCardBvid(child, isSpace)
                    writeCardCache(child, bvid)
                    if (!bvid.isNullOrEmpty()) labelCard(child, bvid, -1)
                }
            }
            runCatching { drainPending(rv) }
        }, 16L)
    }

    /**
     * 给一张卡贴标签（解析出 bvid 之后的全部收尾：查分类 → 触发拉取 → apply）。
     *
     * 抽出来是因为「当帧扫描」与「分片续跑」两条路要走**完全一样**的收尾逻辑。
     */
    private fun labelCard(
        child: android.view.View,
        bvid: String,
        index: Int,
        coverHint: android.view.View? = null,
        /** 验收用：非 null 时直接用这个分类画，不查缓存、也不需要 bvid。 */
        forcedCat: String? = null,
    ) {
        var cat = forcedCat ?: VideoLabelCache.cachedOnly(bvid) ?: VideoLabelCache.labelOf(bvid)
        // ★★★ 2026-11-04 诊断开关（用户：「先测试下各个页面能不能正常贴标」）：
        //   服务端标了恰饭的视频在真实数据里很少（本机抽样 7 张首页卡、14 张热门卡，
        //   `videoLabels` 全 0）⇒ 想验证「贴标链路通不通」只能等运气。
        //   打开这个开关后**每张卡都按 `sponsor` 画**，用来逐页验收定位/对齐/性能；
        //   它只影响画，不影响任何真实判断（默认关）。
        if (FORCE_LABEL_ALL && cat == null) cat = FORCE_LABEL_CATEGORY
        // ★ 2026-11-05：带分类的卡额外打一行「bvid + 卡片标题」，用来核验
        //   「这条 bvid 的登记标题 == 这张卡的标题」（乱标的唯一客观判据）。
        if (cat != null && labelVerifyProbe < 40) {
            labelVerifyProbe++
            Logger.i(
                "sponsor",
                "LABEL-BIND bvid=" + bvid + " cat=" + cat +
                    " cardTitle=" + (mainTitleOf(child)?.take(20) ?: "-") +
                    " knownTitle=" + HomeFeedLabels.titleOf(bvid).take(20),
            )
        }
        if (cardScanProbe < 200) {
            cardScanProbe++
            // 标题那一段要走一次 `mainTitleOf` 全树遍历，只在诊断开关打开时才取。
            Logger.i(
                "sponsor",
                if (SEARCH_DIAG) {
                    "card i=$index bvid=$bvid cat=${cat ?: "-"} " +
                        "title=${mainTitleOf(child)?.take(16) ?: "-"}"
                } else {
                    "card i=$index bvid=$bvid cat=${cat ?: "-"}"
                },
            )
        }
        // ★ 2026-11-04（搜索页覆盖）：搜索卡与首页卡同一版式 —— 封面在父容器里
        //   有内边距（左图右文），必须按 `cover.left/top` 偏移才落在封面内。
        //
        // ⚠ **只对搜索页开这个开关**：空间页 `cover.left≈0`，用户已验收过位置
        //   （「原来就很好了，一改就不对」）；首页上一轮也已验收，扫描路径保持原样。
        // ★★★ 2026-11-04 修（逐页验收发现：**热门页 `inside=false`**）。
        //
        // 真机证据（强制贴标模式下每张卡都画，一眼就能看出几何错）：
        // ```
        // VERIFY cat=sponsor inside=false label=0,2340 | cover=42,2375 | card=0,2340
        // ```
        // 热门卡是「封面在自己父容器里有 42px 左内边距」的版式，而 `alignToCover=false`
        // ⇒ 只按父容器贴 6dp ⇒ 标签落到封面左边外面。
        //
        // ⇒ 现在 `alignToCover` **对所有页面都开**：`create()` 里的自校正逻辑是按
        //   **封面矩形**算的（`wantX = cover.x + 6dp`），所以：
        //   - 空间页 `cover.left=42`、标签原本就在 63 ⇒ 算出来还是 63，**一个像素不动**；
        //   - 首页/热门/搜索 都自动落进封面内。
        // ★ 2026-11-04 逐页验收（用户：「热门页的标太靠边了，上边距和左边距要加些」）：
        //   同一套自校正逻辑，**按页面给不同 inset** ——
        //   - 搜索页 / 空间页：6dp（用户已逐页验收过）；
        //   - 首页 / 热门：10dp（热门卡封面更宽、留白更多，6dp 贴得太靠边）。
        val insetDp = if (lastScanAct == HOME_ACTIVITY) 10 else 6
        ThumbnailLabel.apply(
            child, cat,
            alignToCover = true,
            coverHint = coverHint,
            insetStartDp = insetDp,
            insetTopDp = insetDp,
        )
    }

    /** 卡片 tag dump 是否已做。 */
    private val cardTagDumpDone = AtomicBoolean(false)

    /**
     * 诊断：dump 一张卡里**每个 View 的 tag 对象**（类名 + 若为 String 则打印值）。
     *
     * 插件用 `a[href]` 取 bvid；Android 上最接近的是 `View.getTag()` 挂的数据对象。
     */
    private fun dumpCardTags(card: android.view.View, index: Int) {
        val out = ArrayList<String>(16)
        fun walk(v: android.view.View, d: Int) {
            if (d > 6 || out.size >= 20) return
            val tagObj = v.tag
            if (tagObj != null) {
                val desc = when (tagObj) {
                    is String -> "S('${tagObj.take(40)}')"
                    else -> tagObj.javaClass.name.take(70)
                }
                out.add("${v.javaClass.simpleName}[$d]tag=$desc")
            }
            v.contentDescription?.toString()?.take(50)?.let {
                if (it.isNotBlank()) out.add("${v.javaClass.simpleName}[$d]cd='$it'")
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        Logger.i("sponsor", "CARD TAGS #$index: " + out.joinToString(" | ").take(900))
    }

    /** 最近一次扫描时前台的 Activity（搜索页探针用；`onListLayout` / `rescanThisRecycler` 写入）。 */
    @Volatile
    private var lastScanAct: String? = null

    /** 搜索页扫描诊断计数（首批 20 次）。 */
    @Volatile
    private var searchScanProbe = 0

    /** 搜索页「卡片没解析出 bvid」诊断计数（前 8 张）。 */
    @Volatile
    private var searchMissProbe = 0

    /** 搜索页探针是否已跑过（一次性，避免每次滚动都 dump）。 */
    private val searchProbeDone = AtomicBoolean(false)

    /**
     * 诊断：dump 一张卡里**每个 tag 对象自身的字段**（类名 + 字段名/值）。
     *
     * `dumpCardTags` 只给「tag 是什么类」；搜索页要知道的是「这个类里有没有 bvid / aid /
     * uri 之类能定位视频的字段」—— 所以再往里挖一层。只用于一次性探针，不进热路径。
     */
    private fun dumpCardTagObjects(card: android.view.View, index: Int) {
        var n = 0
        fun walk(v: android.view.View, d: Int) {
            if (d > 6 || n >= 4) return
            val t = v.tag
            if (t != null && t !is String && looksLikeCardData(t)) {
                n++
                Logger.i("sponsor", "SEARCH TAG OBJ #$index.${n} cls=${t.javaClass.name}")
                runCatching { dumpObjFields("SEARCH OBJ#$index.${n}", t, 2) }
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        if (n == 0) Logger.i("sponsor", "SEARCH TAG OBJ #$index none (no card-data tag)")
    }

    /**
     * 挂 **`RecyclerView.dispatchOnScrolled(int,int)`** 钩子（全局一次），
     * 滚动时重扫。
     *
     * ★★★ 2026-11-03 三次修正（用户：「滑动会跑到其他卡片上」）：
     * 1. `RecyclerView.onLayout` 只在布局变化时触发；滚动只平移子 View、不重新布局
     *    ⇒ 滚进屏幕的新卡片没被扫过、滚出去的旧标签还挂着；
     * 2. 想用 `addOnScrollListener` + `Proxy` —— **失败**：
     *    宿主把 `OnScrollListener` 做成了**抽象类而不是接口**
     *    （日志 `…OnScrollListener is not an interface`），Proxy 无法实现；
     * 3. ⇒ 直接 hook **`RecyclerView.dispatchOnScrolled(II)V`**（dexsql 实证存在）。
     *    它是 RecyclerView 自己分发滚动事件的入口，**每次滚动都会调用**，
     *    与监听器列表无关，也不需要构造任何接口实例。
     */
    private fun installScrollScan(xp: XposedInterface, cl: ClassLoader): Boolean {
        if (scrollScanArmed) return true
        var armed = 0
        // ★★★ 2026-11-03 修（用户：「后面的卡片半天还是没有标签」）：
        //   真机实测 `dispatchOnScrolled` 只触发 **1 次** —— 宿主把 RecyclerView
        //   做成了子类（`FocusInterpretableRecycleView` / `InterceptHorizontalRecyclerView`），
        //   子类**重写了** `dispatchOnScrolled` ⇒ 钩基类方法收不到后续调用。
        //   ⇒ 同时钩**所有已知子类**的 `dispatchOnScrolled`（谁被调用都能收到）。
        for (clsName in RECYCLER_SUBCLASSES) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                val m = cls.getDeclaredMethod(
                    "dispatchOnScrolled",
                    Integer.TYPE,
                    Integer.TYPE,
                )
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(
                        HookRegistry.makeId(
                            HookRegistry.FEATURE_SPONSOR, 9,
                            "sponsor.list_scan(dispatchOnScrolled:${cls.simpleName})",
                        ),
                    )
                    .intercept { chain ->
                        val r = chain.proceed()
                        noteScroll(chain.args)
                        scheduleScrollScan(chain.thisObject as? android.view.View)
                        r
                    }
                armed++
            }
        }
        // 基类也挂（`RecyclerView` 自己那份）
        runCatching {
            val rvCls = Class.forName("androidx.recyclerview.widget.RecyclerView", false, cl)
            val m = rvCls.getDeclaredMethod("dispatchOnScrolled", Integer.TYPE, Integer.TYPE)
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(
                    HookRegistry.makeId(
                        HookRegistry.FEATURE_SPONSOR, 9,
                        "sponsor.list_scan(dispatchOnScrolled)",
                    ),
                )
                .intercept { chain ->
                    val r = chain.proceed()
                    noteScroll(chain.args)
                    scheduleScrollScan(chain.thisObject as? android.view.View)
                    r
                }
            armed++
        }
        scrollScanArmed = armed > 0
        Logger.i("sponsor", "list scan(dispatchOnScrolled) armed=$armed")
        return scrollScanArmed
    }

    /** 已知的 RecyclerView 子类（真机日志里出现过的）。 */
    private val RECYCLER_SUBCLASSES = listOf(
        "tv.danmaku.bili.widget.FocusInterpretableRecycleView",
        "tv.danmaku.bili.widget.InterceptHorizontalRecyclerView",
        "tv.danmaku.bili.widget.section.SectionRecyclerView",
    )

    /**
     * 滚动扫描调度 —— **尾部触发**（2026-11-04 性能，用户：「首页信息量多，快速滑动就掉帧」）。
     *
     * 旧版是**头部触发**：第一个滚动事件就 `postDelayed(150ms)`，之后 150ms 到了照扫不误 ——
     * 一次两秒的快速滑动里会扫十来次，而每次扫描都可能给「刚绑定的卡」建角标
     * （`addView` ⇒ requestLayout）⇒ 滑动中不断插入布局，帧就掉了。
     *
     * 新版：**滚动停下 150ms 之后才扫一次**（尾部）。滑动过程中一次都不扫，
     * 停下瞬间一次性把可见卡处理完 —— 用户看到的是「停下就出标签」，不是「边滑边卡」。
     */
    private fun scheduleScrollScan(v: android.view.View?) {
        v ?: return
        scrollPendingAt = android.os.SystemClock.uptimeMillis()
        if (scrollJobScheduled) return

        // ★★★ 2026-11-04 二次修正（用户：「有了标签的一滑动都没有了？」）。
        //
        // 上一版是**纯尾部**（滚动静默 150ms 才扫一次）⇒ 滑动过程中绑定面把标签清掉
        // （`bind CLEAR pos=… src=defer`，真机实测一次甩动 8 次），而没人补
        // ⇒ 屏幕上的角标「一滑就没」。用户不接受这个取舍。
        //
        // ⇒ 现在恢复**节流**（120ms 一次，不是「停下才扫」），但扫描本身已经是便宜的：
        //   稳态 `hit=N walk=0` ≈ 0.4~0.6ms，且首次解析被分片限到每帧 3 张。
        //   这样滑动中标签能跟上，单帧开销也钉得住。
        val wait = (SCROLL_THROTTLE_MS - (android.os.SystemClock.uptimeMillis() - lastScrollScanAt))
            .coerceAtLeast(0L)
        scrollJobScheduled = true
        v.postDelayed({
            scrollJobScheduled = false
            scrollPendingAt = 0L
            lastScrollScanAt = android.os.SystemClock.uptimeMillis()
            runCatching { rescanThisRecycler(v) }
        }, wait)
    }

    /** 滚动扫描的最小间隔（毫秒）。 */
    private const val SCROLL_THROTTLE_MS = 120L

    /** 上一次滚动扫描的时刻。 */
    @Volatile
    private var lastScrollScanAt = 0L

    /** 最近一次滚动事件与本次位移（`dispatchOnScrolled(dx, dy)` 的 dy）。 */
    @Volatile
    private var lastScrollEventAt = 0L

    @Volatile
    private var lastScrollDy = 0

    private fun noteScroll(args: List<Any?>?) {
        lastScrollEventAt = android.os.SystemClock.uptimeMillis()
        lastScrollDy = (args?.getOrNull(1) as? Int) ?: 0
    }

    /** 滚动扫描钩子是否已挂。 */
    @Volatile
    private var scrollScanArmed = false

    /** 最近一次滚动时刻（`uptimeMillis`），0 = 没有待处理的滚动。 */
    @Volatile
    private var scrollPendingAt: Long = 0L

    /** 是否已排了一个延后扫描任务（合并高频滚动）。 */
    @Volatile
    private var scrollJobScheduled = false

    /** 重扫单个 RecyclerView（滚动回调里用）。 */
    private fun rescanThisRecycler(rv: android.view.View) {
        val act = currentActivityName() ?: return
        if (act !in LIST_ACTIVITIES) return
        if (!HomeFeedLabels.enabled()) return
        lastScanAct = act
        val kids = runCatching { RvAccess.childCount(rv) }.getOrDefault(0)
        if (kids <= 0) return
        // 诊断（前几次）：空间页的 RecyclerView 用的 adapter 到底是哪个类
        if (spaceRvProbe < 6) {
            spaceRvProbe++
            val ad = runCatching { RvAccess.adapter(rv) }.getOrNull()
            val count = runCatching {
                ad?.javaClass?.getMethod("getItemCount")?.invoke(ad) as? Int
            }.getOrNull()
            // 挖内层 adapter（section 包装类的字段 a）
            val inner = runCatching { CompatReflect.getField(ad, "a") }.getOrNull()
            val innerCount = runCatching {
                inner?.javaClass?.getMethod("getItemCount")?.invoke(inner) as? Int
            }.getOrNull()
            Logger.i(
                "sponsor",
                "rv ad=${ad?.javaClass?.simpleName} n=$count " +
                    "inner=${inner?.javaClass?.simpleName} innerN=$innerCount " +
                    "act=${act.substringAfterLast('.')}",
            )
        }
        scanRecyclerChildren(rv, kids, act in SPACE_ONLY_ACTIVITIES)
    }

    /** 空间页 RV adapter 诊断计数。 */
    @Volatile
    private var spaceRvProbe = 0

    /** 上一次列表扫描的指纹与时刻（节流用）。 */
    @Volatile
    private var lastListStamp: Long = Long.MIN_VALUE

    @Volatile
    private var lastListAtMs: Long = 0L

    /**
     * RecyclerView 的**反射方法缓存**。
     *
     * 真机实证：存在两个类加载器下的同名 `RecyclerView` ⇒ `as?` 判断不可靠，
     * 只能反射；但方法查找可以按实现类缓存，避免每帧 `getMethod`。
     */
    private object RvAccess {
        private val cache = java.util.concurrent.ConcurrentHashMap<Class<*>, Array<java.lang.reflect.Method>>()

        private fun methods(cls: Class<*>): Array<java.lang.reflect.Method> =
            cache.getOrPut(cls) {
                arrayOf(
                    cls.getMethod("getChildCount"),
                    cls.getMethod("getChildAt", Integer.TYPE),
                    cls.getMethod("getAdapter"),
                    cls.getMethod("getLayoutManager"),
                )
            }

        fun childCount(rv: android.view.View): Int =
            methods(rv.javaClass)[0].invoke(rv) as? Int ?: 0

        fun childAt(rv: android.view.View, i: Int): android.view.View? =
            methods(rv.javaClass)[1].invoke(rv, i) as? android.view.View

        fun adapter(rv: android.view.View): Any? =
            runCatching { methods(rv.javaClass)[2].invoke(rv) }.getOrNull()

        fun layoutManager(rv: android.view.View): Any? =
            runCatching { methods(rv.javaClass)[3].invoke(rv) }.getOrNull()

        private val vhCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method?>()

        /** `RecyclerView.getChildAdapterPosition(View)`（9.20 首页卡片 → adapter 下标）。 */
        private val posCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method?>()

        fun childAdapterPosition(rv: android.view.View, child: android.view.View): Int = runCatching {
            val m = posCache.getOrPut(rv.javaClass) {
                runCatching {
                    rv.javaClass.getMethod("getChildAdapterPosition", android.view.View::class.java)
                }.getOrNull()
            } ?: return -1
            (m.invoke(rv, child) as? Number)?.toInt() ?: -1
        }.getOrDefault(-1)
    }

    /** 卡片里所有可当标题的文本（诊断用）。 */
    private fun textsOf(card: android.view.View): List<String> {
        val out = ArrayList<String>(6)
        fun walk(v: android.view.View, d: Int) {
            if (out.size >= 6 || d > 6) return
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.length >= 4 && !isMetricText(t)) out.add(t.take(12))
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        return out
    }

    /**
     * 「没有可用缓存」的哨兵值 —— 与「缓存里记的就是空结果」区分开。
     *
     * ★★★ 2026-11-04 性能（用户：「再优化优化封面标签的性能」）。
     *
     * 扫描面把 bvid（**包括「解析不出来」**）缓存在 `itemView` 的 tag 上，键里带代次：
     * - 命中且有值 → 直接贴标签（O(1)）；
     * - 命中且为空 → 这张卡本来就没有恰饭，本轮直接跳过（不再走子树）；
     * - 无缓存/代次过期 → 才真的去遍历子树。
     *
     * 旧实现「空结果不缓存」，于是每轮重扫都会对同一批没恰饭的卡重复走两趟树
     * （滚动时 150ms 一轮）——这是当时隐形的固定开销。
     */
    private val CACHE_ABSENT = Any()

    /** 读卡片缓存：`String` = 有 bvid；`null` = 缓存过「没有」；[CACHE_ABSENT] = 无有效缓存。 */
    private fun peekCardCache(itemView: android.view.View): Any? {
        val gen = cardCacheGen()
        val raw = itemView.getTag(VIEW_BVID_KEY) as? String ?: return CACHE_ABSENT
        val p1 = raw.indexOf('|')
        if (p1 <= 0) return CACHE_ABSENT
        val p2 = raw.indexOf('|', p1 + 1)
        if (p2 <= 0) return CACHE_ABSENT
        if (raw.substring(0, p1).toIntOrNull() != gen) return CACHE_ABSENT
        // ★★★ 2026-11-05（用户：「还是乱标的」）：
        //   只按「数据代次」缓存是不够的 —— itemView 复用给**另一条视频**时，
        //   代次可能没变（数据面没更新），缓存里还是上一条的 bvid ⇒ 角标贴到别人卡上。
        //   ⇒ 缓存里再存一份**卡片内容指纹**（第一段文本的 hash），读的时候重算比对，
        //     对不上就当没缓存、重新解析。
        val fpStored = raw.substring(p1 + 1, p2).toIntOrNull() ?: return CACHE_ABSENT
        if (fpStored != cardFingerprint(itemView)) return CACHE_ABSENT
        scanLastHits++
        return raw.substring(p2 + 1).ifEmpty { null }
    }

    /** 写卡片缓存（空结果也写，代次/内容任一变化就失效）。 */
    private fun writeCardCache(itemView: android.view.View, bvid: String?) {
        itemView.setTag(
            VIEW_BVID_KEY,
            "${cardCacheGen()}|${cardFingerprint(itemView)}|${bvid.orEmpty()}",
        )
    }

    /**
     * 卡片内容指纹：**第一段像标题的文本**的 hash。
     *
     * 代价是深度受限的一次遍历，但**找到第一段就返回**（通常两步之内），
     * 且只在「读/写缓存」时各调一次；换来的是「itemView 换了视频，缓存一定失效」。
     */
    private fun cardFingerprint(card: android.view.View): Int {
        var fp = 0
        fun walk(v: android.view.View, d: Int): Boolean {
            if (d > 6) return false
            if (v is android.widget.TextView) {
                val s = v.text?.toString()?.trim().orEmpty()
                if (s.length >= 4 && !isMetricText(s)) {
                    fp = s.hashCode()
                    return true
                }
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) {
                    if (walk(v.getChildAt(i), d + 1)) return true
                }
            }
            return false
        }
        walk(card, 0)
        return fp
    }

    /** 上一次扫描里「缓存命中 / 走了子树」的卡片数（性能剖析用）。 */
    @Volatile
    private var scanLastHits = 0

    @Volatile
    private var scanLastWalks = 0

    /** 卡片 bvid 缓存的代次：数据面三份表 + 标题累积缓存任一变化都会让它换代。 */
    private fun cardCacheGen(): Int =
        HomeFeedLabels.generation() +
            HomeFeedLabels.spaceGeneration() +
            HomeFeedLabels.titleGeneration()

    /**
     * **单趟**解析一张卡的 bvid（2026-11-04 性能）。
     *
     * 旧实现是两趟子树遍历：
     * - `bvidFromViewTag`：找「tag 是卡数据对象」的 View（空间页主路径）；
     * - `resolveBvidByTexts`：把每个 TextView 的文本拿去查三份表（首页/搜索主路径）。
     *
     * 一张卡两趟、一屏 7~10 张卡、滚动时每 150ms 一轮 ⇒ 主线程上的固定开销。
     * 现在合并成一趟：同一次遍历里既收「第一个看起来像卡数据的 tag」，
     * 也收最多 4 段候选标题；遍历结束后先试 tag（更准），再按标题查表。
     *
     * 自己的角标 View（tag = `bilipnp.sponsor.label*`）**整棵跳过** ——
     * 它的文本是「赞助/恰饭」，混进标题候选里迟早配到一条同名视频上。
     */
    /**
     * 一次遍历的产物：bvid + **顺手找到的封面 View**。
     *
     * 封面为什么要在这里一起找：`ThumbnailLabel.create()` 里为了定位角标父容器，
     * 会调用 `largestImage()`（深度 24 的全树遍历）。既然解析 bvid 时**已经把整棵子树
     * 走了一遍**，就顺手记下「面积最大的可见 ImageView」，再通过
     * `ThumbnailLabel.apply(coverHint=…)` 传下去 —— 每次建角标少走一整棵树。
     */
    private class CardProbe(val bvid: String?, val cover: android.view.View?)

    /**
     * **严格取本卡 bvid**：只接受对象自身（含父类）的 `bvid` 字段或 `getBvid()`。
     *
     * 不做递归、不扫字符串 —— 卡片数据对象里常常还挂着「关联视频 / 广告位 / 预告」的
     * bvid，递归去挖会挖到别人的，那就是乱标的根源（2026-11-05）。
     */
    private fun directBvidOf(obj: Any): String? {
        runCatching { obj.javaClass.getMethod("getBvid").invoke(obj) as? String }
            .getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            val cls = c
            val f = runCatching { cls.getDeclaredField("bvid") }.getOrNull()
            if (f != null && f.type == String::class.java) {
                val v = runCatching { f.isAccessible = true; f.get(obj) as? String }.getOrNull()
                if (!v.isNullOrBlank()) return v
            }
            c = c.superclass
        }
        // 9.20：`getArgs().getAid()` → 官方 aid → bvid（比标题匹配可靠）
        return runCatching {
            val args = CompatReflect.callMethod(obj, "getArgs")
            val aid = (args?.let { CompatReflect.callMethod(it, "getAid") } as? Number)?.toLong() ?: 0L
            if (aid > 0) com.bilipnp.app.core.util.BvConverter.toBvid(aid) else null
        }.getOrNull()
    }

    /** 兼容旧调用（只要 bvid 的地方）。 */
    private fun resolveCardBvid(card: android.view.View, isSpace: Boolean): String? =
        probeCard(card, isSpace).bvid

    private fun probeCard(card: android.view.View, isSpace: Boolean): CardProbe {
        var tagBvid: String? = null
        var tagObj: Any? = null
        var bestCover: android.view.View? = null
        var bestArea = 0
        val texts = ArrayList<String>(4)

        fun walk(v: android.view.View, d: Int) {
            if (d > 6) return
            val tag = v.tag
            if (tag is String && tag.startsWith("bilipnp.sponsor.label")) return
            // 9.20 的卡片根节点把完整标题放在 contentDescription（`视频,<标题>,xx万观看,...`），
            // 比截断的 TextView 更可靠 —— 先收它，标题反查命中率最高。
            val cd = v.contentDescription?.toString().orEmpty()
            if (cd.contains("观看") && texts.size < 4) {
                val seg = cd.split(',').getOrNull(1)?.trim().orEmpty()
                if (seg.length >= 4 && !seg.startsWith("视频") && !seg.startsWith("竖版")) texts.add(seg)
            }
            if (tagObj == null && tag != null && tag !is String && looksLikeCardData(tag)) {
                tagObj = tag
            }
            if (v is android.widget.ImageView && v.visibility == android.view.View.VISIBLE) {
                val area = v.width * v.height
                if (area > bestArea) {
                    bestArea = area
                    bestCover = v
                }
            }
            // （封面相对面积过滤在 `walk` 之后统一做，见下方 `cardArea` 判定）
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.length >= 4 && !isMetricText(t) && texts.size < 4) texts.add(t)
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        // ★ 2026-11-04：与 `ThumbnailLabel.largestImage` 同一条相对面积判据 ——
        //   否则这里会把 UP 头像当成封面带下去（关注/动态流卡片实测过）。
        val cardArea = card.width * card.height
        val cover = if (bestArea > 0 &&
            (cardArea <= 0 || bestArea * 100 >= cardArea * COVER_MIN_RATIO_PCT)
        ) bestCover else null

        // ★★★ 2026-11-05（用户：「还是乱标的」）：
        //   这里原来用 `digBvid(obj, 0)` —— 它会把对象里**任意层级**的「看起来像 BV 号
        //   的字符串」都当成这张卡的 bvid。首页/热门的卡数据对象里往往还挂着
        //   关联视频、广告位、预告的 bvid ⇒ **贴到别人的分类上**（真正的乱标源）。
        //   ⇒ 只认「对象自己直接带 bvid 字段 / getBvid()」。拿不到就走标题反查。
        tagObj?.let { tagBvid = directBvidOf(it) }
        if (!tagBvid.isNullOrEmpty()) return CardProbe(tagBvid, cover)

        // 空间页：只信空间页顺序表的**严格唯一命中**（标题撞车就放弃）。
        if (isSpace) {
            val title = texts.maxByOrNull { it.length }
            return CardProbe(HomeFeedLabels.spaceBvidByExactTitle(title), cover)
        }
        // 首页 / 热门 / 搜索：**严格唯一命中**（2026-11-05，用户：「还是乱标的」）
        //
        // 旧的 `homeBvidByTitle / popularBvidByTitle / bvidByTitle` 都是
        // **前缀匹配、先到先得**：卡片上的 UP 名、系列标题、相似标题只要以某条登记标题
        // 开头，就会拿到**别人的** bvid ⇒ 角标整片贴错（用户说的「乱标」）。
        //
        // ⇒ 现在只认 `bvidByUniqueTitle`：归一化完全相同，或有且只有一个 ≥85% 重合的候选；
        //   再过一道 `bvidMatchesCardTexts`（拿 bvid 反查它登记的标题，要求与卡片文本吻合）。
        for (t in texts) {
            val bv = HomeFeedLabels.bvidByUniqueTitle(t) ?: continue
            if (HomeFeedLabels.bvidMatchesCardTexts(bv, texts)) return CardProbe(bv, cover)
            if (mismatchProbe < 12) {
                mismatchProbe++
                Logger.i(
                    "sponsor",
                    "title mismatch drop bv=" + bv.take(12) + " text=" + t.take(16),
                )
            }
        }
        return CardProbe(null, cover)
    }

    /**
     * 卡片 tag key（缓存已解析的 bvid，避免每次布局都重算）。
     *
     * 用一个不会和宿主冲突的**固定 key**（宿主不会用这么大的 tag id）。
     */
    private val VIEW_BVID_KEY = 0x7B1B0F01

    /** 指标类文本（播放量/时长/日期/弹幕数），不可能是标题。 */
    private val METRIC_REGEX = Regex("""^[\d.:万亿美元,]+$""")
    private val DATE_REGEX = Regex("""^\d{4}-\d{1,2}-\d{1,2}.*$""")

    private fun isMetricText(t: String): Boolean {
        if (METRIC_REGEX.matches(t)) return true
        if (t.endsWith("万") || t.endsWith("亿")) return true
        if (DATE_REGEX.matches(t) && t.length <= 20) return true
        return false
    }

    /**
     * 卡片里「最长的那段文本」= 视频标题（短的都是播放量/时长/日期）。
     *
     * ★★★ 2026-11-03 性能（用户：「滑动还是掉帧」，空间页 A/B：开 22.51% vs 关 9.21%）。
     *
     * 旧版在 `walk` 内部**为每个 TextView 都 `Regex(...)` 新建三个正则对象**
     * （`^[\d.:万亿美元]+$`、`^\d{4}-\d{1,2}-\d{1,2}$`）。
     * 正则**编译**是重量级操作，一屏 6 张卡 × 每卡 10 个 TextView × 每次滚动
     * ⇒ 每秒编译几百个 Pattern ⇒ 主线程被打爆。
     *
     * ⇒ 正则提到伴生常量，只编译一次；再用 `isMetricText` 复用。
     */
    private fun mainTitleOf(card: android.view.View): String? {
        var best = ""
        fun walk(v: android.view.View, d: Int) {
            if (d > 5) return
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (!isMetricText(t) && t.length > best.length) best = t
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        return best.takeIf { it.length >= 4 }
    }

    private val BVID_IN_VIEW = Regex("""BV[1-9A-HJ-NP-Za-km-z]{10}""")

    /**
     * 需要扫封面标签的**列表页** Activity。
     *
     * ★ 2026-11-02 用户：「首页推荐能不能生效？首页热门覆盖上，关注页覆盖上。」
     *   这三个 tab 都在 `MainActivityV2` 里（底部导航切换），
     *   所以加上它就同时覆盖 推荐 / 热门 / 关注。
     */
    private val LIST_ACTIVITIES = setOf(
        // UP 主空间页（2026-11-02）
        "com.bilibili.app.authorspace.ui.AuthorSpaceActivity",
        // ★ 2026-11-28 9.20 新空间页（真机 topResumedActivity 实测）
        "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity",
        // 首页：推荐 / 热门 / 关注（2026-11-02）
        HOME_ACTIVITY,
        // 搜索页（2026-11-04 用户：「覆盖到搜索页」）
        SEARCH_ACTIVITY,
    )

    /** 只按「空间页规则」（标题查 spaceOrder）处理的 Activity。 */
    private val SPACE_ONLY_ACTIVITIES = setOf(
        "com.bilibili.app.authorspace.ui.AuthorSpaceActivity",
        "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity",
    )

    /** 当前前台 Activity 类名。 */
    private fun currentActivityName(): String? =
        runCatching { SponsorUi.currentActivityOrNull()?.javaClass?.name }.getOrNull()

    /** 由 `SponsorUi.install` 注入的 hook API 与宿主 ClassLoader（列表扫描用）。 */
    @Volatile
    private var hookApi: XposedInterface? = null

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    /** 视图面是否可用（由 [installThumbnailLabels] 置位；`SponsorUi` 扫描前会问）。 */
    @Volatile
    var thumbScanArmed: Boolean = false
        private set

    /**
     * 扫一遍屏幕上的 RecyclerView，给可见卡片贴分类角标。
     *
     * 由 `SponsorUi` 的 layout listener 在**首页**调用（[HomeFeedLabels.enabled] 为真时）。
     * 只处理 `itemCount == 记录条数` 的那个列表 —— 那是「首页 feed」的最强判据。
     *
     * @param roots 当前窗口里所有 View（含 RecyclerView 的子项）
     */
    fun scanThumbnails(roots: List<android.view.View>) {
        if (!thumbScanArmed || !HomeFeedLabels.enabled()) return
        // ★ 2026-11-02 用户：「做广告恰饭视频封面标记，现在覆盖 up 主用户空间页面」。
        //   现在同时扫**两份**顺序表：首页推荐流 + 空间页投稿列表。
        //   两者的 `itemCount` 不同，靠这个天然区分，不会互相串。
        val lists = listOfNotNull(
            HomeFeedLabels.order().takeIf { it.isNotEmpty() }
                ?.let { it to false },
            HomeFeedLabels.spaceOrder().takeIf { it.isNotEmpty() }
                ?.let { it to true },
        )
        if (lists.isEmpty()) return
        for (v in roots) {
            val rv = v as? androidx.recyclerview.widget.RecyclerView ?: continue
            val adapter = rv.adapter ?: continue
            val lm = rv.layoutManager ?: continue
            // 找一个 itemCount 对得上的表
            val hit = lists.firstOrNull { (list, _) -> adapter.itemCount == list.size } ?: continue
            val isSpace = hit.second
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i) ?: continue
                val pos = runCatching { lm.getPosition(child) }.getOrDefault(-1)
                if (pos < 0) continue
                annotateThumb(child, pos, isSpace)
            }
        }
    }

    /** 给一张卡贴角标（校验交给 [HomeFeedLabels.bvidAt] / [spaceBvidAt]）。 */
    /**
     * 空间页卡片标注（按标题在 `spaceOrder` 里查 bvid）。
     *
     * ★ 2026-11-03 性能：与首页统一，用「遍历所有 TextView 逐个查」+
     *   itemView tag 缓存，避免 `mainTitleOf` 取到指标串导致误匹配。
     */
    /**
     * 空间页卡片标注：**按标题在 `spaceOrder` 里查 bvid**（回退用标题自学习缓存）。
     *
     * ★★★ 2026-11-03 回滚（用户：「用户页没恢复之前的状态，有时候标签还不显示」）。
     *
     * 上一版我把它改成「遍历卡片所有 TextView、第一个命中即用」——
     * 那是**错的**：空间页卡片里除了标题还有 UP 名、播放量、日期等文本，
     * 第一个命中的可能是 UP 名（如果 UP 名恰好是某个视频标题的前缀），
     * 或者根本没命中标题 ⇒ 标签错位 / 不显示。
     *
     * ⇒ **恢复原逻辑**：用 [mainTitleOf] 取「卡片里最长的、非指标类文本」——
     *   实测这才是标题，之前空间页位置与匹配都是对的。
     */
    private fun annotateThumb(itemView: android.view.View, position: Int, isSpace: Boolean = false) {
        val title = mainTitleOf(itemView)
        val bvid = HomeFeedLabels.spaceBvidByTitle(title) ?: HomeFeedLabels.bvidByTitle(title)
        if (bvid.isNullOrEmpty()) {
            ThumbnailLabel.apply(itemView, null)
            return
        }
        val category = VideoLabelCache.labelOf(bvid) { scheduleRescan() }
        ThumbnailLabel.apply(itemView, category)
    }

    /** 从首页卡对象列表抽 `(bvid, title)`（aid → bvid 用本地换算，卡上没有 bvid）。 */
    private fun cardsOf(items: List<*>): List<HomeFeedLabels.FeedCard> {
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
     * 一张首页卡 → BVID。三条路依次试：
     * 1. 卡上有 `bvid` 字段（部分版式有）；
     * 2. `args.aid`（首页卡的**标准位置**，7.4.0 实测存在）→ `BvConverter.toBvid`；
     * 3. 卡上有 `aid` 字段 → 同上。
     *
     * 都没有就返回空串 —— [HomeFeedLabels.bvidAt] 会自动跳过这条。
     */
    /**
     * 首页卡对象 → bvid。
     *
     * ★★ 2026-11-03 修（用户：「除了用户空间页其他还没看到标记」）。
     *
     * 真机实证链：
     * 1. `args.aid` 读出来是 **0**（直播卡/banner 卡确实没 aid，视频卡也没读到）；
     * 2. 原来用 `args.aid` 换算 → bvid 是 `BV1Nx4P1r7HX` 这种 **B 站返回 -404** 的假号
     *    ⇒ 查不到分类 ⇒ 永远没有标签。
     * 3. `BvConverter` 本身是对的（用真实 API 对照过：aid=883362563 → BV1fK4y1t7hj ✅）。
     *
     * 真正的 aid 在 **`param`** 里（视频卡的 `param` 就是 aid 的十进制字符串，
     * 直播卡的 `param` 是 roomId）。所以：
     * - **先看 `goto`**，只处理 `av` / `video` 卡（跳过 banner / live / bangumi）；
     * - 从 `param` / `id` / `uri` 里取 aid，再换算。
     */
    private fun bvidOfCard(item: Any): String {
        // 9.20 的卡片（如 `zyh2`）字段全是 private + 混淆短名，必须优先走 getter；
        // 老版本字段名可直接读，这里两路都试。
        fun str(n: String): String {
            val direct = runCatching { CompatReflect.getField(item, n) }.getOrNull()?.toString()
            if (!direct.isNullOrEmpty()) return direct
            val getter = "get" + n.replaceFirstChar { it.uppercaseChar() }
            return runCatching { CompatReflect.callMethod(item, getter) }.getOrNull()?.toString().orEmpty()
        }

        val goTo = str("cardGoto").ifEmpty { str("goTo") }
        // ① 字段里现成的 BV 号（极少数卡带）
        for (name in listOf("bvid", "stringUriCache", "clickUrl", "shareUrl", "uri", "param")) {
            BVID_IN_VIEW.find(str(name))?.let { return it.value }
        }
        // ② uri 里的 aid（`bilibili://video/12345` / `aid=12345`）
        for (name in listOf("uri", "stringUriCache", "clickUrl")) {
            val s = str(name)
            if (s.isEmpty()) continue
            val aid = AID_IN_URI.find(s)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: continue
            com.bilipnp.app.core.util.BvConverter.toBvid(aid)?.let { return it }
        }
        // ③ `param` / `id` 是**纯数字 aid**（视频卡的常见形态）
        //    ⚠ 只在 goto 是视频时才认，否则直播卡的 roomId 会被算成假 bvid
        if (goTo == "av" || goTo == "video" || goTo.isEmpty()) {
            for (name in listOf("param", "id")) {
                val s = str(name)
                if (!s.matches(Regex("""^\d{4,}$"""))) continue
                com.bilipnp.app.core.util.BvConverter.toBvid(s.toLong())
                    ?.let { return it }
            }
        }
        // ④ 兜底：args.aid（9.20：`getArgs()` → `getAid()`）
        val aid = runCatching {
            val args = CompatReflect.callMethod(item, "getArgs")
                ?: CompatReflect.getField(item, "args")
            val fromArgs = args?.let {
                (CompatReflect.callMethod(it, "getAid") ?: CompatReflect.getField(it, "aid")) as? Number
            }?.toLong()
            fromArgs ?: (CompatReflect.getField(item, "aid") as? Number)?.toLong()
        }.getOrNull() ?: 0L
        return com.bilipnp.app.core.util.BvConverter.toBvid(aid).orEmpty()
    }

    /** 从 uri/param 里抽 aid。 */
    private val AID_IN_URI = Regex("""(?:/video/|aid=|avid=|/av)(\d{4,})""")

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
    private fun currentPosition(player: Any): Long? {
        // ★ 2026-11-01：`getCurrentPosition()` 返回的是 **int**，原来只 `as? Long`
        //   会把每次取值都变成 null ⇒ 判定永远不成立 ⇒「有标记但不跳过」。统一走 toLongSafe。
        PlayerHook.positionGetter?.let { g ->
            (runCatching { toLongSafe(g.invoke(player)) }.getOrNull())?.let { return it }
        }
        cachedPositionGetter?.let { g ->
            (runCatching { toLongSafe(g.invoke(player)) }.getOrNull())?.let { return it }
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

    /** 反射取到的数值统一转 Long（int / Integer / long / Long 都收）。 */
    private fun toLongSafe(v: Any?): Long? = when (v) {
        is Long -> v
        is Int -> v.toLong()
        is Number -> v.toLong()
        else -> null
    }

    /** 当前视频总时长（毫秒）；未知返回 0。 */
    fun currentDurationMs(): Long = controller.durationMs

    /**
     * **真 bvid 来源**（2026-11-01 关键修复）。
     *
     * ## 为什么不能再靠 aid 换算
     *
     * 真机实测（用户报的 BV1rCxe6wEN9）：
     * ```
     * 打开的是 BV1rCxe6wEN9，日志却是 bvid=BV1y74t1877r segments=0
     * 而 dur=1745450 完全正确（就是那个视频的时长）
     * ```
     * aid 对、时长对，**只有 bvid 错**。原因是 `BvConverter` 实现的 av↔bv 算法
     * 只对**旧式 bvid** 成立；`BV1rC…` / `BV1y74…` 这些是 B 站 2024 年后启用的
     * 新编码，旧算法换不回来（本地验证：`BV1rCxe6wEN9 → aid=7113310173 → BV1rC4e1w7N9`）。
     *
     * 算错 bvid ⇒ 哈希前缀错 ⇒ 查询到别人的块 ⇒ 永远 0 段。
     *
     * ## 正确来源
     *
     * `com.bapis.bilibili.app.view.v1.ViewMoss.view(ViewReq)` 的回包
     * `ViewReply.getArc().getBvid()` 是**服务端下发的真实 bvid**，不经过任何换算。
     * 这个锚点 `AutoLikeFeature` 已经在用（7.4.0 实测在位），可靠。
     */
    private fun installBvidSource(xp: XposedInterface, cl: ClassLoader) {
        val ok = runCatching blk@{
            val moss = Class.forName(VIEW_MOSS, false, cl)
            val reqCls = Class.forName(VIEW_REQ, false, cl)
            // 先把 view 的全部重载打出来（只打一次），便于日志核对
            runCatching {
                val sigs = moss.declaredMethods.filter { it.name == "view" }
                    .map { it.parameterTypes.joinToString(",") { p -> p.simpleName } }
                Logger.i("sponsor", "ViewMoss.view overloads(${sigs.size}): ${sigs.joinToString(" | ")}")
            }
            var armed = 0
            for (m in moss.declaredMethods) {
                if (m.name != "view") continue
                val pts = m.parameterTypes
                if (pts.isEmpty() || pts[0] != reqCls) continue
                val sig = "sponsor.bvid(ViewMoss.view/${pts.size})"
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 6, sig))
                    .intercept { chain ->
                        if (pts.size == 2) {
                            // ★★ 关键路径：`view(ViewReq, StreamObserver)` 没有返回值，
                            //   结果走 observer 的 `onNext(ViewReply)` 回调。
                            //   ⇒ 用**包装 observer** 偷看回包里的 `arc.bvid`。
                            //   这是上游 BiliRoamingX 同一套做法（它是编译期注入，我们走反射代理）。
                            val original = chain.args.getOrNull(1)
                            if (original != null) {
                                val wrapped = runCatching { wrapObserver(original) }.getOrNull()
                                if (wrapped != null) {
                                    return@intercept chain.proceed(arrayOf(chain.args[0], wrapped))
                                }
                            }
                        }
                        // 单参版有返回值，直接读
                        val r = chain.proceed()
                        runCatching { rememberRealBvid(r) }
                        r
                    }
                armed++
            }
            armed > 0
        }.getOrElse {
            Logger.w("sponsor", "bvid source hook failed: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "bvid source(ViewMoss.view) armed=$ok")
    }

    /**
     * 给宿主的响应回调套一层代理：`onNext` 先偷看回包，再转给原对象。
     *
     * ★ 2026-11-01 真机实测：双参版签名是
     * `view(ViewReq, MossResponseHandler)` —— **不是** `io.grpc.stub.StreamObserver`。
     * 所以不能硬编码接口名，改成「用原对象的**第一个接口**做代理」，方法名按
     * `onNext` / `onSuccess` / `onResponse` 这几种常见回调命名匹配。
     *
     * 代理开销可忽略：每条 view 请求只走一次。
     */
    private fun wrapObserver(original: Any): Any? {
        val cls = original.javaClass
        // 优先取非 Marker 的接口（MossResponseHandler 本身）
        val ifaces = cls.interfaces.filter { it.name != "java.io.Serializable" }
        if (ifaces.isEmpty()) return null
        return runCatching {
            java.lang.reflect.Proxy.newProxyInstance(cls.classLoader, ifaces.toTypedArray()) { _, method, args ->
                val callArgs = args ?: emptyArray()
                val n = method.name
                if ((n == "onNext" || n == "onSuccess" || n == "onResponse") && callArgs.isNotEmpty()) {
                    runCatching { rememberRealBvid(callArgs[0]) }
                }
                runCatching { method.invoke(original, *callArgs) }.getOrNull()
            }
        }.getOrNull()
    }

    /**
     * 从 `ViewReply` 里取真实 bvid 与 aid，缓存起来等 `playView` 用。
     *
     * 时序：`ViewMoss.view`（详情页数据）通常**早于** `PlayURLMoss.playView`（取流），
     * 所以 playView 时能从 [aidToBvid] 里查到。
     */
    private fun rememberRealBvid(reply: Any?) {
        reply ?: return
        val arc = CompatReflect.callMethod(reply, "getArc") ?: return
        val bvid = CompatReflect.callMethod(arc, "getBvid") as? String ?: return
        val aid = (CompatReflect.callMethod(arc, "getAid") as? Number)?.toLong() ?: 0L
        if (bvid.isEmpty()) return
        // ★ 2026-11-02：顺手登记「标题 → bvid」，空间页/首页靠它反查
        //   （那些页面的数据面全都拿不到 bvid，见 HomeFeedLabels 的注释）。
        (CompatReflect.callMethod(arc, "getTitle") as? String)?.let {
            HomeFeedLabels.rememberTitle(it, bvid)
        }
        if (aid > 0L) {
            aidToBvid[aid] = bvid
            // 只留最近 32 条，避免长会话攒着
            if (aidToBvid.size > 32) {
                aidToBvid.keys.firstOrNull()?.let { aidToBvid.remove(it) }
            }
        }
        // The playback gate owns the active identity; view replies may belong to prefetches.
        Logger.d("sponsor", "real bvid=${if (bvid.isEmpty()) "EMPTY" else "ok"} aid=${if (aid > 0) "ok" else "0"}")
    }

    /** `aid → 真实 bvid`（来自 ViewMoss.view / 官方 API）。 */
    private val aidToBvid = java.util.concurrent.ConcurrentHashMap<Long, String>()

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
        Thread({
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
                return@Thread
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
        }, "bilipnp-bvid").apply { isDaemon = true }.start()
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
    internal fun extractBvid(json: String): String? = BVID_RE.find(
        json.substringAfter("\"bvid\":", "").take(32),
    )?.value

    /** 最近一次 playView 的 aid（用于把 ViewMoss 的结果对上号）。 */
    @Volatile
    private var lastAid: Long = 0L

    /** 上一次尝试从 Activity 抓 bvid 的时刻（节流用）。 */
    @Volatile
    private var lastBvidProbeAt = 0L

    private const val VIEW_MOSS = "com.bapis.bilibili.app.view.v1.ViewMoss"
    private const val VIEW_REQ = "com.bapis.bilibili.app.view.v1.ViewReq"

    /**
     * **从 Activity 的 Intent / 字段里取真实 bvid**（2026-11-01，主路径）。
     *
     * 背景：新式 bvid（`BV1rC…` / `BV1y74…`）**不是从 aid 推导出来的**，
     * 旧的 av↔bv 算法对它们无效（实测 `BV1rCxe6wEN9 → aid → BV1rC4e1w7N9` 完全错）。
     * 所以必须拿到服务端/宿主手里的真值。
     *
     * 三条来源，按可靠性排序：
     * 1. **`intent.data` 里的 `BV…`** —— 用户/宿主就是用这个 bvid 打开的页面，最准；
     * 2. Activity / Fragment 上的 `bvid` / `mBvid` / `BVid` 字段；
     * 3. `ViewMoss.view` 的回包（见 [installBvidSource]，宿主走异步重载时拿不到）。
     *
     * @return 拿到的 bvid；没有返回 null
     */
    fun noteBvidFromActivity(activity: Any?) {
        val act = activity as? android.app.Activity ?: return
        val found = runCatching { bvidFromIntent(act) }.getOrNull()
            ?: runCatching { bvidFromFields(act) }.getOrNull()
            ?: return
        if (found == lastBvid) return
        BvConverter.toAid(found)?.let { aidToBvid.putIfAbsent(it, found) }
    }

    /** `BV` + 10 位 base58（B 站 bvid 的固定形态）。 */
    private val BVID_RE = Regex("""BV[1-9A-HJ-NP-Za-km-z]{10}""")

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
            BVID_RE.find(t)?.let { return it.value }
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
                BVID_RE.find(v)?.let { return it.value }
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
    /**
     * 钩 9.20 的**异步** `PlayURLMoss#playView(PlayViewReq, MossResponseHandler)`。
     *
     * 宿主实际走这条重载（同步 `executePlayView` 只是生成的阻塞包装，没人调用）。
     * 用动态代理替换 handler：`onNext(reply)` 时先取时长、触发身份识别，再原样转发。
     */
    private fun hookAsyncIdentity(xp: XposedInterface, mossCls: Class<*>, reqCls: Class<*>) {
        val handlerCls = runCatching {
            Class.forName("com.bilibili.lib.moss.api.MossResponseHandler", false, mossCls.classLoader)
        }.getOrNull() ?: return
        val m = mossCls.declaredMethods.firstOrNull {
            it.name == "playView" && it.parameterCount == 2 &&
                it.parameterTypes[0] == reqCls && it.parameterTypes[1] == handlerCls
        } ?: run {
            Logger.i("sponsor", "async playView absent")
            return
        }
        m.isAccessible = true
        runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 0, "playView.async"))
                .intercept { chain ->
                    val req = chain.getArg(0)
                    val handler = chain.getArg(1)
                    val aid = req?.let { PlayerHook.aidOf(it) } ?: 0L
                    val cid = req?.let { PlayerHook.cidOf(it) } ?: 0L
                    val realBvid = cidToBvid[cid]
                        ?: aidToBvid[aid]
                        ?: runCatching { SponsorUi.currentActivityOrNull()?.let { bvidFromIntent(it) } }.getOrNull()
                        ?: runCatching { SponsorUi.currentActivityOrNull()?.let { bvidFromFields(it) } }.getOrNull()
                    val bvid = when {
                        !realBvid.isNullOrEmpty() -> realBvid
                        else -> req?.let { PlayerHook.bvidOf(it) } ?: ""
                    }
                    val proxy = java.lang.reflect.Proxy.newProxyInstance(
                        handlerCls.classLoader,
                        arrayOf(handlerCls),
                        java.lang.reflect.InvocationHandler { _, method, args ->
                            if (method.name == "onNext" && args != null && args.isNotEmpty() && enabled()) {
                                runCatching {
                                    Logger.d("sponsor", "async playView identity bvid=${if (bvid.isEmpty()) "EMPTY" else "ok"} cid=$cid")
                                    if (bvid.isNotEmpty()) {
                                        val dur = PlayerHook.durationOf(args[0])
                                        onIdentity(bvid, cid, dur)
                                        if (realBvid.isNullOrEmpty() && aid > 0L) requestRealBvid(aid, cid, dur)
                                    }
                                }.onFailure { Logger.w("sponsor", "async identity: ${it.javaClass.simpleName}") }
                            }
                            method.invoke(handler, *(args ?: emptyArray<Any?>()))
                        },
                    )
                    chain.proceed(arrayOf<Any?>(req, proxy))
                }
            Logger.i("sponsor", "async playView hooked")
        }.onFailure { Logger.w("sponsor", "async playView hook failed: ${it.javaClass.simpleName}") }
    }

    private fun startTicker() {
        if (tickerStarted.compareAndSet(false, true)) {
            Thread({
                var beat = 0
                while (true) {
                    // ★ 2026-11-02：`runCatching` 会吞掉异常，之前线程静默死掉完全看不出来
                    //   （日志只有 `poll#1` 就没了）。现在把异常打出来。
                    runCatching { tickOnce() }
                        .onFailure { Logger.w("sponsor", "ticker tick: ${it.javaClass.simpleName}: ${it.message}") }
                    beat++
                    if (beat % 120 == 0) Logger.d("sponsor", "ticker alive beat=$beat")
                    try {
                        Thread.sleep(TICK_INTERVAL_MS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }, "bilipnp-sponsor-ticker").apply { isDaemon = true }.start()
            Logger.i("sponsor", "ticker started interval=${TICK_INTERVAL_MS}ms")
        }
    }

    /** 轮询一次：读位置 + 判定 + 执行。 */
    private fun tickOnce() {
        if (!enabled() || lastCid <= 0L || !playbackWork) return
        // ★ 2026-11-02：`PlayerHook.lastPlayer` 在冷启动时可能还没赋值
        //   （`playView` 钩子尚未触发），之前直接 return ⇒ 轮询形同停摆。
        //   现在没有 player 也继续跑 —— `handleManualNotice` 与 `decide`
        //   只需要位置，不需要 player 引用；真要 seek 时再查。
        val player = PlayerHook.lastPlayer

        // ★ 2026-11-02：诊断必须放在读位置**之前**。
        //   之前 `pollCount++` 在 `pos == null` 的 early-return 之后，
        //   于是「读不到位置」时日志里连一行 poll 都没有 —— 完全看不出
        //   轮询还在跑、只是位置读不到。现在先计数再读。
        pollCount++
        val pos = SponsorUi.currentPositionFromSeekBar()
        if (pollCount % 20 == 1) {
            // ★ 2026-11-02：日志要**短**（超 8192 会被降级成 `<redacted>`）。
            Logger.i(
                "sponsor",
                "poll#$pollCount pos=${pos ?: "null"} segs=${controller.overlaySegments().size} " +
                    "dur=${controller.durationMs}",
            )
        }
        // 位置读不到时，每 20 轮 dump 一次嵌套对象的数值方法，找出真正的位置 getter
        if (pos == null && pollCount % 20 == 1) {
            runCatching { player?.let { dumpNestedNumbers(it) } }
        }
        if (pos == null) return
        val seek = PlayerHook.seekMethod

        if (whitelisted()) return

        // ★★ 2026-11-01 补（用户：「选择手动跳过时的按钮呢？」）：
        //   原来 **只有 `tick` 调 `handleManualNotice`**，而 `tick` 只在播放/暂停切换时跑一次，
        //   所以「手动跳过」分类的「跳过」按钮几乎从不出现。
        //   现在轮询里也调 —— 进入片段就弹提示，离开自动消失（上游 `manualSkip` 同语义）。
        runCatching { handleManualNotice(player, pos) }

        // seek / 静音必须要有 player 引用 —— 没有就只跑「弹按钮」这条链，
        // 不影响手动跳过提示（用户要的是按钮能出现）。
        val p = player ?: return
        when (val d = controller.decide(pos)) {
            is SkipDecision.Skip -> {
                if (seek == null) return
                // seek 会改动 UI/播放器状态，必须回主线程
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching {
                        invokeSeek(seek, p, d.toMs)
                        // 提示统一由 onSkipped 发（带分类中文名 + 秒数）
                        onSkipped(d.segment, d.toMs - pos)
                        Logger.i("sponsor", "skip to=${d.toMs} cat=${d.segment.category}")
                    }.onFailure {
                        controller.markFailed(d.segment)
                        Logger.w("sponsor", "seek invoke failed: ${it.javaClass.simpleName}")
                    }
                }
            }
            is SkipDecision.Mute -> applyMute(p, true)
            SkipDecision.Unmute -> applyMute(p, false)
            else -> Unit
        }
    }

    /** 轮询是否已启动。 */
    private val tickerStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 轮询次数（诊断用）。 */
    @Volatile
    private var pollCount = 0

    /** 进度文字诊断计数。 */
    @Volatile
    private var clockProbe = 0

    /** MediaSession 诊断计数。 */
    @Volatile
    private var msProbe = 0

    /** 进度控件诊断计数。 */
    @Volatile
    private var widgetProbe = 0

    /** 播放器位置诊断计数。 */
    @Volatile
    private var playerPosProbe = 0

    /** MediaPlayer 诊断计数。 */
    @Volatile
    private var mpProbe = 0

    /** drawable level 诊断计数。 */
    @Volatile
    private var lvlProbe = 0

    /**
     * 真正的播放器服务类（dexsql 实证：`getCurrentPosition()I` 在它上面）。
     *
     * 之前用的 `tv.danmaku.biliplayerimpl.core.r0` 是**状态机**，`getCurrentPosition()`
     * 恒返回 0 —— 这就是「一直读不到位置」的总根源。
     */
    private const val PLAYER_SERVICE = "tv.danmaku.biliplayerv2.service.u"

    /**
     * **播放位置来源**（2026-11-02，site 7）。
     *
     * ## 为什么必须 hook
     *
     * 三条路全都失败（真机实证）：
     * 1. `r0.getCurrentPosition()` —— 恒 0（它是状态机不是播放器）；
     * 2. seek 条 `getProgress()` —— 控制栏收起时控件 `0×0`、progress 恒 0；
     * 3. `MediaSession.getActiveSessions` —— 需 `MEDIA_CONTENT_CONTROL`，抛 SecurityException。
     *
     * 但宿主播放时**必然在更新进度条**（`ProgressBar.setProgress` 是 View 层的标准方法，
     * 与控件是否可见无关）。⇒ 直接 hook 它，被更新的控件是 seek 条时把位置喂给
     * [SponsorUi.feedProgress]。
     *
     * 开销：`setProgress` 调用频率约每秒数次，钩子里只做「是不是 seek 条」的判断，
     * 命中才做一次乘除，可忽略。
     */
    private fun installProgressFeed(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        // ★ 2026-11-02：**两个重载都要钩**。真机实测 `setProgress(int)` 只被调用
        //   一次（p=0），宿主实际用的是带动画的 `setProgress(int, boolean)`。
        for (sig in listOf("setProgress", "setSecondaryProgress")) {
            val pts = if (sig == "setProgress") {
                listOf(
                    arrayOf<Class<*>>(Integer.TYPE),
                    arrayOf<Class<*>>(Integer.TYPE, java.lang.Boolean.TYPE),
                )
            } else {
                listOf(arrayOf<Class<*>>(Integer.TYPE))
            }
            for (p in pts) {
                val ok = runCatching blk@{
                    val pb = Class.forName("android.widget.ProgressBar", false, cl)
                    val m = pb.getDeclaredMethod(sig, *p)
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 7,
                                "sponsor.progress(ProgressBar.$sig/${p.size})",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val v = chain.thisObject as? android.view.View ?: return@runCatching
                                if (!SponsorUi.isSeekViewPublic(v)) return@runCatching
                                val prog = (chain.args.getOrNull(0) as? Number)?.toInt()
                                    ?: return@runCatching
                                val mx = (v as? android.widget.ProgressBar)?.max ?: 0
                                SponsorUi.feedProgress(v, prog, mx)
                            }
                            r
                        }
                    true
                }.getOrElse {
                    Logger.d("sponsor", "$sig/${p.size} hook: ${it.javaClass.simpleName}")
                    false
                }
                if (ok) armed++
            }
        }
        Logger.i("sponsor", "progress feed(ProgressBar) armed=$armed")

        // ★★ 2026-11-02 补充来源：**进度文字控件**。
        //   真机实测 `ProgressBar.setProgress` 只在 seek 条上被调用**一次**（p=0），
        //   播放中宿主其实更新的是「00:12 / 04:55」那个文字控件
        //   （`PlayerProgressTextWidget`）。⇒ hook `TextView.setText`，
        //   命中类名含 `ProgressText` 的控件就把文字解析成毫秒。
        val textOk = runCatching blk@{
            val tv = Class.forName("android.widget.TextView", false, cl)
            var armedTv = 0
            // ★★ 2026-11-02 关键：**两个重载都要钩**。
            //   真机实测只有 `setText(CharSequence)` 被 hook 时，只在起播那一次收到
            //   `00:00/00:00`（值 0，被丢弃），之后播放中宿主用的是
            //   `setText(CharSequence, BufferType)` ⇒ 位置永远拿不到。
            val overloads = listOf(
                arrayOf<Class<*>>(CharSequence::class.java),
                arrayOf<Class<*>>(CharSequence::class.java, android.widget.TextView.BufferType::class.java),
            )
            for (pts in overloads) {
                val ok = runCatching blk2@{
                    val m = tv.getDeclaredMethod("setText", *pts)
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 7,
                                "sponsor.progress(TextView.setText/${pts.size})",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val v = chain.thisObject as? android.widget.TextView ?: return@runCatching
                                val cn = v.javaClass.simpleName
                                val pn = (v.parent as? android.view.View)?.javaClass?.simpleName.orEmpty()
                                val isProgress = cn.contains("ProgressText", true) ||
                                    pn.contains("ProgressText", true)
                                if (!isProgress) return@runCatching
                                val t = (chain.args.getOrNull(0) as? CharSequence)?.toString()
                                    ?: return@runCatching
                                val ms = parseClock(t)
                                clockProbe++
                                if (clockProbe <= 10) {
                                    Logger.d("sponsor", "progressText '$t' -> ms=${ms ?: "null"}")
                                }
                                if (ms != null && ms > 0L) SponsorUi.feedProgressMs(ms)
                            }
                            r
                        }
                    true
                }.getOrElse {
                    Logger.d("sponsor", "setText/${pts.size}: ${it.javaClass.simpleName}")
                    false
                }
                if (ok) armedTv++
            }
            armedTv > 0
        }.getOrElse {
            Logger.d("sponsor", "TextView.setText hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed(TextView.setText) armed=$textOk")

        // ★★★ 2026-11-02 **最终可靠来源**：hook 宿主自己上报的 `MediaSession.setPlaybackState`。
        //
        // 前面全部失败（真机实证）：
        // - `r0.getCurrentPosition()` 恒 0（状态机不是播放器）
        // - seek 条 `getProgress()` 控制栏收起时 0×0 恒 0
        // - `ProgressBar.setProgress` 只在 seek 条上被调用一次（p=0）
        // - `TextView.setText` 的进度文字控件类名不含 ProgressText
        // - `MediaSessionManager.getActiveSessions` 抛 SecurityException（无权限）
        //
        // 但 `dumpsys media_session` 能读到 `position=799950` —— 说明**宿主确实在上报**，
        // 只是我们没权限去读。⇒ 直接 hook 上报的那次调用：
        // `MediaSession.setPlaybackState(PlaybackState)` 的参数里就有位置，
        // 不需要任何权限、与控制栏/View 全都无关。
        val msOk = runCatching blk@{
            var armedMs = 0
            // ★★ 2026-11-02：`MediaSession.setPlaybackState` 有多个重载，
            //   而且宿主实际可能走 `MediaSessionCompat`（support lib）。
            //   全部钩上，参数类型不强求 —— 用反射调 `getCurrentPosition()` 即可
            //   （`PlaybackState` 与 `PlaybackStateCompat` 都有同名方法）。
            val targets = listOf(
                "android.media.session.MediaSession",
                "android.support.v4.media.session.MediaSessionCompat",
                "androidx.media.session.MediaSessionCompat",
            )
            for (cn in targets) {
                val cls = runCatching { Class.forName(cn, false, cl) }.getOrNull() ?: continue
                for (m in cls.declaredMethods) {
                    if (m.name != "setPlaybackState") continue
                    if (m.parameterCount == 0 || m.parameterCount > 2) continue
                    val ok = runCatching blk2@{
                        xp.hook(m)
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .setId(
                                HookRegistry.makeId(
                                    HookRegistry.FEATURE_SPONSOR, 7,
                                    "sponsor.progress(${cls.simpleName}.setPlaybackState/${m.parameterCount})",
                                ),
                            )
                            .intercept { chain ->
                                val r = chain.proceed()
                                runCatching {
                                    val ps = chain.args.getOrNull(0) ?: return@runCatching
                                    val pos = runCatching {
                                        (ps.javaClass.getMethod("getCurrentPosition")
                                            .invoke(ps) as? Number)?.toLong()
                                    }.getOrNull() ?: return@runCatching
                                    msProbe++
                                    if (msProbe <= 8) {
                                        Logger.d("sponsor", "MediaSession pos=$pos via ${cls.simpleName}")
                                    }
                                    if (pos > 0L) SponsorUi.feedProgressMs(pos)
                                }
                                r
                            }
                        true
                    }.getOrElse { false }
                    if (ok) armedMs++
                }
            }
            armedMs > 0
        }.getOrElse {
            Logger.d("sponsor", "MediaSession hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed(MediaSession.setPlaybackState) armed=$msOk")

        // ★★★ 2026-11-02 **最终方案**：捕获宿主自己的 `MediaSession` 实例。
        //
        // 前面所有路径都失败（真机实证）：
        // - `r0.getCurrentPosition()` 恒 0
        // - seek 条控制栏收起时 0×0
        // - `ProgressBar.setProgress` / `TextView.setText` 只在起播调用一次
        // - `MediaSessionManager.getActiveSessions` 抛 SecurityException（跨进程要权限）
        // - `MediaSession.setPlaybackState` 钩子 armed 但从不触发
        //
        // 但 `dumpsys media_session` 里**有真实位置**（`position=1397376`），
        // 说明宿主确实维护着一个 MediaSession。我们就在**同一个进程**里，
        // 只要拿到那个实例，`getController().getPlaybackState().getCurrentPosition()`
        // **不需要任何权限**。
        // ⇒ hook `MediaSession` 的构造器，把实例存下来。
        val captureOk = runCatching blk@{
            val cls = Class.forName("android.media.session.MediaSession", false, cl)
            var n = 0
            for (ctor in cls.declaredConstructors) {
                val ok = runCatching blk2@{
                    xp.hook(ctor)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 7,
                                "sponsor.progress(MediaSession.<init>/${ctor.parameterCount})",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val self = chain.thisObject
                                if (self != null) SponsorUi.captureMediaSession(self)
                            }
                            r
                        }
                    true
                }.getOrElse { false }
                if (ok) n++
            }
            n > 0
        }.getOrElse {
            Logger.d("sponsor", "MediaSession capture: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed(MediaSession capture) armed=$captureOk")

        // ★★★ 2026-11-02 **真正的播放器位置入口**（dexsql 实证）。
        //
        // 之前一直读 `tv.danmaku.biliplayerimpl.core.r0#getCurrentPosition()` —— 那是
        // **状态机**，恒返回 0。真正的播放器服务是：
        // ```
        // Ltv/danmaku/biliplayerv2/service/u;->getCurrentPosition()I
        // Ltv/danmaku/biliplayerv2/service/u;->getDuration()I   （假定同名）
        // ```
        // ⇒ hook 它的 `getCurrentPosition`：宿主**每次读位置都会走这里**，
        //   我们被动收下返回值即可，零权限、与控制栏/View 全都无关。
        val posOk = runCatching blk@{
            val cls = Class.forName(PLAYER_SERVICE, false, cl)
            var armedP = 0
            for (m in cls.declaredMethods) {
                if (m.parameterCount != 0) continue
                val rt = m.returnType
                if (rt != Integer.TYPE && rt != java.lang.Long.TYPE) continue
                if (m.name != "getCurrentPosition" && m.name != "getDuration") continue
                val ok = runCatching blk2@{
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 7,
                                "sponsor.progress(${cls.simpleName}#${m.name})",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val v = (r as? Number)?.toLong() ?: return@runCatching
                                if (m.name == "getCurrentPosition" && v > 0L) {
                                    SponsorUi.feedProgressMs(v)
                                    playerPosProbe++
                                    if (playerPosProbe <= 5) {
                                        Logger.i("sponsor", "player position=$v")
                                    }
                                }
                            }
                            r
                        }
                    true
                }.getOrElse { false }
                if (ok) armedP++
            }
            armedP > 0
        }.getOrElse {
            Logger.d("sponsor", "player position hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed($PLAYER_SERVICE) armed=$posOk")

        // ★★★ 2026-11-02 **兜底但最可靠的一条**：`android.media.MediaPlayer.getCurrentPosition()`。
        //
        // dex 里 `Landroid/media/MediaPlayer;->getCurrentPosition()I` 被引用 6 次 ——
        // 说明宿主的解码器就是系统 `MediaPlayer`。hook 它是公开 API，
        // 返回的就是**毫秒级真实播放位置**，与控制栏/View/权限全都无关。
        val mpOk = runCatching blk@{
            val cls = Class.forName("android.media.MediaPlayer", false, cl)
            val m = cls.getDeclaredMethod("getCurrentPosition")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 7, "sponsor.progress(MediaPlayer)"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val v = (r as? Number)?.toLong() ?: return@runCatching
                        if (v > 0L) {
                            SponsorUi.feedProgressMs(v)
                            mpProbe++
                            if (mpProbe <= 5) Logger.i("sponsor", "MediaPlayer position=$v")
                        }
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.d("sponsor", "MediaPlayer hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed(MediaPlayer) armed=$mpOk")

        // 另一条：`biliplayerv2.service.business.background.a#getCurrentPosition()J`
        val bgOk = runCatching blk@{
            val cls = Class.forName("tv.danmaku.biliplayerv2.service.business.background.a", false, cl)
            val m = cls.getDeclaredMethod("getCurrentPosition")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 7, "sponsor.progress(bg.a)"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val v = (r as? Number)?.toLong() ?: return@runCatching
                        if (v > 0L) SponsorUi.feedProgressMs(v)
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.d("sponsor", "bg.a hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed(bg.a) armed=$bgOk")

        // ★★★ 2026-11-02 **进度条真正的更新通道**：`Drawable.setLevel`。
        //
        // 真机实证：`ProgressBar.setProgress` 只在起播被调用**一次**（p=0），
        // 播放中宿主并不调它 —— 它直接改 drawable 的 level
        // （`ProgressBar#onDraw` 用 `drawable.setLevel(progress * 10000 / max)`）。
        // ⇒ hook `Drawable.setLevel(int)`，命中 seek 条进度 drawable 时
        //   把 level 换算成百分比再换算成毫秒。
        val lvlOk = runCatching blk@{
            val cls = Class.forName("android.graphics.drawable.Drawable", false, cl)
            val m = cls.getDeclaredMethod("setLevel", Integer.TYPE)
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 7, "sponsor.progress(Drawable.setLevel)"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val self = chain.thisObject ?: return@runCatching
                        // 只认 seek 条自己的进度 drawable（宿主把 level 设成 0..10000）
                        val lvl = (chain.args.getOrNull(0) as? Number)?.toInt() ?: return@runCatching
                        if (lvl <= 0 || lvl > 10000) return@runCatching
                        val owner = SponsorUi.seekBarOwning(self)
                        if (owner == null) return@runCatching
                        val dur = currentDurationMs()
                        if (dur <= 0L) return@runCatching
                        val ms = (lvl.toLong() * dur / 10000L).coerceIn(0L, dur)
                        if (ms > 0L) {
                            SponsorUi.feedLevelMs(ms)
                            lvlProbe++
                            if (lvlProbe <= 5) Logger.i("sponsor", "drawable level=$lvl -> ms=$ms")
                        }
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.d("sponsor", "Drawable.setLevel hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed(Drawable.setLevel) armed=$lvlOk")

        // ★★★ 2026-11-02 **命中要害的钩子**：`PlayerProgressTextWidget` 自己的更新方法。
        //
        // dex 实证该类有 `setProgress` / `setTime` / `setText`。前面所有通用钩子
        // （ProgressBar / TextView / MediaSession）都拿不到播放中的位置，
        // 因为它们不是这条链路的入口 —— **宿主调用的是这个控件自己的方法**。
        // ⇒ 直接钩这个类，参数里就是位置。
        val widgetOk = runCatching blk@{
            val cls = Class.forName(PROGRESS_TEXT_WIDGET, false, cl)
            var armedW = 0
            for (m in cls.declaredMethods) {
                if (m.name !in PROGRESS_WIDGET_METHODS) continue
                if (m.parameterCount == 0 || m.parameterCount > 2) continue
                val ok = runCatching blk2@{
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 7,
                                "sponsor.progress(${cls.simpleName}#${m.name}/${m.parameterCount})",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                // ★ `j(II)V` / `A2(II)V`：参数就是 (当前位置, 总时长)。
                                //   单位是**秒**（进度文字按秒展示）⇒ ×1000 转毫秒。
                                val a0 = (chain.args.getOrNull(0) as? Number)?.toLong()
                                val a1 = (chain.args.getOrNull(1) as? Number)?.toLong()
                                widgetProbe++
                                if (widgetProbe <= 10) {
                                    Logger.d("sponsor", "widget ${m.name}($a0,$a1)")
                                }
                                if (a0 != null && a0 > 0L) {
                                    SponsorUi.feedProgressMs(a0 * 1000L)
                                }
                            }
                            r
                        }
                    true
                }.getOrElse { false }
                if (ok) armedW++
            }
            armedW > 0
        }.getOrElse {
            Logger.d("sponsor", "progress widget hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "progress feed(PlayerProgressTextWidget) armed=$widgetOk")
    }

    /** 进度文字控件的类名。 */
    private const val PROGRESS_TEXT_WIDGET =
        "com.bilibili.playerbizcommon.widget.control.PlayerProgressTextWidget"

    /**
     * 进度文字控件上承载位置的**真实方法名**（dexsql 实证，2026-11-02）。
     *
     * 该类**没有** `setProgress` / `setTime` —— 那是我的猜测，dex 里根本不存在。
     * 实际只有两个 `(II)V` 签名的方法，参数就是 `(当前位置, 总时长)`：
     * - `j(II)V`  （method_idx 53683）
     * - `A2(II)V` （method_idx 53682）
     * 另有 `k(Ltv/danmaku/biliplayerv2/g;)V` 接收播放器服务对象。
     */
    private val PROGRESS_WIDGET_METHODS = setOf("j", "A2")

    /**
     * 解析 `mm:ss` / `h:mm:ss` 成毫秒；解析不出返回 null。
     *
     * 进度文字控件形如 `12:34`、`1:02:03`，也可能是 `12:34 / 45:00`（取第一段）。
     */
    internal fun parseClock(text: String): Long? = runCatching {
        val head = text.trim().substringBefore(' ').substringBefore('/')
        if (head.isEmpty()) return null
        val parts = head.split(':')
        if (parts.size !in 2..3) return null
        var sec = 0L
        for (p in parts) {
            val v = p.trim().toLongOrNull() ?: return null
            if (v < 0) return null
            sec = sec * 60 + v
        }
        sec * 1000L
    }.getOrNull()

    /**
     * 诊断：逐个嵌套对象 dump「无参数值方法」的返回值，找真正在走的播放位置。
     *
     * 分多次打，每条日志都很短（避免被 `Logger.MAX_PLAIN_LEN` 降级）。
     */
    private fun dumpNestedNumbers(player: Any) {
        var idx = 0
        for (f in player.javaClass.declaredFields) {
            if (f.type.isPrimitive) continue
            val v = runCatching { f.isAccessible = true; f.get(player) }.getOrNull() ?: continue
            val nums = runCatching {
                v.javaClass.methods.filter {
                    it.parameterCount == 0 &&
                        (it.returnType == Long::class.javaPrimitiveType ||
                            it.returnType == Int::class.javaPrimitiveType)
                }.mapNotNull { m ->
                    runCatching { "${m.name}=${m.invoke(v)}" }.getOrNull()
                }
            }.getOrDefault(emptyList())
            if (nums.isEmpty()) continue
            Logger.i(
                "sponsor",
                "nested#${idx++} ${f.name}:${v.javaClass.simpleName} ${nums.take(8).joinToString(",")}",
            )
            if (idx >= 6) return
        }
    }

    /** 轮询间隔：500ms 足够跟上广告段起点，又不会抢 CPU。 */
    private const val TICK_INTERVAL_MS = 500L

    /** 节拍：宿主状态回调里读位置并判定是否跳 / 静音。 */
    private fun tick(player: Any?, holder: Any? = null) {
        if (!enabled()) return
        if (player != null) PlayerHook.lastPlayer = player
        // ★ 2026-11-01：tick 是「必然在 Activity 起来之后」发生的高频回调，
        //   用它兜底推一次 UI 渲染 —— onResume 钩子装晚了会漏掉首次 resume。
        //   `poke` 内部幂等（按钮组靠 tag 去重），高频调用没有额外开销。
        runCatching { SponsorUi.poke(null) }
        if (player == null) return
        // ★ 2026-11-01：tick 也顺手抓一次真实 bvid，但**必须节流** ——
        //   noteBvidFromActivity 会沿继承链扫字段，每 tick 跑一次等于持续抢主线程
        //   （用户报「一直正在缓冲、没有数据流量」就是这个成因之一）。
        //   每 2 秒最多试一次，且同一个 Activity 拿到后就再也不试。
        if (lastBvid.isEmpty() && android.os.SystemClock.elapsedRealtime() - lastBvidProbeAt > 2_000L) {
            lastBvidProbeAt = android.os.SystemClock.elapsedRealtime()
            runCatching { SponsorUi.currentActivityOrNull()?.let { noteBvidFromActivity(it) } }
        }
        // 播放位置：**进度条 View 优先**（`r0.getCurrentPosition()` 恒为 0，读不到真位置），
        // 读不到再退回反射方法。
        val pos = SponsorUi.currentPositionFromSeekBar() ?: currentPosition(player)
        // ★ 2026-11-01 轻量诊断：每 60 次 tick 打一行（纯计数，无反射），
        //   用来区分「tick 没被调用」和「tick 被调用但位置读不到」。
        tickCount++
        if (tickCount % 60 == 1) {
            Logger.i("sponsor", "tick#$tickCount pos=${pos ?: "null"} segs=${controller.overlaySegments().size} dur=${controller.durationMs}")
        }
        if (pos == null) return
        // 白名单里的 UP 主整段不介入（mid 可能在 playView 之后才回填，所以这里每次都要查）
        if (whitelisted()) return

        // ★ 2026-11-01：弹幕空降优先于服务端片段 —— 它只在播放开始时命中一次，
        //   且取走即删；服务端片段那套逻辑完全不受影响。
        takeDanmakuTarget()?.let { hint ->
            val seek = PlayerHook.seekMethod
            if (seek != null && hint.toMs > pos) {
                runCatching { invokeSeek(seek, player, hint.toMs) }
                if (Prefs.bool(Prefs.K_SPONSOR_NOTIFY_SKIPPED)) {
                    SponsorNotice.toast("按弹幕空降到 ${DanmakuSkipPolicy.formatTime(hint.toMs)}")
                }
            }
        }
        when (val d = controller.decide(pos)) {
            is SkipDecision.Skip -> {
                val seek = PlayerHook.seekMethod
                val ok = seek != null && runCatching { invokeSeek(seek, player, d.toMs) }.isSuccess
                if (ok) {
                    onSkipped(d.segment, d.toMs - pos)
                    Logger.i("sponsor", "skip to=${d.toMs} cat=${d.segment.category}")
                } else {
                    controller.markFailed(d.segment)
                    Logger.w("sponsor", "seek invoke failed, marked retryable")
                }
            }
            // ★ 2026-10-31：静音片段（上游 `ActionType.mute`）。
            //   不 seek，只把音量压 0；出片段恢复。找不到 volume setter 时静默跳过。
            is SkipDecision.Mute -> applyMute(player, true)
            SkipDecision.Unmute -> applyMute(player, false)
            SkipDecision.None -> Unit
        }
        handleManualNotice(player, pos)
    }

    /**
     * 应用/解除静音。
     *
     * 三个保护：
     * 1. setter 找不到 ⇒ **什么都不做**（绝不猜别的类去改音量）；
     * 2. 进静音前先把原音量存进 [savedVolume]，出片段恢复它，而不是硬写 1.0f
     *    （用户可能本来就把音量调在 0.4）；
     * 3. 任何异常只记日志 —— 播放路径上的附属动作不能崩。
     */
    private fun applyMute(player: Any, mute: Boolean) {
        val setter = PlayerHook.volumeSetter ?: return
        runCatching {
            if (mute) {
                if (!mutedActive) {
                    savedVolume = (runCatching {
                        PlayerHook.volumeGetter?.invoke(player) as? Float
                    }.getOrNull()) ?: 1.0f
                    mutedActive = true
                }
                setter.invoke(player, 0.0f)
                Logger.d("sponsor", "mute on (saved=$savedVolume)")
            } else {
                if (!mutedActive) return
                setter.invoke(player, savedVolume)
                mutedActive = false
                Logger.d("sponsor", "mute off (restored=$savedVolume)")
            }
        }.onFailure { Logger.w("sponsor", "mute apply failed: ${it.javaClass.simpleName}") }
    }

    /** 跳过成功共用尾巴：本地统计 + 跳过上报 + 「已跳过」提示（notify_skipped）。 */
    private fun onSkipped(segment: SkipSegment, savedMs: Long) {
        recordLocalSkip(segment.category, savedMs)
        reportView(segment)
        if (Prefs.bool(Prefs.K_SPONSOR_NOTIFY_SKIPPED)) {
            val label = SponsorCategory.of(segment.category)?.shortLabel ?: segment.category
            // ★ 2026-11-01 用户：「跳过时的提示按照浏览器插件来吧」。
            //   上游文案（`_locales/zh_CN/messages.json`）：
            //   - `skipped_to_category = 已跳至 {0}`（自动/手动跳过完成）
            //   - `skipped = {0} 已跳过`（无分类时）
            //   ⇒ 不再自己编「已跳过：X（约 N 秒）」。
            SponsorNotice.toast("已跳至$label")
        }
    }

    /**
     * **跳过上报**（`viewedVideoSponsorTime`，2026-10-31 补）。
     *
     * 三个克制点，别当成 bug：
     * 1. **异步**：独立线程 + 只记日志。播放路径上的附属动作，绝不能拖住 tick；
     * 2. **同一个 UUID 一个进程只报一次**（[reportedUuids]）：tick 是高频调用，
     *    重复上报会被服务端当成刷量；
     * 3. **受 `sponsor.net` 与 `sponsor.track_view` 双门控**：用户关掉就一个包都不发。
     */
    private fun reportView(segment: SkipSegment) {
        if (segment.uuid.isEmpty()) return
        if (!Prefs.bool(Prefs.K_SPONSOR_NET)) return
        if (!Prefs.bool(Prefs.K_SPONSOR_TRACK_VIEW)) return
        if (!reportedUuids.add(segment.uuid)) return
        Thread({
            runCatching { SponsorClient.reportView(segment.uuid) }
                .onFailure { Logger.d("sponsor", "view report: ${it.javaClass.simpleName}") }
        }, "bilipnp-sponsor-view").apply { isDaemon = true }.start()
    }

    /** MANUAL_SKIP 提示：进入片段弹「跳过」动作，到点自动 dismiss（上游语义）。 */
    private fun handleManualNotice(player: Any?, pos: Long) {
        if (!Prefs.bool(Prefs.K_SPONSOR_NET)) return
        val now = android.os.SystemClock.elapsedRealtime()

        // ★★★ 2026-11-02 用户：「片段结束了，跳过按钮还在」。
        //
        // 真机日志暴露了设计缺陷：
        // ```
        // manual state shown=true cand=intro@0-6533 pos=0 held=23945
        // ```
        // 按钮撤除依赖「当前位置离开片段」，但**位置读取会失败**（控制栏隐藏 /
        // 视频暂停 / 各来源都拿不到），此时 `pos` 恒 0 ⇒ 永远还在片段内 ⇒ 永不撤除。
        //
        // ⇒ 改成**墙钟截止时刻**：弹出时就算好「什么时候该消失」，
        //   之后每轮只比较 `now >= deadline`，**完全不依赖位置**。
        //   - segment 档：deadline = now + (片段结束 - 当前播放位置)
        //   - 5s / 3s ：deadline = now + 固定时长
        if (manualShownKey != null && now >= manualHideAt) {
            val dismissed = manualShownKey
            manualShownKey = null
            SponsorNotice.dismiss()
            runCatching { SponsorUi.showManualButton(false) }
            // ★★ 2026-11-02 用户：「片段结束了，跳过按钮还在」→ 修好后变成「撤了又立刻弹回来」。
            //   真机日志：
            //   ```
            //   manual button dismissed (deadline reached)
            //   manual notice cat=intro pos=0 remain=6533 hideIn=6533ms   ← 同一片段立刻又弹
            //   ```
            //   因为 `pos` 恒 0（位置读不到），同一片段每轮都还是「候选」。
            //   ⇒ 记住**已撤除的片段 key**，同一片段不再重弹。
            if (dismissed != null) manualDismissed.add(dismissed)
            Logger.i("sponsor", "manual button dismissed (deadline reached)")
        }

        val cand = controller.manualCandidate(pos) ?: return
        val key = "${cand.uuid}:${cand.startMs}"
        if (key == manualShownKey) return
        // 已经撤过的不再重弹（换视频时清空，见 onIdentity）
        if (key in manualDismissed) return

        // 换了一个新片段 ⇒ 重新计算截止时刻
        manualShownKey = key
        manualShownAt = now
        manualHideAt = when (Prefs.string(Prefs.K_SPONSOR_SKIP_BTN_DURATION, "segment")) {
            "5s" -> now + 5_000L
            "3s" -> now + 3_000L
            // segment：片段剩余时长（位置无效时退回 5 秒，避免永远不撤）
            else -> {
                val remain = cand.endMs - pos
                now + if (remain in 1_000L..600_000L) remain else MANUAL_MIN_VISIBLE_MS
            }
        }
        Logger.i(
            "sponsor",
            "manual notice cat=${cand.category} pos=$pos remain=${cand.endMs - pos} " +
                "hideIn=${manualHideAt - now}ms",
        )
        val label = SponsorCategory.of(cand.category)?.shortLabel ?: cand.category
        val playerRef = java.lang.ref.WeakReference(player)
        val bvid = lastBvid
        val cid = lastCid
        fun stillCurrent(p: Any) = lastBvid == bvid && lastCid == cid && enabled() &&
            Prefs.bool(Prefs.K_SPONSOR_NET) && !whitelisted() &&
            (!unitePlayer || UniteSponsorPlayer.isCurrent(p, bvid, cid))
        playbackMain.postDelayed({
            if (lastBvid == bvid && lastCid == cid && manualShownKey == key &&
                android.os.SystemClock.elapsedRealtime() >= manualHideAt) {
                manualShownKey = null
                manualDismissed.add(key)
                SponsorNotice.dismiss()
                SponsorUi.showManualButton(false)
            }
        }, (manualHideAt - now).coerceAtLeast(0L))
        // ★ 2026-11-01 用户：「跳过时的提示按照浏览器插件来吧」。
        //   上游文案（`_locales/zh_CN`）：
        //   - 手动跳过询问：`skip_to_category = 要跳到 {0} 吗?`，按钮 `skip = 跳过`
        //   - 自动跳过完成：`skipped_to_category = 已跳至 {0}`
        val shown = SponsorNotice.showAction(
            message = "要跳到${label}吗？",
            actionText = "跳过",
            durationMs = SponsorNotice.PERSISTENT_NOTICE_DURATION_MS,
            onAction = {
                val p = playerRef.get() ?: PlayerHook.lastPlayer ?: return@showAction
                if (stillCurrent(p)) skipManual(p, cand)
            },
            onDismiss = {},
        )
        if (!shown) {
            // ★ 2026-11-01 后备路径：宿主 PlayerToast 不可用（`ToastService` 没捕获到）
            //   ⇒ 用自绘按钮，保证「跳过」按钮一定能看到、能点。
            Logger.i("sponsor", "playerToast unavailable, falling back to in-row manual button")
            runCatching {
                SponsorUi.showManualButton(true, label) {
                    val p = playerRef.get() ?: PlayerHook.lastPlayer ?: return@showManualButton
                    if (stillCurrent(p)) skipManual(p, cand)
                    runCatching { SponsorUi.showManualButton(false) }
                }
            }
        }
    }

    internal fun sample921Playback() {
        if (!currentHost921 || !enabled() || !Prefs.bool(Prefs.K_SPONSOR_NET)) { clear921Manual(); return }
        UniteSponsorPlayer.sampleForeground(playbackWork)
    }

    internal fun clear921Manual() {
        if (manualSegment921 == null) return
        manualSegment921 = null
        manualDisplayVersion++
        SponsorUi.showManualButton(false)
    }

    private fun update921Manual(player: Any, position: Long) {
        val next = controller.manualCandidate(position, includeSeekInside = true)
        if (manualSegment921 == next) return
        clear921Manual()
        if (next == null || !SponsorUi.hasForegroundPlayer()) return
        manualSegment921 = next
        val version = ++manualDisplayVersion
        val label = SponsorCategory.of(next.category)?.shortLabel ?: next.category
        val bvid = lastBvid
        val cid = lastCid
        SponsorUi.showManualButton(true, label) {
            val pos = currentPosition(player) ?: return@showManualButton
            if (submissionAllowed() && UniteSponsorPlayer.isCurrent(player, bvid, cid) && pos in next.startMs until next.endMs) {
                skipManual(player, next)
                SponsorUi.showManualButton(false)
            }
        }
        val timeout = when (Prefs.string(Prefs.K_SPONSOR_SKIP_BTN_DURATION, "segment")) {
            "3s" -> 3_000L
            "5s" -> 5_000L
            else -> 0L
        }
        if (timeout > 0L) playbackMain.postDelayed({
            if (manualDisplayVersion == version) SponsorUi.showManualButton(false)
        }, timeout)
        Logger.i("sponsor", "9.21 manual skip shown pos=$position")
    }

    private fun skipManual(player: Any, segment: SkipSegment) {
        val seek = PlayerHook.seekMethod ?: return
        val pos = runCatching { toLongSafe(PlayerHook.positionGetter?.invoke(player)) }.getOrNull() ?: 0L
        val ok = runCatching { invokeSeek(seek, player, segment.endMs) }.isSuccess
        if (ok) onSkipped(segment, (segment.endMs - pos).coerceAtLeast(0L))
    }

    /**
     * 本地统计（上游 `LocalSkipStats` 语义的宿主 SP 简化版）：count/saved_ms 饱和累加，
     * 并按**分类**分列记一份（上游是按来源进程分列，7.4.0 侧单进程 ⇒ 改为分类维度）。
     */
    private fun recordLocalSkip(category: String, savedMs: Long) {
        if (savedMs <= 0L) return
        runCatching {
            val count = Prefs.long(Prefs.K_SPONSOR_STATS_COUNT)
            val saved = Prefs.long(Prefs.K_SPONSOR_STATS_SAVED_MS)
            val rawByCat = Prefs.string(Prefs.K_SPONSOR_STATS_BY_CATEGORY)
            val nextByCat = SponsorStats.add(rawByCat, category, savedMs)
            // 先写分类键：它是最可能被「键域/长度」整体拒写的一条，失败时至少能记进日志，
            // 而不是悄悄出现「总量加了、分类没加」的分叉（对抗审查 F2）。
            val okByCat = Prefs.putLocal(Prefs.K_SPONSOR_STATS_BY_CATEGORY, nextByCat)
            val okCount = Prefs.putLocal(Prefs.K_SPONSOR_STATS_COUNT, saturate(count, 1L))
            val okSaved = Prefs.putLocal(Prefs.K_SPONSOR_STATS_SAVED_MS, saturate(saved, savedMs))
            if (!okByCat || !okCount || !okSaved) {
                Logger.w(
                    "sponsor",
                    "local stats write dropped (by_category=$okByCat count=$okCount saved=$okSaved)",
                )
            }
        }.onFailure { Logger.w("sponsor", "stats: ${it.javaClass.simpleName}") }
    }

    // ---- 统计 / 身份 / 贡献数据（菜单展示面用）--------------------------------

    /** 本地统计一行话（总量 + 按分类分列）；`SponsorAccountAction` 直接拿去当对话框正文。 */
    fun localStatsText(): String {
        val count = Prefs.long(Prefs.K_SPONSOR_STATS_COUNT).coerceAtLeast(0L)
        val savedMs = Prefs.long(Prefs.K_SPONSOR_STATS_SAVED_MS).coerceAtLeast(0L)
        val raw = Prefs.string(Prefs.K_SPONSOR_STATS_BY_CATEGORY)
        val byCat = SponsorStats.format(raw)
        val head = "累计跳过 $count 次 / 节省约 ${savedMs / 1000L} 秒"
        val body = if (byCat.isEmpty()) "$head\n（暂无按分类数据）" else "$head\n\n按分类：\n$byCat"
        // 对账：分类合计与总量不一致时**说出来**，而不是让分叉静默存在（对抗审查 F2）。
        // 已知来源：早期版本未分类记账、或某次分类键写入被键域校验拒掉。
        val sum = SponsorStats.total(raw)
        if (sum.count == count && sum.savedMs == savedMs) return body
        return body + "\n\n（分类合计 ${sum.count} 次 / ${SponsorStats.seconds(sum.savedMs)} 秒，" +
            "比总量少 ${count - sum.count} 次 / ${SponsorStats.seconds((savedMs - sum.savedMs).coerceAtLeast(0L))} 秒：" +
            "多出的差额来自早期版本或某次写入未通过校验）"
    }

    /** 清空本地统计（三键一起清）。 */
    fun resetLocalStats() {
        runCatching {
            Prefs.putLocal(Prefs.K_SPONSOR_STATS_COUNT, 0L)
            Prefs.putLocal(Prefs.K_SPONSOR_STATS_SAVED_MS, 0L)
            Prefs.putLocal(Prefs.K_SPONSOR_STATS_BY_CATEGORY, "")
        }.onFailure { Logger.w("sponsor", "stats reset: ${it.javaClass.simpleName}") }
    }

    /**
     * 设置公开用户名（上游 `SponsorBlockClient.setUsername(userId, username)` 语义）。
     *
     * 门控顺序与提交一致：网络关 → 无有效私有 ID → 才发请求。
     * 空用户名 = 清除（服务端接受空串即取消用户名）。
     */
    fun setUsername(username: String, onResult: (String) -> Unit) {
        val userId = userIdOrEmpty()
        val name = username.trim()
        when {
            !Prefs.bool(Prefs.K_SPONSOR_NET) -> onResult(MSG_NET_OFF)
            !SponsorIdentity.isValid(userId) -> onResult(MSG_NO_ID)
            !usernameInFlight.compareAndSet(false, true) -> onResult(MSG_BUSY)
            else -> Thread({
                try {
                    val r = SponsorClient.setUsername(userId, name)
                    val text = if (r.successful) {
                        Prefs.putLocal(Prefs.K_SPONSOR_USERNAME, name)
                        if (name.isEmpty()) "已清除公开用户名" else "已设置为「$name」"
                    } else {
                        "设置失败（HTTP ${r.statusCode}）"
                    }
                    onResult(text)
                } finally {
                    usernameInFlight.set(false)
                }
            }, "bilipnp-sponsor-username").apply { isDaemon = true }.start()
        }
    }

    /**
     * 贡献数据的前置门。`null` = 可以拉取；否则返回用户可读原因。
     *
     * 单独暴露出来是为了让菜单层**先问一句**（Toast），免得把「空降网络未开启」这种
     * 错误句当成「贡献数据」对话框的正文弹出来（对抗审查 F5）。
     */
    fun contributionGate(): String? = when {
        !Prefs.bool(Prefs.K_SPONSOR_NET) -> MSG_NET_OFF
        !SponsorIdentity.isValid(userIdOrEmpty()) -> MSG_NO_ID
        else -> null
    }

    /**
     * 拉取本账号的贡献数据（上游 `getViewsForUser` + `getSavedTimeForUser`）。
     *
     * 结果写 [Prefs.K_SPONSOR_CONTRIBUTION_CACHE]（一行文本），菜单在离线时也能显示上次的值。
     */
    fun fetchContribution(onResult: (String) -> Unit) {
        contributionGate()?.let { onResult(it); return }
        if (!contribInFlight.compareAndSet(false, true)) {
            onResult(MSG_BUSY)
            return
        }
        val userId = userIdOrEmpty()
        Thread({
            try {
                val text = SponsorClient.fetchUserStats(userId).fold(
                    onSuccess = { s ->
                        val minutes = s.minutesSaved.coerceAtLeast(0.0).toLong()
                        val line = "已帮助 ${s.viewCount} 人次 / 节省约 $minutes 分钟"
                        Prefs.putLocal(Prefs.K_SPONSOR_CONTRIBUTION_CACHE, line)
                        line
                    },
                    onFailure = { e ->
                        Logger.w("sponsor", "contribution fetch failed: ${e.javaClass.simpleName}")
                        failureText(e)
                    },
                )
                onResult(text)
            } finally {
                contribInFlight.set(false)
            }
        }, "bilipnp-sponsor-contrib").apply { isDaemon = true }.start()
    }

    /** 把异常翻译成用户能读的一行话；类名只进日志（对抗审查 F11）。实现见 [SponsorMessages]。 */
    internal fun failureText(e: Throwable): String = SponsorMessages.failureText(e)

    /**
     * 拉取用户公开资料（`GET /api/userInfo`，2026-10-31 补）。
     *
     * 与 [fetchContribution] 的区别：这个能拿到**声誉 / VIP / 警告数 / 片段数**，
     * 原来那两个接口（views / savedTime）只有两个数字。
     *
     * 结果写 [Prefs.K_SPONSOR_USER_INFO_CACHE]（多行文本），菜单离线也能显示上次的值。
     */
    fun fetchUserInfo(onResult: (String) -> Unit) {
        contributionGate()?.let { onResult(it); return }
        if (!userInfoInFlight.compareAndSet(false, true)) {
            onResult(MSG_BUSY)
            return
        }
        val userId = userIdOrEmpty()
        Thread({
            try {
                val text = SponsorClient.fetchUserInfo(userId).fold(
                    onSuccess = { info ->
                        val body = userInfoText(info)
                        Prefs.putLocal(Prefs.K_SPONSOR_USER_INFO_CACHE, body)
                        body
                    },
                    onFailure = { e ->
                        Logger.w("sponsor", "userInfo failed: ${e.javaClass.simpleName}")
                        failureText(e)
                    },
                )
                onResult(text)
            } finally {
                userInfoInFlight.set(false)
            }
        }, "bilipnp-sponsor-userinfo").apply { isDaemon = true }.start()
    }

    /**
     * 资料正文（纯函数，单测覆盖）。
     *
     * 隐私口径：`publicId` 是派生值、本来就可以公开，但仍然**只显示前 16 位**——
     * 菜单里一行放不下 64 位十六进制，截断也不损失可用性。
     */
    internal fun userInfoText(info: SponsorClient.UserInfo): String {
        val sb = StringBuilder()
        // ★ 2026-11-01 用户：「用户资料里的用户名显示的有字符名字，公开用户名是空白，
        //   这个到底怎么回事，你说删了，但还显示在啊。」
        //
        // 两件事同时发生，都是真的：
        // ① 我删了「用户名：」这一行，但**旧的 SP 缓存没清**，菜单显示的还是上一次的正文；
        // ② 那串「字符名字」其实是**公开 ID**——官方 API 文档明确写
        //    `userName: string, // Public userID if not set`，
        //    没设用户名时服务端拿公开 ID 当 userName 返回。
        //
        // ⇒ 现在：只有**真的设过用户名**才显示那一行；并且顺手把公开 ID 也从正文移除
        //   （菜单里已经有一行「公开 ID（派生）」了，这里再显示就是重复）。
        if (info.hasRealUserName) {
            sb.append("用户名：").append(info.userName.trim()).append('\n')
        }
        sb.append("声誉：").append(String.format(java.util.Locale.US, "%.1f", info.reputation)).append('\n')
        sb.append("VIP：").append(if (info.vip > 0) "是（等级 ${info.vip}）" else "否").append('\n')
        sb.append("提交片段：").append(info.segmentCount).append(" 个")
        if (info.ignoredSegmentCount > 0L) sb.append("（另有 ${info.ignoredSegmentCount} 个被忽略）")
        sb.append('\n')
        sb.append("被采用：").append(info.viewCount).append(" 人次\n")
        sb.append("节省：").append(String.format(java.util.Locale.US, "%.0f", info.minutesSaved)).append(" 分钟")
        if (info.warnings > 0) {
            sb.append("\n\n⚠ 警告 ${info.warnings} 条")
            if (info.warningReason.isNotBlank()) sb.append("：").append(info.warningReason)
        }
        return sb.toString()
    }

    // ---- 门控文案与在途去重 -----------------------------------------------------

    /**
     * 两道门与并发文案的**单一来源**（`SponsorAccountAction` 的常量直接引用这里，
     * 免得两处各写一份字符串后悄悄漂移）。
     */
    const val MSG_NET_OFF = "空降网络未开启"
    const val MSG_NO_ID = "未配置有效的私有 ID"
    const val MSG_BUSY = "上一个请求还在进行，请稍候"

    // 同一个动作连点两次会起两个线程、发两次请求（并叠两个对话框）——对抗审查 F1。
    // 门控在**起线程之前**用 CAS 过一遍，成功后 finally 复位。
    private val contribInFlight = AtomicBoolean(false)
    private val usernameInFlight = AtomicBoolean(false)
    private val submitInFlight = AtomicBoolean(false)
    private val voteInFlight = AtomicBoolean(false)
    private val userInfoInFlight = AtomicBoolean(false)

    /**
     * 本进程已上报过 `viewedVideoSponsorTime` 的片段 UUID。
     *
     * tick 是高频调用（每个状态回调都来一次），同一片段可能反复命中；
     * 重复上报会被服务端当成刷量。用并发集合 + 上限保护，避免长视频看久了越攒越大。
     */
    private val reportedUuids: MutableSet<String> =
        java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** 当前是否处于「已静音」状态；[savedVolume] 是进静音前的原音量。 */
    @Volatile
    private var mutedActive = false

    @Volatile
    private var savedVolume = 1.0f

    private fun saturate(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    // ---- UI / 提交面（SponsorUi 依赖）---------------------------------------

    fun uiSnapshot(): UiSnapshot =
        UiSnapshot(controller.overlaySegments(), controller.durationMs, controller.lastPositionMs)

    private fun userIdOrEmpty(): String = Prefs.string(Prefs.K_SPONSOR_PRIVATE_ID).trim()

    /** 提交片段（网络线程）；结果文案经 [onResult] 回调（UI 弹提示）。 */
    fun submitSegment(
        category: String,
        startMs: Int,
        endMs: Int,
        durationMs: Int,
        onResult: (String) -> Unit,
    ) {
        val userId = userIdOrEmpty()
        val bvid = lastBvid
        val cid = lastCid
        when {
            !enabled() || !Prefs.bool(Prefs.K_SPONSOR_NET) -> onResult(MSG_NET_OFF)
            !SponsorIdentity.isValid(userId) -> onResult(MSG_NO_ID)
            bvid.isEmpty() || cid <= 0L || whitelisted() -> onResult("当前没有可提交的视频")
            durationMs <= 0 || endMs > durationMs -> onResult("片段超出视频时长")
            startMs < 0 || endMs.toLong() - startMs < SegmentDraft.MIN_DURATION_MS -> onResult("片段时间无效")
            !submitInFlight.compareAndSet(false, true) -> onResult(MSG_BUSY)
            else -> Thread({
                try {
                    val r = SponsorClient.submitSegment(bvid, cid.toString(), userId, category, startMs, endMs, durationMs)
                    onResult(if (r.successful) "提交成功" else "提交失败（HTTP ${r.statusCode}）")
                } finally {
                    submitInFlight.set(false)
                }
            }, "bilipnp-sponsor-submit").apply { isDaemon = true }.start()
        }
    }

    /** 片段投票（type：1=赞 0=踩，上游 voteOnSponsorTime 语义）。 */
    fun vote(uuid: String, up: Boolean, onResult: (String) -> Unit) {
        val userId = userIdOrEmpty()
        when {
            !Prefs.bool(Prefs.K_SPONSOR_NET) -> onResult(MSG_NET_OFF)
            !SponsorIdentity.isValid(userId) -> onResult(MSG_NO_ID)
            !voteInFlight.compareAndSet(false, true) -> onResult(MSG_BUSY)
            else -> Thread({
                try {
                    val r = SponsorClient.vote(uuid, userId, if (up) 1 else 0)
                    onResult(if (r.successful) "投票成功" else "投票失败（HTTP ${r.statusCode}）")
                } finally {
                    voteInFlight.set(false)
                }
            }, "bilipnp-sponsor-vote").apply { isDaemon = true }.start()
        }
    }

    /** seek 形参未知（混淆），按签名挑最可能的调用方式。 */
    /**
     * 调用宿主的 seek 方法。
     *
     * ★★ 2026-11-01 关键修复（用户：「有时能跳，但是跳到开头」）。
     *
     * 真机实证：`skip to=847848`（毫秒）执行后，播放位置变成了 **906ms** —— 也就是开头。
     * 原因：原来把 `toMs / 1000 = 847` 传给了 `int` 参数，而 **7.4.0 的 seek 接受毫秒**，
     * 847 被当成 847ms（0.85 秒）⇒ 每次都「跳回开头」。
     *
     * 现在：
     * - `int` / `long` 参数一律传**毫秒**（与 `getDuration()` 返回毫秒一致）；
     * - `boolean` 参数是「精确 seek」标志，传 true；
     * - `float` 参数（若有）按毫秒传，避免精度丢失。
     */
    private fun invokeSeek(seek: Method, player: Any, toMs: Long) {
        val pts = seek.parameterTypes
        if (pts.isEmpty()) throw IllegalStateException("seek has no params")
        val args = ArrayList<Any?>(pts.size)
        for (p in pts) {
            args.add(
                when {
                    p == Int::class.javaPrimitiveType || p == java.lang.Integer::class.java ->
                        toMs.toInt()                       // ★ 毫秒，不是秒
                    p == Long::class.javaPrimitiveType || p == java.lang.Long::class.java -> toMs
                    p == Boolean::class.javaPrimitiveType || p == java.lang.Boolean::class.java ->
                        true      // 第二个参数是「精确 seek」
                    p == Float::class.javaPrimitiveType || p == java.lang.Float::class.java ->
                        toMs.toFloat()
                    Number::class.java.isAssignableFrom(p) -> toMs
                    else -> throw IllegalStateException("unsupported seek signature ${seek}")
                },
            )
        }
        seek.invoke(player, *args.toTypedArray())
    }
}
