package com.bilipnp.app.feature.video

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.RoamFeature
import com.bilipnp.app.core.hook.IHookBridge
import java.util.WeakHashMap

/**
 * 视频超分的运行期半边（site240 / site241）。
 *
 * ## 钩点（2026-12-21 挂点前移）
 *
 * `IJKPlayerExternalRender.drawFrame(I,J)Z`：宿主在方法里只把 OES 纹理登记到
 * `mInputOESFramebuffer` 再 `newFrameReady` 驱动滤镜链（IJKPlayerExternalRender.java:286-307），
 * 真正的放大发生在随后的滤镜链/终端渲染里。所以现在：
 *   1. `chain.proceed()` **之前**：把入参 OES 纹理按源分辨率（`mImageSize`）抓进 SrRenderer；
 *   2. `chain.proceed()`：宿主照常画它自己的（双线性放大后的）画面；
 *   3. 用抓到的**源分辨率帧**做 Lanczos2 + 自适应锐化重采样到窗口（覆盖宿主成品）。
 * 源帧与输出宽高比不一致（旋转/裁剪/竖屏）或 OES 抓取失败时，自动退回旧的「窗口快照」路径。
 *
 * 两个功能可以同时开：补帧在外层（后装），它快照到的窗口帧就是超分后的帧。
 *
 * ## 失败面
 *
 * 锚点缺失 / shader 编译失败 / FBO 不完整 ⇒ 记 `MISSED` 或 `broken`，
 * **窗口里还是宿主画好的原图**，绝不会因为超分失败而黑屏。
 */
