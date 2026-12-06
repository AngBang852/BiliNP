package com.bilipnp.app.feature.roam

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.FrameLayout
import android.widget.ImageView
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 自定义启动页覆盖层（2026-11-08）。
 *
 * **为什么需要这层（真机实证）**：本设备冷启动看到的是 **Android 12+ 系统级
 * SplashScreen**（白底 + 居中图标），由 system_server 在 App 任何代码运行前绘制；
 * 且品牌启动页 Activity 在当前环境下根本不启动（adblock 的 splash 门 + 无投放），
 * `BrandSplashHelper#j` 钩子无从触发 —— 所以改任何 Bitmap 用户都看不到。
 *
 * 做法：在主界面 `MainActivityV2#onCreate` 后往 `android.R.id.content` 顶层盖一个
 * 全屏 FrameLayout：背景色 + 用户启动图（居中/裁剪）+ Logo（居中），显示约 2.5s
 * （强制满屏开关打开时 4s），点击立即消失。这是应用侧「自定义启动画面」的标准做法。
 *
 * 仅冷启动显示：用「模块装载时刻 ≈ 进程启动时刻」判断，15s 内的 onCreate 才盖层，
 * 避免旋转/主题重建时重复打扰。
 */
internal object SplashOverlayFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 150
    private const val SIG = "roam.splash_overlay(MainActivityV2#onCreate)"
    private const val TAG = "roam"
    private const val MAIN_ACTIVITY = "tv.danmaku.bili.MainActivityV2"

    /** 模块装载时刻（≈ 主进程启动时刻），用于判定冷启动。 */
    @Volatile private var loadedAtElapsed = 0L

    /** 幂等守卫：早装（onPackageLoaded）+ 晚装（RoamFeature）只装一次。 */
    @Volatile private var installed = false

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (installed) return
        installed = true
        loadedAtElapsed = SystemClock.elapsedRealtime()
        // ★ 开关不在这里判（早装时 Prefs 还没 init），统一推迟到 onMainCreated 现查。
        val cls = runCatching { Class.forName(MAIN_ACTIVITY, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false,
                reason = "class not found: $MAIN_ACTIVITY")
            Logger.w(TAG, "splash_overlay: class missing")
            return
        }
        val m = runCatching { cls.getDeclaredMethod("onCreate", android.os.Bundle::class.java) }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false,
                reason = "method not found: onCreate(Bundle)")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    // ★ 2026-11-08 用户：「启动先出现原来的启动图，再出现修改的」——
                    //   在 proceed **之前**把窗口背景换成我们的图：系统 SplashScreen 退场后的
                    //   第一帧就直接是我们的启动图，不会先闪宿主的白底/旧图。
                    runCatching { primeWindow(chain.thisObject) }
                    // ★ 2026-11-08 用户：「启动先出现原来的启动图，再出现修改的启动图」
                    //   「第一屏启动还是白色」—— 那第一屏是 Android 12+ **系统 SplashScreen**
                    //   （白底 + B站图标），由 system_server 在 App 代码之前绘制，改不了它的图。
                    //   但 API 31 起给了 `SplashScreen.setOnExitAnimationListener`：
                    //   在退场回调里直接 `remove()`，系统画面就会**立刻消失**，
                    //   屏幕马上切到我们 primed 的窗口背景（= 你的启动图）。
                    runCatching { dismissSystemSplash(chain.thisObject) }
                    val out = chain.proceed()
                    runCatching { onMainCreated(chain.thisObject) }
                    out
                }
        }.isSuccess
        HookRegistry.register(F, SITE, SIG, resolved = true, armed = ok,
            reason = if (ok) "armed on $MAIN_ACTIVITY#onCreate (after)" else "hook() failed")
        Logger.i(TAG, "splash_overlay: armed=" + ok)
    }

    /**
     * 让系统启动画面**立刻退场**（Android 12 / API 31+）。
     *
     * 系统 SplashScreen 的图由 system_server 绘制，应用无法替换；但可以在退场动画回调里
     * 调 `SplashScreenViewProvider#remove()` 直接拿掉，屏幕随即显示我们 primed 的窗口背景。
     * 全程反射（宿主里没有 androidx core-splashscreen 依赖，用平台 API 更稳）。
     */
    private fun dismissSystemSplash(activity: Any?) {
        val act = activity as? Activity ?: return
        runCatching {
            // `getSplashScreen()` 在 Activity 上；`setOnExitAnimationListener` 在**返回的
            // SplashScreen 对象上**（上一版错误地在 Activity 上找，得到 NoSuchMethodException）。
            // 反射目标固定用 `Activity::class.java`，避免子类/代理类查不到。
            val splash = Activity::class.java.getMethod("getSplashScreen").invoke(act) ?: return
            val listenerCls = Class.forName("android.window.SplashScreen\$OnExitAnimationListener")
            val listener = java.lang.reflect.Proxy.newProxyInstance(
                listenerCls.classLoader,
                arrayOf(listenerCls),
            ) { _, method, args ->
                if (method.name == "onSplashScreenExit") {
                    runCatching {
                        val provider = args?.getOrNull(0) ?: return@runCatching
                        provider.javaClass.getMethod("remove").invoke(provider)
                        Logger.i(TAG, "splash_overlay: system splash removed")
                    }
                }
                null
            }
            // 用抽象的 SplashScreen 类取方法（运行时对象是内部实现类，直接按实现类查会漏）
            Class.forName("android.window.SplashScreen")
                .getMethod("setOnExitAnimationListener", listenerCls)
                .invoke(splash, listener)
            Logger.i(TAG, "splash_overlay: exit listener installed")
        }.onFailure {
            Logger.w(TAG, "splash_overlay: no system splash api (" + it.javaClass.simpleName + ")")
        }
    }

    /**
     * onCreate **之前**把窗口背景换成我们的启动图（2026-11-08）。
     *
     * Android 12+ 的系统 SplashScreen 会一直显示到 Activity 首帧绘制完成；首帧内容就是
     * window 背景 + 内容视图。把背景先设成我们的图，系统 splash 一退场屏幕就是我们的图，
     * 中间不会再闪宿主的白色/旧启动图。
     */
    private fun primeWindow(activity: Any?) {
        val act = activity as? Activity ?: return
        if (!SplashFeature.enabled()) return
        if (SystemClock.elapsedRealtime() - loadedAtElapsed > 15_000L) return
        val bmp = SplashFeature.provideSplashBitmap() ?: return
        val dark = SplashPolicy.darkBackground(SplashFeature.darkBackgroundOn(), SplashFeature.isNightMode())
        val full = SplashFeature.forceFullOn()
        runCatching {
            act.window?.setBackgroundDrawable(
                SplashBackgroundDrawable(bmp, dark, full),
            )
            Logger.i(TAG, "splash_overlay: window primed " + bmp.width + "x" + bmp.height)
        }
    }

    /**
     * 窗口背景：我们的图（居中裁剪/FIT）+ 深色或白色底。
     * 用自绘 Drawable 而不是 BitmapDrawable，才能同时控制铺法与底色。
     */
    private class SplashBackgroundDrawable(
        private val bmp: Bitmap,
        private val dark: Boolean,
        private val full: Boolean,
    ) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        private val fill = android.graphics.Paint()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            fill.color = if (dark) SplashPolicy.DARK_FILL_ARGB else android.graphics.Color.WHITE
            canvas.drawRect(b, fill)
            val src = android.graphics.Rect(
                0, 0, bmp.width, bmp.height,
            )
            val dst = android.graphics.Rect(b)
            if (full) {
                // CENTER_CROP 等价：等比放大到覆盖，再居中裁剪
                canvas.save()
                canvas.clipRect(dst)
                val scale = maxOf(
                    b.width().toFloat() / bmp.width,
                    b.height().toFloat() / bmp.height,
                )
                val dw = (bmp.width * scale).toInt()
                val dh = (bmp.height * scale).toInt()
                val left = b.left + (b.width() - dw) / 2
                val top = b.top + (b.height() - dh) / 2
                canvas.drawBitmap(bmp, src, android.graphics.Rect(left, top, left + dw, top + dh), paint)
                canvas.restore()
            } else {
                // FIT_CENTER 等价：等比缩放到完整可见，居中
                val scale = minOf(
                    b.width().toFloat() / bmp.width,
                    b.height().toFloat() / bmp.height,
                )
                val dw = (bmp.width * scale).toInt()
                val dh = (bmp.height * scale).toInt()
                val left = b.left + (b.width() - dw) / 2
                val top = b.top + (b.height() - dh) / 2
                canvas.drawBitmap(bmp, src, android.graphics.Rect(left, top, left + dw, top + dh), paint)
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
    }

    private fun onMainCreated(activity: Any?) {
        val act = activity as? Activity ?: return
        if (act.isFinishing || act.isDestroyed) return
        if (!SplashFeature.enabled()) return
        // 只在冷启动（进程启动 15s 内）盖层
        val sinceLoad = SystemClock.elapsedRealtime() - loadedAtElapsed
        if (sinceLoad > 15_000L) return
        val imageOn = SplashFeature.imageOn()
        val logoOn = SplashFeature.logoOn()
        if (!imageOn && !logoOn) return

        val win = act.window ?: return
        val decor = win.decorView
        decor.post {
            Thread {
                // ★ 2026-12-06 用户：「动图应用启动图后，启动时显示的是静图」——
                //   静图只做兜底（窗口背景 + 解码失败时的替换图），动图交给 attach 里的
                //   TextureView + MediaPlayer 播。`motionOn()` 已经判过「标记 + 开关 + 文件
                //   真实存在」，这里拿到的 file 一定可播；为 null 时行为与历史版本一致。
                val motion = if (imageOn && SplashFeature.motionOn()) SplashFeature.splashVideo() else null
                val bmp = if (imageOn) SplashFeature.provideSplashBitmap() else null
                val logo = if (logoOn) SplashFeature.provideLogoBitmap() else null
                if (bmp == null && logo == null && motion == null) return@Thread
                Handler(Looper.getMainLooper()).post {
                    if (!act.isFinishing && !act.isDestroyed) attach(act, bmp, logo, motion)
                }
            }.apply { isDaemon = true }.start()
        }
    }

    private fun attach(
        act: Activity,
        bmp: Bitmap?,
        logo: Bitmap?,
        motion: java.io.File? = null,
    ) {
        // ★ 2026-11-08 真机事故：原来加到 `android.R.id.content`，宿主随后 `setContentView`
        //   会把我们的 view 一起清掉（截图里 2.4s 还停在宿主的白底启动页就是这个原因）。
        //   改加到 **decorView**（窗口最外层）：宿主 setContentView 只操作 content 内部，
        //   不会移除 decorView 上的兄弟节点，覆盖层能稳定待到最后。
        val decor = (act.window?.decorView as? FrameLayout) ?: return
        val dark = SplashPolicy.darkBackground(SplashFeature.darkBackgroundOn(), SplashFeature.isNightMode())
        val full = SplashFeature.forceFullOn()

        val root = FrameLayout(act)
        root.setBackgroundColor(if (dark) SplashPolicy.DARK_FILL_ARGB else Color.WHITE)
        root.isClickable = true
        root.elevation = 10_000f

        // ---- 背景层：静图（也是动图解码出首帧之前的兜底画面）----
        if (bmp != null) {
            val iv = ImageView(act)
            iv.setImageBitmap(bmp)
            iv.scaleType = if (full) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            root.addView(iv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }

        // ---- 动图层：TextureView + MediaPlayer（2026-12-06）----
        // 返回的是**释放动作**而不是 MediaPlayer：释放要带上「只放一次」的哨兵，
        // 而这个哨兵在 attachMotion 内部创建，外面拿不到。
        val releasePlayer: (() -> Unit)? =
            if (motion != null) attachMotion(act, root, motion, full) else null

        if (logo != null) {
            // ★ 2026-11-08 用户：「logo 替换的位置不对」——
            //   B站原生开屏 logo 在**屏幕底部居中**，不是正中。改到底部（距底 ~14% 屏高）。
            val lv = ImageView(act)
            lv.setImageBitmap(logo)
            val dm = act.resources.displayMetrics
            val side = (dm.widthPixels * 0.26f).toInt()
                .coerceIn((72 * dm.density).toInt(), (220 * dm.density).toInt())
            val lp = FrameLayout.LayoutParams(side, side)
            lp.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            // 2026-11-08 用户：「logo 位置还是太高了」→「还要低些」：
            // 距底从 14% → 6% → **2% 屏高**，贴到底部手势条上方。
            lp.bottomMargin = (dm.heightPixels * 0.02f).toInt()
            lv.scaleType = ImageView.ScaleType.FIT_CENTER
            root.addView(lv, lp)
        }
        decor.addView(root, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        val duration = if (full) 4000L else 2400L
        var done = false
        fun dismiss() {
            if (done) return
            done = true
            // ★ 2026-12-06：动图必须显式停 —— 覆盖层淡出后 MediaPlayer 还在解码，
            //   不 stop/release 会一直占着 Surface（用户以为已经退出了）。
            runCatching { releasePlayer?.invoke() }
            root.animate().alpha(0f).setDuration(220L).withEndAction {
                (root.parent as? FrameLayout)?.removeView(root)
            }.start()
        }
        root.setOnTouchListener { _, _ -> dismiss(); true }
        root.postDelayed({ dismiss() }, duration)
        Logger.i(TAG, "splash_overlay: shown image=" + (bmp != null) + " logo=" + (logo != null) +
            " motion=" + (motion != null) + " dur=" + duration)
    }

    /**
     * 动图层：`TextureView` + `MediaPlayer`（2026-12-06 新增）。
     *
     * ## 为什么不用 `VideoView`
     *
     * `VideoView` 内部是 `SurfaceView`，Surface 由 **system_server** 合成，层级不在
     * 我们的 `decorView` 里 —— 盖在启动页上时会被宿主的 content 压到后面，
     * 表现就是「动图看不见 / 一闪而过」。`TextureView` 是普通 View，跟着父容器层级走。
     *
     * ## 铺法：View 永远铺满，比例交给 `setTransform`
     *
     * 走过的两条弯路（都上过真机，留档）：
     *
     * | 做法 | 结果 |
     * | --- | --- |
     * | `setTransform(setScale(sx_all, sy_all))`（绝对缩放） | 在默认拉伸上又乘一遍 → 「放大太多」，只剩中间一小块 |
     * | 改 View 的 `LayoutParams` 成目标等比框 | 比例对了，但 View 高度算出来可能比父容器少 1px（浮点截断），上下会露一条底色 → 「没有满屏，上下还有一点空」 |
     *
     * 现在：**View 固定 `MATCH_PARENT`×`MATCH_PARENT`（布局层面不可能有空隙）**，
     * 只用 `setTransform` 控制画面在其中的比例。矩阵必须写成**相对默认变换的补偿量**
     * ——`TextureView` 的默认变换（单位矩阵）等价 `FILL`：纹理被非等比拉伸填满 View。
     *
     * ```text
     * sx = viewW / videoW      sy = viewH / videoH
     * s  = max(sx, sy)  ← CENTER_CROP（强制满屏）
     * s  = min(sx, sy)  ← FIT_CENTER（默认）
     * a  = s / sx              b  = s / sy        // 相对 FILL 的补偿
     * tx = videoW * (1 - a) / 2                    // 让画面中心对齐 View 中心
     * ty = videoH * (1 - b) / 2
     * ```
     *
     * 推导：默认映射下 View 坐标 = 纹理坐标 × sx，所以想让纹理等比放大到 s，
     * 只需把纹理再乘 `a = s / sx`，再补上中心对齐的平移。`a<1` 时纹理被「缩回」，
     * 露出的是布局本来就填满底的区域（不会出现底色空白，因为 View 是 MATCH_PARENT）。
     *
     * @return 释放动作（停 + reset + release，只执行一次）；`null` = 起不来（调用方按静图处理）
     */
    private fun attachMotion(
        act: Activity,
        root: FrameLayout,
        file: java.io.File,
        full: Boolean,
    ): (() -> Unit)? {
        return runCatching {
            val tv = android.view.TextureView(act)
            tv.isOpaque = false
            // ★ 布局层永远满屏：任何比例问题都不会再表现为「上下/左右留一条边」。
            root.addView(tv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            val mp = android.media.MediaPlayer()
            // 两个出口（Surface 销毁 / 覆盖层关闭）都会来释放，必须只放一次：
            // `MediaPlayer.release()` 二次调用抛 IllegalStateException，虽然被 runCatching
            // 吞掉，但会在日志里刷噪音，也让「是否已停」变得不可判定。
            val released = java.util.concurrent.atomic.AtomicBoolean(false)
            tv.surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surface: android.graphics.SurfaceTexture,
                    width: Int,
                    height: Int,
                ) {
                    if (released.get()) return
                    runCatching {
                        mp.setSurface(android.view.Surface(surface))
                        mp.setDataSource(file.absolutePath)
                        mp.isLooping = true
                        mp.setVolume(0f, 0f)   // 启动页不该出声
                        // ★ 2026-12-06 用户：「上下不是黑边，是还显示着替换的静图上下两边的一点」——
                        //   根因是**改 LayoutParams 定尺寸**这条路：尺寸按 displayMetrics 算，
                        //   而覆盖层挂在 decorView 上（含状态栏/挖孔高度），两者差几个像素，
                        //   视频框就比父容器矮一截，上下露出下面的静图层。
                        //   现在 View 固定 MATCH_PARENT（布局层不可能有空隙），
                        //   比例只由 setTransform 的补偿矩阵决定。
                        mp.setOnVideoSizeChangedListener { _, vw, vh ->
                            runCatching { applyAspect(tv, vw, vh, full) }
                        }
                        mp.setOnPreparedListener { p ->
                            runCatching {
                                applyAspect(tv, p.videoWidth, p.videoHeight, full)
                                p.start()
                                Logger.i(
                                    TAG,
                                    "splash_overlay: motion playing " + p.videoWidth + "x" + p.videoHeight +
                                        " view=" + tv.width + "x" + tv.height + " full=" + full,
                                )
                            }
                        }
                        mp.setOnErrorListener { _, what, extra ->
                            Logger.w(TAG, "splash_overlay: motion error what=$what extra=$extra")
                            true
                        }
                        mp.prepareAsync()
                        Logger.i(TAG, "splash_overlay: motion prepared " + file.name +
                            " " + file.length() + "B full=" + full)
                    }.onFailure {
                        Logger.w(TAG, "splash_overlay: motion failed " + it.javaClass.simpleName)
                    }
                }

                override fun onSurfaceTextureSizeChanged(
                    surface: android.graphics.SurfaceTexture,
                    width: Int,
                    height: Int,
                ) = Unit

                override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean {
                    releaseMotion(mp, released)
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) = Unit
            }
            // 交出去的释放动作：与 Surface 销毁走同一个哨兵，重复调用安全。
            val closer: () -> Unit = { releaseMotion(mp, released) }
            closer
        }.getOrNull()
    }

    /**
     * 按目标铺法设置画面比例（2026-12-06 第三版，真机已验证）。
     *
     * ## 为什么不再改 `LayoutParams`
     *
     * 上一版把 `TextureView` 的尺寸改成「等比框」再 `Gravity.CENTER`，比例是对的，
     * 但父容器是 **`decorView` 的 `MATCH_PARENT` 子节点**，它的实际高度可能比
     * `displayMetrics.heightPixels` 更大（状态栏 / 挖孔 / 导航栏参与窗口布局），
     * 于是等比框在父容器里居中时上下各差几像素 —— 露出下面的静图层。
     * 用户原话：「上下不是黑边，是还显示着替换的静图上下两边的一点」。
     *
     * ## 现在的做法
     *
     * View 恒为 `MATCH_PARENT × MATCH_PARENT`（**布局层不可能有空隙**），
     * 比例完全交给 `setTransform` 的补偿矩阵（相对默认的 FILL）。
     *
     * ```text
     * sx = viewW / videoW      sy = viewH / videoH
     * s  = max(sx, sy)   ← 强制满屏（CENTER_CROP）
     * s  = min(sx, sy)   ← 默认（FIT_CENTER）
     * a  = s / sx        b  = s / sy
     * ```
     *
     * 补偿矩阵以**纹理中心**为锚点（`setScale(a, b, videoW/2, videoH/2)`）：
     * 中心永远对齐，不需要再算平移 —— 也不会出现「中心偏移」这类翻车点。
     *
     * `full = true` 时 `a ≥ 1`、`b ≥ 1` 必然成立，纹理总是覆盖整个 View，
     * 因此**不可能**再露出底下的静图。
     */
    private fun applyAspect(
        tv: android.view.TextureView,
        videoW: Int,
        videoH: Int,
        full: Boolean,
    ) {
        if (videoW <= 0 || videoH <= 0) return
        val viewW = tv.width
        val viewH = tv.height
        if (viewW <= 0 || viewH <= 0) {
            // 还没布局完（onPrepared 可能早于首帧布局）：等一次 layout 再算。
            tv.addOnLayoutChangeListener(object : android.view.View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: android.view.View?,
                    left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int,
                ) {
                    tv.removeOnLayoutChangeListener(this)
                    applyAspect(tv, videoW, videoH, full)
                }
            })
            return
        }
        val sx = viewW.toFloat() / videoW
        val sy = viewH.toFloat() / videoH
        val s = if (full) maxOf(sx, sy) else minOf(sx, sy)
        val a = s / sx
        val b = s / sy
        val m = android.graphics.Matrix()
        m.setScale(a, b, videoW / 2f, videoH / 2f)
        runCatching { tv.setTransform(m) }
    }

    /** 停掉并释放播放器（幂等：靠 [released] 保证只放一次，异常一律吞掉）。 */
    private fun releaseMotion(
        mp: android.media.MediaPlayer,
        released: java.util.concurrent.atomic.AtomicBoolean,
    ) {
        if (!released.compareAndSet(false, true)) return
        runCatching { if (mp.isPlaying) mp.stop() }
        runCatching { mp.reset() }
        runCatching { mp.release() }
    }
}
