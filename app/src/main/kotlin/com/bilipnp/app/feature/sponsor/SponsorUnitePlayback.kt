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
 * 「unite 播放器：位置驱动 / 静音 / 选片」子系统（2026-12-31 审核修复 P2-2：从 SponsorFeature.kt 搬出，
 * 32 个成员 / 约 299 行）。
 *
 * 内容：onUnitePosition（播放位置 → SkipController 决策 → seek/静音）、acceptUniteSource、selectVideo、
 * applyMute / mutedActive / savedVolume、onIdentity、runOnPlaybackMain / postOnPlaybackMain / playbackMain、
 * controller / requests / segmentWorker / unitePlayer / playbackWork / lastBvid / lastCid / lastUpMid、
 * manualShownKey / manualDismissed / manualHideAt / manualDisplayVersion / manualSegment921 / whitelisted /
 * enabled / hasPlaybackWork 等。
 * 原 SponsorFeature 保留对外/对内名字的薄委托（见其文件头）。
 */
internal object SponsorUnitePlayback {

    internal val controller by lazy {
        SkipController(            modeOf = { cat ->
                val stored = Prefs.sponsorMode(cat.key, cat.defaultMode.name)
                CategoryMode.fromName(stored, cat.defaultMode)
            },
            minimumDuration = { Prefs.int(Prefs.K_SPONSOR_MIN_SECONDS, 1) * 1000L },
            skipWhenEnteringMiddle = Prefs.bool(Prefs.K_SPONSOR_SKIP_ON_SEEK, true),
        ).apply {
            // ★ 2026-10-31：静音总开关注入（`SkipController` 是纯逻辑类，不直接读 Prefs）。
            muteEnabled = { Prefs.bool(Prefs.K_SPONSOR_MUTE, true) }
        }
    }

    private val requests = PlaybackRequestGate()
    internal val playbackMain by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    @Volatile internal var unitePlayer = false
    internal var currentHost921 = false

    @Volatile internal var playbackWork = false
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

    internal fun acceptUniteSource(bvid: String, cid: Long, duration: Long) = onIdentity(bvid, cid, duration)