internal object FxSrFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val CLASS_MISSING = "IJKPlayerExternalRender not found in host"
    private const val METHOD_MISSING = "drawFrame(I,J)Z not found"

    private val renderers = WeakHashMap<Any, SrRenderer>()

    @Volatile private var armed = false
    @Volatile private var note: String = "not installed"
    @Volatile private var frames = 0L
    @Volatile private var glNote: String = ""

    private val firstCall = java.util.concurrent.atomic.AtomicBoolean(false)
    private val offLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var diagCounter = 0

    fun install(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName(SrPolicy.CLASS_EXTERNAL_RENDER, false, cl)
        }.getOrNull()
        if (cls == null) {
            register(SrPolicy.SIG, SrPolicy.SITE, resolved = false, armed = false, reason = CLASS_MISSING)
            register(SrPolicy.SIG_RESET, SrPolicy.SITE_RESET, resolved = false, armed = false, reason = CLASS_MISSING)
            note = CLASS_MISSING
            return
        }
        val draw = runCatching {
            cls.declaredMethods.firstOrNull {
                it.name == SrPolicy.METHOD_DRAW_FRAME &&
                    it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Long::class.javaPrimitiveType
            }?.apply { isAccessible = true }
        }.getOrNull()
        if (draw == null) {
            register(SrPolicy.SIG, SrPolicy.SITE, resolved = false, armed = false, reason = METHOD_MISSING)
            register(SrPolicy.SIG_RESET, SrPolicy.SITE_RESET, resolved = false, armed = false, reason = METHOD_MISSING)
            note = METHOD_MISSING
            return
        }
        val fail = runCatching {
            xp.hook(draw)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SrPolicy.SITE, SrPolicy.SIG))
                .intercept { chain -> onDrawFrame(chain) }
        }.exceptionOrNull()
        armed = fail == null
        register(
            SrPolicy.SIG, SrPolicy.SITE,
            resolved = true, armed = armed,
            reason = if (armed) {
                "armed on ${SrPolicy.CLASS_EXTERNAL_RENDER}#drawFrame(I,J)Z (post-proceed resample)"
            } else {
                "hook() failed: ${fail?.javaClass?.simpleName}"
            },
        )

        // Surface 销毁时释放 GL 对象
        val reset = runCatching {
            cls.declaredMethods.firstOrNull { it.name == "onSurfaceDestroyed" && it.parameterCount == 0 }
                ?.apply { isAccessible = true }
        }.getOrNull()
        val resetArmed = reset != null && runCatching {
            xp.hook(reset)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SrPolicy.SITE_RESET, SrPolicy.SIG_RESET))
                .intercept { chain ->
                    val self = chain.thisObject
                    try {
                        chain.proceed()
                    } finally {
                        if (self != null) runCatching {
                            synchronized(renderers) { renderers.remove(self) }?.release()
                        }
                    }
                }
        }.exceptionOrNull() == null
        register(
            SrPolicy.SIG_RESET, SrPolicy.SITE_RESET,
            resolved = reset != null, armed = resetArmed,
            reason = when {
                reset == null -> "onSurfaceDestroyed()V not found"
                resetArmed -> "armed on onSurfaceDestroyed()V (release sr renderer)"
                else -> "hook() failed"
            },
        )

        note = when {
            armed && resetArmed -> "armed (drawFrame + onSurfaceDestroyed)"
            armed -> "armed on drawFrame only"
            else -> "drawFrame hook failed"
        }
        Logger.i(SrPolicy.LOG_TAG, "install: $note")
    }

    private fun onDrawFrame(chain: IHookBridge.Chain): Any? {
        val self = chain.thisObject
        // 2026-12-28：直播间里超分会让画面左右抖动 → 直播场景直接跳过，点播不受影响。
        // 2026-12-29：竖屏视频播放器（StoryVideoActivity）里超分按裁剪后的 mDisplayRect 重画会把
        //   画面横向压扁（rect 比窗口宽，如 -38,125,1479,2821 → 1517 宽被画进 1440）→ 同样跳过。
        if (SrPolicy.enabled() && (LiveSceneGate.inLiveRoom() || LiveSceneGate.inStoryVideo())) return chain.proceed()
        // ★ 2026-12-21：超分挂点前移 —— 宿主 drawFrame 只是把 OES 纹理登记到 mInputOESFramebuffer
        //   再 newFrameReady 驱动滤镜链（IJKPlayerExternalRender.java:286-307）。在 proceed 之前
        //   把源分辨率 OES 纹理抓进 SrRenderer，proceed 之后再从源帧重采样到窗口，
        //   不再对宿主已双线性放大的成品做补救。
        var captured = false
        // ★ 2026-12-21：宿主自己开了画质增强/模糊/多渲染时，不要走「源帧直出」——
        //   我们的源帧路径是把抓到的解码帧直接重画到视频矩形，会**覆盖**宿主滤镜链
        //   （BiliEnhanceFilter / BiliGaussianFilter / BiliMultiRenderFilter）的成品。
        //   这种情况下退回窗口快照路径（对宿主成品做重采样），画质增强仍然生效。
        val hostFilters = self != null && hasHostFilters(self)
        val renderer: SrRenderer? = if (self != null && SrPolicy.enabled() && !isHdrChain(self)) {
            runCatching {
                val texId = (chain.getArg(0) as? Int) ?: 0
                val img = imageSizeOf(self)
                if (texId > 0 && img[0] > 0 && img[1] > 0) {
                    val r = rendererOf(self)
                    if (hostFilters) {
                        if (hostFiltersLogged.compareAndSet(false, true)) {
                            Logger.i(
                                SrPolicy.LOG_TAG,
                                "host enhancement filters active; sr falls back to window snapshot " +
                                    "(source-frame path would override host processing)",
                            )
                        }
                    } else {
                        captured = r.captureOes(texId, img[0], img[1])
                    }
                    r
                } else {
                    null
                }
            }.onFailure {
                Logger.w(SrPolicy.LOG_TAG, "sr capture failed: ${it.javaClass.simpleName}")
                null
            }.getOrNull()
        } else {
            null
        }
        val result = chain.proceed()
        if (firstCall.compareAndSet(false, true)) {
            Logger.i(
                SrPolicy.LOG_TAG,
                "drawFrame reached (first time this process); switch=" + Prefs.bool(Prefs.K_ROAM_SR_ON) +
                    " roamGate=" + RoamFeature.enabled() + " target=" + SrPolicy.target() +
                    " srcCapture=" + captured,
            )
        }
        if (!SrPolicy.enabled()) {
            if (offLogged.compareAndSet(false, true)) {
                Logger.i(
                    SrPolicy.LOG_TAG,
                    "switch OFF at drawFrame (roam.sr.on=" + Prefs.bool(Prefs.K_ROAM_SR_ON) +
                        ", roamGate=" + RoamFeature.enabled() + ")",
                )
            }
            return result
        }
        if (self == null) return result
        runCatching {
            val size = surfaceSizeOf(self)
            val gate = SrPolicy.gate(true, isHdrChain(self), size[0], size[1])
            if (!gate.applying) {
                logOnce(gate)
                return@runCatching
            }
            val r = renderer ?: rendererOf(self)
            val rect = runCatching {
                CompatReflect.getField(self, "mDisplayRect") as? android.graphics.Rect
            }.getOrNull()
            // ★ 2026-12-21：目标分辨率按**实际视频矩形**（mDisplayRect，竖屏是 1440x810）算，
            //   不能用 mSurfaceSize（整窗 1440x2910）—— 否则 4K 档会算出 1900x3840 的竖屏中间缓冲，
            //   把 16:9 源帧画进去再降回 1440x810 会挤压变形，还白跑一个 7.3MP 的 pass。
            val outW = rect?.width()?.takeIf { it > 0 } ?: size[0]
            val outH = rect?.height()?.takeIf { it > 0 } ?: size[1]
            val target = SrPolicy.resolveTarget(SrPolicy.target(), outW, outH)
            // 源帧直出（OES 抓取失败/无源帧时自动退回窗口快照路径）；目标区域用宿主的 mDisplayRect
            var ok = false
            if (captured) ok = r.draw(size[0], size[1], target, fromSource = true, destRect = rect)
            if (!ok) ok = r.draw(size[0], size[1], target)
            if (ok) frames = r.frames
            diagTick(size, target, r, rect)
        }.onFailure {
            Logger.w(SrPolicy.LOG_TAG, "sr failed: ${it.javaClass.simpleName}: ${it.message}")
        }
        return result
    }

    private fun rendererOf(self: Any): SrRenderer = synchronized(renderers) {
        renderers.getOrPut(self) { SrRenderer() }
    }

    /** 窗口 Surface 尺寸：优先 `mSurfaceSize`，退 `mImageSize`（同补帧的教训）。 */
    private fun surfaceSizeOf(self: Any): IntArray {
        for (field in arrayOf("mSurfaceSize", "mImageSize")) {
            val sz = CompatReflect.getField(self, field) ?: continue
            val w = (CompatReflect.callMethod(sz, "getWidth") as? Int) ?: 0
            val h = (CompatReflect.callMethod(sz, "getHeight") as? Int) ?: 0
            if (w > 0 && h > 0) return intArrayOf(w, h)
        }
        return intArrayOf(0, 0)
    }

    /** 解码帧（源）分辨率：`mImageSize`（宿主 onImageSizeChange 写入）。 */
    private fun imageSizeOf(self: Any): IntArray {
        val sz = CompatReflect.getField(self, "mImageSize") ?: return intArrayOf(0, 0)
        val w = (CompatReflect.callMethod(sz, "getWidth") as? Int) ?: 0
        val h = (CompatReflect.callMethod(sz, "getHeight") as? Int) ?: 0
        return if (w > 0 && h > 0) intArrayOf(w, h) else intArrayOf(0, 0)
    }

    /**
     * 宿主是否在自己的滤镜链里做了画面处理（画质增强 / 模糊 / 多渲染）。
     * 命中时源帧直出会覆盖宿主成品，因此退回窗口快照路径。
     */
    private fun hasHostFilters(self: Any): Boolean {
        if (CompatReflect.getField(self, "mEnableEnhance") == true) return true
        for (name in HOST_FILTER_FIELDS) {
            if (CompatReflect.getField(self, name) != null) return true
        }
        return false
    }

    private fun isHdrChain(self: Any): Boolean {
        if (CompatReflect.getField(self, "mDolbyModel") == true) return true
        val retrieval = CompatReflect.getField(self, SrPolicy.FIELD_OES_RETRIEVAL) ?: return false
        for (name in HDR_FLAGS) {
            if (CompatReflect.getField(retrieval, name) == true) return true
        }
        return false
    }

    private fun diagTick(size: IntArray, target: IntArray?, renderer: SrRenderer, rect: android.graphics.Rect?) {
        diagCounter++
        if (diagCounter % 120 != 1) return
        Logger.i(
            SrPolicy.LOG_TAG,
            "diag #" + diagCounter + " surface=" + size[0] + "x" + size[1] +
                " target=" + (target?.let { it[0].toString() + "x" + it[1] } ?: "native") +
                " frames=" + frames + " rect=" + (rect?.let { it.left.toString() + "," + it.top + "," + it.right + "," + it.bottom } ?: "none") +
                " " + renderer.diag() +
                " glNote=" + glNote.ifEmpty { "none" },
        )
    }

    private fun logOnce(gate: SrPolicy.Gate) {
        if (logged.add(gate.name)) {
            Logger.i(SrPolicy.LOG_TAG, "gate: ${gate.text} (只记一次)")
        }
    }

    internal fun noteGlError(err: Int) {
        val text = "0x" + Integer.toHexString(err)
        if (glNote.isEmpty()) {
            glNote = text
            Logger.w(SrPolicy.LOG_TAG, "gl error $text; sr renderer disabled for this surface")
        }
    }

    fun statusLine(): String {
        if (!SrPolicy.enabled()) return "未开启"
        val base = if (armed) "$note · 已处理 $frames 帧" else "未装钩：$note"
        return if (glNote.isEmpty()) base else "$base · GL 错误 $glNote（本 Surface 已停用）"
    }

    private fun register(sig: String, site: Int, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, site, sig, resolved, armed, reason)
    }

    private val HDR_FLAGS = arrayOf("isHDRRender", "isDolbyHDR", "isHdrVivid")

    /** 宿主滤镜链字段（任一非 null = 宿主在画面处理，源帧直出会覆盖它）。 */
    private val HOST_FILTER_FIELDS = arrayOf(
        "mBlurFilter", "mEnhanceFilter", "mMultiRenderFilter",
    )

    private val hostFiltersLogged = java.util.concurrent.atomic.AtomicBoolean(false)
}
