package com.bilipnp.app.feature.sponsor

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import java.lang.ref.WeakReference
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.R
import java.util.WeakHashMap

/**
 * - 标题标签：详情页标题 TextView（id 名 `title`）追加「〔空降…〕」文案后缀，
 *   原文经 [titleOriginals] 保存，可恢复；
 *
 * 纯渲染，无 hook 面；宿主视图缺失时静默跳过（宁缺毋崩）。
 */
internal object SponsorUi {

    /**
     * ★ 9.18.0 适配（2026-11-10）：详情页 Activity 已从
     * `com.bilibili.video.videodetail.VideoDetailsActivity`（7.4.0，9.18.0 精确查询 0 命中）
     * 迁至 `com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity`（dexsql 实测在位）。
     */
    private const val VIDEO_ACTIVITY = "com.bilibili.ship.theseus.detail.UnitedBizDetailsActivity"

    /** 按钮组的 tag（组本身），单个按钮的 tag 是 `GROUP_TAG:BTN_ID`。 */
    private const val GROUP_TAG = "bilipnp.sponsor.buttons"
    private const val BTN_INFO = "info"
    private const val BTN_UPLOAD = "upload"
    private const val BTN_DELETE = "delete"
    private const val BTN_CANCEL = "cancel"
    private const val BTN_START = "start"

    internal val PROGRESS_ID_NAMES = listOf(
        "bbplayer_halfscreen_seekbar",
        "bbplayer_fullscreen_seekbar",
        "gemini_halfscreen_seekbar",
    )

    internal val SEEK_CLASS_NAMES = setOf(
        "com.bilibili.playerbizcommonv2.widget.seek.v3.PlayerSeekWidget3",
        "com.bilibili.video.story.view.StorySeekBar",
    )

    private const val MARKER_HEIGHT_DP = 3f
    private const val MIN_MARKER_WIDTH_DP = 2f
    private const val MARKER_ALPHA = 235

    /**
     * 底部控制栏的 id 名候选（**退化路径**用；主路径是「找字幕按钮取父容器」）。
     *
     * 这些名字来自宿主 APK 资源表（`aapt dump --values resources`）实查，
     * 不再是凭感觉猜：`player_controller` / `video_controller` / `player_controller_parent`。
     */
    private val CONTROL_BAR_ID_HINTS = listOf(
        "player_controller", "video_controller", "player_controller_parent",
        "bottom_control", "control_bottom", "media_controller",
    )

    /** 类名兜底（宿主自定义控制栏 ViewGroup）。**必须足够窄**，否则会命中评论区。 */
    private val CONTROL_BAR_CLASS_HINTS = listOf(
        "PlayerControlBar", "PlayerControlLayout", "BottomControlBar", "MediaControlBar",
    )


    private var snapshotProvider: (() -> SponsorFeature.UiSnapshot?)? = null
    private var labelProvider: (() -> String)? = null
    private var submitClickListener: ((Activity) -> Unit)? = null
    private var markersEnabled: (() -> Boolean)? = null

