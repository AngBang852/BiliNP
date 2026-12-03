package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「默认原画」（直播）—— 9.21 装钩层。
 *
 * 9.21 的 `getRoomPlayInfo` 走 `com.bilibili.live.livebase.api.a#c(...)`（suspend），
 * 参数表里有一个 `Integer`（qn）。上游在请求侧把 `qn` 抬到 `10000`（原画），
 * 这里在 `proceed` 前替换该参数；开关关闭时原样放行。
 *
 * 与 [LiveRoomQnFeature] 的分工：那个是 7.4/9.20 的 moss okhttp 钩面（9.21 MISSED），
 * 本类补 9.21 的 ktor/仓库入口；两者都装，谁命中算谁。
 */
internal object LiveQn921Feature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 207
    private const val SIG = "roam.live_max_qn(9.21 livebase.api.a#c qn=10000)"
    private const val API = "com.bilibili.live.livebase.api.a"
    private const val SERVICE = "com.bilibili.live.livebase.api.RoomApiService"
    private const val TARGET_QN = 10000

    private val logged = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun on(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_LIVE_MAX_QN, false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(API, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$API not found")
            return
        }
        var armed = 0
        for (method in cls.declaredMethods) {
            if (method.name != "c" || method.parameterCount < 15) continue
            val qnIndex = method.parameterTypes.indexOfFirst { it == Integer::class.java }
            if (qnIndex < 0) continue
            val ok = runCatching {
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG#${method.parameterCount}p"))
                    .intercept { chain ->
                        val args = chain.args.toMutableList()
                        if (logged.compareAndSet(false, true)) {
                            Logger.i(
                                "roam",
                                "live_qn921 hit ${method.parameterCount}p idx=$qnIndex on=${on()} old=${args[qnIndex]}",
                            )
                        }
                        if (!on()) return@intercept chain.proceed()
                        args[qnIndex] = TARGET_QN
                        chain.proceed(args.toTypedArray())
                    }
                true
            }.getOrElse {
                Logger.d("roam", "live_qn921 arm failed: ${it.javaClass.simpleName}")
                false
            }
            if (ok) armed++
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed > 0,
            reason = if (armed > 0) "livebase.api.a#c qn forced to $TARGET_QN ($armed overload(s)); toggle checked at intercept"
            else "livebase.api.a#c with Integer qn not found",
        )
        Logger.i("roam", "live_qn921 armed=$armed")
        armService(xp, cl)
    }

    /**
     * 9.21 的直播播放信息实际入口（ktor 接口）：`RoomApiService#getRoomPlayInfoV2`。
     *
     * 2026-12-03 真机：`livebase.api.a#c` 与 moss bridge 都没命中，直播请求走 ktor；
     * 这里直接 hook 接口方法，把 `Integer` 参数（qn）抬到 10000。找不到类/方法时只记日志，不影响其他钩子。
     */
    private fun armService(xp: XposedInterface, cl: ClassLoader) {
        val svc = runCatching { Class.forName(SERVICE, false, cl) }.getOrNull()
        if (svc == null) {
            Logger.i("roam", "live_qn921 service missing")
            return
        }
        var armed = 0
        for (m in svc.declaredMethods) {
            if (!m.name.startsWith("getRoomPlayInfo")) continue
            val idx = m.parameterTypes.indexOfFirst { it == Integer::class.java }
            Logger.i("roam", "live_qn921 svc ${m.name}/${m.parameterCount}p intIdx=$idx")
            if (idx < 0) continue
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG#svc${m.parameterCount}p"))
                    .intercept { chain ->
                        val args = chain.args.toMutableList()
                        if (logged.compareAndSet(false, true)) {
                            Logger.i("roam", "live_qn921 svc hit ${m.name} idx=$idx on=${on()} old=${args[idx]}")
                        }
                        if (!on()) return@intercept chain.proceed()
                        args[idx] = TARGET_QN
                        chain.proceed(args.toTypedArray())
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        Logger.i("roam", "live_qn921 service armed=$armed")
    }
}
