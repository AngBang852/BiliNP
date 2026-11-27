package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.quality.VipWindow
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 「无限试用会员画质」的装钩层 —— **两条路并行**，见 [TrialVipPolicy] 的取证与结论。
 *
 * ## 为什么要两条（2026-10-30 dex 实证）
 *
 * 「这一档到底能不能播」在 7.4.0 上由**两套完全不同的判据**决定，UGC 与 PGC 各一套：
 *
 * | 路径 | 判据 | 读点 | 本模块的着力点 |
 * |---|---|---|---|
 * | UGC（普通视频） | `StreamInfo.needVip` → 抄进 `PlayIndex.t:Z` | `media/resolver/resolve/implment/a;->e(...)` 的 `iput-boolean` | **改响应**：`PlayViewMoss#playView` 回包里把 needVip 置 false（site 59） |
 * | PGC（番剧/影视） | `BiliAccountInfo.isEffectiveVip()` | `bangumi/player/resolver/OGVResolver;->fromPlayViewReply` | **窗口化伪造 VIP**：把这个方法整段包进 [VipWindow]（site 65） |
 *
 * 两条都要：只改响应，番剧解析器照样读真 `isEffectiveVip` → 会员档被跳过；
 * 只伪造 VIP，UGC 解析器只认 `needVip` → 会员流仍被标成需要大会员。
 *
 * ## 与 bili-hook 的差异（如实）
 *
 * - bili-hook 把 `isEffectiveVip` **全局** `setResult(true)`。本模块只在**解析器调用帧内**伪造
 *   （[VipWindow]），帧外一律返回真实值 —— 宿主里其它 VIP 门控 UI（评论装扮、头像挂件、
 *   下载权限等）不受影响。代价：帧外读该谓词的判定（例如画质列表里的试看角标）拿不到伪造值。
 * - bili-hook 的 7.42.0 三段式事务（`PremiumQualityState`）依赖 7.42.0 类名，7.4.0 不存在，不移植。
 * - `j2`、`IResolveParams.setRealQuality` 在 7.4.0 均不存在（dexsql 实证）⇒ 如实记 MISSED。
 *
 * ## 请求侧在哪
 *
 * `setQn` / `setFourk` / `setFnval`、面板选档记忆、列表项解析、VIP 决策帧
 * 都在 [com.bilipnp.app.feature.quality.QualityFeature]（site 0/3/6/7/10），本类不重复挂。
 */
