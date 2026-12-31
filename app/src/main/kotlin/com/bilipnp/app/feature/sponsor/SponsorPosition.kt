package com.bilipnp.app.feature.sponsor

import android.view.View
import com.bilipnp.app.core.util.Logger
import java.lang.ref.WeakReference

/**
 * 空降助手 · 播放进度来源（2026-12-31 按功能块拆分：从 2120 行的 SponsorUi 搬出，413 行）。
 *
 * 进度来源按优先级取：钩到的 SeekBar 进度（feedProgress）/ 钩到的毫秒（feedProgressMs / feedLevelMs）/
 * 系统媒体会话（captureMediaSession + MediaSessionManager）/ 读当前 SeekBar 视图；带缓存与外推
 * （EXTRAPOLATE_MAX_MS）。状态全在本对象；[SponsorUi] 只留同名薄委托，对外 API 不变。
 *
 * 需要宿主（SponsorUi）提供：currentActivity / currentDecor / currentActivityViaReflection() / collect()；
 * 资源 id 名用包级扩展 [resourceName]（同包 SponsorNames.kt）；PROGRESS_ID_NAMES / SEEK_CLASS_NAMES 仍在 SponsorUi（单测引用）。
 */
internal object SponsorPosition {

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
        val decor = SponsorUi.currentDecor ?: return null
        val views = ArrayList<View>(256)
        SponsorUi.collect(decor, views)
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
        val ctx = SponsorUi.currentActivity ?: SponsorUi.currentActivityViaReflection() ?: return@runCatching null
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
        val decor = SponsorUi.currentDecor ?: return null
        val views = ArrayList<View>(256)
        SponsorUi.collect(decor, views)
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

    fun isSeekView(view: View): Boolean = runCatching {
        val cls = view.javaClass.name
        if (cls.contains("PlayerSeekWidget", ignoreCase = true)) return true
        if (cls.contains("StorySeekBar", ignoreCase = true)) return true
        if (cls.contains("HighEnergySeekWidget", ignoreCase = true)) return true
        view.resourceName() in SponsorUi.PROGRESS_ID_NAMES
    }.getOrDefault(false)

}
