package com.bilipnp.app.feature.unlock

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.NpControlBar
import com.bilipnp.app.core.util.dialogThemeOf
import java.lang.ref.WeakReference
import java.net.URLEncoder

/**
 * **播放器覆盖层**（2026-11-06）：用户选好线路后，把我们自己的播放器（WebView + hls.js）
 * 盖在官方播放器上，并让官方那套交互收不到手指。
 *
 * ## 为什么是「往宿主容器里 addView」，而不是再开一个 Activity
 *
 * `docs/播放器覆盖层调研.md` §1.2 / §1.5 的 dex 结论（逐字 smali 可查）：
 *
 * ```
 * UgcPlayerFragment.onCreateView
 *   └─ a:Ltv/danmaku/biliplayerv2/d; .A(inflater, container, bundle)
 *        └─ biliplayerimpl/j.A(...)
 *             └─ new Ltv/danmaku/biliplayerimpl/panel/c;   // FrameLayout，黑底，MATCH_PARENT
 *                  .getView() → 返回 panel/c 自身
 * ```
 *
 * 也就是说「官方播放器」本身就是一个 `FrameLayout`（`panel/c`），它的 5 个 `BuiltInLayer`
 * 也是往里加层。我们只要在同一个父容器里再加一层 `MATCH_PARENT`，就**天然与它同尺寸**：
 * 半屏跟着半屏、全屏跟着全屏、详情页折叠动画也一起走 —— 不需要自己监听
 * `ControlContainerType` 去算尺寸。这是选「插入」而不是「独立 Activity」的唯一理由：
 * 独立 Activity 无法跟随宿主的容器尺寸变化（尤其是详情页滚动折叠那套 `ValueAnimator`）。
 *
 * ## 为什么「停用官方播放器」靠的是触摸而不是 setVisibility
 *
 * 我们的层是**不透明黑底 + 全屏 clickable**，加在子 View 栈最后（`bringToFront()`），于是：
 * - 官方 `LayerGesture` 层再也收不到 `MotionEvent`（触摸被我们吃掉）；
 * - 官方画面被黑底遮住，看不见也点不到。
 *
 * 不用 `hostPlayer.setVisibility(INVISIBLE)`，是因为 `panel/c` 自己实现了 `onLayout` /
 * `onMeasure`（按 `BuiltInLayer` 重排），把它设成 INVISIBLE 会参与它自己的布局计算，
 * 一旦宿主重新 measure 就可能出现 0 尺寸；而「多插一层」与官方加层的语义完全一致。
 *
 * 让官方**解码器真的停下**（省电、省带宽）需要宿主内部服务引用
 * （`biliplayerv2/service/u` 的 `pause()`），那个引用不在本文件手上 ——
 * 由调用方通过 [UnlockOverlayRegistry.setOfficialPause] 挂进来；没挂就只是「看不见 + 点不到」。
 *
 * ## 已知限制（都是真的，不是免责声明）
 *
 * 1. **SurfaceView 穿透**：若宿主 ijk 用 `SurfaceView` 输出画面且未开
 *    `setZOrderMediaOverlay(true)`，它是**独立窗口层**，普通 View 压不住 ——
 *    表现是「我们的控件看得见，画面还是官方那张」。调研文档 §5-2 列为未确认项。
 *    真机出现时的解法是调用方把宿主 `setVisibility(INVISIBLE)`；本文件不擅自改宿主可见性
 *    （理由同上一条）。
 * 2. **全屏是「简化方案」**：不切宿主的 `ControlContainerType`（那是宿主内部状态机，
 *    `service/n;->e2/z4/Q1` 一族），只做「隐藏系统栏 + 请求横屏」。
 *    后果：官方控制层状态与我们不同步，宿主自己仍认为在半屏；退出时把
 *    `requestedOrientation` 设回 `UNSPECIFIED`，朝向交回宿主决定。
 * 3. **控件层是自绘的**：不是宿主的 `PlayerInsetControllerWidget`，视觉与官方不一致，
 *    也没有手势（双击暂停 / 左右拖亮度音量）—— 属于后续迭代。
 * 4. **弹幕只有开关**：`player.html` 里没有弹幕层（本轮禁止改它），所以开关只记录状态 +
 *    回调占位，画面上不会出现弹幕。
 * 5. **mp4 直链走内联页面**：`player.html` 只会走 hls.js 分支（对 mp4 必然报错），
 *    所以非 HLS 源这里用 `loadDataWithBaseURL` 内联一个只有 `<video id="v">` 的页面，
 *    保证 `document.getElementById('v')` 那套控制代码在两种源下完全一致。
 */
internal object UnlockOverlay {

    private const val TAG = "unlock.overlay"

    /** JS 桥在页面里的名字（`window.np`）。 */
    private const val BRIDGE = "np"

    /** 进度轮询间隔：500 ms 跟手，又不至于每帧一次 IPC。 */
    private const val TICK_MS = 500L

    /** SeekBar 用 0..1000 的整数表示比例，避免 ms 级的 Int 溢出与精度抖动。 */
    private const val SEEK_MAX = 1000

    private const val BTN_PLAY = "播放"
    private const val BTN_PAUSE = "暂停"

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    /** 「线路」按钮反推番剧名/集号：标题格式约定为 `番剧名 第N集`。 */
    private val TITLE_RE = Regex("""^(.*?)\s*第\s*(\d+)\s*集$""")

    /** 双击快退/快进可选秒数（播放器内设置面板，10~60 每 5 秒一档）。 */
    private val SEEK_STEPS = intArrayOf(10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60)

    // ------------------------------------------------------------------ 当前线路

    @Volatile
    private var url: String = ""

    @Volatile
    private var referer: String? = null

    @Volatile
    private var title: String = ""

    // ------------------------------------------------------------------ 视图句柄
    //
    // 全部弱引用 / 可空：宿主随时可能销毁播放页（返回、切集），
    // 我们不允许因为自己握着 Activity 而让它泄漏。

    private var hostRef: WeakReference<ViewGroup>? = null
    private var ctxRef: WeakReference<Context>? = null

    private var root: FrameLayout? = null
    private var web: WebView? = null
    private var controller: View? = null

    /**
     * 覆盖层显示时被临时 `INVISIBLE` 掉的宿主子 View（官方控制栏、弹幕容器等）。
     *
     * 2026-11-07 用户两轮反馈：「还能透到官方播放器的文字和 UI」→ 挂到 content 又「怎么全屏了」。
     * 折中：覆盖层只盖**播放器区域**（Fragment 根），同一容器里的兄弟节点在播放时藏起来，
     * `detach` 时恢复 —— 既不全屏，也不透字。
     */
    private val hiddenSiblings = java.util.Collections.synchronizedList(ArrayList<View>())

    /**
     * 覆盖层要「贴住」的播放器画面 View（2026-11-07）。
     *
     * 用户要求：**不要全屏**，但也**不能被官方控制栏压住/透出来**。
     * 做法：覆盖层挂到 Activity content（最上层，压住一切），但**尺寸/位置**按这个
     * 画面 View 在 content 里的矩形来摆 —— 视觉上只盖播放器区域，层级却是整页最高。
     */
    private var boundPlayer: java.lang.ref.WeakReference<View>? = null
    private var boundLayoutListener: View.OnLayoutChangeListener? = null

    /** 覆盖层所在的 Dialog（独立 Window，2026-11-07 起）。 */
    private var dialog: Dialog? = null

    /** 半屏窗口的竖屏基准矩形；全屏/旋转期间不使用宿主 View 的瞬时横屏坐标。 */
    private var halfBounds: android.graphics.Rect? = null
    private var boundRoot: View? = null
    private var windowSync = false

    /** 宿主页面的身份，防止 Activity 重建时把旧窗口挂回新页面。 */
    private var activityRef: WeakReference<Activity>? = null

    /** 全屏切换防抖时间戳（ms）。 */
    private var lastFullscreenAt = 0L

    /** 「有流量但没画面」检测用：起播时刻 / 上次进度 / 上次位置 / 是否已出画面。 */
    private var playStartedAt = 0L
    private var lastProgressAt = 0L
    private var lastCheckedPos = -1L
    private var sawVideo = false

    /** 宿主进后台前是否在播（用于 onResume 恢复）。 */
    private var wasPlayingBeforeBackground = false


    /**
     * 原生解码器（Media3 ExoPlayer）——2026-11-08 用户：「支持上其他解码格式不完了」。
     *
     * WebView 的 hls.js 走 MSE，Android WebView 基本不支持 HEVC/H.265，所以那些线路
     * 必然黑屏。改用 ExoPlayer + 系统 MediaCodec 直接解：H.264 / H.265 / H.266(若设备支持)
     * 都由系统解码器决定，不再受 WebView 限制。
     * 控件仍是我们自绘的 [com.bilipnp.app.ui.NpControlBar]，不依赖 R.layout。
     */
    private var exo: androidx.media3.exoplayer.ExoPlayer? = null
    private var exoSurface: android.view.SurfaceView? = null

    /** 官方播放器 pause() 的目标与方法缓存（找到一次就够）。 */
    private var pauseTarget: java.lang.ref.WeakReference<Any>? = null
    private var pauseMethod: java.lang.reflect.Method? = null

    /** 当前线路面板给出的候选（自动换线用）与已失败站名。 */
    private var candidates: List<UnlockLines.Line> = emptyList()
    private var candidateIndex = -1
    private val failedLines = LinkedHashSet<String>()

    /** WebView 上的手势监听器；复制一份给上面的透明触摸层（页面卡死时仍能操作）。 */
    private var gestureListener: android.view.View.OnTouchListener? = null

    // ---- 选集上下文（上一集 / 下一集 / 自动连播，2026-11-07） ----
    @Volatile private var curKeyword = ""
    @Volatile private var curEpisode = 0
    @Volatile private var curRule = ""
    @Volatile private var autoNext = true

    /** 弹幕时间轴最近一次对齐到的位置（ms）。 */
    private var lastDmPos = -1L

    /** 弹幕层（Canvas 滚动弹幕）。 */
    private var danmakuView: com.bilipnp.app.ui.DanmakuView? = null

    /** 当前集的 epId（弹幕按 epId → cid 取）。 */
    @Volatile private var curEpId: Long = 0L

    /** 由解析页在点线路时灌入：知道「哪部剧、第几集、哪条线路」，才能算上一集/下一集。 */
    fun setEpisodeContext(keyword: String, episode: Int, ruleName: String, epId: Long = 0L) {
        if (keyword.isNotBlank()) curKeyword = keyword
        if (episode > 0) curEpisode = episode
        if (ruleName.isNotBlank()) curRule = ruleName
        if (epId > 0) curEpId = epId
        Logger.i(TAG, "episode ctx ep=" + episode + " ruleLen=" + ruleName.length)
    }

    /**
     * 切上一集 / 下一集：按同一部剧、同一采集站再搜一次，找到就播。
     *
     * @param delta -1 = 上一集，+1 = 下一集
     */
    private fun jumpEpisode(delta: Int) {
        val kw = curKeyword
        val target = curEpisode + delta
        if (kw.isBlank() || target <= 0) {
            showTip(if (delta > 0) "没有下一集了" else "没有上一集了")
            return
        }
        showTip(if (delta > 0) "正在找第 $target 集…" else "正在找第 $target 集…")
        Thread({
            val lines = runCatching { UnlockLines.search(kw, target, contentType()) }.getOrNull().orEmpty()
            if (lines.isEmpty()) {
                main.post { runCatching { showTip("第 $target 集没搜到线路") } }
                return@Thread
            }
            // 优先同一采集站（同一规则的列表风格一致，播放体验稳定）
            val pick = lines.firstOrNull { it.ruleName == curRule } ?: lines.first()
            curEpisode = target
            curRule = pick.ruleName
            main.post {
                runCatching {
                    play(pick.url, pick.referer, "$kw 第${target}集")
                    showTip("第 $target 集 · " + pick.ruleName)
                }
            }
        }, "unlock-jump-ep").apply { isDaemon = true }.start()
    }

