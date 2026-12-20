package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 直播间信息（`BiliLiveRoomInfo`）净化 —— 9.21 装钩层（模型/服务层，不依赖 fastjson）。
 *
 * 9.21 的直播间信息可能由 Gson/kotlinx 解析，`JsonHookFeature` 的 fastjson 钩面不一定命中；
 * 这里在**服务初始化入口**（多个 `x#c(BiliLiveRoomInfo)`）里直接把字段置 null：
 *
 * `playerWatermark` → 移除水印；
 * `bannerInfo` → 净化浮窗 · 横幅；
 * `dmComboInfo` → 净化浮窗 · 连击信息；
 * `revenueGiftPendantInfo` → 净化浮窗 · 礼星挂件；
 * `functionCard` → 净化浮窗 · 关注引导 / 心愿单。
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

    /**
     * 9.24 的服务初始化入口：同一批 o8b1 子类在 R8 重排后换了短名，入口方法从 `c` 变为 `d`。
     * 这里收录 9.24 官方 64 位包中全部 137 个 `d(BiliLiveRoomInfo)` 实现类；
     * 运行时按「方法名 c/d + 参数恰为 BiliLiveRoomInfo + 返回 void」校验，缺失的类自动跳过。
     */
    private val INIT_HOOKS_924 = listOf(
        "b191", "f2d1", "fyd1", "gne1", "lyc1", "vxe1", "ffc1", "a2e1", "acc1", "adb1", "afd1",
        "age1", "ape1", "bhe1", "bk61", "bpc1", "bvc1", "c7d1", "cad1", "ccd1", "ced1", "cg51",
        "cjc1", "cl51",
        "com.bilibili.bililive.room.biz.videoenhancement.LiveRoomVideoEnhancementData",
        "com.bilibili.bililive.room.ui.roomv3.operating4.service.data.LiveRoomBigCardData",
        "crc1", "ctb1", "cwc1", "d1f1", "d3e1", "d4d1", "d9e1", "ddd1", "dlc1", "ecd1", "efe1",
        "ehc1", "f4e1", "fbb1", "fde1", "fge1", "fjc1", "fld1", "g9e1", "gkc1", "gmc1", "gwd1",
        "gz31", "hed1", "hmu2", "i751", "ihe1", "ind1", "j4d1", "j4e1", "j8c1", "jfd1", "jne1",
        "jqd1", "kgd1", "kod1", "l2d1", "l9c1", "lme1", "lnd1", "lsc1", "lvc1", "lwc1", "lye1",
        "mkc1", "ml41", "mlc1", "mnc1", "moc1", "mpd1", "msd1", "mxe1", "n5e1", "n6d1", "nxc1",
        "ooc1", "oyc1", "p261", "p651", "pda1", "pld1", "pod1", "qnd1", "r8c1", "rcb1", "rnd1",
        "rt51", "rxe1", "ryd1", "ske1", "ss31", "ssc1", "t1g1", "tgc1", "tpc1", "tqd1", "tre1",
        "tue1", "ume1", "uoc1", "uqd1", "uvg1", "uwc1", "uwe1", "uyd1", "v1d1", "v2e1", "va91",
        "vda1", "vgc1", "vhb1", "vme1", "vqc1", "vqe1", "vte1", "vv31", "w8h1", "w9c1", "wdc1",
        "wdf1", "wed1", "wid1", "wlc1", "x6d1", "xje1", "xsd1", "xzd1", "y7c1", "yqd1", "yqe1",
        "yvd1",
    )

    private val keysLogged = AtomicBoolean(false)

    internal fun install(xp: IHookBridge, cl: ClassLoader) {
        val infoCls = runCatching { Class.forName(INFO, false, cl) }.getOrNull()
        if (infoCls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$INFO not found")
            return
        }
        var armed = 0
        for (className in INIT_HOOKS + INIT_HOOKS_924) {
            val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: continue
            val method = cls.declaredMethods.firstOrNull {
                (it.name == "c" || it.name == "d") && it.parameterCount == 1 &&
                    it.parameterTypes[0] == infoCls && it.returnType == Void.TYPE
            } ?: continue
            val ok = runCatching {
                xp.hook(method)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG#$className#${method.name}"))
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
