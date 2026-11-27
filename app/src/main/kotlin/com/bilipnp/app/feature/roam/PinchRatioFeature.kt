package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference

/**
 * 「重定义双指缩放手势」装钩层（批次30，site 121..124）。
 *
 * 四个钩：
 * 1. site 121 捕获钩：`<player>#T0()`（读当前比例）→ 记 `chain.thisObject` 的弱引用；
 * 2. site 122 `onScaleBegin`：重置累计缩放；
 * 3. site 123 `onScale`：累乘 `detector.scaleFactor`；
 * 4. site 124 `onScaleEnd`：过阈值就写 `setAspectRatio`（铺满/适应内容）。
 *
 * 捕获不到播放器实例时**什么都不做**——宁可手势无效，也不乱改画面比例。
 */
internal object PinchRatioFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "pinch_ratio"
    private const val GATE_OFF = "开关关闭或总闸关闭（未装钩）"

    /** 站点号 → ARMED/MISSED/DUP，装完打一行短状态（`HookRegistry.report()` 太长会被 Logger 脱敏）。 */
    private val statuses = linkedMapOf<Int, String>()

    @Volatile
    private var scale = 1f

    @Volatile
    private var playerRef: WeakReference<Any>? = null

    @Volatile
    private var gate = false

    @Volatile
    private var applied = 0

    internal fun enabled(): Boolean = RoamFeature.enabled() && PinchRatioPolicy.isOn()

    fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        gate = enabled()
        armCapture(xp, cl)
        armGesture(xp, cl)
        Logger.i(
            "roam",
            "$TAG batch30: " + statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site121 player.T0, 122/123/124 GestureService\$e scale] applied=$applied",
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun armCapture(xp: XposedInterface, cl: ClassLoader) {
        val site = PinchRatioPolicy.SITE_CAPTURE
        val sig = PinchRatioPolicy.SIG_CAPTURE
        if (!gate) {
            register(site, sig, resolved = true, armed = false, reason = GATE_OFF)
            return
        }
        var resolved = false
        var armed = false
        var reason = "no player class with ${PinchRatioPolicy.M_READ_RATIO}()"
        for (name in PinchRatioPolicy.PLAYER_CLASSES) {
            val cls = runCatching { Class.forName(name, false, cl) }.getOrNull() ?: continue
            val m = cls.declaredMethods.firstOrNull {
                it.name == PinchRatioPolicy.M_READ_RATIO && it.parameterCount == 0
            } ?: continue
            resolved = true
            val ok = runCatching {
                val id = HookRegistry.makeId(F, site, sig)
                xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val self = chain.thisObject
                            if (self != null) playerRef = WeakReference(self)
                        }
                        r
                    }
                true
            }.getOrDefault(false)
            armed = ok
            reason = if (ok) "captured from $name#${PinchRatioPolicy.M_READ_RATIO}()" else "hook failed on $name"
            break
        }
        register(site, sig, resolved = resolved, armed = armed, reason = reason)
    }

    private fun armGesture(xp: XposedInterface, cl: ClassLoader) {
        val cls = if (gate) {
            runCatching { Class.forName(PinchRatioPolicy.GESTURE_CLASS, false, cl) }.getOrNull()
        } else {
            null
        }
        if (!gate) {
            for (site in intArrayOf(PinchRatioPolicy.SITE_BEGIN, PinchRatioPolicy.SITE_SCALE, PinchRatioPolicy.SITE_END)) {
                register(site, sigOf(site), resolved = true, armed = false, reason = GATE_OFF)
            }
            return
        }
        if (cls == null) {
            for (site in intArrayOf(PinchRatioPolicy.SITE_BEGIN, PinchRatioPolicy.SITE_SCALE, PinchRatioPolicy.SITE_END)) {
                register(site, sigOf(site), resolved = false, armed = false, reason = "GestureService\$e not found")
            }
            return
        }
        hookMethod(xp, cls, PinchRatioPolicy.SITE_BEGIN, PinchRatioPolicy.M_BEGIN) { chain ->
            scale = 1f
            chain.proceed()
        }
        hookMethod(xp, cls, PinchRatioPolicy.SITE_SCALE, PinchRatioPolicy.M_SCALE) { chain ->
            runCatching {
                val factor = (CompatReflect.callMethod(chain.args.getOrNull(0), "getScaleFactor") as? Number)
                    ?.toFloat() ?: 1f
                scale = PinchRatioPolicy.accumulate(scale, factor)
            }
            chain.proceed()
        }
        hookMethod(xp, cls, PinchRatioPolicy.SITE_END, PinchRatioPolicy.M_END) { chain ->
            val r = chain.proceed()
            runCatching { applyRatio() }
            r
        }
    }

    private fun hookMethod(
        xp: XposedInterface,
        cls: Class<*>,
        site: Int,
        methodName: String,
        body: (XposedInterface.Chain) -> Any?,
    ) {
        val sig = sigOf(site)
        val m = cls.declaredMethods.firstOrNull { it.name == methodName && it.parameterCount == 1 }
        if (m == null) {
            register(site, sig, resolved = true, armed = false, reason = "$methodName not found")
            return
        }
        val ok = runCatching {
            val id = HookRegistry.makeId(F, site, sig)
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain -> body(chain) }
            true
        }.getOrDefault(false)
        register(site, sig, resolved = true, armed = ok, reason = if (ok) "hooked $methodName" else "hook failed")
    }

    /** 手势结束时按累计缩放换比例；能取到的每一步失败都静默跳过。 */
    internal fun applyRatio() {
        if (!gate) return
        val target = PinchRatioPolicy.decision(scale) ?: return
        val player = playerRef?.get() ?: return
        val enumValue = enumValueOf(target) ?: return
        for (name in PinchRatioPolicy.WRITE_METHODS) {
            if (CompatReflect.invokeVoid(player, name, enumValue)) {
                applied++
                Logger.i("roam", "$TAG: scale=$scale → $target via $name")
                return
            }
        }
    }

    private fun enumValueOf(name: String): Any? = runCatching {
        val cls = Class.forName(PinchRatioPolicy.ENUM_CLASS, false, PinchRatioFeature.javaClass.classLoader)
        cls.getField(name).get(null)
    }.getOrNull()

    private fun sigOf(site: Int): String = when (site) {
        PinchRatioPolicy.SITE_BEGIN -> PinchRatioPolicy.SIG_BEGIN
        PinchRatioPolicy.SITE_SCALE -> PinchRatioPolicy.SIG_SCALE
        PinchRatioPolicy.SITE_END -> PinchRatioPolicy.SIG_END
        else -> PinchRatioPolicy.SIG_CAPTURE
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, site, sig, resolved, armed, reason)
        statuses[site] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