    private var titleText: TextView? = null
    private var timeText: TextView? = null
    private var totalText: TextView? = null
    private var seekBar: SeekBar? = null
    private var playBtn: TextView? = null
    /** 自绘控制栏（按开源播放器视觉，Canvas 画；不依赖 R.layout）。 */
    private var npBar: com.bilipnp.app.ui.NpControlBar? = null
    private var rateBtn: TextView? = null
    private var dmBtn: TextView? = null
    private var tipText: TextView? = null
    /** 画面内提示（亮度/音量），替代系统 Toast。 */
    private var hud: com.bilipnp.app.ui.NpHudView? = null
    /** 暂停时画面中央的播放标记。 */
    private var pauseMark: com.bilipnp.app.ui.NpPauseIndicator? = null
    /** 双击快退/快进的箭头 + 秒数提示。 */
    private var seekHint: com.bilipnp.app.ui.NpSeekHint? = null
    /** 长按倍速时顶部常驻横幅。 */
    private var boostBanner: com.bilipnp.app.ui.NpBoostBanner? = null
    private var boosted = false
    private var rateBeforeBoost = 1f
    private var hudLayer: FrameLayout? = null

    private val main = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------ 播放状态

    @Volatile
    private var lastPos: Long = 0L

    @Volatile
    private var lastDur: Long = 0L

    @Volatile
    private var paused: Boolean = true

    @Volatile
    private var rate: Float = 1f

    @Volatile
    private var danmakuOn: Boolean = true

    @Volatile
    private var fullscreen: Boolean = false

    /** 用户正在拖进度条：这期间不要用轮询值覆盖 thumb。 */
    @Volatile
    private var seeking: Boolean = false

    private var ticker: Runnable? = null

    /** `panel/c.onLayout` 会重排子 View，挂一个布局守卫把尺寸拉回来。 */
    private var layoutGuard: View.OnLayoutChangeListener? = null

    // ================================================================== 对外 API

