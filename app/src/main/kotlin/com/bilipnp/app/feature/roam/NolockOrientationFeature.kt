package com.bilipnp.app.feature.roam

import android.os.Handler
import android.os.Looper
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference

/**
 * 「不锁定屏幕旋转方向」装钩层（批次19，site 107 + 108）。
 *
 * 两个钩：
 * 1. site 108 `VideoDetailsActivity#onResume` —— 只做**实例追踪**（弱引用），不动行为；
 * 2. site 107 `PlayURLMoss#playView` —— 响应侧读 `dashVideo` 宽高，主线程写 `requestedOrientation`。
 *
 * 为什么不用「hook 播放器里某个 Activity 栈 API」：宿主栈不可控且上游那套要靠 patcher 维护，
 * 直接钩详情页生命周期最小、失败也只影响本功能（弱引用为空 = 什么都不做）。
 */
internal object NolockOrientationFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val GATE_OFF = "开关关闭或总闸关闭（未装钩）"

    /** 站点号 → ARMED/MISSED/DUP，装完打一行短状态（`HookRegistry.report()` 太长会被 Logger 脱敏）。 */
    private val statuses = linkedMapOf<Int, String>()

    private var activityRef: WeakReference<Any>? = null
    private val main = Handler(Looper.getMainLooper())

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(NolockOrientationPolicy.KEY)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        val on = enabled()
        armActivityTrack(xp, cl, on)
        armPlayView(xp, cl, on)
        Logger.i(
            "roam",
            "nolock_orientation batch19: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site107 PlayURLMoss.playView, 108 UnitedBizDetailsActivity.onResume|onCreate(9.18.0)]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun armActivityTrack(xp: XposedInterface, cl: ClassLoader, on: Boolean) {
        val site = NolockOrientationPolicy.SITE_ACTIVITY
        val sig = NolockOrientationPolicy.SIG_ACTIVITY
        if (!on) {
            register(site, sig, resolved = true, armed = false, reason = GATE_OFF)
            return
        }
        val act = runCatching {
            Class.forName(NolockOrientationPolicy.ACTIVITY_CLASS, false, cl)
        }.getOrNull()
        if (act == null) {
            register(site, sig, resolved = false, armed = false, reason = "details activity not found")
            return
        }
        // ★ 9.18.0 适配（2026-11-10）：UnitedBizDetailsActivity 自有方法表无 onResume/onPause
        //   （dexsql 实测只有 onCreate/onBackPressed），故按候选链匹配：onResume()0参 优先，
        //   onCreate(Bundle)1参 兜底。追踪语义不变（进拦截器记弱引用），只是时机从"恢复前台"
        //   提前到"创建"——对实例追踪无影响（写的是同一个 WeakReference）。
        val m = NolockOrientationPolicy.ACTIVITY_TRACK_METHODS.firstNotNullOfOrNull { name ->
            act.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == if (name == "onCreate") 1 else 0
            }
        }
        if (m == null) {
            register(site, sig, resolved = true, armed = false, reason = "track method not found (onResume/onCreate)")
            return
        }
        val ok = runCatching {
            val id = HookRegistry.makeId(F, site, sig)
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val self = chain.thisObject
                        if (self != null) activityRef = WeakReference(self)
                    }
                    r
                }
            true
        }.getOrDefault(false)
        register(
            site, sig, resolved = true, armed = ok,
            reason = if (ok) "onResume tracked (weak ref)" else "hook failed",
        )
    }

    private fun armPlayView(xp: XposedInterface, cl: ClassLoader, on: Boolean) {
        val site = NolockOrientationPolicy.SITE
        val sig = NolockOrientationPolicy.SIG
        if (!on) {
            register(site, sig, resolved = true, armed = false, reason = GATE_OFF)
            return
        }
        val moss = runCatching {
            Class.forName(NolockOrientationPolicy.PLAYURL_MOSS, false, cl)
        }.getOrNull()
        if (moss == null) {
            register(site, sig, resolved = false, armed = false, reason = "PlayURLMoss not found")
            return
        }
        val m = moss.declaredMethods.firstOrNull {
            it.name == NolockOrientationPolicy.PLAY_VIEW &&
                it.parameterCount == 1 && !it.returnType.isPrimitive
        }
        if (m == null) {
            register(site, sig, resolved = true, armed = false, reason = "playView(Req) not found")
            return
        }
        val ok = runCatching {
            val id = HookRegistry.makeId(F, site, sig)
            xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                .intercept { chain ->
                    val reply = chain.proceed()
                    runCatching { applyOrientation(reply) }
                    reply
                }
            true
        }.getOrDefault(false)
        register(
            site, sig, resolved = true, armed = ok,
            reason = if (ok) "hooked playView; orientation from dashVideo w/h" else "hook failed",
        )
    }

    /**
     * 从 `PlayViewReply` 读第一个 `dashVideo` 的宽高，主线程写 `requestedOrientation`。
     * 任何一步取不到就静默返回（宁可不动，也不乱转屏）。
     */
    private fun applyOrientation(reply: Any?) {
        if (reply == null) return
        if (!enabled()) return
        if (CompatReflect.callMethod(reply, NolockOrientationPolicy.HAS_VIDEO_INFO) as? Boolean != true) return
        val info = CompatReflect.callMethod(reply, NolockOrientationPolicy.GET_VIDEO_INFO) ?: return
        val streams = CompatReflect.callMethod(info, NolockOrientationPolicy.GET_STREAM_LIST) as? List<*> ?: return
        var width = 0
        var height = 0
        for (s in streams) {
            if (s == null) continue
            if (CompatReflect.callMethod(s, NolockOrientationPolicy.HAS_DASH_VIDEO) as? Boolean != true) continue
            val dash = CompatReflect.callMethod(s, NolockOrientationPolicy.GET_DASH_VIDEO) ?: continue
            width = (CompatReflect.callMethod(dash, NolockOrientationPolicy.GET_WIDTH) as? Number)?.toInt() ?: 0
            height = (CompatReflect.callMethod(dash, NolockOrientationPolicy.GET_HEIGHT) as? Number)?.toInt() ?: 0
            break
        }
        val orientation = NolockOrientationPolicy.orientationFor(width, height) ?: return
        val ref = activityRef ?: return
        main.post {
            val act = ref.get() ?: return@post
            val done = CompatReflect.invokeVoid(act, NolockOrientationPolicy.SET_REQUESTED_ORIENTATION, orientation)
            if (done) Logger.i("roam", "nolock_orientation: ${width}x$height → requestedOrientation=$orientation")
        }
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
