package com.bilipnp.app.feature.video

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.feature.roam.RoamFeature
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.core.hook.IHookBridge
import java.util.WeakHashMap

/**
 * 视频补帧（site230 / site231）的运行期半边。
 *
 * ## 钩点与时机（唯一必须记住的事）
 *
 * ```
 * IjkExternalRenderThread.renderOneFrame()
 *   └─ mRenderCallback.drawFrame(texture, ptsUS)      ← 我们钩这里（site230）
 *         ├─ 宿主：更新 OES 帧缓冲 → 滤镜链 → 终端渲染器画到窗口 FBO
 *         └─ 我们（chain.proceed() 之后）：快照本帧 → 用上一帧按 alpha 覆盖回去
 *   └─ mWindowSurface.swapBuffers()                   ← 上屏
 * ```
 *
 * **必须**在 `chain.proceed()` 之后动手：宿主画完才有画面可读、又还没 swap，
 * 此刻窗口帧缓冲里的就是「过完全部宿主滤镜的成品帧」。
 *
 * ## 线程
 *
 * `drawFrame` 只在 `IJK_External_Render_Thread` 上被调用，且调用时该线程的
 * EGL 上下文已 makeCurrent —— [FrameBlender] 里的 GL 调用恰好满足 Android 的
 * 「GL 对象必须在创建它的上下文里使用」约束，不需要自己建线程/上下文。
 *
 * ## 失败面（三条，全部软失败）
 *
 * 1. 锚点类/方法不在位（宿主改版）→ `MISSED`，[statusLine] 如实显示；
 * 2. 某个 Surface 的 GL 链炸了（驱动不支持从窗口 FBO 复制）→ 该 Surface 的
 *    [FrameBlender] 标成 broken 并释放，**整个 Surface 生命周期内不再尝试**，
 *    宿主照旧出画；
 * 3. 总开关关着 → 拦截器第一句就返回，零成本。
 */