    /**
     * 往宿主播放器容器里挂上覆盖层。
     *
     * @param hostPlayer 宿主播放器容器（dex 实证为 `tv.danmaku.biliplayerimpl.panel.c`，
     *   一个 `FrameLayout`；拿不到时用 [UnlockOverlayRegistry.findPlayerContainer] 兜底）
     * @param ctx 兜底 Context（优先用宿主 View 自己的 Context，它才是 Activity）
     *
     * 幂等：已经在同一个宿主上挂着就只 `bringToFront()`，不重复建 WebView
     * （重复建 = 两个 hls.js 同时拉流，采集站会当成盗链）。
     */
    fun attach(hostPlayer: ViewGroup, ctx: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { attach(hostPlayer, ctx) }
            return
        }
        runCatching {
            if (root != null && hostRef?.get() === hostPlayer) {
                root?.bringToFront()
                return@runCatching
            }
            // 换宿主（退出再进另一个视频）：先把旧的彻底拆掉，否则旧 WebView 会一直拉流
            teardown()
            val c = hostPlayer.context ?: ctx
            ctxRef = WeakReference(c)
            hostRef = WeakReference(hostPlayer)
            activityRef = WeakReference(activityOf(c))

            val overlay = FrameLayout(c).apply {
                setBackgroundColor(Color.BLACK)
                // clickable：空白处点击由我们自己吃掉（既「停用官方手势」，又能唤出控件）
                isClickable = true
                isLongClickable = true
                isFocusable = true
                isFocusableInTouchMode = true
                setOnClickListener { toggleControls() }
                // 手势 + 唤出控件：
                //   左半屏上下滑 = 亮度，右半屏上下滑 = 音量（用户 2026-11-07 要求），
                //   轻点（位移 < 12px）= 显示/收起控制栏。
                var downX = 0f
                var downY = 0f
                var startBrightness = -1f
                var startVolume = 0f
                var mode = 0            // 1 = 亮度，2 = 音量
                var moved = 0f
                val am = runCatching {
                    c.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                }.getOrNull()
                val maxVol = runCatching {
                    am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
                }.getOrNull() ?: 15
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> {
                            downX = e.x
                            downY = e.y
                            moved = 0f
                            mode = if (e.x < v.width / 2f) 1 else 2
                            if (mode == 1) {
                                startBrightness = currentBrightness(c)
                            } else {
                                startVolume = runCatching {
                                    am?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)?.toFloat()
                                }.getOrNull() ?: 0f
                            }
                            true
                        }
                        android.view.MotionEvent.ACTION_MOVE -> {
                            val dy = downY - e.y
                            moved = maxOf(moved, kotlin.math.abs(dy), kotlin.math.abs(e.x - downX))
                            val ratio = dy / (v.height.coerceAtLeast(1) * 0.6f)
                            if (mode == 1) {
                                setBrightness(c, (startBrightness + ratio).coerceIn(0.01f, 1f))
                            } else {
                                val target = (startVolume + ratio * maxVol).toInt().coerceIn(0, maxVol)
                                runCatching {
                                    am?.setStreamVolume(
                                        android.media.AudioManager.STREAM_MUSIC, target, 0,
                                    )
                                }
                            }
                            true
                        }
                        android.view.MotionEvent.ACTION_UP -> {
                            if (moved < 12f) runCatching { toggleControls() }
                            true
                        }
                        else -> true
                    }
                }
                // ★ 2026-11-07 用户：「我要点线路后才能用模块播放器覆盖官方播放器」。
                //   覆盖层挂上时先**隐藏**，官方播放器照常可见可操作；只有用户点了某条线路
                //   （`play()`）才 `VISIBLE` 接管画面。旧版一挂就盖住 ⇒ 一进播放页就黑屏，
                //   用户以为「点线路没反应」。
                visibility = View.GONE
            }

            val wv = createWebView(c)
            overlay.addView(wv, FrameLayout.LayoutParams(MATCH, MATCH))

            // 2026-11-08 用户：「黑屏时其他按钮也点不了，只能返回」——
            // WebView 页面卡死/渲染进程崩溃时它不再派发触摸，我们挂在它上面的手势全失效。
            // 加一层透明触摸层接管手势：播放控制本来就走 JS，WebView 不需要收触摸。
            wv.isClickable = false
            val touch = View(c).apply {
                isClickable = true
                isFocusable = false
                setBackgroundColor(Color.TRANSPARENT)
            }
            overlay.addView(touch, FrameLayout.LayoutParams(MATCH, MATCH))
            gestureListener?.let { touch.setOnTouchListener(it) }

            // 弹幕层：叠在画面上、控制栏下面。不 clickable ⇒ 不吃触摸。
            val dm = com.bilipnp.app.ui.DanmakuView(c).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                isClickable = false
                visibility = if (danmakuOn) View.VISIBLE else View.GONE
            }
            overlay.addView(dm, FrameLayout.LayoutParams(MATCH, MATCH))
            danmakuView = dm

            val ctrl = buildController(c)
            overlay.addView(ctrl, FrameLayout.LayoutParams(MATCH, MATCH))
            // 提示层与控制栏分离：控制栏 3 秒自动隐藏时，亮度/音量提示和暂停标记不该跟着消失。
            val hudLayerView = buildHudLayer(c)
            overlay.addView(hudLayerView, FrameLayout.LayoutParams(MATCH, MATCH))

            // ★ 2026-11-07 用户：「哔哩哔哩想要打开哔哩NP？？？？」——跨包启动模块 Activity 会被
            //   Android 11+ 的跨应用跳转确认拦下来，所以「独立播放器页面」这条路不能用。
            //   改用 **Dialog（独立 Window）** 承载覆盖层，一次解决三件事：
            //   ① Window 层级高于 Activity 内所有 View（官方控制栏/放映室/小窗/投屏都压得住）；
            //   ② 触摸天然隔离（事件只进这个 Window，不会再落到宿主播放器的手势层）；
            //   ③ 窗口尺寸/位置按播放器矩形设置 → 不全屏。
            val act = activityOf(c)
            if (act != null) {
                val dlg = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                dlg.setContentView(overlay, ViewGroup.LayoutParams(MATCH, MATCH))
                dlg.setCancelable(false)
                dlg.setCanceledOnTouchOutside(false)
                // ★ 2026-11-07：Dialog 禁用了 cancel，返回键会完全无响应。
                //   这里接管返回键：全屏 → 先退半屏；半屏 → 关闭覆盖层。
                dlg.setOnKeyListener { _, keyCode, event ->
                    if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                        event.action == android.view.KeyEvent.ACTION_UP
                    ) {
                        if (fullscreen) toggleFullscreen() else detach()
                        true
                    } else {
                        false
                    }
                }
                dlg.window?.let { w ->
                    // 透明窗口背景：只显示播放矩形，窗口外部不再形成一块黑色遮罩。
                    w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                    // ★ 2026-11-07 用户：「我要能半屏时能看 b 站评论区」。
                    //   FLAG_NOT_TOUCH_MODAL = 窗口**之外**的触摸穿透到下层 Activity ——
                    //   播放器只占上半屏，下面那块（评论区/简介）照常能点能滑。
                    w.addFlags(
                        android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    )
                    val loc = IntArray(2)
                    runCatching { hostPlayer.getLocationOnScreen(loc) }
                    // 半屏几何固定为「状态栏下方 + 16:9」：与官方播放器一致，
                    // 且不会因为详情页 Fragment 根布局短暂返回整页高度而把下半屏涂黑。
                    val half = defaultHalfBounds()
                    halfBounds = half
                    val nm = runCatching { hostPlayer.javaClass.simpleName }.getOrDefault("")
                    w.setLayout(half.width(), half.height())
                    w.setGravity(Gravity.TOP or Gravity.START)
                    val lp = w.attributes
                    lp.x = half.left
                    lp.y = half.top
                    w.setAttributes(lp)
                    Logger.i(
                        TAG,
                        "overlay dialog " + half.width() + "x" + half.height() +
                            " at=" + half.left + "," + half.top + " box=" + nm,
                    )
                }
                // ★ 2026-11-07 用户：「没点线路就直接覆盖官方播放器了？」——
                //   Dialog 必须先**创建但不 show**：只有 play()（用户点了线路）时才 show()。
                //   旧版在这里直接 show，黑底窗口立刻盖住官方播放器。
                dialog = dlg
            } else {
                hostPlayer.addView(overlay, ViewGroup.LayoutParams(MATCH, MATCH))
                overlay.bringToFront()
            }

            root = overlay
            web = wv
            controller = ctrl

            // 只隐藏播放器容器内的官方画面/控件子 View。
            // 2026-11-08 用户：「电影点线路卡住」——UGC 页的容器可能整段是 Fragment 根，
            // 无差别 INVISIBLE 会把整页内容（简介/评论）一起藏掉，看起来就像卡死。
            // 这里按类名只挑「播放器层」。
            hiddenSiblings.clear()
            for (i in 0 until hostPlayer.childCount) {
                val child = runCatching { hostPlayer.getChildAt(i) }.getOrNull() ?: continue
                if (child === overlay || child.visibility != View.VISIBLE) continue
                val n = runCatching { child.javaClass.name }.getOrDefault("")
                val isPlayerLayer = n.contains("playerimpl") || n.contains("biliplayerv2") ||
                    n.contains("panel") || n.contains("danmaku") ||
                    child is android.view.SurfaceView || child is android.view.TextureView
                if (isPlayerLayer) hiddenSiblings.add(child)
            }

            // 布局守卫：panel/c 自己实现了 onLayout（按 BuiltInLayer 重排），
            // 我们这层没有 BuiltInLayer 归属，理论上可能被排成 0 尺寸。
            // 每次宿主布局后尺寸不对就手动拉满 —— 幂等，尺寸正确时什么都不做，不会与它打架。
            val guard = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                runCatching {
                    val r = root
                    val h = v as? ViewGroup
                    if (r != null && h != null && h.width > 0 && h.height > 0 &&
                        (r.width != h.width || r.height != h.height)
                    ) {
                        r.layout(0, 0, h.width, h.height)
                    }
                }
            }
            layoutGuard = guard
            hostPlayer.addOnLayoutChangeListener(guard)
            boundRoot = hostPlayer
            // 独立窗口只跟随播放器矩形；Fragment 根布局会随详情页伸缩，
            // 半屏以固定比例作兜底，避免把整页高度误当成视频高度。
            bindToPlayer(hostPlayer)

            rebuildController(title)
            Logger.i(TAG, "attached " + hostPlayer.javaClass.simpleName + " " + hostPlayer.width + "x" + hostPlayer.height)
            if (url.isNotBlank()) play(url, referer, title)
        }.onFailure { Logger.w(TAG, "attach failed: " + it.javaClass.simpleName) }
    }

    /**
     * 交给 WebView 一条线路。
     *
     * 准备工作都在**后台**做（`UnlockProxy.localize` 要起本地 socket），
     * 只有最后的 `loadUrl` 回主线程 —— WebView 只允许在主线程操作。
     *
     * @param url 采集站原始地址（**不要**传已经 localize 过的地址）
     * @param referer 采集站要求的 Referer，可为 null
     * @param title 标题，显示在顶部栏；「线路」按钮会用它反推番剧名与集号
     * @return true = 已交给覆盖层（或已挂好宿主即将开播）；false = 覆盖层没挂、也没上下文
     *   —— 调用方据此给用户可见反馈（2026-11-07：旧版这里静默 return，用户以为点击无效）
     */
    fun play(url: String, referer: String?, title: String): Boolean {
        this.url = url
        this.referer = referer
        this.title = title
        lastPos = 0L
        lastDur = 0L
        paused = true
        playStartedAt = android.os.SystemClock.elapsedRealtime()
        lastProgressAt = 0L
        lastCheckedPos = -1L
        sawVideo = false
        // 2026-11-08：磁力线路要连节点、等分片，20 秒内必然没画面，看门狗要放宽。
        rebuildController(title)
        startTicker()

        val c = ctxRef?.get() ?: hostRef?.get()?.context
        if (c == null) {
            Logger.w(TAG, "play: no context, overlay not attached")
            return false
        }
        // 用户点了线路 ⇒ 这时才让覆盖层接管画面（挂载时是 GONE，见 attach）
        runCatching {
            // Dialog 承载时，把它显示出来（首次 play 时 dialog 可能已 show，这里幂等）
            dialog?.let {
                if (!it.isShowing) it.show()
            }
            // 窗口刚 show 时才真正有 window；全屏时保持铺满，不能回读宿主矩形。
            if (fullscreen) syncWindow() else applyBounds()
        }
        // 我们的画面接管 → 暂停官方播放器（否则两路声音同时响）
        runCatching { pauseHostPlayer(c) }
        runCatching {
            val r = root
            if (r != null) {
                // ★ 2026-11-07：「点线路没反应」——GONE 期间宿主可能把它量成 0 尺寸，
                //   切回 VISIBLE 后不会自动重新测量。这里按父容器尺寸强制 layout 一次。
                val p = r.parent as? ViewGroup
                if (p != null && p.width > 0 && p.height > 0) {
                    r.layout(0, 0, p.width, p.height)
                }
                r.visibility = View.VISIBLE
                r.requestLayout()
                Logger.i(
                    TAG,
                    "overlay show " + (p?.javaClass?.simpleName ?: "noParent") + " " +
                        (p?.width ?: 0) + "x" + (p?.height ?: 0) + " self=" + r.width + "x" + r.height,
                )
            }
        }
        // 同一容器里的官方子 View 全部藏起来（覆盖层只盖播放器区域，不全屏）
        runCatching { for (v in hiddenSiblings) v.visibility = View.INVISIBLE }
        if (root == null) {
            val h = hostRef?.get()
            if (h != null) {
                // attach() 末尾会带着刚设置的 url 再进来一次（它负责「挂好就开播」），
                // 这里必须直接返回，否则同一条流会被装载两次（两个 hls.js 抢同一条 m3u8）
                attach(h, c)
                return true
            }
            return false
        }

        Thread({
            // 走本地回环代理：采集站普遍校验 Referer，WebView 直接拉会 403。
            // HLS 在 hls.js 眼里就是「同源 m3u8 + 分片」，代理已带 CORS 头。
            val local = runCatching { UnlockProxy.localize(url, referer) }.getOrNull() ?: url
            val hls = looksLikeHlsCheap(url)
            main.post {
                runCatching {
                    // 优先用系统解码器（ExoPlayer）：能解 HEVC，WebView 解不了。
                    val ok = playWithExo(local, hls)
                    if (!ok) loadPage(local, hls, title) else Logger.i(TAG, "engine=exo")
                }.onFailure { Logger.w(TAG, "load: " + it.javaClass.simpleName) }
            }
        }, "unlock-overlay-load").apply { isDaemon = true }.start()
        // 2026-11-08 用户：「有些线路点了黑屏没反应，返回就好」——
        // 12 秒内一帧都没起来就自动退出覆盖层，别让用户卡在黑窗口里。
        main.removeCallbacks(stallWatchdog)
        main.postDelayed(stallWatchdog, 15_000L)
        // 采集站起播经常要 5-10 秒：先给一个常驻加载提示，别让用户猜「是不是死了」。
        showLoadingHud("正在加载线路…")
        loadDanmaku()
        return true
    }

    /** 黑屏看门狗：到点还没有任何播放进度就换线/退出。 */
    private val stallWatchdog = Runnable {
        runCatching {
            if (root != null && lastDur <= 0L && lastPos <= 0L) {
                Logger.w(TAG, "stall watchdog: no media in 12s")
                onPlayFailure("timeout|watchdog|")
            }
        }
    }

    /**
     * 播放失败统一出口（2026-11-08）。
     *
     * 用户：「有些线路点了黑屏没反应」。黑屏的真实原因分几类，这里先归类，
     * 然后**自动换下一条候选线路**（最多 3 次），全部失败才退出并说明原因。
     */
    private fun onPlayFailure(raw: String?) {
        val msg = raw.orEmpty()
        val parts = msg.split('|')
        val detail = parts.getOrNull(0).orEmpty()
        val httpCode = parts.getOrNull(2)?.toIntOrNull() ?: 0
        val reason = when {
            detail.contains("videoStalled", true) ->
                "有流量但画面没解出来（多为 H.265/HEVC）"
            detail.contains("stalled", true) -> "卡在缓冲，进度不走"
            detail.contains("bufferAppend", true) || detail.contains("bufferStalled", true) ->
                "编码不支持（多为 H.265/HEVC）"
            httpCode == 403 || httpCode == 401 -> "源站拒绝访问（403，防盗链）"
            httpCode >= 500 -> "源站服务器错误（" + httpCode + "）"
            detail.startsWith("timeout") -> "线路无响应"
            detail.contains("manifestLoad", true) -> "播放列表拉不下来"
            detail.contains("levelLoad", true) || detail.contains("fragLoad", true) -> "分片加载失败"
            else -> "播放失败（" + detail.take(24) + "）"
        }
        Logger.w(TAG, "play failure: " + reason + " rawLen=" + msg.length)
        if (tryNextLine(reason)) return
        showTip(reason + "，已无可用线路")
        detach()
    }

    /** 自动换下一条候选线路；返回 true = 已切。 */
    private fun tryNextLine(reason: String): Boolean {
        val list = candidates
        if (list.isEmpty() || failedLines.size >= 3) return false
        candidates.forEachIndexed { i, l ->
            if (i == candidateIndex) return@forEachIndexed
            if (l.ruleName in failedLines) return@forEachIndexed
            failedLines.add(l.ruleName)
            candidateIndex = i
            curRule = l.ruleName
            showTip(reason + "，换到 " + l.ruleName)
            play(l.url, l.referer, title)
            return true
        }
        return false
    }

    /**
     * 拉当前集弹幕并挂到 [danmakuView]。
     *
     * 2026-11-08：用户「弹幕没接上」—— 之前弹幕层只接在独立播放器上，WebView 播放器没接。
     * 这里按 epId → cid → 分段 protobuf 拉取（[com.bilipnp.app.ui.DanmakuFetcher]），
     * 主线程灌给 Canvas 层；播放/暂停/seek 由 [onState] 同步。
     */
    private fun loadDanmaku() {
        val epId = curEpId
        val view = danmakuView
        android.util.Log.i("BiliNP-OVL", "danmaku load ep=" + epId + " view=" + (view != null))
        if (epId <= 0L || view == null) {
            if (epId <= 0L) Logger.w(TAG, "danmaku skip: no epId")
            return
        }
        Thread({
            val cid = com.bilipnp.app.ui.DanmakuFetcher.cidOf(epId)
            if (cid <= 0L) {
                Logger.w(TAG, "danmaku skip: no cid")
                return@Thread
            }
            val items = com.bilipnp.app.ui.DanmakuFetcher.fetch(cid)
            // ★ 2026-11-08 审核 L-8：`fetch` 内部是**串行最多 20 个分段请求**（每段 8s/12s
            //   超时）。快速切集时旧线程不会被取消，线程与连接会叠加；而且它们完全没有
            //   必要再走完 —— 集号已经变了。这里在回主线程之前先放弃。
            if (curEpId != epId) {
                Logger.i(TAG, "danmaku drop: episode changed")
                return@Thread
            }
            main.post {
                runCatching {
                    // 二次校验：从 fetch 回来到主线程执行之间，用户还可能再切一次集
                    if (danmakuView === view && curEpId == epId && items.isNotEmpty()) {
                        view.setData(items)
                        view.seekTo(lastPos)
                        view.setPlaying(!paused)
                        view.visibility = if (danmakuOn) View.VISIBLE else View.GONE
                        Logger.i(TAG, "danmaku attached n=" + items.size)
                    }
                }
            }
        }, "unlock-overlay-dm").apply { isDaemon = true }.start()
    }

    /**
     * 移除并销毁 WebView，官方播放器重新露出来。
     *
     * 顺序有讲究：**先摘视图再 destroy**。反过来的话 `destroy()` 会把 WebView 变成已回收的壳，
     * 随后 `removeView` 触发的那一次 draw 就可能把异常抛到宿主的主线程里。
     */
    fun detach() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { detach() }
            return
        }
        runCatching { teardown() }.onFailure { Logger.w(TAG, "detach: " + it.javaClass.simpleName) }
        runCatching { UnlockOverlayRegistry.onOverlayDetached() }
    }

    /** 覆盖层是否已挂上（调用方判断要不要再 attach）。 */
    fun isAttached(): Boolean = root != null

    /**
     * 宿主播放页进入后台（2026-11-08）。
     *
     * 用户报「哔哩哔哩正在后台播放静音音频以保持运行状态」：覆盖层里的 WebView/ExoPlayer
     * 在页面退到后台后仍在出音，系统就把 App 标成后台放音频。
     * 这里停掉播放并记住「之前是不是在播」，onResume 再恢复。
     */
    fun onHostPause() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onHostPause() }
            return
        }
        if (root == null) return
        wasPlayingBeforeBackground = !paused
        if (!paused) runCatching { pause() }
        runCatching { exo?.pause() }
        runCatching { web?.onPause() }
        runCatching { web?.pauseTimers() }
        Logger.i(TAG, "host pause: stopped overlay playback")
    }

    /** 宿主播放页回到前台：按暂停前的状态恢复。 */
    fun onHostResume() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onHostResume() }
            return
        }
        if (root == null) return
        runCatching { web?.resumeTimers() }
        runCatching { web?.onResume() }
        if (wasPlayingBeforeBackground) {
            wasPlayingBeforeBackground = false
            runCatching { play() }
        }
        Logger.i(TAG, "host resume: overlay timers resumed")
    }

    /**
     * 当前宿主播放器是否仍是这个 View。换番剧 / Fragment 销毁后旧窗口不能继续复用。
     */
    fun ownsHost(view: View): Boolean = hostRef?.get() === view && root != null

    /**
     * Activity 因旋转重建时只换窗口宿主，保留当前线路、进度和 WebView。
     * 关键是不能在旧 Dialog.dismiss() 的回调里清掉新 Dialog。
     */
    fun rehost(newHost: ViewGroup, newContext: Context) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { rehost(newHost, newContext) }
            return
        }
        val r = root ?: return
        val act = activityOf(newHost.context) ?: activityOf(newContext) ?: return
        if (hostRef?.get() === newHost && activityRef?.get() === act) return
        val oldDialog = dialog
        val newDialog = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog = newDialog
        newDialog.setContentView(r, ViewGroup.LayoutParams(MATCH, MATCH))
        newDialog.setCancelable(false)
        newDialog.setCanceledOnTouchOutside(false)
        newDialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                event.action == android.view.KeyEvent.ACTION_UP
            ) {
                if (fullscreen) toggleFullscreen() else detach()
                true
            } else false
        }
        newDialog.window?.let { w ->
            w.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
            w.setGravity(Gravity.TOP or Gravity.START)
        }
        newDialog.show()
        syncWindow()
        runCatching { oldDialog?.dismiss() }
        hostRef = WeakReference(newHost)
        ctxRef = WeakReference(newHost.context)
        activityRef = WeakReference(act)
        restoreSiblings()
        hiddenSiblings.clear()
        for (i in 0 until newHost.childCount) {
            val v = runCatching { newHost.getChildAt(i) }.getOrNull() ?: continue
            if (v === r || v.visibility != View.VISIBLE) continue
            val n = runCatching { v.javaClass.name }.getOrDefault("")
            val isPlayerLayer = n.contains("playerimpl") || n.contains("biliplayerv2") ||
                n.contains("panel") || n.contains("danmaku") ||
                v is android.view.SurfaceView || v is android.view.TextureView
            if (isPlayerLayer) hiddenSiblings.add(v)
        }
        for (v in hiddenSiblings) v.visibility = View.INVISIBLE
        layoutGuard?.let { old -> runCatching { boundRoot?.removeOnLayoutChangeListener(old) } }
        val guard = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyBounds() }
        layoutGuard = guard
        boundRoot = newHost
        newHost.addOnLayoutChangeListener(guard)
        bindToPlayer(newHost)
        if (!fullscreen) main.postDelayed({ if (!fullscreen) syncWindow() }, 650L)
        android.util.Log.i("BiliNP-OVL", "rehost full=" + fullscreen)
    }

    /** 页面离开时主动清理线路，确保下个番剧页不会自动续播旧剧。 */
    fun clearSelection() {
        url = ""
        referer = null
        title = ""
        curKeyword = ""
        curEpisode = 0
        curRule = ""
        curEpId = 0L
        lastDmPos = -1L
    }


    // ================================================================== 控制 API
    //
    // ★ 方向说明（重要，别照抄字面）：
    //
    // 需求写的是「用 addJavascriptInterface 暴露 curPos()/duration()/seek(ms)/setRate(x)/
    // pause()/play()」。这六个名字**两边都有**：
    //
    // - Kotlin 侧（下面这些 fun）：真正干活的实现，直接 `evaluateJavascript` 操作
    //   `document.getElementById('v')` —— 方向 Kotlin → JS。
    //   为什么不用 JS 胶水：`player.html` 里没有配合的代码（本轮禁止改它）。
    // - JS 侧（`window.np.curPos()/duration()/seek()/setRate()/pause()/play()`）：
    //   [OverlayBridge] 里的同名方法，转发回上面这些实现。页面若自己画控件、
    //   或者后续弹幕层想联动播放器，直接调它们即可（`np.seek(30000)` 就是跳 30 秒）。
    //
    // 另外桥还开了反方向的状态推送口：`ready()` / `state(...)` / `error(...)`。
    // 将来 player.html 加了胶水 JS，可以
    // `window.np.state(v.currentTime*1000, v.duration*1000, v.paused, v.playbackRate)`
    // 主动推送，我们就省掉轮询。

    /** 上一次轮询到的播放位置（ms）。异步来源，只保证「不太旧」。 */
    fun curPos(): Long = lastPos

    /** 上一次轮询到的总时长（ms）；0 = 还不知道（列表没写完 / 直播）。 */
    fun duration(): Long = lastDur

    /** 跳到指定位置（ms）。 */
    fun seek(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        lastPos = target
        exo?.let { p ->
            runCatching { p.seekTo(target) }
            return
        }
        js("(function(){var v=document.getElementById('v');if(v){try{v.currentTime=" + (target / 1000.0) + ";}catch(e){}}})()")
    }

    /** 倍速（`<video>` 自身范围一般是 0.0625~16，这里收紧到 0.25~4 免得画面卡死）。 */
    fun setRate(x: Float) {
        val r = x.coerceIn(0.25f, 4f)
        rate = r
        rateBtn?.text = rateLabel(r)
        exo?.let { p ->
            runCatching { p.setPlaybackSpeed(r) }
            return
        }
        js("(function(){var v=document.getElementById('v');if(v){try{v.playbackRate=" + r + ";}catch(e){}}})()")
    }

    fun pause() {
        paused = true
        playBtn?.text = BTN_PLAY
        exo?.let { runCatching { it.pause() }; syncPauseMark(); return }
        js("(function(){var v=document.getElementById('v');if(v){v.pause();}})()")
        syncPauseMark()
    }

    fun play() {
        paused = false
        playBtn?.text = BTN_PAUSE
        exo?.let { runCatching { it.play() }; syncPauseMark(); return }
        js("(function(){var v=document.getElementById('v');if(v){var p=v.play();if(p&&p.catch)p.catch(function(){});}})()")
        syncPauseMark()
    }

    // ================================================================== WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(c: Context): WebView = WebView(c).apply {
        layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
        setBackgroundColor(Color.BLACK)
        // ★ 2026-11-07 手势必须挂在 **WebView** 上：它是全屏子 View，会先消费触摸，
        //   父容器（overlay）的 OnTouchListener 根本收不到。这里一次做三件事：
        //   左半屏上下滑 = 亮度，右半屏上下滑 = 音量，轻点 = 显示/收起控制栏。
        var downX = 0f
        var downY = 0f
        var startBrightness = -1f
        var startVolume = 0f
        var mode = 0            // 1 = 亮度，2 = 音量，0 = 中间区（双击暂停 / 长按倍速）
        var moved = 0f
        var gestureArmed = false
        var lastTapAt = 0L
        var longPressFired = false
        val am = runCatching {
            c.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        }.getOrNull()
        val maxVol = runCatching {
            am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        }.getOrNull() ?: 15

        // 单击延迟 280ms 执行：等一等双击，避免「第一下切控件、第二下跳进度」。
        val singleTap = Runnable {
            lastTapAt = 0L
            runCatching { toggleControls() }
        }
        // 长按 500ms → 倍速播放（整屏都可长按）。
        val longPress = Runnable {
            longPressFired = true
            runCatching { startBoost() }
        }

        val gl = android.view.View.OnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = e.x
                    downY = e.y
                    moved = 0f
                    gestureArmed = false
                    longPressFired = false
                    // 边缘 28dp 内的 DOWN 不消费，交给系统手势导航（侧滑返回）。
                    val edge = c.dp(28).toFloat()
                    if (e.x < edge || e.x > v.width - edge) {
                        return@OnTouchListener false
                    }
                    // 三段划分：左 32% = 亮度（双击快退），右 32% = 音量（双击快进），
                    // 中间 36% = 双击暂停/播放。长按三区都生效。
                    val w = v.width.coerceAtLeast(1).toFloat()
                    mode = when {
                        e.x < w * 0.32f -> 1
                        e.x > w * 0.68f -> 2
                        else -> 0
                    }
                    if (mode == 1) {
                        startBrightness = currentBrightness(c)
                    } else if (mode == 2) {
                        startVolume = runCatching {
                            am?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)?.toFloat()
                        }.getOrNull() ?: 0f
                    }
                    main.removeCallbacks(longPress)
                    main.postDelayed(longPress, 500L)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val dy = downY - e.y
                    moved = maxOf(moved, kotlin.math.abs(dy), kotlin.math.abs(e.x - downX))
                    if (moved > c.dp(8)) main.removeCallbacks(longPress)
                    if (mode == 0) return@OnTouchListener true
                    // 起手 24dp 内不动手：避免「点一下就提示」的过敏手感。
                    if (!gestureArmed) {
                        if (kotlin.math.abs(dy) < c.dp(24)) return@OnTouchListener true
                        gestureArmed = true
                    }
                    // 整屏高度滑满 ≈ 100%：比原来 0.6 屏更细腻。
                    val ratio = dy / (v.height.coerceAtLeast(1) * 0.9f)
                    if (mode == 1) {
                        val value = (startBrightness + ratio).coerceIn(0.01f, 1f)
                        setBrightness(c, value)
                        showHud("亮度 " + (value * 100).toInt() + "%", value)
                    } else {
                        val target = (startVolume + ratio * maxVol).toInt().coerceIn(0, maxVol)
                        runCatching {
                            am?.setStreamVolume(
                                android.media.AudioManager.STREAM_MUSIC, target, 0,
                            )
                        }
                        showHud(
                            "音量 " + target + " / " + maxVol,
                            if (maxVol > 0) target.toFloat() / maxVol else 0f,
                        )
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longPress)
                    if (longPressFired) {
                        longPressFired = false
                        runCatching { stopBoost() }
                        return@OnTouchListener true
                    }
                    if (moved < 12f) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (lastTapAt > 0L && now - lastTapAt <= 320L) {
                            main.removeCallbacks(singleTap)
                            lastTapAt = 0L
                            runCatching { onDoubleTap(mode) }
                        } else {
                            lastTapAt = now
                            main.removeCallbacks(singleTap)
                            main.postDelayed(singleTap, 280L)
                        }
                    }
                    hideHudSoon()
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    main.removeCallbacks(singleTap)
                    if (longPressFired) {
                        longPressFired = false
                        runCatching { stopBoost() }
                    }
                    true
                }
                else -> true
            }
        }
        gestureListener = gl
        setOnTouchListener(gl)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // 必须关掉手势要求，否则 hls.js MANIFEST_PARSED 里的 play() 会被拦
            mediaPlaybackRequiresUserGesture = false
            // 采集站分片动辄几 MB，缓存只会在 32 位宿主进程里白占内存
            cacheMode = WebSettings.LOAD_NO_CACHE
            @Suppress("DEPRECATION")
            allowFileAccess = false
            // 播放页由 127.0.0.1 提供，分片可能来自 https/http：一律放行，省一处排查点
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        // 2026-11-07：页面加载/失败都要留痕 —— 之前黑屏时日志里只有「load hls=true」，
        // 分不清是 404、被取消，还是脚本报错。
        webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                Logger.i(TAG, "page finished " + (url?.take(48) ?: ""))
            }

            override fun onReceivedError(
                view: WebView?,
                request: android.webkit.WebResourceRequest?,
                error: android.webkit.WebResourceError?,
            ) {
                Logger.w(
                    TAG,
                    "page error code=" + (error?.errorCode ?: -1) +
                        " " + (request?.url?.toString()?.take(48) ?: ""),
                )
            }
        }
        // WebChromeClient 必须给：hls.js 的报错走 console，没有它就只剩「黑屏」这一条信息
        // 2026-11-07：把 console 里前 160 字符打进日志（之前只给空实现，黑屏时无从判断）。
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(msg: android.webkit.ConsoleMessage?): Boolean {
                if (msg != null) {
                    runCatching {
                        val text = msg.message().take(160)
                        Logger.w(TAG, "js[" + msg.messageLevel() + "] " + text)
                    }
                }
                return true
            }
        }
        addJavascriptInterface(
            OverlayBridge(
                onReady = { Logger.i(TAG, "js ready") },
                onState = { pos, dur, p, r -> main.post { onState(pos, dur, p, r) } },
                // 2026-11-08：hls.js 的 fatal 错误现在带 details/type/HTTP 码回传，
                // 用来区分「编码不支持 / 分片 403 / 线路死了」并自动换下一条。
                onError = { msg -> main.post { onPlayFailure(msg) } },
                onPos = { lastPos },
                onDur = { lastDur },
                // 桥方法可能跑在 JS 线程上，WebView 操作必须回主线程
                onSeek = { ms -> main.post { seek(ms) } },
                onRate = { r -> main.post { setRate(r) } },
                onPause = { main.post { pause() } },
                onPlay = { main.post { play() } },
                // 一集播完：自动连播下一集（用户 2026-11-07 要求）
                onEnded = { main.post { jumpEpisode(1) } },
            ),
            BRIDGE,
        )
        loadUrl("about:blank")
    }

    /**
     * 装载播放页。
     *
     * HLS：走 `UnlockProxy` 的 `/p` 页（= `assets/player.html` + `hls.min.js`，同源、带 CORS）。
     * 直链（mp4/flv）：`player.html` 只走 hls.js 分支、对 mp4 必然报错，所以内联一个只有
     * `<video id="v">` 的页面 —— id 相同，上面那套 `evaluateJavascript` 控制代码两种源通用。
     */
    private fun loadPage(local: String, hls: Boolean, t: String) {
        val wv = web ?: return
        // ★ 2026-11-08 M-1：本地代理的路径现在带每进程随机 token，origin 必须从
        //   UnlockProxy 取，不能自己从 local 里截 host:port 再拼（那样会少一段 token → 404）。
        val origin = com.bilipnp.app.feature.unlock.UnlockProxy.origin()
        if (origin == null) {
            // ★ 2026-11-08 M-5：代理没起来时**不再**把远端地址当页面塞进这个 WebView ——
            //   它上面挂着 `addJavascriptInterface(OverlayBridge, "np")`，远端页面一旦被
            //   加载就直接拿到原生桥。这里改为加载我们自己的最小页面（只有 <video>）。
            Logger.w(TAG, "no local proxy, load own page instead of remote")
            wv.loadDataWithBaseURL(null, directHtml(local), "text/html", "utf-8", null)
            return
        }
        if (hls) {
            val page = origin + "/p?url=" + URLEncoder.encode(local, "UTF-8") +
                "&title=" + URLEncoder.encode(t, "UTF-8")
            wv.loadUrl(page)
        } else {
            wv.loadDataWithBaseURL(origin + "/", directHtml(local), "text/html", "utf-8", null)
        }
        Logger.i(TAG, "load hls=" + hls)
    }

    /** 直链源的最小页面（id 必须是 `v`，与 player.html 保持一致）。 */
    private fun directHtml(local: String): String {
        val src = local.replace("\"", "%22").replace("<", "%3C").replace(">", "%3E")
        return "<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"/>" +
            "<style>html,body{margin:0;height:100%;background:#000}" +
            "video{width:100%;height:100%;background:#000}</style></head>" +
            "<body><video id=\"v\" playsinline autoplay controls src=\"" + src + "\"></video></body></html>"
    }

    /**
     * 便宜地判断是不是 HLS。
     *
     * **不能**用 `UnlockProbe.looksLikeHls`：它对无后缀地址要做一次 15 秒超时的网络请求，
     * 而我们可能刚被点下播放，不能在这里等。
     * 判据退化成「URL 带 m3u8 → HLS；明确是 mp4/m4v/flv/mkv/webm → 直链；其余 → 按 HLS 试」。
     * 无后缀的 HLS 采集站（调研文档里「乐子」那种）因此仍走 hls.js，正好正确。
     */
    private fun looksLikeHlsCheap(u: String): Boolean {
        val path = u.substringBefore('?').substringBefore('#').lowercase()
        if (path.contains("m3u8")) return true
        if (path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".flv") ||
            path.endsWith(".mkv") || path.endsWith(".webm")
        ) {
            return false
        }
        return true
    }

    private fun js(script: String) {
        runCatching { web?.evaluateJavascript(script, null) }
    }

    // ================================================================== 原生解码（ExoPlayer）

    /**
     * 用系统解码器起播（2026-11-08）。
     *
     * 为什么必须这么做：WebView 的 MSE 在 Android 上不支持 HEVC，采集中台里 H.265 的线路
     * 在 hls.js 里必然黑屏（有流量、无画面）。ExoPlayer 直接走 MediaCodec，
     * 由设备解码器决定能解什么，H.264/H.265 都能放。
     *
     * @return true = 已经开始用 ExoPlayer；false = 建不起来，调用方回退 WebView
     */
    private fun playWithExo(url: String, hls: Boolean): Boolean = runCatching {
        val overlay = root ?: return false
        val c = ctxRef?.get() ?: return false
        releaseExo()
        val sv = android.view.SurfaceView(c).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
        }
        // 画面层放在最底部（索引 0），上方还有触摸层/弹幕/控件。
        overlay.addView(sv, 0, FrameLayout.LayoutParams(MATCH, MATCH))
        exoSurface = sv

        val player = androidx.media3.exoplayer.ExoPlayer.Builder(c).build()
        player.setVideoSurfaceView(sv)
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                main.post {
                    onPlayFailure("exo|" + (error.errorCodeName ?: "error") + "||")
                }
            }
        })
        player.setMediaItem(androidx.media3.common.MediaItem.fromUri(url))
        player.prepare()
        player.playWhenReady = true
        exo = player

        // 画面就绪 / 尺寸变化 → 认为「已出画面」，看门狗放行。
        player.addListener(object : androidx.media3.common.Player.Listener {
            override fun onRenderedFirstFrame() {
                sawVideo = true
            }
        })
        // WebView 隐藏，避免它盖在 Surface 上。
        web?.visibility = View.GONE
        sawVideo = false
        playStartedAt = android.os.SystemClock.elapsedRealtime()
        lastProgressAt = 0L
        lastCheckedPos = -1L
        true
    }.getOrDefault(false)

    private fun releaseExo() {
        runCatching { exo?.release() }
        exo = null
        runCatching { (exoSurface?.parent as? ViewGroup)?.removeView(exoSurface) }
        exoSurface = null
    }

    // ================================================================== 控件层

    private fun buildController(c: Context): View {
        val layer = FrameLayout(c).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            // 不 clickable：空白处的点击要落到 overlay 根上（切换控件显隐），只有按钮自己消费点击
            isClickable = false
        }

        val tTitle = TextView(c).apply {
            text = "换源播放"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            // 播放页 WebView 不再自带标题条（会和顶栏按钮重叠），标题由本行显示。
            visibility = View.VISIBLE
            minWidth = 0
            minimumWidth = 0
        }
        val tDm = button(c, "弹幕 开") { toggleDanmaku() }
        val tLine = button(c, "线路") { openLineList() }
        // 2026-11-08 用户：「播放器设置要在播放器界面改，不是跑到模块菜单里」。
        val tSet = button(c, "设置") { openPlayerSettings() }
        // 选集：上一集 / 下一集（用户 2026-11-07 要求）
        val tPrev = button(c, "上一集") { jumpEpisode(-1) }
        val tNext = button(c, "下一集") { jumpEpisode(1) }
        val tExit = button(c, "退出") {
            // ★ 2026-11-07 用户：「点退出也没关闭播放器也没退回半屏」。
            //   上一版让「全屏时退出 = 先回半屏」，但回半屏本身没生效 ⇒ 看起来完全没反应。
            //   现在「退出」**永远**关闭覆盖层（真关）；半屏/全屏切换只由「全屏」按钮负责。
            detach()
        }

        val top = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(c.dp(12), c.dp(4), c.dp(8), c.dp(12))
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x99000000.toInt(), 0x00000000),
            )
            addView(tTitle, LinearLayout.LayoutParams(0, c.dp(36), 1f))
            addView(tPrev, LinearLayout.LayoutParams(WRAP, c.dp(32)).apply { leftMargin = c.dp(3) })
            addView(tNext, LinearLayout.LayoutParams(WRAP, c.dp(32)).apply { leftMargin = c.dp(3) })
            addView(tDm, LinearLayout.LayoutParams(WRAP, c.dp(32)).apply { leftMargin = c.dp(3) })
            addView(tLine, LinearLayout.LayoutParams(WRAP, c.dp(32)).apply { leftMargin = c.dp(3) })
            addView(tSet, LinearLayout.LayoutParams(WRAP, c.dp(32)).apply { leftMargin = c.dp(3) })
            addView(tExit, LinearLayout.LayoutParams(WRAP, c.dp(32)).apply { leftMargin = c.dp(3) })
        }

        val tPlay = button(c, BTN_PLAY) { if (paused) play() else pause() }
        val tPos = TextView(c).apply {
            text = "00:00"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 12f
            setPadding(c.dp(6), 0, c.dp(6), 0)
        }
        val tTotal = TextView(c).apply {
            text = "--:--"
            setTextColor(0xFFBBBBBB.toInt())
            textSize = 12f
            setPadding(c.dp(6), 0, c.dp(6), 0)
        }
        val tRate = button(c, rateLabel(rate)) { cycleRate() }
        val tFull = button(c, "全屏") { toggleFullscreen() }

        val sb = SeekBar(c).apply {
            max = SEEK_MAX
            progress = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                    // 只有用户拖动才预览时间；轮询值会自己刷新
                    if (!fromUser || lastDur <= 0) return
                    timeText?.text = fmt(lastDur * p / SEEK_MAX)
                }

                override fun onStartTrackingTouch(bar: SeekBar?) {
                    seeking = true
                }

                override fun onStopTrackingTouch(bar: SeekBar?) {
                    val p = bar?.progress ?: 0
                    if (lastDur > 0) seek(lastDur * p / SEEK_MAX)
                    seeking = false
                }
            })
        }

        // 底部控制栏：独立进度条在上，播放/时间/倍速/全屏在下。
        // 高度由 NpControlBar.onMeasure 按横竖屏确定，避免半屏控件挤成一团。
        val bottom = NpControlBar(c).apply {
            onPlayPause = { if (paused) play() else pause() }
            onSeek = { p ->
                if (lastDur > 0) runCatching { seek((lastDur * p).toLong()) }
            }
            onRate = { cycleRate() }
            onFullscreen = { toggleFullscreen() }
        }
        npBar = bottom

        val tip = TextView(c).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            visibility = View.GONE
            setPadding(c.dp(10), c.dp(6), c.dp(10), c.dp(6))
            background = GradientDrawable().apply {
                setColor(0x99000000.toInt())
                cornerRadius = c.dp(8).toFloat()
            }
        }

        layer.addView(top, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
        layer.addView(bottom, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        layer.addView(tip, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))

        // 统一登记句柄（先建后登记，避免 buildController 中途抛异常留下半套字段）
        titleText = tTitle
        dmBtn = tDm
        playBtn = tPlay
        timeText = tPos
        totalText = tTotal
        seekBar = sb
        rateBtn = tRate
        tipText = tip
        return layer
    }

    /** 提示层：亮度/音量 HUD + 暂停标记。不拦截触摸。 */
    private fun buildHudLayer(c: Context): View {
        val layer = FrameLayout(c).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            isClickable = false
        }
        val hudView = com.bilipnp.app.ui.NpHudView(c)
        val mark = com.bilipnp.app.ui.NpPauseIndicator(c)
        val hint = com.bilipnp.app.ui.NpSeekHint(c)
        val banner = com.bilipnp.app.ui.NpBoostBanner(c)
        layer.addView(hudView, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        layer.addView(hint, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        layer.addView(mark, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        // 顶部横幅：Gravity.TOP，避开状态栏（20dp 内边距由外层 padding 控制）
        layer.addView(
            banner,
            FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = c.dp(44)
            },
        )
        hud = hudView
        pauseMark = mark
        seekHint = hint
        boostBanner = banner
        hudLayer = layer
        return layer
    }

    /** 双击行为：左半边快退、右半边快进、中间暂停/播放。 */
    private fun onDoubleTap(mode: Int) {
        when (mode) {
            1 -> seekBy(-seekStepSeconds())
            2 -> seekBy(seekStepSeconds())
            else -> runCatching { if (paused) play() else pause() }
        }
    }

    private fun seekStepSeconds(): Int =
        com.bilipnp.app.core.config.Prefs
            .int(com.bilipnp.app.core.config.Prefs.K_UNLOCK_SEEK_STEP,
                com.bilipnp.app.core.config.Prefs.UNLOCK_SEEK_STEP_DEFAULT)
            .coerceIn(5, 120)

    /** 相对跳转并在画面中央给出箭头 + 秒数提示。 */
    private fun seekBy(seconds: Int) {
        val from = lastPos
        val deltaMs = seconds * 1000L
        val max = if (lastDur > 0) lastDur else Long.MAX_VALUE
        val target = (from + deltaMs).coerceIn(0L, max)
        seek(target)
        val actual = kotlin.math.abs(target - from) / 1000
        showSeekHint(seconds > 0, if (actual > 0) actual.toInt() else kotlin.math.abs(seconds))
    }

    private fun showSeekHint(forward: Boolean, seconds: Int) {
        runCatching {
            seekHint?.show(forward, seconds)
            main.removeCallbacks(hideSeekHint)
            main.postDelayed(hideSeekHint, 700L)
        }
    }

    private val hideSeekHint = Runnable { runCatching { seekHint?.hide() } }

    /** 长按倍速开始：记住原倍速 → 2x → 顶部常驻横幅。 */
    private fun startBoost() {
        if (boosted) return
        rateBeforeBoost = rate
        boosted = true
        setRate(2f)
        runCatching { boostBanner?.show("倍数播放中 " + rateLabel(2f)) }
    }

    /** 松手恢复原倍速并收起横幅。 */
    private fun stopBoost() {
        if (!boosted) return
        boosted = false
        setRate(rateBeforeBoost)
        runCatching { boostBanner?.hide() }
    }

    /** 画面内提示：亮度 / 音量。不再用系统 Toast（用户要求实时数值 UI）。 */
    private fun showHud(label: String, value: Float) {
        runCatching {
            hud?.show(label, value)
            main.removeCallbacks(hideHud)
            main.postDelayed(hideHud, 900L)
        }
    }

    private val hideHud = Runnable { runCatching { hud?.hide() } }

    /** 起播等待提示：常驻 20 秒，拿到播放进度后由 [onState] 收掉。 */
    private fun showLoadingHud(label: String) {
        runCatching {
            hud?.show(label, 0f)
            main.removeCallbacks(hideHud)
            main.postDelayed(hideHud, 20_000L)
        }
    }

    private fun hideHudSoon() {
        main.removeCallbacks(hideHud)
        main.postDelayed(hideHud, 500L)
    }

    /** 暂停时在画面中央显示播放标记（用户要求）。 */
    private fun syncPauseMark() {
        runCatching { pauseMark?.setPaused(paused) }
    }

    /** 重建控件状态（换源 / 重新 attach 后调用）。 */
    private fun rebuildController(t: String) {
        titleText?.text = if (t.isBlank()) "换源播放" else t
        timeText?.text = "00:00"
        totalText?.text = "--:--"
        seekBar?.progress = 0
        playBtn?.text = BTN_PLAY
        rateBtn?.text = rateLabel(rate)
        dmBtn?.text = if (danmakuOn) "弹幕 开" else "弹幕 关"
        controller?.visibility = View.VISIBLE
        // 用户：「UI 不能自动隐藏，点击出现」—— 显示 3 秒后自动收起，点画面再唤出
        scheduleHideControls()
    }

    private fun toggleControls() {
        val v = controller ?: return
        if (v.visibility == View.VISIBLE) {
            v.visibility = View.GONE
            main.removeCallbacks(hideControls)
        } else {
            v.visibility = View.VISIBLE
            scheduleHideControls()
        }
    }

    /** 控制栏自动隐藏（用户：「UI 不能自动隐藏，点击出现」）。 */
    private val hideControls = Runnable {
        runCatching { controller?.visibility = View.GONE }
    }

    private fun scheduleHideControls() {
        main.removeCallbacks(hideControls)
        main.postDelayed(hideControls, 3000L)
    }

    private fun showTip(msg: String) {
        // ★ 2026-11-07 用户：「亮度调整没有 UI，音量调整时有时没有」。
        //   原因是提示原本画在 controller 里，而 controller 3 秒后会 GONE —— 手势提示跟着一起消失。
        //   改用系统 Toast：不依赖我们的视图层级，也不会被控制栏隐藏/遮挡。
        runCatching {
            val c = ctxRef?.get() ?: return
            main.post {
                runCatching {
                    toast?.cancel()
                    val t = android.widget.Toast.makeText(c, msg, android.widget.Toast.LENGTH_SHORT)
                    toast = t
                    t.show()
                }
            }
        }
    }

    private var toast: android.widget.Toast? = null

    // ------------------------------------------------------------------ 各项按钮

    private fun cycleRate() {
        val steps = floatArrayOf(1f, 1.25f, 1.5f, 2f, 0.75f)
        val i = steps.indexOfFirst { it == rate }
        val next = steps[(i + 1) % steps.size]
        setRate(next)
        showTip("倍速 " + rateLabel(next))
    }

    /**
     * 弹幕开关。
     *
     * 只做「UI 状态 + 回调占位」：`player.html` 没有弹幕层（本轮禁改），
     * 所以这里不假装能画弹幕，而是把状态推给 [UnlockOverlayRegistry.setDanmakuListener]
     * 挂的回调 —— 弹幕层就绪后由它接管。
     */
    private fun toggleDanmaku() {
        danmakuOn = !danmakuOn
        dmBtn?.text = if (danmakuOn) "弹幕 开" else "弹幕 关"
        danmakuView?.let { dm ->
            if (danmakuOn) {
                // 2026-11-08 用户：「关了重开应该按时间从右边慢慢出来，结果一下就占满屏幕」——
                // 隐藏期间 tick 仍在跑，active 里已堆满弹幕。重开时按当前进度重排时间轴。
                dm.seekTo(lastPos)
                dm.setPlaying(!paused)
                dm.visibility = View.VISIBLE
            } else {
                dm.setPlaying(false)
                dm.visibility = View.GONE
            }
        }
        runCatching { UnlockOverlayRegistry.onDanmaku(danmakuOn) }
    }

    /**
     * 「线路」按钮 = 换源。
     *
     * 优先用外部挂进来的实现（[UnlockOverlayRegistry.setLineSwitcher]）——
     * 比如后续「解析按钮」模块想复用自己那套弹窗；
     * 没挂就用本文件内置的：拿当前标题反推「番剧名 + 集号」→ 并行搜线路 → 弹列表。
     */
    private fun openLineList() {
        val c = ctxRef?.get() ?: return
        val external = UnlockOverlayRegistry.lineSwitcher()
        if (external != null) {
            runCatching { external(c, title) }
                .onFailure { Logger.w(TAG, "lineSwitcher: " + it.javaClass.simpleName) }
            return
        }
        val m = TITLE_RE.find(title)
        if (m == null) {
            showTip("换源需要「番剧名 第N集」标题，请从播放页重新点解析")
            return
        }
        val keyword = m.groupValues[1].trim()
        val ep = m.groupValues[2].toIntOrNull() ?: 0
        if (keyword.isEmpty() || ep <= 0) {
            showTip("标题解析失败：" + title)
            return
        }
        // 2026-11-08：解析页已经搜过这一集，缓存里有就直接弹列表，不再重搜/不再提示。
        val cached = UnlockLines.peek(keyword, ep)
        if (cached != null) {
            showLineDialog(c, cached, keyword, ep)
            return
        }
        searchAndShowLines(c, keyword, ep, force = false)
    }

    /** 当前内容类型：番剧页（有 epId）按番剧过滤；其余不限制。 */
    private fun contentType(): String? =
        if (curEpId > 0L) UnlockSources.TYPE_ANIME else null

    /** 搜线路并弹面板。[force] = 用户在面板上点了「重新搜索」（先作废缓存）。 */
    private fun searchAndShowLines(c: Context, keyword: String, ep: Int, force: Boolean) {
        if (force) runCatching { UnlockLines.invalidate(keyword, ep) }
        val cached = if (force) null else UnlockLines.peek(keyword, ep)
        if (cached != null) {
            showLineDialog(c, cached, keyword, ep)
            return
        }
        if (force) showTip("重新搜索线路…")
        Thread({
            val lines = runCatching { UnlockLines.search(keyword, ep, contentType()) }
                .getOrNull().orEmpty()
            main.post {
                if (lines.isEmpty()) {
                    showTip("没搜到可用线路（检查网络或源规则）")
                } else {
                    showLineDialog(c, lines, keyword, ep)
                }
            }
        }, "unlock-overlay-lines").apply { isDaemon = true }.start()
    }

    /**
     * 播放器内设置：双击快退/快进秒数（2026-11-08 用户要求「在播放器界面改」）。
     */
    private fun openPlayerSettings() {
        val c = ctxRef?.get() ?: return
        val act = activityOf(c) ?: c
        val cur = seekStepSeconds()
        val labels = SEEK_STEPS.map { (if (it == cur) "● " else "○ ") + it + " 秒" }.toTypedArray()
        runCatching {
            AlertDialog.Builder(act, dialogThemeOf(act))
                .setTitle("播放器设置 · 双击快退/快进秒数")
                .setItems(labels) { _, which ->
                    val v = SEEK_STEPS[which]
                    runCatching {
                        com.bilipnp.app.core.config.Prefs
                            .putLocal(com.bilipnp.app.core.config.Prefs.K_UNLOCK_SEEK_STEP, v)
                    }
                    showTip("双击快退/快进 " + v + " 秒")
                }
                .setNegativeButton("关闭", null)
                .show()
        }.onFailure {
            Logger.w(TAG, "player settings: " + it.javaClass.simpleName)
            showTip("打开设置失败：" + it.javaClass.simpleName)
        }
    }

    private fun showLineDialog(c: Context, lines: List<UnlockLines.Line>, keyword: String, ep: Int) {
        val act = activityOf(c) ?: c
        // 用户：「线路面板看不到当前使用的哪条线路」→ 当前那条前面加圆点标记
        val labels = lines.map {
            if (it.ruleName == curRule) "● " + it.label() + "（当前）" else "○ " + it.label()
        }.toTypedArray()
        runCatching {
            val dlg = AlertDialog.Builder(act, dialogThemeOf(act))
                .setTitle("换线路（" + lines.size + "）")
                .setItems(labels) { _, which ->
                    val line = lines[which]
                    // 用户：「线路切换了当前还没切换显示」→ 切线路时同步当前线路标记
                    curRule = line.ruleName
                    candidates = lines
                    candidateIndex = which
                    failedLines.clear()
                    val t = keyword + " 第" + ep + "集"
                    runCatching { UnlockSources.saveLastHit(line.url, line.referer, t) }
                    // 换源 = 同一层里换 WebView 地址，控件层不重建（用户要求「播放中可换源」）
                    play(line.url, line.referer, t)
                }
                // 2026-11-08 用户：「线路面板还要有搜索按钮，可以点了重新搜」。
                .setNeutralButton("重新搜索", null)
                .setNegativeButton("取消", null)
                .create()
            dlg.setOnShowListener {
                runCatching {
                    dlg.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
                        .setOnClickListener {
                            runCatching { dlg.dismiss() }
                            searchAndShowLines(c, keyword, ep, force = true)
                        }
                }
            }
            dlg.show()
        }.onFailure {
            Logger.w(TAG, "line dialog: " + it.javaClass.simpleName)
            showTip("打开线路列表失败：" + it.javaClass.simpleName)
        }
    }

    /**
     * 全屏（简化方案）。
     *
     * 不碰宿主的 `ControlContainerType`（`service/n;->e2/z4/Q1` 是宿主内部状态机，
     * 从外面硬切会与它自己的控制层布局打架；调研文档 §5-3 已说明「全屏不是同一个 View 放大」）。
     * 这里只做两件宿主一定会尊重的事：隐藏系统栏 + 请求横屏。
     * 代价：官方控制层仍认为自己在半屏，退出时朝向由 `UNSPECIFIED` 交回宿主决定。
     */
    private fun toggleFullscreen() {
        // 防抖：窗口刚显示时可能收到上一次点击的重放事件，避免「刚点线路就自己全屏」。
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastFullscreenAt < 700L) return
        lastFullscreenAt = now
        android.util.Log.i(
            "BiliNP-OVL",
            "toggle fullscreen " + fullscreen + " <- " +
                android.util.Log.getStackTraceString(Throwable()).take(500),
        )
        val targetFull = !fullscreen
        val act = activityOf(ctxRef?.get()) ?: return
        if (targetFull) {
            // 先记住半屏矩形；横屏之后的宿主坐标不再用于恢复。
            if (dialog == null) applyBounds()
            fullscreen = true
            syncWindow()
            applyFullscreen(act, true)
            main.postDelayed({ if (fullscreen) syncWindow() }, 500L)
        } else {
            // 先强制回竖屏；等 Activity 完成方向切换后再恢复半屏 Window。
            // 用 PORTRAIT 而不是 UNSPECIFIED，避免陀螺仪仍停在横屏。
            fullscreen = false
            applyFullscreen(act, false)
            syncWindow()
            main.postDelayed({ if (!fullscreen) syncWindow() }, 650L)
        }
        npBar?.setState(
            if (lastDur > 0) lastPos.toFloat() / lastDur else 0f,
            !paused, fmt(lastPos), if (lastDur > 0) fmt(lastDur) else "--:--",
            rateLabel(rate), fullscreen,
        )
    }

    /** 唯一窗口尺寸入口：全屏铺满，半屏使用保存的播放器矩形。 */
    private fun syncWindow() {
        val dlg = dialog ?: return
        val win = dlg.window ?: return
        if (windowSync) return
        windowSync = true
        try {
            if (fullscreen) {
                win.setLayout(MATCH, MATCH)
                val lp = win.attributes
                lp.x = 0
                lp.y = 0
                lp.gravity = Gravity.TOP or Gravity.START
                win.attributes = lp
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    win.insetsController?.hide(WindowInsets.Type.systemBars())
                }
            } else {
                val rect = halfBounds ?: defaultHalfBounds()
                halfBounds = rect
                win.setLayout(rect.width(), rect.height())
                val lp = win.attributes
                lp.x = rect.left
                lp.y = rect.top
                lp.gravity = Gravity.TOP or Gravity.START
                win.attributes = lp
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    win.insetsController?.show(WindowInsets.Type.systemBars())
                }
            }
            win.decorView.requestLayout()
            android.util.Log.i("BiliNP-OVL", "window sync full=" + fullscreen +
                " " + win.attributes.width + "x" + win.attributes.height +
                " at=" + win.attributes.x + "," + win.attributes.y)
        } finally {
            windowSync = false
        }
    }

    /**
     * 应用半屏矩形。
     *
     * 2026-11-08：宿主 Fragment 根布局在方向切换/详情页折叠期间会短暂返回整页尺寸
     * （实测 1440x1440），按它设窗口就会把下半屏涂黑。半屏几何改为**确定性计算**：
     * 宽度 = 屏幕宽度，高度 = 宽度 × 9/16，顶边 = 状态栏高度 —— 与官方播放器一致。
     */
    private fun applyWindowBounds(@Suppress("UNUSED_PARAMETER") x: Int, y: Int, w: Int, h: Int) {
        if (dialog == null || fullscreen) return
        val dm = ctxRef?.get()?.resources?.displayMetrics ?: return
        if (dm.widthPixels > dm.heightPixels) return
        if (w <= 0 || h <= 0) return
        halfBounds = defaultHalfBounds()
        syncWindow()
    }

    private fun defaultHalfBounds(): android.graphics.Rect {
        val c = ctxRef?.get()
        val dm = c?.resources?.displayMetrics
        val width = dm?.widthPixels?.takeIf { it > 0 } ?: 1080
        val height = (width * 9f / 16f).toInt()
        val top = statusBarHeight(c)
        return android.graphics.Rect(0, top, width, top + height)
    }

    private fun statusBarHeight(c: Context?): Int {
        val ctx = c ?: return 0
        return runCatching {
            val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) ctx.resources.getDimensionPixelSize(id) else 0
        }.getOrDefault(0)
    }

    private fun applyFullscreen(act: Activity, on: Boolean) {
        val w = act.window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ic = w.insetsController
            if (on) {
                ic?.hide(WindowInsets.Type.systemBars())
                ic?.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                ic?.show(WindowInsets.Type.systemBars())
            }
        } else {
            @Suppress("DEPRECATION")
            w.decorView.systemUiVisibility = if (on) {
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            } else {
                0
            }
        }
        runCatching {
            act.requestedOrientation = if (on) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                // 恢复半屏必须明确回竖屏；UNSPECIFIED 会继续保持设备横躺。
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
        }
    }

    // ================================================================== 状态轮询

    private fun startTicker() {
        stopTicker()
        val r = object : Runnable {
            override fun run() {
                pollState()
                main.postDelayed(this, TICK_MS)
            }
        }
        ticker = r
        main.postDelayed(r, TICK_MS)
    }

    private fun stopTicker() {
        ticker?.let { runCatching { main.removeCallbacks(it) } }
        ticker = null
    }

    /**
     * 拉一次 `currentTime / duration / paused`。
     *
     * 为什么轮询而不是让页面推：`player.html` 没有胶水 JS（本轮禁改）。
     * 500 ms 一次 `evaluateJavascript` 对 32 位宿主进程是可接受的成本；
     * 页面里 `#v` 不存在时 JS 返回 `0|0|1|0`，不抛异常。
     */
    private fun pollState() {
        if (seeking) return
        // 原生解码器：直接读播放器状态，不用 JS。
        exo?.let { p ->
            runCatching {
                val pos = p.currentPosition.coerceAtLeast(0L)
                val dur = p.duration.coerceAtLeast(0L)
                val playing = p.isPlaying
                if (p.videoSize.height > 0) sawVideo = true
                onState(pos, dur, !playing, rate)
                checkStall()
            }
            return
        }
        val wv = web ?: return
        runCatching { wv.evaluateJavascript(JS_STATE) { raw -> parseState(raw) } }
    }

    /** 解析 `pos|dur|paused|hasVideo|vw|vh|rs`（单独成函数：避免嵌套 `runCatching` 的标签歧义）。 */
    private fun parseState(raw: String?) {
        runCatching {
            val s = raw?.trim()?.trim('"').orEmpty()
            if (s.isEmpty()) return@runCatching
            val p = s.split('|')
            if (p.size < 4) return@runCatching
            val vw = p.getOrNull(4)?.toIntOrNull() ?: 0
            val vh = p.getOrNull(5)?.toIntOrNull() ?: 0
            if (vw > 0 && vh > 0) sawVideo = true
            onState(p[0].toLongOrNull() ?: 0L, p[1].toLongOrNull() ?: 0L, p[2] == "1", rate)
            checkStall()
        }
    }

    /**
     * 「有流量但没画面」的判据（2026-11-08 用户：「黑屏无反应，有流量没提示」）。
     *
     * 原来只看 `dur==0`，而 manifest 解析成功后 dur 就有值了 —— 于是分片在下载、
     * 解码器却起不来（HEVC/参数不匹配）时永远不触发提示。现在两条：
     * ① 已经有总时长但 `videoWidth==0` 超过 12 秒 → 画面没解出来；
     * ② 播放中位置连续 15 秒不前进 → 卡在缓冲。
     */
    private fun checkStall() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (playStartedAt <= 0L) playStartedAt = now
        if (lastPos != lastCheckedPos) {
            lastCheckedPos = lastPos
            lastProgressAt = now
        }
        if (now - playStartedAt < 12_000L) return
        if (lastDur > 0L && !sawVideo) {
            Logger.w(TAG, "stall: manifest ok but no frame")
            onPlayFailure("videoStalled|no-frame|")
            return
        }
        if (!paused && lastProgressAt > 0L && now - lastProgressAt > 15_000L) {
            Logger.w(TAG, "stall: position frozen")
            onPlayFailure("stalled|no-progress|")
        }
    }

    private fun onState(pos: Long, dur: Long, isPaused: Boolean, r: Float) {
        lastPos = pos
        if (dur > 0) lastDur = dur
        paused = isPaused
        if (r > 0) rate = r
        playBtn?.text = if (isPaused) BTN_PLAY else BTN_PAUSE
        timeText?.text = fmt(pos)
        totalText?.text = if (lastDur > 0) fmt(lastDur) else "--:--"
        // 自绘控制栏（NpControlBar）同步状态
        npBar?.setState(
            progress = if (lastDur > 0) pos.toFloat() / lastDur else 0f,
            playing = !isPaused,
            pos = fmt(pos),
            dur = if (lastDur > 0) fmt(lastDur) else "--:--",
            rate = rateLabel(rate),
            full = fullscreen,
        )
        if (!seeking && lastDur > 0) {
            val p = ((pos.toDouble() / lastDur) * SEEK_MAX).toInt().coerceIn(0, SEEK_MAX)
            seekBar?.progress = p
        }
        syncPauseMark()
        // 起播成功（拿到总时长）→ 收掉「正在加载线路…」。
        if (dur > 0L) runCatching { hud?.hide() }
        // 弹幕跟随播放状态。只有「真正跳变」才重排时间轴（seek），
        // 正常每 500ms 的进度推进只更新基准 —— 否则会把正在飘的弹幕整批清掉。
        danmakuView?.let { dm ->
            dm.setPlaying(!isPaused)
            val drift = pos - lastDmPos
            if (lastDmPos < 0L || kotlin.math.abs(drift) > 2500L) {
                dm.seekTo(pos)
            }
            lastDmPos = pos
        }
    }

    // ================================================================== 拆卸

    /** 当前窗口亮度（-1 = 跟随系统，这里按 0.5 起算，避免一碰就跳到极暗）。 */
    private fun currentBrightness(c: Context): Float {
        val act = activityOf(c) ?: return 0.5f
        return runCatching {
            val v = act.window.attributes.screenBrightness
            if (v < 0f) 0.5f else v
        }.getOrDefault(0.5f)
    }

    /** 设置窗口亮度（0.01..1）。 */
    private fun setBrightness(c: Context, value: Float) {
        runCatching {
            val act = activityOf(c) ?: return
            val lp = act.window.attributes
            lp.screenBrightness = value
            act.window.setAttributes(lp)
        }
    }

    /** 恢复被藏起来的官方子 View（覆盖层退出 / 换宿主时调用）。 */
    private fun restoreSiblings() {
        runCatching { for (v in hiddenSiblings) v.visibility = View.VISIBLE }
        hiddenSiblings.clear()
    }

    /**
     * 让覆盖层贴住 [player] 这块画面（挂到 content 上时用）。
     *
     * 覆盖层仍然是最上层（压住官方控制栏），但只占 player 的矩形 —— 用户要求的
     * 「不要全屏」与「不要透出官方 UI」同时成立。
     */
    fun bindToPlayer(player: View) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { bindToPlayer(player) }
            return
        }
        boundLayoutListener?.let { l ->
            runCatching { boundPlayer?.get()?.removeOnLayoutChangeListener(l) }
        }
        boundPlayer = java.lang.ref.WeakReference(player)
        val l = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyBounds() }
        boundLayoutListener = l
        runCatching { player.addOnLayoutChangeListener(l) }
        applyBounds()
    }

    /** 把覆盖层摆到 player 在父容器里的矩形上。 */
    private fun applyBounds() {
        val r = root ?: return
        // Dialog 路径不再依赖宿主矩形：半屏几何是确定性的（屏幕宽 × 9/16）。
        if (dialog != null) {
            if (!fullscreen) applyWindowBounds(0, 0, 1, 1)
            return
        }
        val p = boundPlayer?.get() ?: return
        val loc = IntArray(2)
        runCatching { p.getLocationOnScreen(loc) }
        val w = p.width
        val h = p.height
        if (w <= 0 || h <= 0) {
            Logger.w(TAG, "bounds skip 0 size")
            return
        }
        if (!fullscreen) applyWindowBounds(loc[0], loc[1], w, h)
        // 非 Dialog 路径（直接 addView 到宿主）才需要 View 自身的 margin
        if (dialog == null) {
            val parent = r.parent as? ViewGroup ?: return
            val rect = android.graphics.Rect()
            val ok = runCatching { parent.offsetDescendantRectToMyCoords(p, rect) }
                .isSuccess && rect.width() > 0 && rect.height() > 0
            if (!ok) return
            val lp = FrameLayout.LayoutParams(rect.width(), rect.height())
            lp.leftMargin = rect.left
            lp.topMargin = rect.top
            r.layoutParams = lp
        }
    }

    /** 拆掉视图与 WebView。**只做本地清理**，不回调注册表（由 [detach] 负责）。 */
    private fun teardown() {
        stopTicker()
        // 恢复被我们藏起来的官方子 View（控制栏/弹幕容器等）
        restoreSiblings()
        runCatching { dialog?.dismiss() }
        dialog = null
        halfBounds = null
        boundRoot = null
        boundPlayer = null
        boundLayoutListener = null
        val wv = web
        val r = root
        web = null
        root = null
        controller = null
        titleText = null
        timeText = null
        totalText = null
        seekBar = null
        playBtn = null
        rateBtn = null
        dmBtn = null
        tipText = null
        npBar = null
        danmakuView = null
        lastDmPos = -1L
        hud = null
        pauseMark = null
        seekHint = null
        boostBanner = null
        hudLayer = null
        if (boosted) {
            boosted = false
            runCatching { setRate(rateBeforeBoost) }
        }
        runCatching { main.removeCallbacks(hideHud) }
        runCatching { main.removeCallbacks(hideSeekHint) }
        runCatching { main.removeCallbacks(stallWatchdog) }
        releaseExo()
        runCatching { web?.visibility = View.VISIBLE }

        // 先摘视图：此时 WebView 还活着，宿主那一次 draw 不会碰到已销毁对象
        runCatching { (r?.parent as? ViewGroup)?.removeView(r) }
        runCatching { layoutGuard?.let { g -> hostRef?.get()?.removeOnLayoutChangeListener(g) } }
        layoutGuard = null

        runCatching {
            wv?.let {
                it.loadUrl("about:blank")
                it.removeJavascriptInterface(BRIDGE)
                it.destroy()
            }
        }

        // 系统栏 / 朝向还原：这是我们唯一改动过宿主窗口的地方，必须还回去
        if (fullscreen) {
            fullscreen = false
            runCatching { ctxRef?.get()?.let { c -> activityOf(c)?.let { a -> applyFullscreen(a, false) } } }
        }
        hostRef = null
        ctxRef = null
        activityRef = null
        url = ""
        referer = null
        title = ""
        curKeyword = ""
        curEpisode = 0
        curRule = ""
        candidates = emptyList()
        candidateIndex = -1
        failedLines.clear()
        paused = true
        lastPos = 0L
        lastDur = 0L
        Logger.i(TAG, "detached")
    }

    // ================================================================== 小工具

    private fun button(c: Context, label: String, onClick: () -> Unit): TextView = TextView(c).apply {
        text = label
        setTextColor(0xFFFFFFFF.toInt())
        textSize = 11f
        gravity = Gravity.CENTER
        minHeight = 0
        minimumHeight = 0
        setPadding(c.dp(6), 0, c.dp(6), 0)
        background = GradientDrawable().apply {
            setColor(0x33000000)
            cornerRadius = c.dp(4).toFloat()
        }
        setOnClickListener {
            // 任何控件异常都不许冒到宿主：宿主那边是播放页主线程
            runCatching { onClick() }.onFailure { Logger.w(TAG, "click: " + it.javaClass.simpleName) }
        }
    }

    private fun rateLabel(r: Float): String {
        val i = r.toInt()
        val s = if (r == i.toFloat()) i.toString() else r.toString().trimEnd('0').trimEnd('.')
        return s + "x"
    }

    private fun fmt(ms: Long): String {
        if (ms <= 0) return "00:00"
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) h.toString() + ":" + pad(m) + ":" + pad(s) else pad(m) + ":" + pad(s)
    }

    private fun pad(v: Long): String = if (v < 10) "0$v" else v.toString()

