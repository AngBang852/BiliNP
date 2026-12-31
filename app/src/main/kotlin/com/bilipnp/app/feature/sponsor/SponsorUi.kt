package com.bilipnp.app.feature.sponsor

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import java.lang.ref.WeakReference
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.bilipnp.app.core.util.Logger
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
    internal const val GROUP_TAG = "bilipnp.sponsor.buttons"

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

    private var snapshotProvider: (() -> SponsorFeature.UiSnapshot?)? = null
    private var labelProvider: (() -> String)? = null
    internal var submitClickListener: ((Activity) -> Unit)? = null
    private var markersEnabled: (() -> Boolean)? = null

    private val markers = WeakHashMap<View, SegmentMarkerDrawable>()
    internal val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    @Volatile private var activityRef: WeakReference<Activity>? = null
    private var playerRoot: WeakReference<ViewGroup>? = null
    private var lastSeekHosts = emptyList<WeakReference<View>>()
    private var layoutPending = false
    private var groupPending = true
    private var playbackActivityName = VIDEO_ACTIVITY
    private var enablePlayback = true
    internal var currentHost = false
    private val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        if (!layoutPending) {
            layoutPending = true
            main.postDelayed({
                layoutPending = false
                discoverAndRender()
            }, 120L)
        }
    }

    internal val currentActivity get() = activityRef?.get()
    internal val currentDecor get() = playerRoot?.get()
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
            root.findViewWithTag<View>(SponsorControls.MANUAL_BTN_TAG)?.let { (it.parent as? ViewGroup)?.removeView(it) }
            root.findViewWithTag<View>(SponsorControls.GROUP_OVERLAY_TAG)?.let { (it.parent as? ViewGroup)?.removeView(it) }
        }
        SponsorControls.manualClick = null
        if (currentHost) SponsorManualSkip.clear921Manual()
        SponsorControls.clear921Controls()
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
    internal fun currentActivityViaReflection(): Activity? = runCatching {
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
    internal fun controlContainer(root: View): View? {
        val id = root.resources.getIdentifier("control_container", "id", root.context.packageName)
        return if (id != 0) root.findViewById(id) else null
    }

    private fun discoverAndRender() {
        val root = currentDecor ?: return
        val activity = currentActivity ?: return
        if (SponsorControls.idDiag.compareAndSet(false, true)) runCatching { SponsorControls.dumpIds(root) }
        runCatching {
            if (currentHost) {
                // 9.24 的 UGC 详情页用 `video_area` / `video_area_float_layer_container` 这套布局，
                // 根本没有 `control_container`。找不到时退化成「整棵 decor」，让 seek 条扫描
                // 与浮层按钮组仍然工作（否则整段直接 return，按钮/标记全都没有）。
                val controls = (controlContainer(root) as? ViewGroup) ?: root
                val views = ArrayList<View>(100)
                collect(controls, views)
                lastSeekHosts = views.filter { SponsorPosition.isSeekView(it) && it.isShown && it.width > 0 }.map { WeakReference(it) }
                if (SponsorControls.hostDiag.compareAndSet(false, true)) SponsorControls.dumpPlayerTree(views)
                renderMarkers()
                SponsorControls.reposition921Manual(root)
                // ★ 2026-12-20：**容器版优先**（它贴在宿主自己的控制栏里，位置正确）。
                //   只有容器版插不进去（9.24 某些页面没有 control_container 且找不到 row）时
                //   才退回浮层；两者同时存在就会出现「多一个按钮」。
                val placed = runCatching { SponsorControls.place921Controls(activity, controls, views) }.getOrDefault(false)
                if (placed) {
                    root.findViewWithTag<View>(SponsorControls.GROUP_OVERLAY_TAG)?.let { v ->
                        runCatching { (v.parent as? ViewGroup)?.removeView(v) }
                    }
                } else {
                    runCatching { SponsorControls.ensure921Overlay(activity, root, views) }
                        .onFailure { Logger.d("sponsor", "overlay: ${it.javaClass.simpleName}") }
                }
                return@runCatching
            }
            val tracked = lastSeekHosts.isNotEmpty() && lastSeekHosts.all { it.get()?.isAttachedToWindow == true }
            if (!tracked || groupPending) {
                val views = ArrayList<View>(128)
                collect(root, views)
                lastSeekHosts = views.asSequence().filter { SponsorPosition.isSeekView(it) }.map { WeakReference(it) }.toList()
                if (groupPending) {
                    SponsorControls.ensureSubmitButton(activity, views)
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
            Logger.d("ui", "markers: hosts=" + lastSeekHosts.size + " segs=" + segments.size +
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
    // ---- 播放进度来源（2026-12-31 拆分：实现在 [SponsorPosition]，这里只留同名薄委托） ----
    fun currentPositionFromSeekBar(): Long? = SponsorPosition.currentPositionFromSeekBar()
    fun feedProgress(view: View, progress: Int, max: Int) = SponsorPosition.feedProgress(view, progress, max)
    fun feedProgressMs(ms: Long) = SponsorPosition.feedProgressMs(ms)
    fun feedLevelMs(ms: Long) = SponsorPosition.feedLevelMs(ms)
    fun captureMediaSession(session: Any) = SponsorPosition.captureMediaSession(session)
    fun seekBarOwning(drawable: Any): View? = SponsorPosition.seekBarOwning(drawable)
    fun resetPositionCache() = SponsorPosition.resetPositionCache()
    fun isSeekViewPublic(view: View): Boolean = SponsorPosition.isSeekViewPublic(view)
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
    // ---- 921 控制行按钮 + 提交菜单（2026-12-31 拆分：实现在 [SponsorControls]，这里只留对外薄委托） ----
    fun showManualButton(visible: Boolean, label: String = "", onClick: (() -> Unit)? = null) =
        SponsorControls.showManualButton(visible, label, onClick)

    fun openSubmitMenu(activity: Activity) = SponsorControls.openSubmitMenu(activity)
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

    internal fun collect(root: View, out: ArrayList<View>) {
        out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) collect(root.getChildAt(i), out)
        }
    }

}
