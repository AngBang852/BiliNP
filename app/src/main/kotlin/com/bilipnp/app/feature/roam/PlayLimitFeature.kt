package com.bilipnp.app.feature.roam

import io.github.libxposed.api.XposedInterface
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect

/**
 * 批次8 第八段 · A 区「解除播放限制」的**装钩半边**（site55，纯逻辑见 [PlayLimitPolicy]）。
 *
 * 钩 UGC 与 PGC 两个 `PlayURLMoss#playView(PlayViewReq)`（与 site0 空降助手、site50 UPOS 同一个方法，
 * 但 hook id 不同，libxposed 允许多钩同一方法、链式执行；本实现只改响应对象，不依赖执行顺序）。
 *
 * 拦截体：`chain.proceed()` 之后，从响应里 `getPlayConf()` 取子能力容器，对四项能力
 * `getShow()` 读一次 → 为 false 才写 `show_ = true`（用字段写，因为 `setShow(Z)V` 是 private）。
 *
 * 全链路 fail-soft：类/方法缺失、反射取不到、字段写失败 —— 只记日志，绝不动响应、绝不打断播放。
 */
internal object PlayLimitFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = PlayLimitPolicy.SITE

    private const val GATE_OFF = "gate: roam master/feature off or unlock play limit disabled"

    /** 总开关 + 本项开关都开时才装钩。 */
    fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_UNLOCK_PLAY_LIMIT)

    fun summary(): String = PlayLimitPolicy.describe(enabled())

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(PlayLimitPolicy.SIG_UGC, resolved = false, armed = false, reason = GATE_OFF)
            register(PlayLimitPolicy.SIG_PGC, resolved = false, armed = false, reason = GATE_OFF)
            return
        }

        arm(xp, cl, UposPolicy.UGC_MOSS_CLASS, UposPolicy.UGC_REQ_CLASS, PlayLimitPolicy.SIG_UGC)
        arm(xp, cl, UposPolicy.PGC_MOSS_CLASS, UposPolicy.PGC_REQ_CLASS, PlayLimitPolicy.SIG_PGC)

        Logger.i("roam", HookRegistry.report())
    }

    // ------------------------------------------------------------------ 装钩

    private fun arm(
        xp: XposedInterface,
        cl: ClassLoader,
        mossClassName: String,
        reqClassName: String,
        sig: String,
    ) {
        val moss = runCatching { Class.forName(mossClassName, false, cl) }.getOrNull()
        val req = runCatching { Class.forName(reqClassName, false, cl) }.getOrNull()
        if (moss == null || req == null) {
            register(sig, resolved = false, armed = false, reason = "class absent: $mossClassName")
            return
        }
        // 只认「单参 = PlayViewReq、有返回值」的那个 playView（异步重载返回 void，不是我们要的）。
        val method = moss.declaredMethods.firstOrNull {
            it.name == UposPolicy.METHOD_PLAY_VIEW && it.parameterCount == 1 &&
                it.parameterTypes[0] == req && it.returnType != Void.TYPE
        }
        if (method == null) {
            register(sig, resolved = false, armed = false, reason = "method absent: $mossClassName#playView")
            return
        }

        var armed = false
        var failure: Throwable? = null
        try {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, sig))
                .intercept { chain ->
                    val original = chain.proceed()
                    if (original == null) null else unlock(original)
                }
            armed = true
        } catch (t: Throwable) {
            failure = t
        }
        register(
            sig,
            resolved = true,
            armed = armed,
            reason = if (armed) {
                "armed on $mossClassName#playView (PlayAbilityConf.show_ = true)"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, sig, resolved, armed, reason)
    }

    // ------------------------------------------------------------------ 改写

    /**
     * 把四项能力的 `show_` 位置 true，返回**新造出来的**响应对象（builder 往返）。
     *
     * 为什么不是原地写字段（对抗审查 E1 的修法）：javalite 里 `getXxxConf()` 对**未设置**的字段返回
     * **进程级共享默认实例**，`setBooleanField(sharedDefault, "show_", true)` 会把「已解锁」泄漏给
     * 之后所有视频，且用户关掉开关后旧状态还在。builder 往返每次都造新对象，天然没有共享态。
     *
     * 一处都没改（或反射任何一步失败）时返回**原对象**，交给链上其它钩子继续看。
     */
    private fun unlock(reply: Any): Any? {
        val conf = CompatReflect.callMethod(reply, PlayLimitPolicy.METHOD_GET_PLAY_CONF) ?: return reply
        val pending = ArrayList<String>(PlayLimitPolicy.CONF_GETTERS.size)
        for (getter in PlayLimitPolicy.CONF_GETTERS) {
            val sub = CompatReflect.callMethod(conf, getter) ?: continue
            val hostShow = readShow(sub) ?: continue
            if (PlayLimitPolicy.shouldUnlock(enabled = true, hostShow = hostShow)) pending += getter
        }
        if (pending.isEmpty()) return reply

        val confBuilder = CompatReflect.callMethod(conf, PlayLimitPolicy.METHOD_TO_BUILDER) ?: return reply
        var touched = 0
        for (getter in pending) {
            val sub = CompatReflect.callMethod(conf, getter) ?: continue
            val subBuilder = CompatReflect.callMethod(sub, PlayLimitPolicy.METHOD_TO_BUILDER) ?: continue
            if (!CompatReflect.setBooleanField(subBuilder, PlayLimitPolicy.FIELD_SHOW, true)) continue
            val newSub = CompatReflect.callMethod(subBuilder, PlayLimitPolicy.METHOD_BUILD) ?: continue
            val setter = PlayLimitPolicy.setterOf(getter) ?: continue
            if (invokeWithParam(confBuilder, setter, sub.javaClass, newSub)) touched++
        }
        if (touched == 0) return reply

        val newConf = CompatReflect.callMethod(confBuilder, PlayLimitPolicy.METHOD_BUILD) ?: return reply
        val replyBuilder = CompatReflect.callMethod(reply, PlayLimitPolicy.METHOD_TO_BUILDER) ?: return reply
        if (!invokeWithParam(replyBuilder, PlayLimitPolicy.METHOD_SET_PLAY_CONF, conf.javaClass, newConf)) return reply
        val rebuilt = CompatReflect.callMethod(replyBuilder, PlayLimitPolicy.METHOD_BUILD) ?: return reply
        Logger.i("roam", "play limit unlocked: $touched/${PlayLimitPolicy.CONF_GETTERS.size} confs flipped (builder round-trip)")
        return rebuilt
    }

    /** 读 `CloudConf.show_`：先试 public getter，再退到字段。 */
    private fun readShow(sub: Any): Boolean? =
        (CompatReflect.callMethod(sub, PlayLimitPolicy.METHOD_GET_SHOW) as? Boolean)
            ?: (CompatReflect.getField(sub, PlayLimitPolicy.FIELD_SHOW) as? Boolean)

    /**
     * 按**参数类型**挑 setter 并调用。
     *
     * 不能用 [CompatReflect.callMethod]：`setBackgroundPlayConf` 之类在 javalite 里同时有
     * `(CloudConf)` 与 `(CloudConf$Builder)` 两个单参重载，只按「名字 + 参数个数」会挑错。
     */
    private fun invokeWithParam(target: Any, name: String, paramType: Class<*>, arg: Any): Boolean {
        var cur: Class<*>? = target.javaClass
        var guard = 0
        while (cur != null && guard++ < 12) {
            val hit = cur.declaredMethods.firstOrNull { m ->
                m.name == name && m.parameterCount == 1 && m.parameterTypes[0] == paramType
            }
            if (hit != null) {
                return runCatching {
                    hit.isAccessible = true
                    hit.invoke(target, arg)
                    true
                }.getOrDefault(false)
            }
            cur = cur.superclass
        }
        return false
    }
}