/**
     * 暂停**官方播放器**（用户：「播放器出来后，官方播放器还在播放」）。
     *
     * dex 实证（7.4.0 base）：`PlayControlService.R() -> tv.danmaku.biliplayerv2.service.u`，
     * 该接口有 `pause()V`。纯反射 + runCatching，拿不到就什么都不做。
     */
    internal fun pauseHostPlayer(c: Context?) {
        // 命中过的目标直接复用（O(1)），避免每次点线路都重新扫描。
        val cached = pauseTarget?.get()
        val cm = pauseMethod
        if (cached != null && cm != null) {
            if (runCatching { cm.invoke(cached); true }.getOrDefault(false)) return
            pauseTarget = null
            pauseMethod = null
        }
        // 2026-11-08 用户：「电影点了线路播放不了卡住，只能返回」——
        // 扫描当时跑在点击的主线程上，电影页对象图大 ⇒ 主线程卡死。改为后台线程。
        Thread({ runCatching { pauseHostPlayerScan(c) } }, "np-pause-host")
            .apply { isDaemon = true }.start()
    }

    private fun pauseHostPlayerScan(c: Context?) {
        runCatching {
            val act = activityOf(c) ?: return
            val seen = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())
            val queue = ArrayDeque<Any>()
            queue.addLast(act)
            hostRef?.get()?.let { queue.addLast(it) }
            // Activity 内容树里名字带播放器的 View 也作为起点（panel/c 不一定是我们挂的那个）。
            runCatching {
                val content = act.findViewById<android.view.ViewGroup>(android.R.id.content)
                if (content != null) collectPlayerViews(content, queue, 0)
            }
            var visited = 0
            var drilled = 0
            while (queue.isNotEmpty() && visited < 800) {
                val obj = queue.removeFirst()
                visited++
                if (!seen.add(obj)) continue
                if (invokePause(obj)) {
                    android.util.Log.i(
                        "BiliNP-OVL",
                        "host player paused via " + obj.javaClass.name + " visited=" + visited,
                    )
                    return
                }
                if (drilled >= 500) continue
                drilled++
                val cn = obj.javaClass.name
                if (!cn.startsWith("tv.danmaku") && !cn.startsWith("com.bilibili")) continue
                var cls: Class<*>? = obj.javaClass
                while (cls != null && cls != Any::class.java) {
                    for (f in runCatching { cls.declaredFields }.getOrDefault(emptyArray())) {
                        if (f.type.isPrimitive || f.type.isArray) continue
                        val v = runCatching {
                            f.isAccessible = true
                            f.get(obj)
                        }.getOrNull() ?: continue
                        if (v is android.content.Context) continue
                        queue.addLast(v)
                    }
                    cls = cls.superclass
                }
            }
            android.util.Log.w("BiliNP-OVL", "pause host: no pause() found, visited=" + visited)
        }.onFailure {
            android.util.Log.w(
                "BiliNP-OVL",
                "pause host failed " + it.javaClass.simpleName + ": " + (it.message ?: "").take(80),
            )
        }
    }

    /** 收集 View 树里「像播放器」的 View（名字含 playerimpl / biliplayerv2 / panel）。 */
    private fun collectPlayerViews(v: View, out: ArrayDeque<Any>, depth: Int) {
        if (depth > 12) return
        val n = runCatching { v.javaClass.name }.getOrDefault("")
        if (n.contains("playerimpl") || n.contains("biliplayerv2") || n.contains("panel")) {
            out.addLast(v)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val ch = runCatching { v.getChildAt(i) }.getOrNull() ?: continue
                collectPlayerViews(ch, out, depth + 1)
            }
        }
    }

    /** 该对象自己是否声明了无参 pause()；命中就调用并返回 true。 */
    private fun invokePause(obj: Any): Boolean {
        val m = runCatching { obj.javaClass.getMethod("pause") }.getOrNull() ?: return false
        if (m.parameterCount != 0) return false
        val ok = runCatching { m.invoke(obj); true }.getOrDefault(false)
        if (ok) {
            pauseTarget = java.lang.ref.WeakReference(obj)
            pauseMethod = m
        }
        return ok
    }

    private fun fieldOfType(host: Any, type: Class<*>): Any? {
        var cls: Class<*>? = host.javaClass
        while (cls != null) {
            val c = cls
            for (f in runCatching { c.declaredFields }.getOrDefault(emptyArray())) {
                if (f.type != type) continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(host)
                }.getOrNull()
                if (type.isInstance(v)) return v
            }
            cls = c.superclass
        }
        return null
    }

    private fun activityOf(c: Context?): Activity? {
        var cur: Context? = c
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    /**
     * JS 桥（`window.np`）。
     *
     * 两组方法：
     * 1. **转发口**（JS → Kotlin）：`curPos()` / `duration()` / `seek(ms)` / `setRate(x)` /
     *    `pause()` / `play()`，直接转给本对象的同名实现。它们可能被 JS 线程调用，
     *    而 WebView 操作必须在主线程，所以统一 `main.post`。
     * 2. **状态推送口**：`ready()` / `state(...)` / `error(...)`。现在 `player.html`
     *    不会调，属于「留给后续胶水 JS 的接口」；真正的状态来源是 [pollState]。
     */
    private class OverlayBridge(
        private val onReady: () -> Unit,
        private val onState: (Long, Long, Boolean, Float) -> Unit,
        private val onError: (String?) -> Unit,
        private val onPos: () -> Long,
        private val onDur: () -> Long,
        private val onSeek: (Long) -> Unit,
        private val onRate: (Float) -> Unit,
        private val onPause: () -> Unit,
        private val onPlay: () -> Unit,
        /** 播放结束（HTML5 video 的 `ended`）：用于自动连播下一集。 */
        private val onEnded: () -> Unit,
    ) {
        @JavascriptInterface
        fun ready() {
            runCatching { onReady() }
        }

        @JavascriptInterface
        fun state(posMs: Double, durMs: Double, paused: Boolean, rate: Double) {
            runCatching { onState(posMs.toLong(), durMs.toLong(), paused, rate.toFloat()) }
        }

        @JavascriptInterface
        fun error(msg: String?) {
            runCatching { onError(msg) }
        }

        /** 一集播完 → 自动连播下一集。 */
        @JavascriptInterface
        fun ended() {
            runCatching { onEnded() }
        }

        // ---- 转发口：JS 调这些等于让 Kotlin 去操作 <video> ----

        /** 当前位置（ms）。来自 500 ms 一次的轮询，最多「旧半秒」。 */
        @JavascriptInterface
        fun curPos(): Long = runCatching { onPos() }.getOrDefault(0L)

        /** 总时长（ms）；0 = 还不知道。 */
        @JavascriptInterface
        fun duration(): Long = runCatching { onDur() }.getOrDefault(0L)

        @JavascriptInterface
        fun seek(ms: Long) {
            runCatching { onSeek(ms) }
        }

        @JavascriptInterface
        fun setRate(x: Float) {
            runCatching { onRate(x) }
        }

        @JavascriptInterface
        fun pause() {
            runCatching { onPause() }
        }

        @JavascriptInterface
        fun play() {
            runCatching { onPlay() }
        }
    }

    /** 状态查询脚本：返回 `posMs|durMs|paused|hasVideo|videoWidth|videoHeight|readyState`。 */
    private const val JS_STATE: String =
        "(function(){var v=document.getElementById('v');" +
            "if(!v)return '0|0|1|0|0|0|0';" +
            "var d=(isFinite(v.duration)?v.duration:0);" +
            "return Math.round((v.currentTime||0)*1000)+'|'+Math.round(d*1000)+" +
            "'|'+(v.paused?1:0)+'|1|'+(v.videoWidth||0)+'|'+(v.videoHeight||0)+'|'+(v.readyState||0);})()"
}

/** dp → px（控件层全按 dp 排版，避免不同 dpi 下按钮被挤成一团）。 */
private fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
