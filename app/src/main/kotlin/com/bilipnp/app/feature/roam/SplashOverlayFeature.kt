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
import com.bilipnp.app.core.hook.IHookBridge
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

    fun install(xp: IHookBridge, cl: ClassLoader) {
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
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    //   在 proceed **之前**把窗口背景换成我们的图：系统 SplashScreen 退场后的
                    //   第一帧就直接是我们的启动图，不会先闪宿主的白底/旧图。
                    runCatching { primeWindow(chain.thisObject) }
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
                //   静图只做兜底（窗口背景 + 解码失败时的替换图），动图交给 attach 里的
                //   SurfaceView + MediaPlayer 播。`motionOn()` 已经判过「标记 + 开关 + 文件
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

        // 背景层：静图（也是动图解码出首帧之前的兜底画面）----
        var stillIv: ImageView? = null
        if (bmp != null) {
            val iv = ImageView(act)
            iv.setImageBitmap(bmp)
            iv.scaleType = if (full) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            root.addView(iv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            stillIv = iv
        }

        // 动图层：SurfaceView + MediaPlayer（2026-12-16 换掉 TextureView）----
        // 返回的是**释放动作**而不是 MediaPlayer：释放要带上「只放一次」的哨兵，
        // 而这个哨兵在 attachMotion 内部创建，外面拿不到。
        val releasePlayer: (() -> Unit)? =
            if (motion != null) attachMotion(act, root, motion, full, stillIv) else null

        if (logo != null) {
            //   B站原生开屏 logo 在**屏幕底部居中**，不是正中。改到底部（距底 ~14% 屏高）。
            val lv = ImageView(act)
            lv.setImageBitmap(logo)
            val dm = act.resources.displayMetrics
            val side = (dm.widthPixels * 0.26f).toInt()
                .coerceIn((72 * dm.density).toInt(), (220 * dm.density).toInt())
            val lp = FrameLayout.LayoutParams(side, side)
            lp.gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
            // →「还要低些」：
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
     * 动图层：`SurfaceView` + `MediaPlayer`（2026-12-16 第四版，真机录屏验证）。
     *
     * ## 为什么从 TextureView 换成 SurfaceView
     *
     * TextureView 的每一帧都要走**主线程**：它在 `onAttachedToWindow` 里把
     * `SurfaceTexture` 的帧回调挂在 `mAttachInfo.mHandler`（主线程）上，收到帧再
     * `invalidate()` 重绘。冷启动时宿主主线程被 `StartupFragmentV2`、协程、
     * Choreographer 等塞满（真机 logcat：`Skipped 243 frames`，连续多个 130~150ms
     * 的 `BiliNP-Stall`），视频帧就被主线程卡掉。真机录屏逐帧比对：每次主线程
     * stall 的同一时刻视频就冻结 0.3~0.9s，时间点一一对应。
     *
     * SurfaceView 的画面由 SurfaceFlinger 直接合成，不经过应用主线程；主线程再忙，
     * 视频也按自己的节奏走。SurfaceView 默认在窗口**后面**，靠 `punchHole` 把窗口
     * 对应区域挖空露出来 —— 所以这里把它插到 root 的 **index 0**（静图、logo 都在它
     * 上面），静图负责在首帧出来之前盖住，收到 `MEDIA_INFO_VIDEO_RENDERING_START`
     * 后再隐藏静图，不会闪到底下的页面。
     *
     * ## 比例
     *
     * SurfaceView 不支持 `setTransform`，所以按视频比例直接算 View 的宽高（与
     * ImageView 的 CENTER_CROP / FIT_CENTER 等价），居中放进 FrameLayout：
     * `s = max(viewW/videoW, viewH/videoH)`（强制满屏）或 `min(...)`（默认），
     * `dw = videoW * s`、`dh = videoH * s`，Gravity.CENTER。视频尺寸在 `onPrepared`
     * 拿到后再建 SurfaceView，保证 surface 一创建就是正确的比例。
     *
     * > 旧 TextureView 版还有一个位置 bug：`setTransform` 的矩阵作用在 **View 坐标**
     * > 上，却拿 `videoW/2, videoH/2` 当缩放锚点。本机视频 1079×1618 铺 1440×3088
     * > 时 `a=1.4299`，锚点偏差 (720-539.5)×0.4299 ≈ **77.6px** —— 录屏实测视频比
     * > 静图右偏约 80px，正是「变一下位置才播放」。SurfaceView 按比例摆 View，
     * > 没有这个矩阵问题，静图→视频的切换是无缝的。
     *
     * @param still 静图 ImageView（在 SurfaceView 上面）；首帧渲染后隐藏它
     * @return 释放动作（只执行一次）；`null` = 起不来（调用方按静图处理）
     */
    private fun attachMotion(
        act: Activity,
        root: FrameLayout,
        file: java.io.File,
        full: Boolean,
        still: ImageView?,
    ): (() -> Unit)? {
        return runCatching {
            val mp = android.media.MediaPlayer()
            val released = java.util.concurrent.atomic.AtomicBoolean(false)
            var surfaceView: android.view.SurfaceView? = null
            var revealed = false

            fun reveal() {
                if (revealed) return
                revealed = true
                runCatching { still?.visibility = android.view.View.INVISIBLE }
            }

            fun fallbackToStill() {
                runCatching { still?.visibility = android.view.View.VISIBLE }
                runCatching {
                    surfaceView?.let { sv -> (sv.parent as? android.view.ViewGroup)?.removeView(sv) }
                }
            }

            mp.setOnErrorListener { _, what, extra ->
                Logger.w(TAG, "splash_overlay: motion error what=$what extra=$extra")
                fallbackToStill()
                true
            }
            mp.setOnInfoListener { _, what, _ ->
                if (what == android.media.MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) reveal()
                false
            }
            mp.setOnPreparedListener { p ->
                runCatching {
                    val vw = p.videoWidth
                    val vh = p.videoHeight
                    if (vw <= 0 || vh <= 0) {
                        Logger.w(TAG, "splash_overlay: motion bad size " + vw + "x" + vh)
                        return@runCatching
                    }
                    val dm = act.resources.displayMetrics
                    val rw = if (root.width > 0) root.width else dm.widthPixels
                    val rh = if (root.height > 0) root.height else dm.heightPixels
                    val sx = rw.toFloat() / vw
                    val sy = rh.toFloat() / vh
                    val s = if (full) maxOf(sx, sy) else minOf(sx, sy)
                    val dw = (vw * s).toInt().coerceAtLeast(1)
                    val dh = (vh * s).toInt().coerceAtLeast(1)
                    val sv = android.view.SurfaceView(act)
                    // 放在 root 最底层（index 0）：静图与 logo 都在它上面；punchHole
                    // 挖空后视频从窗口后面透出来，首帧之前由静图盖着不闪。
                    root.addView(sv, 0, FrameLayout.LayoutParams(dw, dh, android.view.Gravity.CENTER))
                    surfaceView = sv
                    sv.holder.addCallback(object : android.view.SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                            if (released.get()) return
                            runCatching {
                                p.setSurface(holder.surface)
                                p.isLooping = true
                                p.setVolume(0f, 0f)   // 启动页不该出声
                                p.start()
                                Logger.i(
                                    TAG,
                                    "splash_overlay: motion playing " + vw + "x" + vh +
                                        " surface=" + dw + "x" + dh + " full=" + full,
                                )
                                // 兜底：个别机型不发 VIDEO_RENDERING_START，0.5s 后也撤静图
                                root.postDelayed({ if (!released.get()) reveal() }, 500L)
                            }.onFailure {
                                Logger.w(TAG, "splash_overlay: motion failed " + it.javaClass.simpleName)
                                fallbackToStill()
                            }
                        }

                        override fun surfaceChanged(
                            holder: android.view.SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) = Unit

                        override fun surfaceDestroyed(holder: android.view.SurfaceHolder) {
                            runCatching { p.setSurface(null) }
                        }
                    })
                }.onFailure {
                    Logger.w(TAG, "splash_overlay: motion prepared failed " + it.javaClass.simpleName)
                    fallbackToStill()
                }
            }
            mp.setDataSource(file.absolutePath)
            mp.prepareAsync()
            Logger.i(TAG, "splash_overlay: motion prepared " + file.name + " " + file.length() + "B full=" + full)

            val closer: () -> Unit = {
                if (released.compareAndSet(false, true)) {
                    runCatching { mp.setOnPreparedListener(null) }
                    runCatching { mp.setOnInfoListener(null) }
                    runCatching { mp.setOnErrorListener(null) }
                    runCatching { mp.setSurface(null) }
                    runCatching { if (mp.isPlaying) mp.stop() }
                    runCatching { mp.reset() }
                    runCatching { mp.release() }
                    // 淡出时把 SurfaceView 撤掉、静图放回来：视频层不随窗口 alpha 淡出，
                    // 不撤的话会「突然消失」；放回静图后 220ms 淡出是连续的。
                    runCatching {
                        surfaceView?.let { sv -> (sv.parent as? android.view.ViewGroup)?.removeView(sv) }
                    }
                    runCatching { still?.visibility = android.view.View.VISIBLE }
                }
            }
            closer
        }.getOrNull()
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
