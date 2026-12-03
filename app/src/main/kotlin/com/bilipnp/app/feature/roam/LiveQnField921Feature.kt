package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「默认原画」的最终落点（2026-12-03）：`LiveRoomApiHandler$loadRoomPlayInfo$5` 的 `$qn` 字段。
 *
 * 真机反编译实证（`_scratch/jadx-livepanel/LoadRoomPlayInfo5.java`）：
 * - `LiveRoomApiHandler#loadRoomPlayInfo` 里 `new LiveRoomApiHandler$loadRoomPlayInfo$5(this, 0, ...)`，
 *   第二个参数就是 qn，**硬编码 0**；
 * - lambda 把它存进 `final /* synthetic */ int $qn`，`invokeSuspend` 里用它构造 `getRoomPlayInfo` 请求。
 *
 * 所以在 `invokeSuspend` 入口把 `$qn` 改成 10000，请求就带原画档。
 * 字段是 Kotlin 合成 final，ART 上反射写入失败时只记日志、不影响播放。
 */
internal object LiveQnField921Feature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 216
    private const val SIG = "roam.live_max_qn(loadRoomPlayInfo lambda qn)"
    private const val LAMBDA =
        "com.bilibili.bililive.room.ui.roomv3.liveflow.api.LiveRoomApiHandler\$loadRoomPlayInfo\$5"
    private const val TARGET_QN = 10000

    private val logged = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun on(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_LIVE_MAX_QN, false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(LAMBDA, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "loadRoomPlayInfo lambda not found")
            return
        }
        val field = runCatching {
            cls.getDeclaredField("\$qn").apply { isAccessible = true }
        }.getOrNull()
        if (field == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "\$qn field not found")
            return
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == "invokeSuspend" && it.parameterCount == 1
        }
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "invokeSuspend not found")
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    if (on()) {
                        val old = runCatching { field.getInt(chain.thisObject) }.getOrDefault(-1)
                        val ok = runCatching { field.setInt(chain.thisObject, TARGET_QN) }.isSuccess
                        if (logged.compareAndSet(false, true)) {
                            Logger.i("roam", "live_qn_field921 hit old=$old set=$ok")
                        }
                    }
                    chain.proceed()
                }
            true
        }.getOrElse {
            Logger.d("roam", "live_qn_field921 arm failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "loadRoomPlayInfo \$qn forced to $TARGET_QN (toggle checked at intercept)"
            else "hook() rejected",
        )
        Logger.i("roam", "live_qn_field921 armed=$armed")
    }
}