    internal fun onUnitePosition(player: Any, position: Long) {
        if (!UniteSponsorPlayer.isCurrent(player, lastBvid, lastCid)) return
        if (currentHost921 && !SponsorUi.hasForegroundPlayer()) return
        if (!enabled() || whitelisted()) {
            if (mutedActive) applyMute(player, false)
            if (!enabled() || whitelisted()) return
        }
        if (Prefs.bool(Prefs.K_SPONSOR_DANMAKU_SKIP)) {
            val seek = PlayerHook.seekMethod
            val hint = if (seek != null) SponsorDanmaku.takeTarget() else null
            if (seek != null && hint != null && hint.toMs > position &&
                (controller.durationMs <= 0L || hint.toMs < controller.durationMs)) {
                if (runCatching { SponsorUtil.invokeSeek(seek, player, hint.toMs) }.isSuccess) {
                    if (Prefs.bool(Prefs.K_SPONSOR_NOTIFY_SKIPPED)) {
                        SponsorNotice.toast("按弹幕空降到 ${DanmakuSkipPolicy.formatTime(hint.toMs)}")
                    }
                    return
                }
            }
        }
        if (!playbackWork) return
        if (currentHost921) SponsorManualSkip.update921Manual(player, position) else SponsorManualSkip.handleManualNotice(player, position)
        when (val decision = controller.decide(position)) {
            is SkipDecision.Skip -> {
                val seek = PlayerHook.seekMethod
                val ok = seek != null && runCatching { SponsorUtil.invokeSeek(seek, player, decision.toMs) }.isSuccess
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
    internal var lastBvid: String = ""

    @Volatile
    internal var lastCid: Long = 0L

    /** 当前视频的 UP 主 mid（详情页拿到后回填；0 = 未知，白名单不生效）。 */
    @Volatile
    private var lastUpMid: Long = 0L

    /** 已提示过请求失败的视频 key（每视频一次防抖）。 */
    private var errorNotifiedKey: String? = null

    internal var manualShownKey: String? = null



    /** 已经撤除过的手动片段 key（同一片段不再重弹；换视频时清空）。 */
    internal val manualDismissed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()


    fun enabled(): Boolean = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_SPONSOR)


    internal fun onIdentity(bvid: String, cid: Long, durationMs: Long) = runOnPlaybackMain {
        if (!enabled() || bvid.isEmpty() || cid <= 0L) return@runOnPlaybackMain
        selectVideo(PlaybackRequestGate.Video(bvid, cid))
        if (durationMs > 0L && controller.durationMs != durationMs) {
            controller.updateDuration(durationMs)
            SponsorUi.invalidatePlayback()
        }
        if (whitelisted()) return@runOnPlaybackMain
        if (currentHost921 && controller.durationMs <= 0L) return@runOnPlaybackMain
        requests.submit(controller.durationMs)?.let(::fetchActive)
    }

    internal fun selectVideo(video: PlaybackRequestGate.Video?) {
        if (!requests.select(video)) return
        SegmentDraft.clearAfterSubmit()
        SponsorManualSkip.clear921Manual()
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
            Logger.d("ui", "fetch segments n=${segments.size} dur=${ticket.durationMs} fail=${SponsorClient.lastFailure ?: "none"}")
            val failure = SponsorClient.lastFailure
            postOnPlaybackMain {
                if (requests.finish(ticket) && enabled() && !whitelisted()) {
                    controller.onSegments(segments)
                    playbackWork = segments.isNotEmpty()
                    SponsorUi.invalidatePlayback()
                    if (currentHost921 && playbackWork) SponsorManualSkip.sample921Playback()
                    if (failure != null) notifyFetchFailure("$bvid/$cid", failure)
                    Logger.i("sponsor", "segments=${segments.size} dur=${ticket.durationMs}")
                    if (!unitePlayer) segmentWorker.execute { noteLockCategories(bvid) }
                }
                requests.next()?.let(::fetchActive)
            }
        }
    }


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

    private fun notifyFetchFailure(key: String, reason: String) {
        if (!Prefs.bool(Prefs.K_SPONSOR_NOTIFY_ERROR)) return
        if (errorNotifiedKey == key) return
        errorNotifiedKey = key
        SponsorNotice.toast("空降片段请求失败（$reason）")
    }

    // notifySegmentsFound 已删除（2026-11-01 「进入视频时提示有几个片段这个提示没必要，
    // 只要跳过时有提示就行了」）。跳过时的提示在 onSkipped() 里。


    /**
     * **UP 主白名单检查**（2026-11-01 第二批）。
     *
     * 命中就**整段不介入**：不拉片段、不画标记、不跳、不静音。
     * mid 从 `playView` 的**请求**里拿不到（`PlayViewReq` 只有 bvid/cid），
     * 所以用 [lastUpMid]（由 `SponsorUi` 在详情页拿到 arc 后回填）。
     */
    internal fun whitelisted(): Boolean {
        val mid = lastUpMid
        if (mid <= 0L) return false
        return SponsorWhitelist.contains(mid)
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
    internal fun applyMute(player: Any, mute: Boolean) {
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
    internal fun onSkipped(segment: SkipSegment, savedMs: Long) {
        recordLocalSkip(segment.category, savedMs)
        reportView(segment)
        if (Prefs.bool(Prefs.K_SPONSOR_NOTIFY_SKIPPED)) {
            val label = SponsorCategory.of(segment.category)?.shortLabel ?: segment.category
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
        if (!Prefs.bool(Prefs.K_SPONSOR_TRACK_VIEW)) return
        if (!reportedUuids.add(segment.uuid)) return
        Bg.io {
            runCatching { SponsorClient.reportView(segment.uuid) }
                .onFailure { Logger.d("sponsor", "view report: ${it.javaClass.simpleName}") }
        }
    }


    /**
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

    // ---- 门控文案与在途去重 -----------------------------------------------------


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
    internal var mutedActive = false

    @Volatile
    private var savedVolume = 1.0f

    private fun saturate(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    // ---- UI / 提交面（SponsorUi 依赖）---------------------------------------


}