internal object TrialVipFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE_UGC_REPLY = 59
    private const val SITE_PGC_REPLY = 60
    private const val SITE_PGC_COMIC_REPLY = 61
    private const val SITE_RESOLVER_LEGACY = 62
    private const val SITE_TOAST = 64
    private const val SITE_OGV_RESOLVER = 65
    private const val GATE_OFF = "roam master/feature off or roam.trial_vip_quality off (gate)"


    /** PGC 解析入口：它读 `BiliAccountInfo.isEffectiveVip()` 决定要不要跳过会员档。 */
    private const val OGV_RESOLVER = "com.bilibili.bangumi.player.resolver.OGVResolver"
    private const val OGV_FROM_REPLY = "fromPlayViewReply"

    /** 真实账号是否是大会员（QualityFeature 的 VIP 谓词观测写入）。 */
    @Volatile private var realVipEffective: Boolean = false

    @Volatile
    private var realVipObserved: Boolean = false

    /** 上次改写的统计（菜单摘要 / 日志用）。 */
    @Volatile
    private var lastMarked: Int = 0

    @Volatile
    private var lastServedQn: Int = -1

    private var toastPatched: Int = 0

    internal fun on(): Boolean = Prefs.bool(Prefs.K_ROAM_TRIAL_VIP_QUALITY)

    internal fun enabled(): Boolean = RoamFeature.enabled() && on()

    internal fun summary(): String = TrialVipPolicy.describe(
        switchOn = enabled(),
        desired = Prefs.int(Prefs.K_ROAM_TRIAL_VIP_DESIRED, 0),
        served = lastServedQn,
    )

    internal fun observeRealVip(observed: Boolean, effective: Boolean) {
        realVipObserved = observed
        realVipEffective = effective
    }

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        lastMarked = 0
        lastServedQn = -1
        toastPatched = 0
        if (!enabled()) {
            for (site in listOf(SITE_UGC_REPLY, SITE_PGC_REPLY, SITE_PGC_COMIC_REPLY, SITE_RESOLVER_LEGACY, SITE_TOAST, SITE_OGV_RESOLVER)) {
                HookRegistry.register(F, site, sigOf(site), resolved = false, armed = false, reason = GATE_OFF)
            }
            return
        }
        // ① UGC/PGC 响应侧：把 needVip 的 DASH 流标成免费（UGC 解析器就是靠这个字段）
        armReply(xp, cl, TrialVipPolicy.UGC_MOSS, TrialVipPolicy.UGC_REQ, TrialVipPolicy.METHOD_PLAY, SITE_UGC_REPLY, "ugc")
        armReply(xp, cl, TrialVipPolicy.PGC_MOSS, TrialVipPolicy.PGC_REQ, TrialVipPolicy.METHOD_PLAY, SITE_PGC_REPLY, "pgc")
        armReply(xp, cl, TrialVipPolicy.PGC_MOSS, TrialVipPolicy.PGC_REQ, TrialVipPolicy.METHOD_COMIC, SITE_PGC_COMIC_REPLY, "pgc_comic")
        // ② PGC 解析器：整段包进 VIP 窗口（它读真 isEffectiveVip 才决定跳过会员档）
        armOgvResolver(xp, cl)
        // ③ 7.4.0 无 setRealQuality，如实记 MISSED
        HookRegistry.register(
            F, SITE_RESOLVER_LEGACY, sigOf(SITE_RESOLVER_LEGACY), resolved = false, armed = false,
            reason = "IResolveParams.setRealQuality(long) absent on 7.4.0 " +
                "(only getFrom/getKey/u per dexsql) — bili-hook's resolver-param route is a no-op here",
        )
        // ④ 提示文案纠正
        armToast(xp, cl)
        Logger.i("roam", "trial_vip on=true (reply-mark + OGV resolver VIP frame)")
    }

    private fun sigOf(site: Int): String = when (site) {
        SITE_UGC_REPLY -> TrialVipPolicy.SIG_UGC
        SITE_PGC_REPLY -> TrialVipPolicy.SIG_PGC
        SITE_PGC_COMIC_REPLY -> TrialVipPolicy.SIG_PGC_COMIC
        SITE_RESOLVER_LEGACY -> TrialVipPolicy.SIG_RESOLVER
        SITE_TOAST -> TrialVipPolicy.SIG_TOAST
        else -> TrialVipPolicy.SIG_OGV_RESOLVER
    }

    // ---- ① 响应侧 ------------------------------------------------------------

    private fun armReply(
        xp: XposedInterface,
        cl: ClassLoader,
        mossClassName: String,
        reqClassName: String,
        methodName: String,
        site: Int,
        scene: String,
    ) {
        val moss = runCatching { Class.forName(mossClassName, false, cl) }.getOrNull()
        val req = runCatching { Class.forName(reqClassName, false, cl) }.getOrNull()
        if (moss == null || req == null) {
            HookRegistry.register(F, site, sigOf(site), false, false, "class absent: $mossClassName")
            return
        }
        // ★ 2026-11-25 9.20：同步版 playView(Req)Reply 改名为 executePlayView；
        //   旧名只剩 (Req,Handler)V 异步重载 ⇒ 按候选顺序找。
        val candidates = if (methodName == TrialVipPolicy.METHOD_PLAY) {
            listOf(methodName, "executePlayView", "executePlayViewComic")
        } else {
            listOf(methodName)
        }
        val method = candidates.firstNotNullOfOrNull { name ->
            moss.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == 1 &&
                    it.parameterTypes[0] == req && it.returnType != Void.TYPE
            }
        }
        if (method == null) {
            HookRegistry.register(F, site, sigOf(site), false, false, "method absent: $mossClassName#$methodName")
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sigOf(site)))
                .intercept { chain ->
                    val reply = chain.proceed()
                    if (reply != null && enabled()) {
                        runCatching { markVipFree(reply, scene) }
                            .onFailure { Logger.d("roam", "trial_vip mark: ${it.javaClass.simpleName}") }
                    }
                    reply
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, site, sigOf(site), resolved = true, armed = armed,
            reason = if (armed) {
                "needVip DASH streams marked free after $methodName ($scene) — UGC resolver copies needVip into PlayIndex.t"
            } else {
                "hook() rejected by framework"
            },
        )
    }

    /**
     * 把响应里 `needVip` 的 DASH 流标成免费。
     *
     * UGC：`StreamInfo.setNeedVip(false)` 是**有效**的 —— 解析器 `implment/a;->e(...)` 会把
     * `getNeedVip()` 抄进 `PlayIndex.t`，抄的时候已经是 false。
     * PGC：`StreamInfo` 没有 `setVipFree`（dexsql），只改 `setNeedVip`。
     */
    private fun markVipFree(reply: Any, scene: String) {
        runCatching { reply.javaClass.getMethod("clearAb").invoke(reply) }
        val videoInfo = runCatching { reply.javaClass.getMethod("getVideoInfo").invoke(reply) }.getOrNull() ?: return
        val servedQn = runCatching {
            (videoInfo.javaClass.getMethod("getQuality").invoke(videoInfo) as? Number)?.toInt()
        }.getOrNull() ?: -1
        val list = runCatching {
            videoInfo.javaClass.getMethod("getStreamListList").invoke(videoInfo) as? List<*>
        }.getOrNull() ?: return

        var marked = 0
        for (stream in list) {
            if (stream == null) continue
            val dash = runCatching {
                stream.javaClass.getMethod("hasDashVideo").invoke(stream) as? Boolean ?: false
            }.getOrDefault(false)
            val si = runCatching { stream.javaClass.getMethod("getStreamInfo").invoke(stream) }.getOrNull() ?: continue
            val needVip = runCatching {
                si.javaClass.getMethod("getNeedVip").invoke(si) as? Boolean ?: false
            }.getOrDefault(false)
            if (!TrialVipPolicy.needMark(dash, needVip)) continue
            val ok = invokeBool(si, "setNeedVip", false)
            // PGC 的 StreamInfo 没有 setVipFree（dexsql 实证）⇒ 有才设
            invokeBool(si, "setVipFree", true)
            if (ok) marked++
        }
        lastMarked = marked
        lastServedQn = servedQn
        Logger.i("roam", "trial_vip: $scene marked=$marked servedQn=$servedQn streams=${list.size}")
    }

    private fun invokeBool(target: Any, name: String, value: Boolean): Boolean = runCatching {
        val m: Method = target.javaClass.getMethod(name, java.lang.Boolean.TYPE)
        m.invoke(target, value)
        true
    }.getOrDefault(false)

    // ---- ② PGC 解析器：VIP 决策帧 ---------------------------------------------

    /**
     * `OGVResolver#fromPlayViewReply` 整段包进 [VipWindow]。
     *
     * dex 实证（`method_calls` 里 `callee_name='isEffectiveVip'`）：番剧播放链上**只有**
     * `OGVResolver.fromPlayViewReply` 在解析 MediaResource 时读 `BiliAccountInfo.isEffectiveVip()`，
     * 它决定了「会员档要不要被跳过」。这一帧就是本模块的合法伪造窗口（INV-3）。
     */
    private fun armOgvResolver(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(OGV_RESOLVER, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE_OGV_RESOLVER, TrialVipPolicy.SIG_OGV_RESOLVER, false, false, "class absent: $OGV_RESOLVER")
            return
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == OGV_FROM_REPLY && it.returnType != Void.TYPE
        } ?: run {
            HookRegistry.register(
                F, SITE_OGV_RESOLVER, TrialVipPolicy.SIG_OGV_RESOLVER, false, false,
                "method absent: $OGV_RESOLVER#$OGV_FROM_REPLY",
            )
            return
        }
        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_OGV_RESOLVER, TrialVipPolicy.SIG_OGV_RESOLVER))
                .intercept { chain ->
                    // 只有「用户选了会员档」时才开帧 —— 平时番剧页不该看到伪造的会员身份
                    if (TrialVipPolicy.shouldFrameVip(Prefs.int(Prefs.K_ROAM_TRIAL_VIP_DESIRED, 0))) {
                        VipWindow.withFrame { chain.proceed() }
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE_OGV_RESOLVER, TrialVipPolicy.SIG_OGV_RESOLVER, resolved = true, armed = armed,
            reason = if (armed) {
                "PGC resolver runs inside VipWindow — isEffectiveVip() returns true only for this call"
            } else {
                "hook() rejected by framework"
            },
        )
    }

    // ---- ④ 提示文案纠正 --------------------------------------------------------

    private fun armToast(xp: XposedInterface, cl: ClassLoader) {
        val toast = runCatching { Class.forName(TrialVipPolicy.PLAYER_TOAST, false, cl) }.getOrNull()
        if (toast == null) {
            HookRegistry.register(F, SITE_TOAST, TrialVipPolicy.SIG_TOAST, false, false, "class absent: ${TrialVipPolicy.PLAYER_TOAST}")
            return
        }
        val m: Method = toast.declaredMethods.firstOrNull {
            it.name == TrialVipPolicy.METHOD_EXTRA_STRING && it.parameterCount == 2 &&
                it.parameterTypes[0] == String::class.java && it.parameterTypes[1] == String::class.java
        } ?: run {
            HookRegistry.register(F, SITE_TOAST, TrialVipPolicy.SIG_TOAST, false, false, "setExtraString(String,String) not found")
            return
        }
        val armed = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_TOAST, TrialVipPolicy.SIG_TOAST))
                .intercept { chain ->
                    val key = chain.getArg(0) as? String
                    val message = chain.getArg(1) as? String
                    if (TrialVipPolicy.shouldPatchToast(key, message, realVipObserved, realVipEffective)) {
                        toastPatched++
                        Logger.i("roam", "trial_vip: toast patched -> ${TrialVipPolicy.TOAST_FALLBACK}")
                        chain.proceed(arrayOf(key, TrialVipPolicy.TOAST_FALLBACK))
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE_TOAST, TrialVipPolicy.SIG_TOAST, resolved = true, armed = armed,
            reason = if (armed) "false 'switched to 4K/1080P+' toast rewritten when the account is not a real VIP"
            else "hook() rejected by framework",
        )
    }
}
