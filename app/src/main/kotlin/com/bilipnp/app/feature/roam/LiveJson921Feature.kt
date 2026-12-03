package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 直播间信息（`BiliLiveRoomInfo`）净化 —— 9.21 装钩层（模型/服务层，不依赖 fastjson）。
 *
 * 9.21 的直播间信息可能由 Gson/kotlinx 解析，`JsonHookFeature` 的 fastjson 钩面不一定命中；
 * 这里在**服务初始化入口**（多个 `x#c(BiliLiveRoomInfo)`）里直接把字段置 null：
 *
 * - `playerWatermark` → 移除水印；
 * - `bannerInfo` → 净化浮窗 · 横幅；
 * - `dmComboInfo` → 净化浮窗 · 连击信息；
 * - `revenueGiftPendantInfo` → 净化浮窗 · 礼星挂件；
 * - `functionCard` → 净化浮窗 · 关注引导 / 心愿单。
 *
 * 常装钩、拦截器里现查 Prefs；开关关闭时不动对象。
 */
internal object LiveJson921Feature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 209
    private const val SIG = "roam.live_json(9.21 BiliLiveRoomInfo services)"
    private const val INFO = "com.bilibili.bililive.videoliveplayer.net.beans.gateway.roominfo.BiliLiveRoomInfo"

    /** 9.21 里读取这些字段的服务初始化入口（method_field_accesses 实证，二进制类名）。 */
    private val INIT_HOOKS = listOf("csd1", "dfb1", "job1", "mec1", "orb1", "p6c1")

    private val keysLogged = AtomicBoolean(false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val infoCls = runCatching { Class.forName(INFO, false, cl) }.getOrNull()
        if (infoCls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$INFO not found")
            return
        }
        var armed = 0
        for (className in INIT_HOOKS) {
            val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: continue
            val method = cls.declaredMethods.firstOrNull {
                it.name == "c" && it.parameterCount == 1 && it.parameterTypes[0] == infoCls
            } ?: continue
            val ok = runCatching {
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG#$className#c"))
                    .intercept { chain ->
                        runCatching { patch(chain.getArg(0)) }
                        chain.proceed()
                    }
                true
            }.getOrElse {
                Logger.d("roam", "live_json921 $className arm failed: ${it.javaClass.simpleName}")
                false
            }
            if (ok) armed++
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed > 0,
            reason = if (armed > 0) "live room info patched at service init ($armed hook(s)); toggles checked at intercept"
            else "BiliLiveRoomInfo service init hooks not resolvable",
        )
        Logger.i("roam", "live_json921 armed=$armed")
    }

    private fun patch(info: Any?) {
        if (info == null) return
        if (Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_ROAM_REMOVE_LIVE_WATERMARK, false)) {
            set(info, "playerWatermark", null)
        }
        val picked = LivePurifyPolicy.current()
        if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_BANNER)) {
            set(info, "bannerInfo", null)
        }
        if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_COMBO)) {
            set(info, "dmComboInfo", null)
        }
        if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_FOLLOW) ||
            LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_WISHLIST)
        ) {
            set(info, "functionCard", null)
        }
        // 2026-12-02 新版浮窗
        if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_GIFT_PLANET)) {
            set(info, "revenueGiftPendantInfo", null)
            removeKeys(info, "planet", "giftstar", "gift_star")
        }
        if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_ACTIVITY_CARD)) {
            removeKeys(info, "glory", "star_glory", "constellation", "constell")
        }
        if (LivePurifyPolicy.wants(picked, LivePurifyPolicy.TOKEN_RED_PACKET)) {
            set(info, "cnyActivityInfo", null)
            removeKeys(info, "red_packet", "redpacket", "cny")
        }
        logSwitchKeysOnce(info)
    }

    private fun switchMap(info: Any): MutableMap<Any?, Any?>? = runCatching {
        info.javaClass.getField("newSwitchInfo").get(info) as? MutableMap<Any?, Any?>
    }.getOrNull()

    private fun removeKeys(info: Any, vararg patterns: String) {
        val map = switchMap(info) ?: return
        for (key in map.keys.toList()) {
            val text = key?.toString() ?: continue
            if (patterns.any { text.contains(it, true) }) map.remove(key)
        }
    }

    private fun logSwitchKeysOnce(info: Any) {
        if (!keysLogged.compareAndSet(false, true)) return
        val map = switchMap(info) ?: return
        val needles = listOf("star", "glory", "constell", "planet", "red", "cny", "packet", "gift")
        val matched = map.keys.mapNotNull { it?.toString() }
            .filter { key -> needles.any { key.contains(it, true) } }
        Logger.i("roam", "live switch keys(match)=$matched")
    }

    private fun set(obj: Any, name: String, value: Any?) {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            val cur = c
            val field = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (field != null) {
                field.isAccessible = true
                runCatching { field.set(obj, value) }
                return
            }
            c = cur.superclass
        }
    }
}
