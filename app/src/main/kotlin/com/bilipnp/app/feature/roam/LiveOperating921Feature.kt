package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 直播间「运营位」按**位置**净化（2026-12-02 用户澄清：右上角小卡片/右下角大卡片可能显示别的活动）。
 *
 * 9.21 的运营位由 `LiveRoomOperationContainer#j(Tag, List)` 接收每个槽位的内容：
 * - `CARD_TAG`：右下角大卡片；
 * - `PENDANT_TAG`：右上角小挂件/小卡片；
 * - `NORMAL_TAG`：普通横幅（红包等常在这里）。
 *
 * 用户勾选对应 token 时，直接把该 Tag 的列表换成空表 —— 不依赖具体活动名，
 * 因此「星座王 / 星耀赛 / 红包 / 礼物星球」换成别的活动也照样清掉。
 */
internal object LiveOperating921Feature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 213
    private const val SIG = "roam.live_operating(9.21 slot filter)"
    private const val CONTAINER =
        "com.bilibili.bililive.room.ui.roomv3.operating4.ui.LiveRoomOperationContainer"

    private fun on(): Boolean = Prefs.bool(Prefs.K_MASTER)

    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(CONTAINER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$CONTAINER not found")
            return
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == "j" && it.parameterCount == 2 &&
                it.parameterTypes[1] == java.util.List::class.java
        }
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "LiveRoomOperationContainer#j not found")
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    if (!on()) return@intercept chain.proceed()
                    val tag = (chain.getArg(0) as? Enum<*>)?.name.orEmpty()
                    val size = (chain.getArg(1) as? List<*>)?.size ?: -1
                    if (size > 0 && seen.add("$tag:$size")) {
                        Logger.i("roam", "live_operating921 call tag=$tag size=$size")
                    }
                    val picked = LivePurifyPolicy.current()
                    val drop = when (tag) {
                        "CARD_TAG" -> LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_ACTIVITY_CARD)
                        "PENDANT_TAG" ->
                            LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_ACTIVITY_CARD) ||
                                LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_RED_PACKET) ||
                                LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_GIFT_PLANET)
                        "NORMAL_TAG" -> LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_RED_PACKET)
                        else -> false
                    }
                    if (drop) {
                        chain.proceed(arrayOf(chain.getArg(0), emptyList<Any?>()))
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse {
            Logger.d("roam", "live_operating921 arm failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "operating slots filtered by tag (CARD/PENDANT/NORMAL); toggles checked at intercept"
            else "hook() rejected",
        )
        Logger.i("roam", "live_operating921 armed=$armed")
    }
}
