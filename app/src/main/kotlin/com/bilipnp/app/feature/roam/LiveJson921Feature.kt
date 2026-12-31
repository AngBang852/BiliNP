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

    /**
     * 9.25 的服务初始化入口：9.24 的 137 个类名在 9.25 几乎全部被 R8 重排（仅 2 个非混淆长名 + 1 个短名重合），
     * 入口方法名回到 `c`（`c(BiliLiveRoomInfo) -> void`）。本表由 9.25 classes*.dex 全量扫描
     * `c/d(BiliLiveRoomInfo) -> void` 得到，共 137 个类；运行时仍按「方法名 c/d + 参数恰为
     * BiliLiveRoomInfo + 返回 void」校验，缺失的类自动跳过。
     */
    private val INIT_HOOKS_925 = listOf(
        "a6g1", "a8e1", "aod1", "atd1", "awe1", "b251", "b2e1", "b4d1", "b5e1", "b9e1", "bee1", "bhe1",
        "bke1", "bne1", "bpb1", "bwd1", "c1e1", "cbe1", "ccg1",
        "com.bilibili.bililive.room.biz.videoenhancement.LiveRoomVideoEnhancementData",
        "com.bilibili.bililive.room.ui.roomv3.operating4.service.data.LiveRoomBigCardData",
        "cse1", "ctd1", "cvf1",
        "cyd1", "cz41", "d271", "ddg1", "dhf1", "ds61", "e5g1", "ebw2", "ecf1", "enf1", "epe1", "eqe1",
        "ere1", "fae1", "fkd1", "fn61", "goi1", "gpe1", "h1g1", "h3e1", "h5g1", "hbg1", "hcg1", "hnf1",
        "hse1", "hwd1", "hxd1", "i8g1", "i9g1", "igf1", "ihf1", "ild1", "j4f1", "joc1", "k1g1", "k4f1",
        "k9e1", "ktc1", "kuf1", "kvf1", "l3g1", "lrd1", "lre1", "ltf1", "m0g1", "m1e1", "mcg1", "mrf1",
        "ms71", "msg1", "mye1", "n3f1", "naa1", "nb71", "nje1", "ntd1", "o4f1", "oe61", "okd1", "p551",
        "p6f1", "pif1", "pmc1", "pse1", "puf1", "q7e1", "q8e1", "qee1", "qxd1", "r0f1", "r9f1", "rcf1",
        "rgh1", "rte1", "s1f1", "s4e1", "sob1", "sud1", "tif1", "tjd1", "toc1", "tzd1", "u0f1", "u0g1",
        "ubi1", "ucf1", "ufg1", "uld1", "uyf1", "v0e1", "v0g1", "v2f1", "vje1", "vr51", "vud1", "wwd1",
        "x0e1", "x0f1", "x1f1", "xd61", "xdf1", "xee1", "y0f1", "y5f1", "yge1", "ypd1", "yye1", "z2e1",
        "z9f1", "zae1", "zja1", "zjf1", "zxf1",
    )

    /**
     * 9.26 的服务初始化入口：9.25 的 137 个类名在 9.26 几乎全部被 R8 重排，入口方法名仍是 `c`/`d`
     * （`c/d(BiliLiveRoomInfo) -> void`）。本表由 9.26 classes*.dex 全量扫描得到，共 138 个类；
     * 运行时仍按「方法名 c/d + 参数恰为 BiliLiveRoomInfo + 返回 void」校验，缺失的类自动跳过。
     */
    private val INIT_HOOKS_926 = listOf(
        "a1h1",
        "aag1",
        "agf1",
        "amf1",
        "amg1",
        "b3f1",
        "b6e1",
        "b8e1",
        "bag1",
        "bde1",
        "byi1",
        "c7g1",
        "cef1",
        "com.bilibili.bililive.room.biz.videoenhancement.LiveRoomVideoEnhancementData",
        "com.bilibili.bililive.room.ui.roomv3.operating4.service.data.LiveRoomBigCardData",
        "cvw2",
        "dfg1",
        "dmf1",
        "doe1",
        "dtf1",
        "e7e1",
        "eie1",
        "ekg1",
        "eoe1",
        "ete1",
        "eud1",
        "fbe1",
        "fig1",
        "fwd1",
        "g4g1",
        "g6e1",
        "gaf1",
        "gdf1",
        "gjf1",
        "glg1",
        "gn61",
        "gyb1",
        "h8f1",
        "heg1",
        "hhe1",
        "hhg1",
        "i1f1",
        "ili1",
        "inf1",
        "j3e1",
        "jaf1",
        "jte1",
        "jua1",
        "jwf1",
        "keg1",
        "kke1",
        "kl71",
        "kwe1",
        "l0e1",
        "l0f1",
        "l3d1",
        "l3e1",
        "lbf1",
        "lcf1",
        "lee1",
        "lff1",
        "llg1",
        "loe1",
        "lqe1",
        "me51",
        "mwf1",
        "myd1",
        "n3g1",
        "nae1",
        "nag1",
        "ncg1",
        "ned1",
        "nie1",
        "nke1",
        "nog1",
        "nph1",
        "o1f1",
        "o4g1",
        "o9e1",
        "oaf1",
        "olf1",
        "oqf1",
        "oud1",
        "oyc1",
        "p161",
        "pae1",
        "paf1",
        "phe1",
        "pje1",
        "pka1",
        "pye1",
        "q7e1",
        "qag1",
        "qbf1",
        "qne1",
        "r0g1",
        "r2g1",
        "r5f1",
        "rbe1",
        "rpf1",
        "rqe1",
        "rye1",
        "rze1",
        "s0f1",
        "s171",
        "s3g1",
        "swc1",
        "t751",
        "tvd1",
        "u281",
        "u3e1",
        "u9g1",
        "ub71",
        "uce1",
        "uee1",
        "uw61",
        "v4e1",
        "v7g1",
        "vae1",
        "vrf1",
        "vse1",
        "w1e1",
        "w1f1",
        "w6e1",
        "wqf1",
        "wyc1",
        "x7f1",
        "xa51",
        "xdf1",
        "xie1",
        "xud1",
        "y4e1",
        "ydf1",
        "yif1",
        "yxb1",
        "zkg1",
        "zn61",
        "zrf1"
    )

    private val keysLogged = AtomicBoolean(false)

    internal fun install(xp: IHookBridge, cl: ClassLoader) {
        val infoCls = runCatching { Class.forName(INFO, false, cl) }.getOrNull()
        if (infoCls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$INFO not found")
            return
        }
        var armed = 0
        for (className in INIT_HOOKS + INIT_HOOKS_924 + INIT_HOOKS_925 + INIT_HOOKS_926) {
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
