package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 清单行 235「强制旧版直播间样式」的装钩层（site 51）。
 *
 * 钩 `Lcom/bilibili/bililive/tec/kvfactory/a;->y(Ljava/lang/String;)Ljava/lang/String;`
 * 的**后置**：只有入参是 `live_new_room_setting` 且宿主真的返回了非空结果时，
 * 才用 [LiveRoomLegacyPolicy.rewrite] 改写 JSON 里的 `all_new_room_enable`。
 *
 * 三条口径：
 * 1. 改写失败/无需改写一律返回宿主原值（fail-soft，最多是样式没变）；
 * 2. 只改这一个键的结果，其它 KV 一律不碰；
 * 3. `y` 是 public 实例方法（file_id=16 有实体，18 opcodes），仍按项目惯例先 `isAccessible = true`。
 */
internal object LiveRoomLegacyFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val GATE_OFF = "master/roam feature off or 强制旧版直播间样式关"
    private const val CLASS_MISSING = "com.bilibili.bililive.tec.kvfactory.a not found"
    private const val METHOD_MISSING = "kvfactory.a#y(String)String not found"

    internal fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_REVERT_LIVE_ROOM_FEED)

    internal fun summary(): String = LiveRoomLegacyPolicy.describe(enabled())

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = LiveRoomLegacyPolicy.SIG
        if (!enabled()) {
            register(sig, false, false, GATE_OFF)
            return
        }
        val hostClass = runCatching { Class.forName(LiveRoomLegacyPolicy.HOST_CLASS, false, cl) }.getOrNull()
        if (hostClass == null) {
            register(sig, false, false, CLASS_MISSING)
            return
        }
        val method = hostClass.declaredMethods.firstOrNull {
            it.name == LiveRoomLegacyPolicy.METHOD_GET_STRING &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java &&
                it.returnType == String::class.java
        }
        if (method == null) {
            register(sig, false, false, METHOD_MISSING)
            return
        }
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, LiveRoomLegacyPolicy.SITE, sig))
                .intercept { chain ->
                    val result = chain.proceed()
                    if (!LiveRoomLegacyPolicy.shouldHandle(chain.getArg(0) as? String)) {
                        return@intercept result
                    }
                    val rewritten = runCatching {
                        LiveRoomLegacyPolicy.rewrite(result as? String)
                    }.getOrNull()
                    if (rewritten == null) {
                        result
                    } else {
                        Logger.i("roam", "live room legacy style: ${LiveRoomLegacyPolicy.JSON_KEY} rewritten")
                        rewritten
                    }
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            sig, true, armed,
            if (armed) {
                "armed on ${LiveRoomLegacyPolicy.HOST_CLASS}#${LiveRoomLegacyPolicy.METHOD_GET_STRING}(String)String"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, LiveRoomLegacyPolicy.SITE, sig, resolved, armed, reason)
    }
}
