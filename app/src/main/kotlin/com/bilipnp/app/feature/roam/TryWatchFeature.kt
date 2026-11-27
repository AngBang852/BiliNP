package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 禁用免费试看大会员清晰度：钩 `HighDefinitionTrialInfo#getTrialAble()`（protobuf getter，classes13.dex），
 * 开关打开时返回 false，播放器就不再把这档清晰度当成可试看。
 *
 * 锚点取证：
 * - `HighDefinitionTrialInfo.smali` / `ViewInfo.smali`（`HIGH_DEFINITION_TRIAL_INFO_FIELD_NUMBER = 0xa`，classes13.dex）
 * - `D:\bilinp_tmp\smali15\com\bilibili\bangumi\player\resolver\j$a.smali` 第一个读取点就是 `getTrialAble()`
 *
 * 诚实边界：只覆盖经该 getter 的判定；宿主若在别处直接读 ViewInfo 的该字段，本钩子拦不到。
 */
internal object TryWatchFeature {
    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 41
    internal const val SIG = "roam.disable_try_watch(HighDefinitionTrialInfo.getTrialAble)"

    internal fun tryWatchOffOn(): Boolean = Prefs.bool(Prefs.K_ROAM_DISABLE_TRY_WATCH_VIP)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val on = RoamFeature.enabled() && tryWatchOffOn()
        if (!on) {
            HookRegistry.register(
                F, SITE, SIG,
                resolved = true, armed = false,
                reason = "roam master/feature off or roam.disable_try_watch_vip off (gate)",
            )
            return
        }

        val cls = runCatching { Class.forName(TryWatchPolicy.HOST_TRIAL_INFO, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false, reason = "HighDefinitionTrialInfo not found")
            Logger.i("roam", HookRegistry.report())
            return
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == TryWatchPolicy.HOST_TRIAL_ABLE_METHOD && it.parameterCount == 0
        }
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false, reason = "getTrialAble() not found")
            Logger.i("roam", HookRegistry.report())
            return
        }

        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val host = chain.proceed() as? Boolean ?: false
                    if (tryWatchOffOn()) {
                        Logger.d("roam", "try_watch ${TryWatchPolicy.describe(switchOn = true, hostTrialAble = host)}")
                        false
                    } else {
                        host
                    }
                }
        }.isSuccess

        HookRegistry.register(
            F, SITE, SIG,
            resolved = true, armed = armed,
            reason = if (armed) "trial-able forced false (no VIP try-watch downgrade)" else "hook() rejected by framework",
        )
        Logger.i("roam", "try_watch off on=$on armed=$armed")
        Logger.i("roam", HookRegistry.report())
    }
}
