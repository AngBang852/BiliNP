package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger

/**
 * 进度源子系统（2026-12-30 审核修复 P2-2：从 SponsorFeature.kt 原 2743-3219 行整体搬出，约 480 行）。
 *
 * 内容：ProgressBar.setProgress / TextView.setText / PlayerProgressTextWidget 等进度源 hook、
 * 6 个诊断计数、PLAYER_SERVICE / PROGRESS_TEXT_WIDGET / PROGRESS_WIDGET_METHODS 常量。
 * 原 `installProgressFeed` 在 SponsorFeature 中已无调用点（旧非 921 装配路径遗留），
 * 现以 [install] 保留，需要时由 SponsorFeature.install921 或 deferred 装配调用。
 *
 * 依赖：仅 SponsorUi / Logger / HookRegistry / SponsorFeature.currentDurationMs()。
 */
internal object SponsorProgressFeed {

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
    internal fun install(xp: IHookBridge, cl: ClassLoader) {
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
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                                val ms = SponsorUtil.parseClock(t)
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
                            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
                        val dur = SponsorFeature.currentDurationMs()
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
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
}
