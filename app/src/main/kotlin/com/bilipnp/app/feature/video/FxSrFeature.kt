package com.bilipnp.app.feature.video

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.RoamFeature
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/**
 * 视频超分的运行期半边（site240 / site241）。
 *
 * ## 钩点
 *
 * 与补帧同一个锚点：`IJKPlayerExternalRender.drawFrame(I,J)Z`，都在
 * `chain.proceed()` **之后**读窗口帧缓冲 —— 此刻宿主已经把 1080p 的解码帧
 * 双线性放大到了屏幕尺寸，画质已经定了；我们做的是「重新采样 + 锐化」的补救。
 *
 * 两个功能可以同时开：补帧负责多出一帧，超分负责把每一帧重新采样。
 * 谁后装谁在外层，跑的是同一块窗口缓冲，互不破坏（都会先快照再重画）。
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

    fun install(xp: XposedInterface, cl: ClassLoader) {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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

    private fun onDrawFrame(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        if (firstCall.compareAndSet(false, true)) {
            Logger.i(
                SrPolicy.LOG_TAG,
                "drawFrame reached (first time this process); switch=" + Prefs.bool(Prefs.K_ROAM_SR_ON) +
                    " roamGate=" + RoamFeature.enabled() + " target=" + SrPolicy.target(),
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
        val self = chain.thisObject ?: return result
        runCatching {
            val size = surfaceSizeOf(self)
            val gate = SrPolicy.gate(true, isHdrChain(self), size[0], size[1])
            if (!gate.applying) {
                logOnce(gate)
                return@runCatching
            }
            val renderer = rendererOf(self)
            val target = SrPolicy.resolveTarget(SrPolicy.target(), size[0], size[1])
            if (renderer.draw(size[0], size[1], target)) {
                frames = renderer.frames
            }
            diagTick(size, target, renderer)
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

    private fun isHdrChain(self: Any): Boolean {
        if (CompatReflect.getField(self, "mDolbyModel") == true) return true
        val retrieval = CompatReflect.getField(self, SrPolicy.FIELD_OES_RETRIEVAL) ?: return false
        for (name in HDR_FLAGS) {
            if (CompatReflect.getField(retrieval, name) == true) return true
        }
        return false
    }

    private fun diagTick(size: IntArray, target: IntArray?, renderer: SrRenderer) {
        diagCounter++
        if (diagCounter % 120 != 1) return
        Logger.i(
            SrPolicy.LOG_TAG,
            "diag #" + diagCounter + " surface=" + size[0] + "x" + size[1] +
                " target=" + (target?.let { it[0].toString() + "x" + it[1] } ?: "native") +
                " frames=" + frames + " " + renderer.diag() +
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
}