internal object FxMemcFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val CLASS_MISSING = "IJKPlayerExternalRender not found in host"
    private const val METHOD_MISSING = "drawFrame(I,J)Z not found"
    private const val RENDER_MODE_UNSUPPORTED =
        "host render thread is in Choreographer mode (already per-vsync; doubling would queue buffers)"

    /** 每个 `IJKPlayerExternalRender` 实例一份混合器（多播放器实例不共享 GL 对象）。 */
    private val blenders = WeakHashMap<Any, FrameBlender>()

    /** 装钩结论（状态行用）。 */
    @Volatile private var armed = false

    @Volatile private var note: String = "not installed"

    /** 本进程累计混合帧数（状态行用；不落盘，重进宿主归零）。 */
    @Volatile private var blended = 0L

    /** 最近一次因 GL 错误停用的说明（空 = 没出错）。 */
    @Volatile private var glNote: String = ""

    /**
     * 装钩入口。
     *
     * ★ **常装钩，开关在拦截器里现查**（与 `LiveRoomQnFeature` 同一口径）。
     *
     * 为什么不在装钩期判开关：`install` 发生在 `onHostReady`，此刻 `Prefs` 可能还没
     * `init`（entry-only 宿主尤其明显），读到的恒是默认值 `false` —— 那样用户把开关
     * 打开后必须重启宿主才生效，而本功能恰恰是「随手开一下看效果」的类型。
     * 代价只是关着的时候每帧多一次 `intercept` 早退（几十纳秒），可以接受。
     */
    fun install(xp: IHookBridge, cl: ClassLoader) {
        // ★ 2026-12-14：`probeExternalRender` 只用于判定「宿主是否走 IJK 外部渲染」，
        //   结论已拿到（arm=1 已在日志里出现过）。它挂在播放器每次开启外部渲染的路径上，
        //   留着纯属多一层分发。需要重新取证时放开。
        // probeExternalRender(xp, cl)

        val cls = runCatching {
            Class.forName(FxMemcPolicy.CLASS_EXTERNAL_RENDER, false, cl)
        }.getOrNull()
        if (cls == null) {
            register(FxMemcPolicy.SIG, resolved = false, armed = false, reason = CLASS_MISSING)
            register(FxMemcPolicy.SIG_RESET, resolved = false, armed = false, reason = CLASS_MISSING)
            note = CLASS_MISSING
            return
        }
        val draw = runCatching {

        // ★ 先判宿主渲染线程模式：Choreographer 模式（EXTERNAL_RENDER_TYPE == 1）下
        //   宿主本来每个 vsync 都重画一次；我们再插就是 3 次 / 2 vsync，BufferQueue 会堵，
        //   表现是掉帧而不是更顺。只在 NORMAL 模式（默认 0）启用。
        val renderType = runCatching {
            val f = Class.forName(
                "tv.danmaku.ijk.media.player.render.IjkExternalRenderThread", false, cl,
            ).getField("EXTERNAL_RENDER_TYPE")
            f.isAccessible = true
            f.getInt(null)
        }.getOrDefault(0)
        if (renderType == 1) {
            register(FxMemcPolicy.SIG, resolved = true, armed = false, reason = RENDER_MODE_UNSUPPORTED)
            register(FxMemcPolicy.SIG_RESET, resolved = true, armed = false, reason = RENDER_MODE_UNSUPPORTED)
            note = RENDER_MODE_UNSUPPORTED
            Logger.i(FxMemcPolicy.LOG_TAG, "install skipped: $note")
            return
        }
            cls.declaredMethods.firstOrNull {
                it.name == FxMemcPolicy.METHOD_DRAW_FRAME &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Long::class.javaPrimitiveType
            }?.apply { isAccessible = true }
        }.getOrNull()
        if (draw == null) {
            register(FxMemcPolicy.SIG, resolved = false, armed = false, reason = METHOD_MISSING)
            register(FxMemcPolicy.SIG_RESET, resolved = false, armed = false, reason = METHOD_MISSING)
            note = METHOD_MISSING
            return
        }
        val drawFailure = runCatching {
            xp.hook(draw)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, FxMemcPolicy.SITE, FxMemcPolicy.SIG))
                .intercept { chain -> onDrawFrame(chain) }
        }.exceptionOrNull()
        val drawArmed = drawFailure == null
        register(
            FxMemcPolicy.SIG,
            resolved = true,
            armed = drawArmed,
            reason = if (drawArmed) {
                "armed on ${FxMemcPolicy.CLASS_EXTERNAL_RENDER}#drawFrame(I,J)Z (post-proceed blend)"
            } else {
                "hook() failed: ${drawFailure?.javaClass?.simpleName}"
            },
        )

        // site231：Surface 销毁时释放 GL 对象 —— 必须挂，否则旋转/切后台会漏纹理。
        val reset = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == FxMemcPolicy.METHOD_ON_SURFACE_DESTROYED && it.parameterCount == 0
            }?.apply { isAccessible = true }
        }.getOrNull()
        val resetArmed = reset != null && runCatching {
            xp.hook(reset)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, FxMemcPolicy.SITE_RESET, FxMemcPolicy.SIG_RESET))
                .intercept { chain ->
                    val self = chain.thisObject
                    try {
                        chain.proceed()
                    } finally {
                        // 宿主在 onSurfaceDestroyed 里会销毁自己的 GL 资源；
                        // 我们的上下文此刻仍是 current，跟着释放才是对的顺序。
                        if (self != null) runCatching {
                            synchronized(blenders) { blenders.remove(self) }?.release()
                        }
                    }
                }
        }.exceptionOrNull() == null

        register(
            FxMemcPolicy.SIG_RESET,
            resolved = reset != null,
            armed = resetArmed,
            reason = when {
                reset == null -> "onSurfaceDestroyed()V not found"
                resetArmed -> "armed on onSurfaceDestroyed()V (release blender)"
                else -> "hook() failed"
            },
        )

        armed = drawArmed
        note = when {
            drawArmed && resetArmed -> "armed (drawFrame + onSurfaceDestroyed)"
            drawArmed -> "armed on drawFrame only (surface reset missing)"
            else -> "drawFrame hook failed"
        }
        Logger.i(FxMemcPolicy.LOG_TAG, "install: $note")
        Logger.i(FxMemcPolicy.LOG_TAG, HookRegistry.reportOf(F))
    }

    /**
     * 每帧一次的拦截器。
     *
     * `chain.proceed()` **先**跑完（宿主出画），之后我们才读画面；
     * 整个混合过程包在 `runCatching` 里 —— 补帧失败绝不能让宿主播放崩掉。
     */
    private fun onDrawFrame(chain: IHookBridge.Chain): Any? {
        val result = chain.proceed()
        val first = firstCall.compareAndSet(false, true)
        if (first) {
            val on = Prefs.bool(Prefs.K_ROAM_MEMC_ON)
            Logger.i(
                FxMemcPolicy.LOG_TAG,
                "drawFrame reached (first time this process); switch=" + on +
                    " roamGate=" + RoamFeature.enabled() + " alpha=" + FxMemcPolicy.alpha() +
                    " minFps=" + FxMemcPolicy.minFps(),
            )
            // 一次性的 GL 环境信息：决定能不能用 half-float MV / GLES3 特性
            runCatching {
                val ver = android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_VERSION).orEmpty()
                val ren = android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_RENDERER).orEmpty()
                val ext = android.opengl.GLES20.glGetString(android.opengl.GLES20.GL_EXTENSIONS).orEmpty()
                val halfFloat = ext.contains("color_buffer_half_float") || ext.contains("color_buffer_float")
                Logger.i(
                    FxMemcPolicy.LOG_TAG,
                    "gl: version=$ver renderer=$ren halfFloatColorBuffer=$halfFloat",
                )
            }
        }
        if (!FxMemcPolicy.enabled()) {
            if (!offLogged) {
                offLogged = true
                Logger.i(
                    FxMemcPolicy.LOG_TAG,
                    "switch OFF at drawFrame (roam.memc.on=" + Prefs.bool(Prefs.K_ROAM_MEMC_ON) +
                        ", roamGate=" + RoamFeature.enabled() + ")",
                )
            }
            return result
        }
        // 2026-12-28：直播间里补帧会让画面左右抖动（真机 通透/老飞宇66 录屏 ±12px 跳变）→ 直播场景直接跳过，点播不受影响。
        // 2026-12-29：竖屏视频播放器（StoryVideoActivity）里补帧同样导致画面间歇抖动 → 一并跳过。
        if (LiveSceneGate.inLiveRoom() || LiveSceneGate.inStoryVideo()) return result
        val ptsUs = (chain.getArg(1) as? Long) ?: 0L
        val self = chain.thisObject ?: return result
        runCatching {
            val blender = blenderOf(self)
            val fps = blender.updateFps(ptsUs)
            val gate = FxMemcPolicy.gate(
                enabled = true,
                alpha = FxMemcPolicy.alpha(),
                srcFps = fps,
                minFps = FxMemcPolicy.minFps(),
                hdr = isHdrChain(self),
            )
            diagTick(ptsUs, fps, gate, blender, imageSizeOf(self))
            if (!gate.applying) {
                // 「还没测出帧率」只在前几帧出现，不值得每帧打日志。
                logGateOnce(gate)
                return@runCatching
            }
            val size = surfaceSizeOf(self)
            if (blender.blend(FxMemcPolicy.alpha(), size[0], size[1], FxMemcPolicy.useFlow(), ptsUs)) {
                blended = blender.insertedFrames
            }
        }.onFailure {
            Logger.w(FxMemcPolicy.LOG_TAG, "blend failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        return result
    }

    /**
     * 宿主当前窗口 Surface 的像素尺寸。
     *
     * 读 `mSurfaceSize`（`BiliSize`，由 `onSurfaceChange` 写入），拿不到再退 `mImageSize`。
     * 之所以不信 GL viewport：`drawFrame` 返回后宿主的终端渲染器可能已把 viewport 还原，
     * 实测这里读到 0x0，导致全部帧在「尺寸无效」处早退（真机 `inserted=0` 的根因）。
     */
    private fun surfaceSizeOf(self: Any): IntArray {
        for (field in SIZE_FIELDS) {
            val sz = CompatReflect.getField(self, field) ?: continue
            val w = (CompatReflect.callMethod(sz, "getWidth") as? Int) ?: 0
            val h = (CompatReflect.callMethod(sz, "getHeight") as? Int) ?: 0
            if (w > 0 && h > 0) return intArrayOf(w, h)
        }
        return intArrayOf(0, 0)
    }

    /** 源视频（解码输出）分辨率 —— 判断「有没有超分空间」的唯一依据。 */
    private fun imageSizeOf(self: Any): String {
        val sz = CompatReflect.getField(self, "mImageSize") ?: return "?"
        val w = (CompatReflect.callMethod(sz, "getWidth") as? Int) ?: 0
        val h = (CompatReflect.callMethod(sz, "getHeight") as? Int) ?: 0
        return if (w > 0 && h > 0) w.toString() + "x" + h else "?"
    }

    private fun blenderOf(self: Any): FrameBlender = synchronized(blenders) {
        blenders.getOrPut(self) { FrameBlender() }
    }

    /**
     * 宿主这条链当前是否在跑 HDR 映射。
     *
     * `BiliOESRetrieval` 上的三个布尔（`isHDRRender` / `isDolbyHDR` / `isHdrVivid`）
     * 任一为真就跳过 —— HDR 帧做 SDR 域的 alpha 混合会掉亮度、偏色，
     * 而且宿主的 tone map 是在混合**之后**的终端渲染器里做的，我们插在中间采样会读到非线性值。
     */
    private fun isHdrChain(self: Any): Boolean {
        // 播放器自身的杜比标记（宿主 drawFrame 里就读它决定 initDolbyHDR）。
        if (CompatReflect.getField(self, "mDolbyModel") == true) return true
        val retrieval = CompatReflect.getField(self, FxMemcPolicy.FIELD_OES_RETRIEVAL) ?: return false
        var readable = 0
        for (name in HDR_FLAGS) {
            val v = CompatReflect.getField(retrieval, name) ?: continue
            readable++
            if (v == true) return true
        }
        if (readable == 0 && !hdrNoteLogged) {
            // 三个字段一个都读不到 ⇒ 宿主把 BiliOESRetrieval 的字段名换了（R8）。
            // 无法判断 HDR 时按 SDR 处理（常见情况），但必须留一条日志，
            // 否则「HDR 片源偏色」会被当成玄学。
            hdrNoteLogged = true
            Logger.w(FxMemcPolicy.LOG_TAG, "hdr flags unreadable; treat as SDR")
        }
        return false
    }

    /** 同一闸门原因只记一次，避免 30fps 刷屏。 */
    private val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 每 120 帧打一条诊断：钩子在跑、帧率多少、闸门结论是什么。
     *
     * 没有这条的话，真机上「没生效」完全无迹可循 —— 分不清是 drawFrame 没被调用、
     * 还是闸门全跳过。120 帧 ≈ 30fps 下 4 秒一条，不刷屏。
     */
    private fun diagTick(ptsUs: Long, fps: Float, gate: FxMemcPolicy.Gate, blender: FrameBlender, img: String) {
        diagCounter++
        if (diagCounter % 120 != 1) return
        Logger.i(
            FxMemcPolicy.LOG_TAG,
            "diag #" + diagCounter + " pts=" + ptsUs + "us fps=" + ((fps * 10).toInt() / 10f) +
                " gate=" + gate.text + " img=" + img + " inserted(total)=" + blended + " " + blender.diag() +
                " glNote=" + glNote.ifEmpty { "none" },
        )
    }

    private fun logGateOnce(gate: FxMemcPolicy.Gate) {
        if (logged.add(gate.name)) {
            Logger.i(FxMemcPolicy.LOG_TAG, "gate: ${gate.text} (只记一次)")
        }
    }

    /** 光流初始化失败只报一次（含具体哪一步失败，见 [FrameBlender.diag]）。 */
    internal fun noteFlowFailure(note: String) {
        if (flowNoteLogged.compareAndSet(false, true)) {
            Logger.w(FxMemcPolicy.LOG_TAG, "flow init failed: $note; 本 Surface 退回帧混合")
        }
    }

    private val flowNoteLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /** GL 错误只报一次（[FrameBlender] 会自行停用）。 */
    internal fun noteGlError(err: Int) {
        val text = "0x" + Integer.toHexString(err)
        if (glNote.isEmpty()) {
            glNote = text
            Logger.w(FxMemcPolicy.LOG_TAG, "gl error $text; blender disabled for this surface")
        }
    }

    /** 设置页状态行：装没装上、补了多少帧、为什么停 —— 一次说清。 */
    fun statusLine(): String {
        if (!FxMemcPolicy.enabled()) return "未开启"
        val base = if (armed) {
            "$note · 已补 $blended 帧"
        } else {
            "未装钩：$note"
        }
        return if (glNote.isEmpty()) base else "$base · GL 错误 $glNote（本 Surface 已停用）"
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val site = if (sig == FxMemcPolicy.SIG_RESET) FxMemcPolicy.SITE_RESET else FxMemcPolicy.SITE
        HookRegistry.register(F, site, sig, resolved, armed, reason)
    }

    /**
     * site232 探针：宿主是否真的开启了 IJK 外部渲染。
     *
     * 只打日志，不做任何改写。返回 void，异常全吞（不能让探针影响播放）。
     */
    private fun probeExternalRender(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(FxMemcPolicy.CLASS_IJK_PLAYER, false, cl) }.getOrNull()
        if (cls == null) {
            registerProbe(resolved = false, armed = false, reason = "IjkMediaPlayer not found")
            return
        }
        val m = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == FxMemcPolicy.METHOD_ENABLE_EXTERNAL_RENDER && it.parameterCount == 0
            }?.apply { isAccessible = true }
        }.getOrNull()
        if (m == null) {
            registerProbe(resolved = false, armed = false, reason = "enableExternalRender()V not found")
            return
        }
        val err = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, FxMemcPolicy.SITE_PROBE, FxMemcPolicy.SIG_PROBE))
                .intercept { chain ->
                    if (probeLogged.compareAndSet(false, true)) {
                        Logger.i(FxMemcPolicy.LOG_TAG, "probe: host called enableExternalRender() -> external render chain IS used")
                    }
                    chain.proceed()
                }
        }.exceptionOrNull()
        registerProbe(
            resolved = true,
            armed = err == null,
            reason = if (err == null) "armed on IjkMediaPlayer#enableExternalRender()V" else "hook() failed",
        )
    }

    private fun registerProbe(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, FxMemcPolicy.SITE_PROBE, FxMemcPolicy.SIG_PROBE, resolved, armed, reason)
    }

    /** 探针只打一次日志（AtomicBoolean：钩子回调可能来自多个渲染线程）。 */
    private val probeLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /** drawFrame 首次被调用的标记（用来区分「钩子没被调用」与「开关没生效」）。 */
    private val firstCall = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 窗口 Surface 尺寸字段（按优先级）。 */
    private val SIZE_FIELDS = arrayOf("mSurfaceSize", "mImageSize")

    private val HDR_FLAGS = arrayOf("isHDRRender", "isDolbyHDR", "isHdrVivid")

    @Volatile private var hdrNoteLogged = false

    /** drawFrame 被调用但开关关着 —— 只记一次，用来区分「钩子没被调用」与「开关没读到」。 */
    @Volatile private var offLogged = false

    /** 每 N 帧打一条诊断（确认钩子在跑、帧率估计是否正常）。 */
    private var diagCounter = 0
}