    private val markers = WeakHashMap<View, SegmentMarkerDrawable>()
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    @Volatile private var activityRef: WeakReference<Activity>? = null
    private var playerRoot: WeakReference<ViewGroup>? = null
    private var lastSeekHosts = emptyList<WeakReference<View>>()
    private var layoutPending = false
    private var groupPending = true
    private var playbackActivityName = VIDEO_ACTIVITY
    private var enablePlayback = true
    private var currentHost = false
    private var controls921: ViewGroup? = null
    private var restoreControls921: (() -> Unit)? = null
    private val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        if (!layoutPending) {
            layoutPending = true
            main.postDelayed({
                layoutPending = false
                discoverAndRender()
            }, 120L)
        }
    }

    private val currentActivity get() = activityRef?.get()
    private val currentDecor get() = playerRoot?.get()
    fun hasForegroundPlayer(): Boolean = currentActivity != null && currentDecor?.isAttachedToWindow == true

    private val sample921 = object : Runnable {
        override fun run() {
            if (currentDecor == null || currentActivity == null) return
            if (hasForegroundPlayer()) SponsorManualSkip.sample921Playback()
            main.postDelayed(this, 450L)
        }
    }

    fun install(
        context: Context,
        snapshotProvider: () -> SponsorFeature.UiSnapshot?,
        labelProvider: () -> String,
        submitClickListener: (Activity) -> Unit,
        markersEnabled: () -> Boolean = { true },
        activityClassName: String = VIDEO_ACTIVITY,
        enablePlayback: Boolean = true,
        currentHost: Boolean = false,
    ) {
        this.enablePlayback = enablePlayback
        this.currentHost = currentHost
        this.snapshotProvider = snapshotProvider
        this.labelProvider = labelProvider
        this.submitClickListener = submitClickListener
        this.markersEnabled = markersEnabled
        playbackActivityName = activityClassName
        val app = context.applicationContext as? Application
        app?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = resumed(activity)
            override fun onActivityPaused(activity: Activity) {
                if (currentHost && activity.javaClass.name == "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity") {
                    Sponsor921SpaceView.detach(activity.window.peekDecorView())
                }
                if (activity === currentActivity) activityRef = null
                if (activity.window.peekDecorView() === currentDecor) detachPlayerRoot()
            }
            override fun onActivityDestroyed(activity: Activity) = onActivityPaused(activity)
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
        main.post {
            if (currentActivity == null) currentActivityViaReflection()?.let(::resumed)
        }
        runCatching { SponsorFeature.installListScan() }
            .onFailure { Logger.w("sponsor", "list scan install: ${it.javaClass.simpleName}") }
    }

    private fun resumed(activity: Activity) {
        activityRef = WeakReference(activity)
        if (currentHost && activity.javaClass.name == "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity") {
            main.post { if (currentActivity === activity) Sponsor921SpaceView.refresh(activity.window.peekDecorView()) }
        }
        val isPlayback = enablePlayback && (activity.javaClass.name == playbackActivityName ||
            activity.javaClass.name == "com.bilibili.video.videodetail.VideoDetailsActivity")
        val root = if (isPlayback) activity.window.decorView as? ViewGroup else null
        if (root === currentDecor) return
        detachPlayerRoot()
        if (root == null) return
        playerRoot = WeakReference(root)
        groupPending = true
        root.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        discoverAndRender()
        if (currentHost) main.post(sample921)
    }

    private fun detachPlayerRoot() {
        main.removeCallbacks(sample921)
        currentDecor?.let { root ->
            root.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layoutListener)
            root.findViewWithTag<View>(MANUAL_BTN_TAG)?.let { (it.parent as? ViewGroup)?.removeView(it) }
            root.findViewWithTag<View>(GROUP_OVERLAY_TAG)?.let { (it.parent as? ViewGroup)?.removeView(it) }
        }
        manualClick = null
        if (currentHost) SponsorManualSkip.clear921Manual()
        clear921Controls()
        playerRoot = null
        lastSeekHosts = emptyList()
        markers.forEach { (view, mark) -> view.overlay.remove(mark) }
        markers.clear()
    }

    fun poke(activity: Any?) {
        if (activity is Activity) {
            if (android.os.Looper.myLooper() == main.looper) resumed(activity) else main.post { resumed(activity) }
        } else invalidatePlayback()
    }

    fun invalidatePlayback() {
        fun refresh() { if (currentHost) discoverAndRender() else renderMarkers() }
        if (android.os.Looper.myLooper() == main.looper) refresh()
        else main.post { refresh() }
    }

    fun currentActivityOrNull(): Activity? = currentActivity ?: currentActivityViaReflection()

    fun currentDecorOrNull(): ViewGroup? = currentActivityOrNull()?.window?.peekDecorView() as? ViewGroup

    /**
     * **反射取当前前台 Activity**（2026-11-01 兜底链的最后一环）。
     *
     * 为什么需要：真机日志实测两条推送路径都失效 ——
     * 1. `PartFixResumeHub` 的 `onResume` 钩子**在首次 resume 之后才装上**，
     *    那一次永远被漏掉；
     * 2. 它的备用路径（播放器 tick）也没起来：`positionGetter MISSED`
     *    ⇒ state 钩子没武装 ⇒ tick 一次都没跑。
     *
     * 走 `ActivityThread` 的 `mActivities` / `mResumedActivity` 是 Android 上
     * 取「当前前台 Activity」最通用的办法（不改宿主状态，只读）。
     */
    private fun currentActivityViaReflection(): Activity? = runCatching {
        val atCls = Class.forName("android.app.ActivityThread")
        val at = atCls.getMethod("currentActivityThread").invoke(null) ?: return@runCatching null
        // 先试 mResumedActivity（Android 10+ 常见）
        runCatching {
            val f = atCls.getDeclaredField("mResumedActivity").apply { isAccessible = true }
            (f.get(at) as? Activity)?.let { return@runCatching it }
        }
        // 再试 mActivities 里 resumed 的那个
        val f = atCls.getDeclaredField("mActivities").apply { isAccessible = true }
        val map = f.get(at) as? Map<*, *> ?: return@runCatching null
        for (v in map.values) {
            if (v == null) continue
            val rec = v.javaClass
            val resumed = runCatching {
                val paused = rec.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(v)
                if (paused) null else rec.getDeclaredField("activity").apply { isAccessible = true }.get(v) as? Activity
            }.getOrNull()
            if (resumed != null && !resumed.isFinishing) return@runCatching resumed
        }
        null
    }.getOrNull()

    /**
     * 9.24 的 aapt 重排了资源 ID：9.21 的 `control_container` 是 0x7f090c86，
     * 9.24 变成 0x7f090c92。按资源名解析，避免硬编码 ID 失效导致标记/按钮全都不渲染。
     */
    private fun controlContainer(root: View): View? {
        val id = root.resources.getIdentifier("control_container", "id", root.context.packageName)
        return if (id != 0) root.findViewById(id) else null
    }

    private fun discoverAndRender() {
        val root = currentDecor ?: return
        val activity = currentActivity ?: return
        if (idDiag.compareAndSet(false, true)) runCatching { dumpIds(root) }
        runCatching {
            if (currentHost) {
                // 9.24 的 UGC 详情页用 `video_area` / `video_area_float_layer_container` 这套布局，
                // 根本没有 `control_container`。找不到时退化成「整棵 decor」，让 seek 条扫描
                // 与浮层按钮组仍然工作（否则整段直接 return，按钮/标记全都没有）。
                val controls = (controlContainer(root) as? ViewGroup) ?: root
                val views = ArrayList<View>(100)
                collect(controls, views)
                lastSeekHosts = views.filter { isSeekView(it) && it.isShown && it.width > 0 }.map { WeakReference(it) }
                if (hostDiag.compareAndSet(false, true)) dumpPlayerTree(views)
                renderMarkers()
                reposition921Manual(root)
                // ★ 2026-12-20：**容器版优先**（它贴在宿主自己的控制栏里，位置正确）。
                //   只有容器版插不进去（9.24 某些页面没有 control_container 且找不到 row）时
                //   才退回浮层；两者同时存在就会出现「多一个按钮」。
                val placed = runCatching { place921Controls(activity, controls, views) }.getOrDefault(false)
                if (placed) {
                    root.findViewWithTag<View>(GROUP_OVERLAY_TAG)?.let { v ->
                        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
                    }
                } else {
                    runCatching { ensure921Overlay(activity, root, views) }
                        .onFailure { Logger.d("sponsor", "overlay: ${it.javaClass.simpleName}") }
                }
                return@runCatching
            }
            val tracked = lastSeekHosts.isNotEmpty() && lastSeekHosts.all { it.get()?.isAttachedToWindow == true }
            if (!tracked || groupPending) {
                val views = ArrayList<View>(128)
                collect(root, views)
                lastSeekHosts = views.asSequence().filter(::isSeekView).map { WeakReference(it) }.toList()
                if (groupPending) {
                    ensureSubmitButton(activity, views)
                    groupPending = root.findViewWithTag<ViewGroup>(GROUP_TAG) == null
                }
            } else {
                // Fullscreen may attach after the half-screen seekbar was already found.
                for (id in PROGRESS_ID_NAMES) {
                    val resId = root.resources.getIdentifier(id, "id", activity.packageName)
                    val view = if (resId != 0) root.findViewById<View>(resId) else null
                    if (view != null && lastSeekHosts.none { it.get() === view }) {
                        lastSeekHosts = lastSeekHosts + WeakReference(view)
                    }
                }
            }
            renderMarkers()
        }.onFailure { Logger.d("sponsor", "render: ${it.javaClass.simpleName}") }
    }

    private val markerDiag = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun renderMarkers() {
        val snap = if (markersEnabled?.invoke() == true) snapshotProvider?.invoke() else null
        val segments = snap?.segments.orEmpty()
        if (markerDiag.compareAndSet(false, true)) {
            android.util.Log.e(
                "BiliNP-DIAG",
                "markers: hosts=" + lastSeekHosts.size + " segs=" + segments.size +
                    " dur=" + (snap?.durationMs ?: -1L) + " enabled=" + (snap != null),
            )
        }
        if (segments.isEmpty() || snap == null || snap.durationMs <= 0L) {
            if (markers.isNotEmpty()) {
                markers.forEach { (view, mark) -> view.overlay.remove(mark) }
                markers.clear()
            }
            return
        }
        for (ref in lastSeekHosts) {
            val host = ref.get() ?: continue
            if (host.isAttachedToWindow) attachMarkers(host, snap)
        }
    }

    // ---- 标题 ---------------------------------------------------------------



    // ---- 进度条 ---------------------------------------------------------------

    /**
     * **从进度条 View 读当前播放位置**（2026-11-01，位置来源的主路径）。
     *
     * 为什么不用 `PlayerHook.positionGetter`：真机 dump 证明 `tv.danmaku.biliplayerimpl.core.r0`
     * 是**状态机**不是播放器 —— 它的 `getCurrentPosition()` / `getDuration()` 恒为 0
     * （`getState` 才会变：0→2）。位置在那个类里根本读不到。
     *
     * 而进度条 View 本身就是「位置的权威展示」：`AbsSeekBar.getProgress()/getMax()`
     * 与画面同步，且读取零成本（不用反射、不用 hook）。
     *
     * @return 毫秒；没找到进度条或 max<=0 返回 null
     */
    fun currentPositionFromSeekBar(): Long? {
        // ★★ 2026-11-02 最终方案。
        //
        // 真机 dump 的铁证：
        // ```
        // seekbars: bbplayer_halfscreen_seekbar:p=0,m=100,vis=0,wh=0x0
        // ```
        // **控制栏收起时 seek 条是 0×0、progress 恒 0** —— 它只是一个显示控件。
        // B 站播放中控制栏 3 秒自动隐藏 ⇒ 大部分时间读不到位置。
        // （我之前「能跳动」是因为我点了屏幕让控制栏出现。）
        //
        // MediaSession 也走不通：`getActiveSessions` 需要 `MEDIA_CONTENT_CONTROL`，
        // 宿主没有该权限，实测抛 `SecurityException`。
        //
        // ⇒ **缓存 + 外推**：
        // 1. seek 条能读到时，记下 (位置, 时刻)；
        // 2. 读不到时（控制栏隐藏），用「上次位置 + 流逝时间」推算；
        // 3. 换视频时清零（[resetPositionCache]）。
        // 这是播放器位置读取的通行做法，误差 < 1 秒，足够做片段判定。
        // ★★★ 2026-11-02 顺序修正：**钩子数据优先**。
        //
        // 上一版把 `seekBarPosition()` 放最前面，而控制栏可见时它返回 0
        // （`getProgress()` 就是 0）—— `real != null` 成立 ⇒ 直接 return 0，
        // **后面辛苦 hook 到的真实位置永远没机会用**。
        // 真机日志 `poll#N pos=0` 恒不变就是这个原因。
        //
        // 正确顺序：
        // 1. 钩子喂进来的位置（MediaSession / 进度文字 / setProgress）—— 最可信；
        // 2. seek 条读数（>0 才用）；
        // 3. 都没有 ⇒ 0（起播位置）。
        // ★★★ 2026-11-02 **最高优先**：Drawable.setLevel 通道
        //   真机实证这是播放中**唯一持续更新**的位置来源
        //   （drawable level=1194 -> ms=197893 → level=1200 -> ms=198888）。
        //   其他来源在播放中都不触发，或被满格 seek 条冲成总时长。
        val lvMs = levelMs
        if (lvMs > 0L) {
            val age = android.os.SystemClock.elapsedRealtime() - levelMsAt
            val dur = SponsorFeature.currentDurationMs()
            val est = if (age <= EXTRAPOLATE_MAX_MS) lvMs + age else lvMs
            return if (dur > 0L) est.coerceIn(0L, dur) else est
        }
        // 其次：宿主自己的 MediaSession（零权限、与控制栏无关）
        sessionPosition()?.let { return it }
        val rawP = hookedProgressRaw
        val rawM = hookedMaxRaw
        if (rawP > 0) {
            val dur = SponsorFeature.currentDurationMs()
            val base = if (rawM > 0) {
                // ★ 2026-12-04：拿不到总时长就无法把 rawP 换算成毫秒 —— 这里必须返回 null
                //   （"未知"），不能返回 0：0 会被下游当成"起播位置"参与片段判定。
                if (dur <= 0L) return null
                (rawP.toLong() * dur / rawM).coerceIn(0L, dur)
            } else {
                rawP.toLong()          // 已是毫秒
            }
            val age = android.os.SystemClock.elapsedRealtime() - hookedProgressAt
            val est = if (age <= EXTRAPOLATE_MAX_MS) base + age else base
            return if (dur > 0L) est.coerceIn(0L, dur) else est
        }
        // 其次：seek 条（只有读到 >0 才算有效），并**更新缓存**
        val real = seekBarPosition()
        if (real != null && real > 0L) {
            cachedPos = real
            cachedPosAt = android.os.SystemClock.elapsedRealtime()
            return real
        }
        // ★★★ 2026-11-02 **外推**：控制栏 3 秒后自动隐藏 ⇒ seek 条 0×0 读不到。
        //   这时用「上次有效读数 + 流逝时间」推算 —— 这是播放器位置读取的通行做法，
        //   误差 < 1 秒，足够做片段判定。
        //   真机实证：控制栏可见时能读到 pos=5119 / 15944 / 26051，
        //   隐藏后立刻变 0（就是缺了这一步）。
        val last = cachedPos
        if (last > 0L) {
            val age = android.os.SystemClock.elapsedRealtime() - cachedPosAt
            val dur = SponsorFeature.currentDurationMs()
            val est = if (age <= EXTRAPOLATE_MAX_MS) last + age else last
            return if (dur > 0L) est.coerceIn(0L, dur) else est
        }
        // 最后：MediaSession（需要权限，通常拿不到）
        systemMediaPosition()?.let { if (it > 0L) return it }
        // ★ 2026-12-04：**还没有任何数据 ⇒ 返回 null（未知）**，不是 0。
        //   原实现恒返回 0L，于是 `SponsorFeature` 里 `if (pos == null) return` 与
        //   `?: currentPosition(player)` 两条兜底都是死代码，「读不到位置」被当成
        //   "起播位置 0" 参与 decide() —— 起播那一拍会把 0 当成真实进度。
        return null
    }

    /** 上次读到的真实播放位置（毫秒）；-1 = 尚无。 */
    @Volatile
    private var cachedPos = -1L

    /** 上次读到真实位置的时刻（`elapsedRealtime`）。 */
    @Volatile
    private var cachedPosAt = 0L

    /**
     * **由 `ProgressBar.setProgress` 钩子直接喂进来的位置**（毫秒）。
     *
     * ★★ 2026-11-02 终极方案。前面所有读法都失败的原因：
     * - seek 条在控制栏收起时是 `0×0`、`getProgress()` 恒 0；
     * - MediaSession 需要 `MEDIA_CONTENT_CONTROL` 权限，宿主没有；
     * - `r0.getCurrentPosition()` 恒 0（它是状态机不是播放器）。
     *
     * 但宿主**播放时一定在更新进度条**（哪怕控件不可见，`setProgress` 也会被调用）。
     * ⇒ 直接 hook `android.widget.ProgressBar.setProgress(int)`，
     *   当被更新的控件是 seek 条时，把 `progress/max*duration` 记下来。
     *   这是位置读取的**唯一可靠入口**，与控制栏显隐、View 尺寸全都无关。
     */
    /** 钩子喂进来的时刻。 */
    @Volatile
    private var hookedProgressAt = 0L

    /** 由 `SponsorFeature` 的 `ProgressBar.setProgress` 钩子调用。 */
    fun feedProgress(view: View, progress: Int, max: Int) {
        if (!isSeekView(view)) return
        if (max <= 0) return
        // ★★ 2026-11-02：**满格不是位置**。真机实证读到 `p == m` 时换算出来
        //   正好等于总时长（`pos=1657400`），那是占位/缓冲条，不是播放进度。
        if (progress <= 0 || progress >= max) return
        hookedProgressRaw = progress
        hookedMaxRaw = max
        hookedProgressAt = android.os.SystemClock.elapsedRealtime()
        posSource = "seekbar"
    }

    /** 钩子喂进来的原始 progress（未换算）。 */
    @Volatile
    private var hookedProgressRaw = -1

    /** 钩子喂进来的原始 max。 */
    @Volatile
    private var hookedMaxRaw = 0

    /**
     * 直接喂毫秒（`TextView.setText` 那条来源用 —— 进度文字本身就是毫秒语义）。
     *
     * 只在**比现有值更可信**时覆盖：文字控件是「当前播放位置」的权威展示，
     * 直接用即可；0 一律丢弃（那是另一条控件的重置噪声）。
     */
    fun feedProgressMs(ms: Long) {
        if (ms <= 0L) return
        hookedProgressRaw = ms.toInt().coerceAtLeast(1)
        hookedMaxRaw = 0          // 0 = 已是毫秒，无需换算
        hookedProgressAt = android.os.SystemClock.elapsedRealtime()
        posSource = "text"
        feedCount++
        if (feedCount <= 5) Logger.i("sponsor", "feedProgressMs=$ms (#$feedCount)")
    }

    /** 毫秒喂入计数（诊断用）。 */
    @Volatile
    private var feedCount = 0

    /** 最近一次位置来源（诊断用）：text / seekbar / media / hook / none。 */
    @Volatile
    private var posSource = "none"

    /**
     * **`Drawable.setLevel` 钩子喂进来的位置**（毫秒）—— 2026-11-02 最终来源。
     *
     * 真机实证这是**唯一在播放中持续更新**的通道：
     * ```
     * drawable level=1194 -> ms=197893
     * drawable level=1200 -> ms=198888
     * ```
     * 其他所有来源（ProgressBar.setProgress / TextView.setText / MediaSession /
     * MediaPlayer / 进度控件）在播放中都不触发。
     *
     * 单独存一个字段，**不被其他来源覆盖**（否则会被满格 seek 条冲掉，
     * 真机实测 poll 一度恒为 `1657400` = 总时长）。
     */
    @Volatile
    private var levelMs = -1L

    /** level 值写入时刻。 */
    @Volatile
    private var levelMsAt = 0L

    /** 由 `SponsorFeature` 的 `Drawable.setLevel` 钩子调用。 */
    fun feedLevelMs(ms: Long) {
        if (ms <= 0L) return
        levelMs = ms
        levelMsAt = android.os.SystemClock.elapsedRealtime()
    }

    /**
     * 捕获到的**所有** `MediaSession` 实例。
     *
     * ★ 2026-11-02：宿主进程里有多个 MediaSession（实测第一个 `base=-1` 不是播放器
     * 那个）。⇒ 全部存下来，读的时候挑**有真实位置**的那个。
     */
    private val mediaSessions = java.util.concurrent.CopyOnWriteArrayList<java.lang.ref.WeakReference<Any>>()

    /** 由 `SponsorFeature` 的 `MediaSession.<init>` 钩子调用。 */
    fun captureMediaSession(session: Any) {
        mediaSessions.add(java.lang.ref.WeakReference(session))
        if (mediaSessions.size > 8) mediaSessions.removeAt(0)
        Logger.i("sponsor", "media session captured #${mediaSessions.size}: ${session.javaClass.simpleName}")
    }

    /**
     * 从捕获的 `MediaSession` 读位置（遍历全部，取有真实位置的那个）。
     *
     * `getController().getPlaybackState()` 是公开 API，同进程调用零权限。
     */
    private fun sessionPosition(): Long? = runCatching {
        var best = -1L
        for (ref in mediaSessions) {
            val s = ref.get() ?: continue
            val pos = positionOf(s) ?: continue
            if (pos > best) best = pos
        }
        if (best > 0L) {
            sessionProbe++
            if (sessionProbe <= 6) Logger.d("sponsor", "session pos=$best")
            return@runCatching best
        }
        if (sessionProbe <= 6) {
            sessionProbe++
            Logger.d("sponsor", "session: no position among ${mediaSessions.size} sessions")
        }
        null
    }.getOrNull()

    /** 读单个 session 的当前位置（含播放中的外推）。 */
    private fun positionOf(s: Any): Long? = runCatching {
        val ctrl = s.javaClass.getMethod("getController").invoke(s) ?: return@runCatching null
        val st = ctrl.javaClass.getMethod("getPlaybackState").invoke(ctrl) ?: return@runCatching null
        val state = (st.javaClass.getMethod("getState").invoke(st) as? Number)?.toInt() ?: -1
        val base = (st.javaClass.getMethod("getCurrentPosition").invoke(st) as? Number)
            ?.toLong() ?: -1L
        if (base <= 0L) return@runCatching null
        val upd = (st.javaClass.getMethod("getLastPositionUpdateTime").invoke(st) as? Number)
            ?.toLong() ?: 0L
        val speed = (st.javaClass.getMethod("getPlaybackSpeed").invoke(st) as? Number)
            ?.toFloat() ?: 1f
        val playing = state == android.media.session.PlaybackState.STATE_PLAYING
        val now = android.os.SystemClock.elapsedRealtime()
        val pos = if (playing && upd > 0L) base + ((now - upd) * speed).toLong() else base
        pos.takeIf { it > 0L }
    }.getOrNull()

    /** session 探测计数。 */
    @Volatile
    private var sessionProbe = 0

    /**
     * 判断某个 `Drawable` 是否属于 seek 条的进度（2026-11-02）。
     *
     * 做法：遍历视图树里所有 seek 条，用反射读它们的 `getProgressDrawable()`
     * / `getThumb()`，比对身份。命中就返回那个 seek 条（用它的 max 做换算基准）。
     */
    fun seekBarOwning(drawable: Any): View? {
        val decor = currentDecor ?: return null
        val views = ArrayList<View>(256)
        collect(decor, views)
        for (bar in views) {
            if (!isSeekView(bar)) continue
            val cls = bar.javaClass
            for (name in listOf("getProgressDrawable", "getThumb", "getIndeterminateDrawable")) {
                val d = runCatching { cls.getMethod(name).invoke(bar) }.getOrNull()
                if (d != null && d === drawable) return bar
            }
            // SeekBar 的 drawable 可能在 mProgressDrawable 字段里
            var c: Class<*>? = cls
            var depth = 0
            while (c != null && depth++ < 4) {
                for (f in c.declaredFields) {
                    if (f.type.name != "android.graphics.drawable.Drawable") continue
                    val d = runCatching { f.isAccessible = true; f.get(bar) }.getOrNull()
                    if (d != null && d === drawable) return bar
                }
                c = c.superclass
            }
        }
        return null
    }

    /** 换视频时清空位置缓存（由 `SponsorFeature.onIdentity` 调用）。 */
    fun resetPositionCache() {
        cachedPos = -1L
        cachedPosAt = 0L
        hookedProgressRaw = -1
        hookedMaxRaw = 0
        hookedProgressAt = 0L
        // ★ 2026-12-04 修：原来漏清 Drawable.setLevel 通道。它是 `currentPositionFromSeekBar`
        //   **第一优先**来源（356-362 行），不清 ⇒ 换视频后仍读上一条视频的位置，
        //   且 30 秒内还会继续外推 —— 跳过/静音判定会一直用错时间轴。
        levelMs = -1L
        levelMsAt = 0L
        // 旧 MediaSession 记录的也是上一条视频的位置
        mediaSessions.clear()
        seekBarRef = null
    }

    /** 外推上限：超过 30 秒没有真实读数就不再外推（大概率已暂停）。 */
    private const val EXTRAPOLATE_MAX_MS = 30_000L

    /**
     * 从系统 `MediaSession` 读当前播放位置（毫秒）。
     *
     * B 站播放器通过 `MediaSession` 向系统上报播放状态，`PlaybackState` 里就有
     * 基准位置与速率，配合 `lastPositionUpdateTime` 能推算实时位置。
     * 与控制栏显隐、View 树结构都无关。
     *
     * `getActiveSessions` 需要 `MEDIA_CONTENT_CONTROL`；宿主没有就抛
     * `SecurityException` —— 捕获后静默降级，不刷日志（只在首次记一行）。
     */
    private fun systemMediaPosition(): Long? = runCatching {
        val ctx = currentActivity ?: currentActivityViaReflection() ?: return@runCatching null
        val msm = ctx.getSystemService(android.content.Context.MEDIA_SESSION_SERVICE)
            as? android.media.session.MediaSessionManager ?: return@runCatching null
        val sessions = msm.getActiveSessions(null)
        for (s in sessions) {
            val st = s.playbackState ?: continue
            val playing = st.state == android.media.session.PlaybackState.STATE_PLAYING
            val buffering = st.state == android.media.session.PlaybackState.STATE_BUFFERING
            if (!playing && !buffering) continue
            val base = st.position
            if (base < 0L) continue
            val since = android.os.SystemClock.elapsedRealtime() - st.lastPositionUpdateTime
            val pos = if (playing) base + (since * st.playbackSpeed).toLong() else base
            if (pos < 0L) continue
            mediaProbe++
            if (mediaProbe % 20 == 1) Logger.i("sponsor", "media pos=$pos base=$base playing=$playing")
            return@runCatching pos
        }
        if (mediaProbe == 0) {
            mediaProbe = -1
            Logger.i("sponsor", "media session: no playing session found (n=${sessions.size})")
        }
        null
    }.getOrElse {
        if (mediaProbe == 0) {
            mediaProbe = -1
            Logger.i("sponsor", "media session unavailable: ${it.javaClass.simpleName}")
        }
        null
    }

    /** MediaSession 探测计数（诊断用；-1 表示已确认不可用）。 */
    @Volatile
    private var mediaProbe = 0

    /** 旧路径：从 seek 条读（**只在控制栏可见时有效**）。 */
    private fun seekBarPosition(): Long? {
        val decor = currentDecor ?: return null
        val views = ArrayList<View>(256)
        collect(decor, views)
        val bars = views.filter { isSeekView(it) }
        if (bars.isEmpty()) return null
        val dur = SponsorFeature.currentDurationMs()
        if (dur <= 0L) return null
        var bestProgress = -1L
        var bestMax = 0L
        for (bar in bars) {
            // ★★ 必须要求控件真的有尺寸（控制栏收起时 0×0，getMax 仍返回 100）
            if (bar.width <= 0 || bar.height <= 0) continue
            val m = readMax(bar)
            if (m <= 0L) continue
            val p = readProgress(bar)
            // ★★ 2026-11-02：**满格条不是位置**。真机实证会读到 `p == m`
            //   （占位/缓冲条），换算出来正好等于总时长（`pos=1657400`）。
            //   真正的进度条必然 `0 < p < m`（除非刚好播完）。
            if (p <= 0L || p >= m) continue
            // 优先取刻度更细（max 更大）的那条 —— 真实进度条通常 max=1000
            if (m > bestMax || (m == bestMax && p > bestProgress)) {
                bestProgress = p
                bestMax = m
            }
        }
        if (bestMax <= 0L || bestProgress <= 0L) return null
        return (bestProgress * dur / bestMax).coerceIn(0L, dur)
    }

    /** 读 seek 条的 progress（读不到返回 0）。 */
    private fun readProgress(bar: View): Long = runCatching {
        (bar.javaClass.getMethod("getProgress").invoke(bar) as? Number)?.toLong() ?: 0L
    }.getOrDefault(0L)

    /** 读 seek 条的 max（读不到返回 0）。 */
    private fun readMax(bar: View): Long = runCatching {
        (bar.javaClass.getMethod("getMax").invoke(bar) as? Number)?.toLong() ?: 0L
    }.getOrDefault(0L)

    /** 缓存的 seek 条引用（tick 高频调用，不能每次遍历视图树）。 */
    @Volatile
    private var seekBarRef: java.lang.ref.WeakReference<View>? = null

    /**
     * 判断某个 View 是不是**真正可用的进度条**。
     *
     * ★★ 2026-11-01 修正（我之前判断错了）：
     * 真机日志里唯一命中的就是
     * `cls=HighEnergySeekWidget id=bbplayer_fullscreen_seekbar hostWh=2541x7`
     * —— **B 站 7.4.0 的 seek 条类名就是 HighEnergySeekWidget**（历史命名），
     * 把它排除等于完全不画标记（就是这个）。
     *
     * 它高 7px 是**正常**的（那是轨道高度，外面的触摸区在父容器上）。
     *
     * ⇒ 恢复认它；「章节错位」的真正原因另行处理（见 [markerBottomAligned]）。
     */
    /** 给 SponsorFeature 的 ProgressBar 钩子用（公开只读判断）。 */
    fun isSeekViewPublic(view: View): Boolean = isSeekView(view)

    private fun isSeekView(view: View): Boolean = runCatching {
        val cls = view.javaClass.name
        if (cls.contains("PlayerSeekWidget", ignoreCase = true)) return true
        if (cls.contains("StorySeekBar", ignoreCase = true)) return true
        if (cls.contains("HighEnergySeekWidget", ignoreCase = true)) return true
        view.resourceName() in PROGRESS_ID_NAMES
    }.getOrDefault(false)

    private fun attachMarkers(host: View, snap: SponsorFeature.UiSnapshot) {
        val existing = markers[host]
        if (existing != null) {
            existing.update(host, snap.segments, snap.durationMs)
            return
        }
        val created = SegmentMarkerDrawable(host)
        host.overlay.add(created)
        markers[host] = created
        created.update(host, snap.segments, snap.durationMs)
        Logger.i("sponsor", "markers attached segs=${snap.segments.size} dur=${snap.durationMs} cls=${host.javaClass.simpleName}")
    }

    private class SegmentMarkerDrawable(host: View) : Drawable() {
        private val hostRef = WeakReference(host)

        private data class Marker(val start: Float, val end: Float, val color: Int)

        private val list = ArrayList<Marker>(8)
        private val paint = Paint().apply { alpha = MARKER_ALPHA }
        private val density = host.resources.displayMetrics.density

        private var previous: List<SkipSegment> = emptyList()
        private var previousDuration = -1L

        fun update(host: View, segments: List<SkipSegment>, durationMs: Long) {
            val geometryChanged = bounds.width() != host.width || bounds.height() != host.height
            val dataChanged = previousDuration != durationMs || previous != segments
            if (!geometryChanged && !dataChanged) return
            if (geometryChanged) setBounds(0, 0, host.width, host.height)
            if (!dataChanged) return
            previous = segments
            previousDuration = durationMs
            list.clear()
            if (durationMs > 0L) {
                for (s in segments) {
                    val st = (s.startMs.toFloat() / durationMs).coerceIn(0f, 1f)
                    val en = (s.endMs.toFloat() / durationMs).coerceIn(0f, 1f)
                    if (en < st || (en == st && s.action != ActionType.POI)) continue
                    list.add(Marker(st, en, categoryColor(s.category)))
                }
            }
            invalidateSelf()
        }

        /**
         * 画分类色块。
         *
         * 原来固定画在 `bounds.bottom`（贴 View 底边），而 seek 条的**可见轨道在垂直居中**，
         * 且轨道左右各留了 thumb 半径的 padding ⇒ 两条位置都对不上。
         *
         * 现在：
         * 1. **垂直居中**（`(top+bottom)/2`，色块自身高 3dp）—— 压在轨道上；
         * 2. **水平扣掉 padding**（`paddingLeft` / `paddingRight`）—— 与轨道等宽。
         */
        override fun draw(canvas: Canvas) {
            val host = hostRef.get() ?: return
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0 || list.isEmpty()) return
            // +「半屏的没对上」。
            //   宿主 seek 条 View 高 84px，但**可见轨道只有中间一条细线**，
            //   上下都是触摸热区。所以：
            //   2. 垂直范围扣掉 paddingTop/Bottom（轨道在内容区里居中）。
            val barH = (MARKER_HEIGHT_DP * density).toInt().coerceIn(1, b.height())
            val minWidth = MIN_MARKER_WIDTH_DP * density
            // 轨道实际范围（扣掉 thumb 占位与触摸热区）
            val trackLeft = b.left + host.paddingLeft
            val trackRight = b.right - host.paddingRight
            val trackW = (trackRight - trackLeft).coerceAtLeast(1)
            val contentTop = b.top + host.paddingTop
            val contentBottom = b.bottom - host.paddingBottom
            // 垂直居中：色块中心 = 内容区中心
            val cy = (contentTop + contentBottom) / 2f
            val top = cy - barH / 2f
            val bottom = cy + barH / 2f
            for (m in list) {
                paint.color = m.color
                val x0 = trackLeft + m.start * trackW
                val x1 = trackLeft + m.end * trackW
                paint.alpha = MARKER_ALPHA
                val right = (x0 + (x1 - x0).coerceAtLeast(minWidth)).coerceAtMost(trackRight.toFloat())
                canvas.drawRect(x0, top, right, bottom, paint)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    internal fun categoryColor(category: String): Int {
        val hex = when (category) {
            "sponsor" -> "00d400"
            "selfpromo" -> "ffff00"
            "interaction" -> "cc00ff"
            "intro" -> "00ffff"
            "outro" -> "0202ed"
            "preview" -> "008fd6"
            "music_offtopic" -> "ff9900"
            "filler" -> "7300ff"
            "padding" -> "222222"
            "jumpscare" -> "e53935"
            "poi_highlight" -> "ff1684"
            "exclusive_access" -> "008a5c"
            else -> "999999"
        }
        return ((0xFF shl 24) or hex.toLong(16).toInt())
    }

    // ---- 提交入口 ------------------------------------------------------------

    /**
     * 提交入口（2026-11-01）。
     *
     * 入口位置与图标：空降助手图标放在播放器底部、字幕按钮左侧，使用与浏览器插件一致的图标。
     *
     * ## 定位方式（第三轮重写：不再猜控制栏）
     *
     * 前两版都是「先找底部控制栏、再插进去」，而控制栏的 id 名靠猜 —— 真机日志实测
     * **全部没命中**（`sponsor buttons skipped: player control bar not found`）。
     *
     * 从宿主 APK 的资源表（`aapt dump --values resources`）里查到了真实 id：
     * ```
     * bbplayer_fullscreen_edit_subtitle     ← 字幕按钮（要插在它左边）
     * bbplayer_fullscreen_edit_quality / _speed / _share / _setting / …
     * bbplayer_fullscreen_edit_placeholder ← 控制栏里的空占位
     * ```
     *
     * ⇒ 现在**直接找字幕按钮**，用它的 `parent` 当容器，插在它前面。
     * 「字幕按钮左边」这个需求本身就自带锚点，不需要再知道控制栏叫什么。
     *
     * 退化链：字幕按钮 → `bbplayer_fullscreen_edit_placeholder` 的同级 →
     * 控制栏 id 候选 → 都不命中就**不创建**（绝不往屏幕上贴悬浮按钮）。
     */
    // ---- 手动跳过后备按钮（2026-11-01）------------------------------------------
    //
    // 根因链：手动跳过的提示走宿主 `PlayerToast`
    // （`SponsorNotice.showAction`），而它需要先捕获到 `ToastService` 实例。
    // 那个捕获钩在某些路径下（比如从推荐流直接起播、`ToastService` 早已构造完）
    // 可能一次都没触发 ⇒ `showAction` 返回 false ⇒ **按钮完全不出现**。
    //
    // 这条后备路径不依赖任何宿主内部类：直接在播放器控制行里插一个自绘按钮，
    // 命中手动片段时显示，点一下就跳。两者并存不冲突（宿主提示优先，失败才用这个）。

    private const val MANUAL_BTN_TAG = "bilipnp.sponsor.manual"
    private const val GROUP_OVERLAY_TAG = "bilipnp.sponsor.group.overlay"

    /**
     * 同步「手动跳过」按钮的显隐。
     *
     * ★ 2026-11-01 改：
     * 第一版把按钮塞进播放器控制行，但控制行在**播放时会自动隐藏**，
     * 而且那时可能还没构建出来 ⇒ 按钮看不见。
     * ⇒ 改成**浮层**：直接挂到 `decorView`，**右下角**定位，与控制栏显隐无关。
     *   视频里弹一次「跳过」按钮，点了就跳，离开片段自动消失。
     */
    fun showManualButton(visible: Boolean, label: String = "", onClick: (() -> Unit)? = null) {
        // ★ 必须切主线程：`showManualButton` 由 500ms 轮询线程调用，
        //   直接 addView 会抛 `CalledFromWrongThreadException`（真机已踩）。
        val act = if (currentHost) currentActivity ?: return else currentActivity ?: currentActivityViaReflection() ?: return
        val show = Runnable {
            if (!currentHost || (currentActivity === act && hasForegroundPlayer())) showManualButtonOnMain(act, visible, label, onClick)
        }
        if (android.os.Looper.myLooper() == main.looper) show.run() else main.post(show)
    }

    private val mainHandler get() = main

    private fun reposition921Manual(decor: ViewGroup) {
        val container = decor.findViewWithTag<FrameLayout>(MANUAL_BTN_TAG) ?: return
        val button = container.findViewWithTag<View>(MANUAL_BTN_TAG + ".btn") ?: return
        val player = controlContainer(decor) ?: return
        if (player.width == 0 || player.height == 0) return
        val origin = IntArray(2); val location = IntArray(2)
        decor.getLocationOnScreen(origin); player.getLocationOnScreen(location)
        val lp = button.layoutParams as? FrameLayout.LayoutParams ?: return
        val bottom = (decor.height - (location[1] - origin[1] + player.height) + dp(decor, CONTROL_BAR_CLEARANCE_DP)).coerceAtLeast(dp(decor, 8))
        val right = (decor.width - (location[0] - origin[0] + player.width) + dp(decor, 36)).coerceAtLeast(dp(decor, 8))
        if (lp.bottomMargin != bottom || lp.rightMargin != right) {
            lp.bottomMargin = bottom; lp.rightMargin = right; button.layoutParams = lp
        }
    }

    /**
     * 「跳过」按钮离播放器底边的高度（dp）。
     *
     * B 站播放器控制栏（进度条 + 全屏/清晰度那一排）在屏幕上约 110px 高（≈40dp）。
     * 之前用 12dp ⇒ 按钮正好压在**全屏按钮**上；用 100dp 又抬得太高（离控制栏 245px）。
     * 实测后取 **44dp**（≈121px）：按钮底边刚好落在控制栏上沿之上、紧贴控制栏，
     * 既不挡任何按钮，也不会飘到画面中间。
     */
    private const val CONTROL_BAR_CLEARANCE_DP = 44


    /**
     * 播放器在屏幕上的实际区域（2026-11-02）。
     *
     * 为什么要它：竖屏半屏时播放器只占**上半部分**，用整屏 `Gravity.BOTTOM`
     * 会把按钮放到评论区去（真机截图证实 y=2680，而播放器只占上半屏）。
     *
     * 取法（按可靠性）：
     * 1. **`SurfaceView` / `TextureView` 的祖先** —— 视频画面本体，任何时刻都有尺寸；
     * 2. seek 条的祖先 —— 但控制栏**收起时 seek 条宽高为 0**，只在备选；
     * 3. 都拿不到返回 null，调用方退回整屏右下。
     */
    private fun playerAreaRect(decor: View): android.graphics.Rect? = runCatching {
        val views = ArrayList<View>(256)
        collect(decor, views)

        // ① 视频画面本体（最可靠）
        val surface = views.firstOrNull { v ->
            v.width > 0 && v.height > 0 &&
                (v is android.view.SurfaceView || v is android.view.TextureView)
        }
        if (surface != null) {
            val loc = IntArray(2)
            surface.getLocationOnScreen(loc)
            return@runCatching android.graphics.Rect(
                loc[0], loc[1], loc[0] + surface.width, loc[1] + surface.height,
            )
        }

        // ② seek 条的祖先
        val bar = views.firstOrNull { isSeekView(it) && it.width > 0 } ?: return@runCatching null
        val barH = bar.height.coerceAtLeast(1)
        var p: View? = bar.parent as? View
        var best: View? = null
        var depth = 0
        while (p != null && depth++ < 8) {
            if (p is ViewGroup && p.height > barH * 3 && p.width > 0) best = p
            p = p.parent as? View
        }
        val v = best ?: return@runCatching null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }.getOrNull()

    private fun showManualButtonOnMain(
        act: Activity,
        visible: Boolean,
        label: String,
        onClick: (() -> Unit)?,
    ) {
        val decor = act.window?.decorView as? ViewGroup ?: return
        val existing = decor.findViewWithTag<View>(MANUAL_BTN_TAG)
        if (!visible) {
            if (existing != null) {
                runCatching { (existing.parent as? ViewGroup)?.removeView(existing) }
            }
            manualClick = null
            return
        }
        manualClick = onClick
        // 已存在就只更新文字（容器里那个红色按钮）
        val existingBtn = (existing as? android.widget.FrameLayout)
            ?.findViewWithTag<View>(MANUAL_BTN_TAG + ".btn") as? android.widget.TextView
        if (existingBtn != null) {
            existingBtn.text = "跳过 $label"
            existingBtn.setOnClickListener { manualClick?.invoke() }
            return
        }
        val density = act.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        // ★★ 2026-11-02 按浏览器插件样式重做（「样式不对，要和浏览器插件的样式一样，
        //   放在播放器右下角」）。
        //
        // ```
        // .sponsorSkipNoticeParent { position: absolute; bottom: 100px; right: 10px; }
        // .sponsorSkipButton {
        //     background-color: #ec1c1c;            // 红色
        //     border-radius: 28px;                  // 胶囊
        //     border: 1px solid #d31919;
        //     color: #ffffff; font-size: 14px;
        //     padding: 4px 15px;                    // 上下一行高
        //     margin-top: 5px; margin-right: 15px;
        // }
        // .sponsorSkipMessage { font-size: 14px; font-weight: bold; color: rgb(235,235,235); }
        // ```
        // ⇒ 现在：**右下角**、**红色胶囊**、**14sp 粗体白字**，与插件观感一致。
        val container = android.widget.FrameLayout(act).apply {
            tag = MANUAL_BTN_TAG
            isClickable = false
            isFocusable = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val btn = android.widget.TextView(act).apply {
            tag = MANUAL_BTN_TAG + ".btn"
            text = "跳过 $label"
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(android.graphics.Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0xFFEC1C1C.toInt())          // #ec1c1c
                setStroke(dp(1), 0xFFD31919.toInt())  // border #d31919
            }
            setPadding(dp(15), dp(5), dp(15), dp(5))
            elevation = dp(4).toFloat()
            setOnClickListener { manualClick?.invoke() }
        }
        //   之前用 `Gravity.BOTTOM|END` 定在**整屏**右下 ⇒ 竖屏下按钮跑到评论区里
        //   （截图实测 y=2680，而播放器只占上半屏）。
        //   ⇒ 改成**按播放器区域算坐标**：找到 seek 条的祖先（播放器容器），
        //     把按钮放在它的右下角、控制栏上方。
        val playerRect = playerAreaRect(decor)
        // ★★ 2026-11-02 坐标 bug 修复。
        //
        // 原来：`lp.bottomMargin = decor.height - playerRect.bottom` —— **混用了两套坐标系**。
        //   `playerAreaRect` 返回的是 `getLocationOnScreen` 的**屏幕坐标**（含状态栏），
        //   而 `decor.height` 是**decor 坐标**（不含状态栏）⇒ 差一个状态栏高度（125px），
        //   按钮被推到播放器底边之外（实测按钮屏幕 y=1018，播放器底边 y=935）。
        //
        // 现在：先把 playerRect 换算到 **decor 坐标**，再算 margin。
        val decorLoc = IntArray(2)
        decor.getLocationOnScreen(decorLoc)
        val lp = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END,
        )
        if (playerRect != null) {
            // 播放器底边在 decor 坐标系里的位置
            val playerBottomInDecor = playerRect.bottom - decorLoc[1]
            val playerRightInDecor = playerRect.right - decorLoc[0]
            //   `bottom: 100px` 把提示浮在控制栏**上方**，这里同理：
            //   抬到播放器底边往上 [CONTROL_BAR_CLEARANCE_DP]，避开整条控制栏。
            lp.bottomMargin = (decor.height - playerBottomInDecor + dp(CONTROL_BAR_CLEARANCE_DP))
                .coerceAtLeast(dp(8))
            //   之前右边距 = 播放器右边 + 12dp；全屏时播放器铺满屏幕，
            //   按钮贴到最右边缘显得太靠边。多留 24dp 让它往左挪一点。
            lp.rightMargin = (decor.width - playerRightInDecor + dp(36)).coerceAtLeast(dp(8))
        } else {
            lp.bottomMargin = dp(100)
            lp.rightMargin = dp(10)
        }
        container.addView(btn, lp)
        Logger.i(
            "sponsor",
            "manual button rect=$playerRect decorLoc=${decorLoc[0]},${decorLoc[1]} " +
                "decor=${decor.width}x${decor.height} bm=${lp.bottomMargin} rm=${lp.rightMargin}",
        )
        runCatching {
            decor.addView(container)
            if (currentHost) reposition921Manual(decor)
            Logger.i("sponsor", "manual button overlaid via full-screen container")
        }.onFailure { Logger.w("sponsor", "manual button add failed: ${it.javaClass.simpleName}") }
    }

    /** 当前手动跳过按钮的点击回调。 */
    @Volatile
    private var manualClick: (() -> Unit)? = null

    private fun clear921Controls() {
        val old = controls921
        controls921 = null
        restoreControls921?.invoke()
        restoreControls921 = null
        (old?.parent as? ViewGroup)?.removeView(old)
    }

    /** Install once into the currently displayed Gemini layout; never pin a group to the player edge. */
    private fun place921Controls(activity: Activity, root: ViewGroup, views: List<View>): Boolean {
        if (!SponsorFeature.submissionAllowed()) { clear921Controls(); return false }
        val full = views.firstOrNull { it.resourceName() == "bottom_end_widget_group" && it.isShown && it is LinearLayout } as? LinearLayout
        val subtitle = full?.let { row -> (0 until row.childCount).map(row::getChildAt).firstOrNull {
            it.javaClass.simpleName == "SubtitleAndAiWidget" || it.resourceName() == "bbplayer_fullscreen_edit_subtitle"
        } }
        val time = views.firstOrNull { it.resourceName() == "gemini_halfscreen_progress_text" && it.isShown && it.width > 0 }
        val expand = views.firstOrNull { it.resourceName() == "gemini_halfscreen_expand" && it.isShown && it.width > 0 }
        val half = time?.parent as? ViewGroup
        val design = if (full != null) full else half?.takeIf { expand?.parent === it && it !== root }
        if (design == null) {
            if (controls921?.isAttachedToWindow == false) clear921Controls()
            return false
        }
        if (controls921?.parent === design) { refreshGroupButtons(); return true }
        clear921Controls()
        val group = LinearLayout(activity).apply {
            id = View.generateViewId()
            tag = GROUP_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnSize = dp(group, if (full == null) 40 else 44)
        for (key in BUTTON_ORDER) group.addView(createIconButton(activity, key, if (full == null) 20 else 22).apply {
            isFocusable = true
        }, LinearLayout.LayoutParams(btnSize, btnSize))
        wireButtons(activity, group)
        if (full != null) {
            val anchor = subtitle ?: (0 until full.childCount).map(full::getChildAt).firstOrNull {
                it.javaClass.simpleName.contains("Speed") || it.javaClass.simpleName == "saq2"
            }
            full.addView(group, anchor?.let(full::indexOfChild)?.coerceAtLeast(0) ?: 0, rowParams(full))
        } else {
            val clock = time ?: return false
            val edge = views.firstOrNull { it.resourceName() == "bbplayer_halfscreen_story" && it.parent === design && it.isShown && it.width > 0 }
                ?: expand ?: return false
            val original = clock.layoutParams ?: return false
            val type = original.javaClass
            if (!type.name.contains("ConstraintLayout")) return false
            val rightToLeft = type.getField("rightToLeft")
            val endToStart = type.getField("endToStart")
            val right = rightToLeft.getInt(original)
            val end = endToStart.getInt(original)
            val originalTarget = when {
                right > 0 -> right
                end > 0 -> end
                else -> edge.id
            }
            val layout = type.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT) as ViewGroup.LayoutParams
            fun link(name: String, value: Int) = type.getField(name).setInt(layout, value)
            // ★ 9.24：`topToTop + bottomToBottom` 双约束下 group 高度按 wrap（140px）算，
            //   而 clock 在控制栏底部 ⇒ 140px 高的按钮组有 100 多像素被视频区裁掉，
            //   表现就是「插进去了但看不见」。改成只对齐 clock 的底边（向上展开）。
            link("bottomToBottom", clock.id)
            if (right > 0) link("rightToLeft", originalTarget)
            else if (end > 0) link("endToStart", originalTarget)
            else {
                // This variant lays out clock from the left. Only use the measured free slot.
                if (edge.left - clock.right < btnSize * 3) return false
                link("leftToRight", clock.id)
            }
            design.addView(group, layout)
            if (right > 0 || end > 0) {
                if (right > 0) rightToLeft.setInt(original, group.id) else endToStart.setInt(original, group.id)
                clock.layoutParams = original
                restoreControls921 = {
                    if (clock.layoutParams === original) {
                        if (rightToLeft.getInt(original) == group.id) rightToLeft.setInt(original, right)
                        if (endToStart.getInt(original) == group.id) endToStart.setInt(original, end)
                        clock.layoutParams = original
                    }
                }
            }
        }
        controls921 = group
        refreshGroupButtons()
        Logger.i("sponsor", "9.21 segment tools mounted mode=${if (full == null) "half" else "full"}")
        // 诊断（原生 Log，绕过 Logger 脱敏）：确认按钮组真的在屏内、宽高非 0。
        group.post {
            val r = android.graphics.Rect()
            val vis = group.getGlobalVisibleRect(r)
            android.util.Log.e(
                "BiliNP-DIAG",
                "submitGroup wh=" + group.width + "x" + group.height +
                    " vis=" + group.visibility + " visible=" + vis + " rect=" + r +
                    " parent=" + (group.parent as? android.view.View)?.javaClass?.simpleName +
                    " parentWh=" + (group.parent as? android.view.View)?.width + "x" +
                    (group.parent as? android.view.View)?.height +
                    " parentVis=" + (group.parent as? android.view.View)?.visibility,
            )
        }
        return true
    }

    /**
     * 空降按钮组的 **decor 浮层兜底版**（只在容器版插不进去时使用）。
     *
     * 容器版（[place921Controls]）贴在宿主自己的控制栏里，位置才是对的，优先使用。
     * 当页面找不到可用的容器（例如 `control_container` / `bottom_end_widget_group` /
     * 半屏进度条都不可用）时，才退回浮层：挂到 decor 上，按**可见的 seek 条**定位，
     * 压在视频上方；seek 条不在（控制栏收起）时整组隐藏，与宿主行为一致。
     */
    private val idDiag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 一次性取证：遍历 decor，把所有带 id 的 View 打出来（定位 9.24 的播放器控制栏结构）。 */
    private fun dumpIds(root: View) {
        var n = 0
        fun walk(v: View, d: Int) {
            if (n >= 120 || d > 25) return
            val name = runCatching { if (v.id == View.NO_ID) "" else v.resources.getResourceEntryName(v.id) }
                .getOrDefault("")
            if (name.isNotEmpty()) {
                n++
                android.util.Log.e(
                    "BiliNP-DIAG",
                    "id " + name + " cls=" + v.javaClass.simpleName + " vis=" + v.visibility +
                        " wh=" + v.width + "x" + v.height + " shown=" + v.isShown + " depth=" + d,
                )
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
        }
        walk(root, 0)
    }

    private val hostDiag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 一次性取证：把播放页里与进度条/控制栏相关的 View 打出来（id 名/类名/大小/可见性/alpha）。 */
    private fun dumpPlayerTree(views: List<View>) {
        runCatching {
            for (v in views) {
                val name = v.resourceName().orEmpty()
                if (name.isEmpty()) continue
                if (name.contains("seek") || name.contains("progress") || name.contains("control") ||
                    name.contains("widget_group") || name.contains("expand") || name.contains("player")
                ) {
                    android.util.Log.e(
                        "BiliNP-DIAG",
                        "view " + name + " cls=" + v.javaClass.simpleName + " vis=" + v.visibility +
                            " wh=" + v.width + "x" + v.height + " shown=" + v.isShown +
                            " alpha=" + v.alpha + " parent=" + (v.parent as? View)?.javaClass?.simpleName,
                    )
                }
            }
        }
    }

    private fun ensure921Overlay(activity: Activity, decor: ViewGroup, views: List<View>): Boolean {
        val existing = decor.findViewWithTag<LinearLayout>(GROUP_OVERLAY_TAG)
        val seek = views.firstOrNull { isSeekView(it) && it.isShown && it.width > 0 }
        if (!SponsorFeature.submissionAllowed() || seek == null) {
            existing?.let { runCatching { decor.removeView(it) } }
            return false
        }
        val group = existing ?: LinearLayout(activity).apply {
            tag = GROUP_OVERLAY_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            for (id in BUTTON_ORDER) addView(createIconButton(activity, id), buttonParams(activity))
            decor.addView(this, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.TOP or Gravity.END })
            wireButtons(activity, this)
        }
        // 状态同步（upload/delete/cancel 只在有待提交片段时出现）
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_UPLOAD")?.visibility =
            if (SegmentDraft.showUpload()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_DELETE")?.visibility =
            if (SegmentDraft.showDelete()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_CANCEL")?.visibility =
            if (SegmentDraft.showCancel()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_START")?.let { v ->
            val marking = SegmentDraft.isMarking()
            (v as? SponsorIconView)?.setRole(
                if (marking) SponsorIconView.ROLE_STOP else SponsorIconView.ROLE_START,
            )
            v.contentDescription = if (marking) "结束标记" else "开始标记"
        }
        // 贴到 seek 条上方、右对齐（与宿主控制栏同一视觉层级）
        val loc = IntArray(2)
        val origin = IntArray(2)
        decor.getLocationOnScreen(origin)
        seek.getLocationOnScreen(loc)
        val density = decor.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val lp = group.layoutParams as FrameLayout.LayoutParams
        val right = (decor.width - (loc[0] - origin[0] + seek.width) + dp(4)).coerceAtLeast(dp(4))
        val top = (loc[1] - origin[1] - group.height - dp(6)).coerceAtLeast(dp(4))
        if (lp.rightMargin != right || lp.topMargin != top) {
            lp.rightMargin = right
            lp.topMargin = top
            group.layoutParams = lp
        }
        if (group.visibility != View.VISIBLE) group.visibility = View.VISIBLE
        return true
    }

    private fun ensureSubmitButton(activity: Activity, views: List<View>) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        if (decor.findViewWithTag<ViewGroup>(GROUP_TAG) != null) {
            refreshGroupButtons()
            return
        }
        val anchor = findSubtitleButton(views)
        val bar = anchor?.parent as? ViewGroup ?: findGeminiRow(views) ?: findControlRow(views)
        // ★★ 9.20.0：Gemini 半屏播放器的控制栏**默认就是 GONE**（自动隐藏，点一下视频才出来）。
        //   旧逻辑「等可见再插」在这里等于永远不插 —— 这就是 9.20 上图标一直不出现的根因。
        //   ⇒ 改成**挂到容器上就算成功**：容器 GONE 时插进去的按钮跟着容器一起显示，
        //     这正是宿主自己的行为（字幕/倍速那些按钮也一样在 GONE 容器里）。
        if (bar != null) logBarChainOnce(bar)
        if (bar == null) {
            // ★ 2026-11-02：浮层版按钮组兜底已删除。
            //   原设计就是挂在**字幕按钮旁边**，控制栏没出来时本来就不该显示，
            //   这是与宿主一致的正常行为，不是 bug。
            // 只在视图树「已经长起来」时才打诊断，否则早期那几次空树会把日志刷满
            if (views.size >= FULL_TREE_THRESHOLD) {
                Logger.d("sponsor", "sponsor buttons skipped: no subtitle button / control row (n=${views.size})")
                logScanOnce(views)
            } else {
                Logger.d("sponsor", "sponsor buttons waiting: tree small (n=${views.size})")
            }
            return
        }
        val group = LinearLayout(activity).apply {
            tag = GROUP_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (id in BUTTON_ORDER) {
            group.addView(createIconButton(activity, id), buttonParams(activity))
        }
        insertBefore(bar, anchor, group)
        wireButtons(activity, group)
        refreshGroupButtons()
        Logger.d("sponsor", "sponsor buttons attached near=${anchor?.resourceName()} parent=${bar.javaClass.name}")
        logRowOnce(bar)
        // 布局完成后回读实际尺寸 —— 「插进去了但看不见」最常见的原因就是宽高被算成 0、
        // 或者父容器把它裁掉了。**用 getGlobalVisibleRect 量绝对坐标**，
        // 这比截图可靠：能直接判断「在不在屏幕内、可见面积是多少」。
        group.post {
            val kids = StringBuilder()
            for (i in 0 until group.childCount) {
                val k = group.getChildAt(i)
                val kr = android.graphics.Rect()
                val kv = k.getGlobalVisibleRect(kr)
                kids.append("\n    [").append(i).append("] wh=").append(k.width).append('x').append(k.height)
                    .append(" vis=").append(k.visibility).append(" rect=$kv $kr")
            }
            val r = android.graphics.Rect()
            val visible = group.getGlobalVisibleRect(r)
            val screenW = group.resources.displayMetrics.widthPixels
            val screenH = group.resources.displayMetrics.heightPixels
            Logger.i(
                "sponsor",
                "group wh=${group.width}x${group.height} vis=${group.visibility} " +
                    "visibleRect=$visible $r screen=${screenW}x$screenH " +
                    "parentWh=${(group.parent as? View)?.width}x${(group.parent as? View)?.height} " +
                    "parentVis=${(group.parent as? View)?.visibility} kids=$kids",
            )
        }
    }

    /** 只打一次的诊断：把那一排的子 View 的 id 名/文案/类名记下来（真机排查用）。 */
    private var rowLogged = false

    private fun logRowOnce(bar: ViewGroup) {
        if (rowLogged) return
        rowLogged = true
        val sb = StringBuilder("row children(${bar.childCount}):")
        for (i in 0 until bar.childCount) {
            val c = bar.getChildAt(i) ?: continue
            sb.append("\n  [$i] id=${c.resourceName()} text=${textOf(c).orEmpty()} cls=${c.javaClass.simpleName}")
        }
        Logger.i("sponsor", sb.toString())
    }

    /** 只打一次：把 bar 往上的**祖先链**打出来（9.20 排查用）。 */
    private var chainLogged = false

    private fun logBarChainOnce(bar: ViewGroup) {
        if (chainLogged) return
        chainLogged = true
        val sb = StringBuilder("bar chain:")
        var p: View? = bar
        var depth = 0
        while (p != null && depth < 9) {
            sb.append("\n  ").append(depth).append(". id=").append(p.resourceName())
                .append(" cls=").append(p.javaClass.simpleName)
                .append(" vis=").append(p.visibility)
                .append(" ").append(p.width).append('x').append(p.height)
                .append(" children=").append((p as? ViewGroup)?.childCount ?: -1)
            p = p.parent as? View
            depth++
        }
        Logger.i("sponsor", sb.toString())
        // 同一层里 bar 的兄弟（用来判断「可见的那一排」是不是另一个容器）
        val parent = bar.parent as? ViewGroup
        if (parent != null) {
            val sib = StringBuilder("bar siblings(${parent.childCount}):")
            for (i in 0 until parent.childCount) {
                val c = parent.getChildAt(i) ?: continue
                sib.append("\n  [").append(i).append("] id=").append(c.resourceName())
                    .append(" cls=").append(c.javaClass.simpleName)
                    .append(" vis=").append(c.visibility)
                    .append(" ").append(c.width).append('x').append(c.height)
            }
            Logger.i("sponsor", sib.toString())
        }
    }

    /**
     * 只打一次的**全树扫描**诊断（2026-11-01）：
     * 把 decorView 里所有 `bbplayer` / `player` / `subtitle` 相关的 id 名记下来，
     * 用于确认真机上那些按钮到底叫什么、在不在当前视图树里。
     */
    private var scanLogged = false

    private fun logScanOnce(views: List<View>) {
        if (scanLogged) return
        scanLogged = true
        // 全量 dump：所有**有 id** 的 View + 所有可点的短文本控件。
        // 这是唯一能确定「真机上控制栏那一排到底叫什么」的手段。
        val ids = views.mapNotNull { v ->
            val n = v.resourceName()
            if (n.isEmpty()) return@mapNotNull null
            "$n|${v.javaClass.simpleName}|${textOf(v).orEmpty()}"
        }.distinct()
        val clickable = views.filter { it.isClickable }
            .map { "${it.resourceName().ifEmpty { "-" }}|${it.javaClass.simpleName}|${textOf(it).orEmpty()}" }
            .distinct()
        Logger.i(
            "sponsor",
            "scan total=${views.size} ids=${ids.size} clickable=${clickable.size}\n" +
                "== ids ==\n" + ids.joinToString("\n") +
                "\n== clickable ==\n" + clickable.joinToString("\n"),
        )
    }

    /**
     * 找字幕按钮 —— 以及**它所在的那一排**。
     *
     * ★ 给出了真机那一排按钮的完整清单：
     * ```
     * 暂停/播放 · 下一集 · 弹幕开启/关闭 · 弹幕设置 · 输入框 · 字幕 · 选集 · 倍速 · 清晰度
     * ```
     * 与宿主 APK 资源表里 `bbplayer_fullscreen_edit_*` 系列一一对应：
     *
     * | 按钮 | id |
     * |---|---|
     * | 弹幕开启/关闭 | `bbplayer_fullscreen_edit_danmuku_switch` |
     * | 弹幕设置 | `bbplayer_fullscreen_edit_danmuku_setting` |
     * | 输入框 | `bbplayer_fullscreen_edit_danmaku` |
     * | **字幕** | **`bbplayer_fullscreen_edit_subtitle`** |
     * | 选集 | `bbplayer_fullscreen_edit_pages` |
     * | 倍速 | `bbplayer_fullscreen_edit_speed` |
     * | 清晰度 | `bbplayer_fullscreen_edit_quality` |
     *
     * ⇒ **不再靠文案猜**：只要找到任意一个 `bbplayer_fullscreen_edit_*`，它的 `parent`
     *   就是那一排；再在那排里找 `edit_subtitle` 当插入锚点。
     *   这条路径同时给 `_quality` / `_speed` 等作退化锚点 —— 任何一个存在就能定位。
     */
    /**
     * 找字幕按钮 —— 用**类名**，这是真机日志实测出来的唯一可靠锚点。
     *
     * ★★ 2026-11-01 真机 View 树实测（`row children(7)` 全量 dump）：
     * ```
     * [0] LinearLayout                     ← 本模块插入的按钮组
     * [1] 字幕      PlayerSubtitleWidget    ← 字幕按钮：**没有 id**，类名未混淆
     * [2] 选集      VideoListSelectorWidget  (id=bbplayer_fullscreen_listselector)
     * [3] 进度回溯  InteractHistoriesWidget
     * [4] 倍速      PlayerSpeedWidget        (id=bbplayer_fullscreen_playbackrate)
     * [5] 大会员    AudioControlWidget
     * [6] 4K        PlayerQualitySwitchWidget (id=bbplayer_fullscreen_switchquality)
     * ```
     *
     * 结论：**字幕按钮没有 android:id**（`resourceName()` 为空），所以按 id 名匹配永远不会命中；
     * 但它的**类名 `PlayerSubtitleWidget` 没有被混淆** —— 这才是稳定的锚点。
     * 同理 `PlayerSpeedWidget` / `PlayerQualitySwitchWidget` 也可作退化锚点。
     */
    private fun findSubtitleButton(views: List<View>): View? {
        //
        // 日志铁证：
        // ```
        // sponsor buttons attached near=senior_comment_subtitle
        //   parent=tv.danmaku.bili.widget.ForegroundConstraintLayout
        // ```
        // `senior_comment_subtitle` 是**评论区的字幕筛选控件**，不是播放器字幕按钮！
        // 它命中的是「③ 文案 = 字幕」这条兜底（评论区有「字幕」字样）。
        //
        // 而且 `playerAreaRect` 当时返回 null，`insidePlayer` 就 `return true`
        // 放行了一切 —— 区域校验等于没做。
        //
        // ⇒ 三重收紧：
        // 1. **区域校验 fail-closed**：拿不到播放器区域就**不认**（宁可不挂，也不挂错地方）；
        // 2. **显式黑名单**：id 名含 comment / senior_comment / reply 的一律排除；
        // 3. 文案兜底只在「区域确认 + 非评论区」时才用。
        val player = currentDecor?.let { playerAreaRect(it) } ?: return null
        fun insidePlayer(v: View): Boolean {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val cy = loc[1] + v.height / 2
            return cy in player.top..player.bottom
        }
        fun inCommentArea(v: View): Boolean {
            val id = v.resourceName().lowercase()
            if (id.contains("comment") || id.contains("reply") || id.contains("danmaku_filter")) {
                return true
            }
            // 祖先也查一层（评论区的容器 id 常常带 comment）
            var p: android.view.ViewParent? = v.parent
            var depth = 0
            while (p is View && depth++ < 4) {
                val pid = p.resourceName().lowercase()
                if (pid.contains("comment") || pid.contains("reply")) return true
                // ★ 必须显式转型：`p` 同时是 View 和 ViewParent，
                //   直接写 `p.parent` 会 Overload resolution ambiguity（编译期实证）。
                p = (p as View).parent
            }
            return false
        }
        fun usable(v: View): Boolean = insidePlayer(v) && !inCommentArea(v)

        // ① 类名（真机实测最可靠）
        views.firstOrNull { v ->
            usable(v) && SUBTITLE_CLASS_HINTS.any {
                v.javaClass.simpleName.contains(it, ignoreCase = true)
            }
        }?.let { return it }
        // ② id 名（备用；有些版本可能有 id）
        views.firstOrNull { v ->
            usable(v) && v.resourceName().contains(EDIT_ROW_PREFIX + "subtitle", ignoreCase = true)
        }?.let { return it }
        // ③ 文案（最后兜底）：必须区域确认 + 非评论区 + 有尺寸
        views.firstOrNull { v ->
            usable(v) && textOf(v) == SUBTITLE_TEXT && v.width > 0 && v.height > 0
        }?.let { return it }
        return null
    }

    /**
     * 字幕按钮的**类名**（真机实测未混淆）。
     *
     * `PlayerSubtitleWidget` 是底部控制栏里的字幕按钮本体；
     * 其余几个是同排的兄弟（字幕找不到时用它们定位「那一排」）。
     */
    private val SUBTITLE_CLASS_HINTS = listOf("PlayerSubtitleWidget", "SubtitleWidget")

    /** 同排兄弟的类名（只要命中任一，其 parent 就是那一排）。 */
    private val SIBLING_CLASS_HINTS = listOf(
        "PlayerSubtitleWidget", "PlayerSpeedWidget", "PlayerQualitySwitchWidget",
        "VideoListSelectorWidget", "InteractHistoriesWidget",
        // ★ 9.20.0 Gemini 控制栏（Theseus 重写）
        "PlayerPlayPauseWidget", "PlayerProgressTextWidget", "GeminiPlayerFullscreenWidget",
        "GeminiWatchpointTextWidget", "GeminiPlayerFullStoryWidget",
    )

    /**
     * 找那一排按钮的容器。
     *
     * 真机实测：那一排是字幕/选集/倍速/清晰度等 `*Widget` 的共同父容器。
     * 只要命中**任意一个**兄弟（按类名），它的 parent 就是那一排。
     */
    /**
     * ★ 9.20.0：Gemini 播放器（全新 Theseus/Gemini 控制栏）。
     *
     * 9.20 竖屏半屏播放器**没有字幕按钮**，旧 `bbplayer_fullscreen_edit_*` 那一排
     * 在视图树里已经不存在（资源 id 还在，但控件没实例化）。
     * 真机 scan 实测控制栏里的稳定容器是：
     * ```
     * control_container|ControlContainer
     *   right_bottom_widget_group|LinearLayout   ← 右下角按钮组
     * ```
     * 返回 `right_bottom_widget_group` 作为按钮组的挂载点；找不到再退 `control_container`。
     */
    private fun findGeminiRow(views: List<View>): ViewGroup? {
        // ⓪ ★ 9.20.0：真正可见的底部控制栏 = `gemini_halfscreen_seekbar` 的**可见祖先**。
        //   旧 ① 拿 `gemini_halfscreen_play` 的父级，实测那是一个 GONE 0x0 的
        //   ConstraintLayout（全屏专用布局），插进去永远量不到宽高。
        views.firstOrNull { it.resourceName() == "gemini_halfscreen_seekbar" }?.let { sb ->
            var p: View? = sb
            var depth = 0
            while (p != null && depth < 5) {
                val vg = p as? ViewGroup
                if (vg != null && vg !== sb && vg.width > 0 && vg.height > 0 &&
                    vg.visibility == View.VISIBLE
                ) {
                    return vg
                }
                p = p.parent as? View
                depth++
            }
        }
        // ① 半屏播放键 `gemini_halfscreen_play` 的父容器 = 底部控制栏那一排（实测可见）
        views.firstOrNull { it.resourceName() == "gemini_halfscreen_play" }
            ?.let { v -> (v.parent as? ViewGroup)?.let { return it } }
        // ② 右下角按钮组
        views.firstOrNull { it.resourceName() == "right_bottom_widget_group" }
            ?.let { v -> (v as? ViewGroup)?.let { if (it.width > 0 && it.height > 0) return it } }
        // ③ 控制容器兜底
        views.firstOrNull { it.resourceName() == "control_container" }
            ?.let { v -> (v as? ViewGroup)?.let { if (it.width > 0 && it.height > 0) return it } }
        return null
    }

    private fun findControlRow(views: List<View>): ViewGroup? {
        // ★ 2026-11-02：同样要限制在播放器区域内（否则评论区里的
        //   `*Widget` 也会被当成控制栏那一排）。
        val player = currentDecor?.let { playerAreaRect(it) } ?: return null
        fun insidePlayer(v: View): Boolean {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val cy = loc[1] + v.height / 2
            return cy in player.top..player.bottom
        }
        views.firstOrNull { v ->
            v.parent is ViewGroup &&
                insidePlayer(v) &&
                SIBLING_CLASS_HINTS.any { v.javaClass.simpleName.contains(it, ignoreCase = true) }
        }?.let { return it.parent as ViewGroup }
        return findControlBar(views)
    }

    /** 自身或**直接子** View 的文本（取第一个非空的短文本）。 */
    private fun textOf(v: View): String? {
        if (v is TextView) {
            val t = v.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && t.length <= 4) return t
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c is TextView && c.visibility == View.VISIBLE) {
                    val t = c.text?.toString()?.trim().orEmpty()
                    if (t.isNotEmpty() && t.length <= 4) return t
                }
            }
        }
        return null
    }

    /** 字幕按钮的文案。 */
    private const val SUBTITLE_TEXT = "字幕"

    /** 那一排按钮的 id 名前缀（实查自宿主 APK 资源表）。 */
    private const val EDIT_ROW_PREFIX = "bbplayer_fullscreen_edit_"

    /**
     * 「视图树已经长起来」的阈值。
     *
     * 真机实测：视频页刚 onResume 时 decorView 只有 **64** 个 View（连标题都没挂上），
     * 这时候扫不到任何 `bbplayer_*` 是正常的。等树大到这个量级再判定「真的没有」，
     * 避免把「还没加载完」误报成「找不到控制栏」。
     */
    private const val FULL_TREE_THRESHOLD = 150

    /** 按 id 名/类名找底部控制栏（字幕按钮找不到时的退化路径）。 */
    /**
     * 找那一排按钮的容器。
     *
     *
     * 根因：类名兜底 `CONTROL_BAR_CLASS_HINTS` 里的 `ControlPanel` 太宽 ——
     * 评论区/推荐卡里也有名字含 `Control` 的容器，`firstOrNull` 恰好先命中它，
     * 图标就被插到评论区的「热门评论」下面去了。
     *
     * ⇒ 现在**必须落在播放器区域内**（用 [playerAreaRect] 判定），
     *   评论区在播放器下方，自然被排除。
     */
    private fun findControlBar(views: List<View>): ViewGroup? {
        // ★ 2026-11-02：**fail-closed** —— 拿不到播放器区域就返回 null，
        //   不再「不限制」（那样会把图标挂到评论区）。
        val player = currentDecor?.let { playerAreaRect(it) } ?: return null
        fun insidePlayer(v: View): Boolean {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val cy = loc[1] + v.height / 2
            return cy in player.top..player.bottom
        }
        views.firstOrNull { v ->
            v is ViewGroup &&
                CONTROL_BAR_ID_HINTS.any { v.resourceName().contains(it, ignoreCase = true) } &&
                insidePlayer(v)
        }?.let { return it as ViewGroup }
        return views.firstOrNull { v ->
            v is ViewGroup &&
                CONTROL_BAR_CLASS_HINTS.any { v.javaClass.name.contains(it, ignoreCase = true) } &&
                insidePlayer(v)
        } as? ViewGroup
    }

    private fun insertBefore(bar: ViewGroup, anchor: View?, group: View) {
        val idx = if (anchor != null) bar.indexOfChild(anchor) else -1
        if (idx >= 0) bar.addView(group, idx, rowParams(bar)) else bar.addView(group, 0, rowParams(bar))
        // ★ 9.20.0：Gemini 控制栏是 **ConstraintLayout**。`addView(..., ViewGroup.LayoutParams)`
        //   会被它换成「没有任何约束」的 LayoutParams ⇒ 子 View 落到 (0,0) 并和别的按钮叠在一起。
        //   这里用反射把三条约束补上（竖向居中、贴右），不引 constraintlayout 依赖。
        constrainEndCenter(group, bar)
        // ★★ 2026-11-01 真机实测：插进去后 `group wh=0x0 visibleRect=false` ——
        //   插入时机在宿主本次 layout **之后**，没人再触发测量，于是宽高永远是 0（看不见）。
        //   ⇒ 必须**主动**发起一次 layout。三层一起 requestLayout 最稳：
        //   自己、父容器、以及祖先（宿主的控制栏可能是被包在两层 ViewGroup 里）。
        group.requestLayout()
        bar.requestLayout()
        (bar.parent as? View)?.requestLayout()
    }

    /**
     * 给 [child] 补上 ConstraintLayout 的默认约束（竖向居中 + 贴右）。
     *
     * 不走编译期依赖：宿主的 ConstraintLayout 是 `androidx.constraintlayout`，
     * 本模块不引它，直接用反射写 `topToTop / bottomToBottom / endToEnd = PARENT_ID(0)`。
     * 其它类型容器（LinearLayout/FrameLayout）原样跳过 —— 它们的 params 已经带 gravity。
     */
    private fun constrainEndCenter(child: View, bar: ViewGroup) {
        val lp = child.layoutParams ?: return
        if (!lp.javaClass.name.contains("ConstraintLayout", ignoreCase = true)) return
        runCatching {
            val gap = (4 * bar.resources.displayMetrics.density).toInt()
            fun setInt(name: String, value: Int) {
                runCatching { lp.javaClass.getField(name).setInt(lp, value) }
            }
            // PARENT_ID == 0
            setInt("topToTop", 0)
            setInt("bottomToBottom", 0)
            setInt("endToEnd", 0)
            setInt("marginEnd", gap)
            child.layoutParams = lp
        }.onFailure { Logger.w("sponsor", "constrain failed: ${it.javaClass.simpleName}") }
    }

    /**
     * 给按钮组用的 LayoutParams —— **按父容器的类型生成**。
     *
     * 直接 `addView(v, index)` 会走 `generateDefaultLayoutParams()`，
     * 部分宿主容器（尤其 ConstraintLayout / 自定义 Layout）会返回 null 导致宽高 0。
     * 这里显式按类型构造，并用 `WRAP_CONTENT` 让三个数字按内容算。
     */
    private fun rowParams(bar: ViewGroup): ViewGroup.LayoutParams {
        val w = ViewGroup.LayoutParams.WRAP_CONTENT
        val h = ViewGroup.LayoutParams.WRAP_CONTENT
        // 组整体左右各留 4dp：左边界不贴前一个按钮，右边界与「字幕」之间也留一点
        val gap = (4 * bar.resources.displayMetrics.density).toInt()
        return when (bar) {
            is LinearLayout -> LinearLayout.LayoutParams(w, h).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = gap
                marginEnd = gap
            }
            is FrameLayout -> FrameLayout.LayoutParams(w, h).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = gap
                marginEnd = gap
            }
            else -> {
                // 其它容器（ConstraintLayout / RelativeLayout / 自定义）：
                // generateDefaultLayoutParams 是 protected，只能退到 WRAP_CONTENT。
                // 这类容器不认 WRAP_CONTENT 时仍可能算出 0 —— 那就靠 requestLayout 补救。
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    /**
     * 按钮的固定顺序。
     *
     * 原来第一个是 **info（打开片段面板）** —— 整个去掉：
     * 那个面板里的功能（看片段列表、点赞点踩）在手机上没有用，
     * 而**提交**已经由 upload 按钮的对话框承担，不需要第二个入口。
     *
     * ⇒ 现在只剩 4 个：上传 → 删除 → 取消 → 开始/结束。
     */
    private val BUTTON_ORDER = listOf(BTN_UPLOAD, BTN_DELETE, BTN_CANCEL, BTN_START)

    /**
     * 按钮之间的间距。
     *
     * 宿主自己的 `player_controller_item_spacing` 是 1dp（资源表实查 `d=0x00000001`），
     * 那是因为它的按钮自带大内边距；我们自绘的图标没有内边距，1dp 会挤在一起。
     * ⇒ 每个图标左右各留 6dp，视觉间隔 12dp，与宿主按钮的观感一致。
     */
    private fun buttonParams(activity: Activity): LinearLayout.LayoutParams {
        val density = activity.resources.displayMetrics.density
        val size = (26 * density).toInt()
        // 每个图标左右各 10dp ⇒ 相邻两个间隔 20dp，看得出是「两个独立按钮」而不是一坨
        val gap = (10 * density).toInt()
        return LinearLayout.LayoutParams(size, size).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginStart = gap
            marginEnd = gap
        }
    }

    /**
     * 造按钮：**代码绘制**的盾牌图标（2026-11-01）。
     *
     * 按钮在、能点、但看不见。
     * 现在改成 [SponsorIconView] 自绘，不依赖 aapt 的矢量解析。
     */
    private fun createIconButton(activity: Activity, id: String, glyphSizeDp: Int? = null): View {
        val role = when (id) {
            BTN_INFO -> SponsorIconView.ROLE_INFO
            BTN_UPLOAD -> SponsorIconView.ROLE_UPLOAD
            BTN_DELETE -> SponsorIconView.ROLE_DELETE
            BTN_CANCEL -> SponsorIconView.ROLE_CANCEL
            else -> SponsorIconView.ROLE_START
        }
        return SponsorIconView(activity, role, glyphSizeDp).apply {
            tag = "$GROUP_TAG:$id"
            contentDescription = when (id) {
                BTN_INFO -> "空降助手"
                BTN_UPLOAD -> "提交片段"
                BTN_DELETE -> "清空待提交"
                BTN_CANCEL -> "取消标记"
                else -> "开始/结束标记"
            }
        }
    }

    /**
     * 挂点击。**每个按钮的语义都直接对应 [SegmentDraft] 的一个动作** ——
     * 点一下就生效，不弹任何对话框。
     */
    private fun wireButtons(activity: Activity, group: ViewGroup) {
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_INFO")?.setOnClickListener {
            // info：打开面板（这是唯一还弹窗的，因为它承载「看片段列表/投票/改名」）
            submitClickListener?.invoke(activity)
        }
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_START")?.setOnClickListener {
            val pos = if (currentHost) SponsorFeature.currentDraftPositionMs() ?: return@setOnClickListener
                else SponsorFeature.currentPositionMs()
            val cat = Prefs.string(Prefs.K_SPONSOR_DEFAULT_CATEGORY, "sponsor")
            val msg = SegmentDraft.toggle(pos, cat)
            SponsorNotice.toast(msg)
            SegmentDraft.logState("toggle")
            refreshGroupButtons()
        }
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_CANCEL")?.setOnClickListener {
            SponsorNotice.toast(SegmentDraft.cancel())
            refreshGroupButtons()
        }
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_DELETE")?.setOnClickListener {
            SponsorNotice.toast(SegmentDraft.clear())
            refreshGroupButtons()
        }
        // upload：**打开提交对话框**（2026-11-01 「点提交菜单按钮要和浏览器插件一样
        // 弹出窗口可以选择类别，显示时长，有删除有提交有关闭」）。
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_UPLOAD")?.setOnClickListener {
            if (SegmentDraft.submitArgs() == null) {
                SponsorNotice.toast("没有可提交的片段")
                return@setOnClickListener
            }
            openSubmitMenu(activity)
        }
    }

    /**
     * 按 [SegmentDraft] 状态刷新显隐 + 换图标。
     *
     * 每次全局布局都会调一次（`render` 里）—— 所以标记中→完成后按钮会自动切过来，
     * 不需要额外的状态广播。
     */
    private fun refreshGroupButtons() {
        val decor = currentDecor ?: return
        // 容器版优先：按钮组贴在宿主自己的控制栏里，位置才对；只有容器版没插进去时
        // 才刷新 decor 浮层（浮层位置不对，只做兜底）。
        val container = if (currentHost) controls921?.takeIf { it.parent != null } else null
        val group = container
            ?: decor.findViewWithTag<ViewGroup>(GROUP_OVERLAY_TAG)
            ?: decor.findViewWithTag<ViewGroup>(GROUP_TAG)
            ?: return
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_UPLOAD")?.visibility =
            if (SegmentDraft.showUpload()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_DELETE")?.visibility =
            if (SegmentDraft.showDelete()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_CANCEL")?.visibility =
            if (SegmentDraft.showCancel()) View.VISIBLE else View.GONE
        // start ↔ stop：标记中换成「方块」图标。
        // ★ 2026-11-01：图标改成自绘后不能 setImageResource，改为**换 role 后重绘**。
        group.findViewWithTag<View>("$GROUP_TAG:$BTN_START")?.let { v ->
            val marking = SegmentDraft.isMarking()
            (v as? SponsorIconView)?.setRole(
                if (marking) SponsorIconView.ROLE_STOP else SponsorIconView.ROLE_START,
            )
            v.contentDescription = if (marking) "结束标记" else "开始标记"
        }
    }

    private fun dp(view: View, v: Int): Int =
        (v * view.resources.displayMetrics.density).toInt()

    /**
     * **提交对话框**（2026-11-01 「点提交菜单按钮要和浏览器插件一样弹出窗口
     * 可以选择类别，显示时长，有删除有提交有关闭」）。
     *
     * 第二轮样式修正：
     * - **宽度**：`WRAP_CONTENT` + 最大 280dp，不再是全屏宽；
     * - **关闭按钮**：移到**右上角**（一个 ✕，不再是右下角的「关闭」文字按钮）；
     * - **半透明**：对话框背景换成 `#CC1C1C1E`（80% 深灰），并去掉 AlertDialog 自带的
     *   不透明窗口底 —— 用 `GradientDrawable` 圆角 + `setBackgroundDrawable(透明)` 组合。
     *
     *
     * |---|---|
     * | 类别 `<select>` | `Spinner`（12 分类，预选草稿里那个） |
     * | 起止时间 + 时长 | 只读显示 `03:20 - 03:35（15 秒）` |
     * | Delete | 左下「删除」 |
     * | Submit | 右下「提交」 |
     * | closeListener | **右上角 ✕** |
     */
    fun openSubmitMenu(activity: Activity) {
        val draft = SegmentDraft.get() ?: return
        val video = if (currentHost) SponsorFeature.currentSubmissionVideo() ?: return else null
        val end = draft.endMs ?: return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        // 外层：半透明圆角卡片
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xCC1C1C1E.toInt())      // ★ 80% 深灰 = 半透明
            }
        }

        // ---- 顶栏：标题 + 右上角关闭 ✕ ----
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(activity).apply {
            text = "提交空降片段"
            textSize = 15f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val dialogRef = arrayOfNulls<android.app.AlertDialog>(1)
        header.addView(TextView(activity).apply {
            text = "\u2715"                        // ✕
            textSize = 16f
            setTextColor(0xFFAAAAAA.toInt())
            setPadding(dp(10), dp(2), dp(2), dp(2))
            setOnClickListener { dialogRef[0]?.dismiss() }
        })
        card.addView(header)

        // ---- 时长（只读）----
        val seconds = ((end - draft.startMs) / 1000L).coerceAtLeast(1L)
        card.addView(TextView(activity).apply {
            text = "${formatTime(draft.startMs)} - ${formatTime(end)}（${seconds} 秒）"
            textSize = 13f
            setTextColor(0xFF9E9E9E.toInt())
            setPadding(0, dp(4), 0, dp(10))
        })

        // ---- 类别 ----
        card.addView(TextView(activity).apply {
            text = "类别"
            textSize = 11f
            setTextColor(0xFF9E9E9E.toInt())
        })
        val categories = SponsorCategory.entries.toTypedArray()
        val initial = categories.indexOfFirst { it.key == draft.category }.coerceAtLeast(0)
        val spinner = Spinner(activity).apply {
            adapter = android.widget.ArrayAdapter(
                activity, android.R.layout.simple_spinner_dropdown_item,
                categories.map { it.label },
            )
            setSelection(initial, false)
        }
        card.addView(spinner)

        // ---- 底部动作：删除（左） + 提交（右）----
        var submitted = false
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        actions.addView(miniButton(activity, "删除") {
            SponsorNotice.toast(SegmentDraft.clear())
            refreshGroupButtons()
            dialogRef[0]?.dismiss()
        })
        actions.addView(miniButton(activity, "提交", primary = true) {
            if (currentHost && (SponsorFeature.currentSubmissionVideo() != video || SegmentDraft.get() !== draft)) {
                SponsorNotice.toast("视频已切换，请重新标记")
                dialogRef[0]?.dismiss()
                return@miniButton
            }
            val cat = categories[spinner.selectedItemPosition.coerceIn(0, categories.lastIndex)]
            SponsorNotice.toast("正在提交…")
            SponsorFeature.submitSegment(
                cat.key, draft.startMs.toInt(), end.toInt(),
                SponsorFeature.currentDurationMs().toInt(),
            ) { msg ->
                main.post {
                    SponsorNotice.toast(msg)
                    if (msg.startsWith("提交成功")) {
                        submitted = true
                        if (SegmentDraft.get() === draft) SegmentDraft.clearAfterSubmit()
                        refreshGroupButtons()
                        dialogRef[0]?.dismiss()
                    }
                }
            }
        })
        card.addView(actions)

        // ---- 对话框：窄 + 半透明窗口底 ----
        dialogRef[0] = android.app.AlertDialog.Builder(activity)
            .setView(card)
            .create()
        dialogRef[0]?.apply {
            setOnDismissListener {
                if (!submitted) SegmentDraft.logState("submit-dismiss")
            }
            show()
            // ★ 宽度：WRAP_CONTENT，并夹到屏幕 82%
            val screenW = activity.resources.displayMetrics.widthPixels
            window?.setLayout(
                (screenW * 0.82f).toInt(),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            // ★ 半透明：把 AlertDialog 自带的窗口底去掉，只留我们那张半透明卡片
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
    }

    private fun miniButton(
        activity: Activity,
        text: String,
        primary: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = 8 * activity.resources.displayMetrics.density
            setColor(if (primary) 0xFF00A1D6.toInt() else 0x33FFFFFF)
        }
        val px = (16 * activity.resources.displayMetrics.density).toInt()
        val py = (8 * activity.resources.displayMetrics.density).toInt()
        setPadding(px, py, px, py)
        val m = (6 * activity.resources.displayMetrics.density).toInt()
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = m }
        setOnClickListener { onClick() }
    }

    // ---- 纯逻辑（JVM 可测）----------------------------------------------------

    /** "mm:ss"/"h:mm:ss"/纯秒 → 毫秒；非法返回 null。 */
    internal fun parseTime(text: String): Long? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return runCatching {
            val parts = t.split(":")
            when (parts.size) {
                1 -> parts[0].toLong()
                2 -> parts[0].toLong() * 60 + parts[1].toLong()
                3 -> parts[0].toLong() * 3600 + parts[1].toLong() * 60 + parts[2].toLong()
                else -> return null
            } * 1000L
        }.getOrNull()?.takeIf { it >= 0L }
    }

    internal fun formatTime(ms: Long): String {
        val total = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%02d:%02d", total / 60L, total % 60L)
    }

    // ---- 工具 ---------------------------------------------------------------

    private fun collect(root: View, out: ArrayList<View>) {
        out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collect(root.getChildAt(i), out)
        }
    }

    private fun View.resourceName(): String = runCatching {
        if (id == View.NO_ID) "" else resources.getResourceEntryName(id)
    }.getOrDefault("")

}
