package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 推荐封面比例：钩 `PegasusConfigHandleKt#d(float)`（7.4.0 classes4.dex），
 * 把宿主"应用封面宽高比"的入参换成本模块配置的值；配置为「跟随云控」时原样放行。
 *
 * 为什么钩应用处而不是上游那样写 `Config.smallCoverWhRatio` 字段：
 * - 应用处只有一个调用方（`IndexFeedFragmentV2.smali:2283`），改一个入参即可，作用面最小；
 * - 不碰 `Config` bean，避免与云控 JSON 解析（fastjson 钩面）互相干扰。
 *
 * 诚实边界：只覆盖首页推荐（`IndexFeedFragmentV2`）这条路径；其它页面若各自读 `Config` 字段，
 * 本钩子拦不到（本段全仓搜索未发现第二个读取点，但不能证否未来版本）。
 */
internal object CoverRatioFeature {
    private const val F = HookRegistry.FEATURE_ROAM

    /**
     * 站点号 42：`roam` 下 26/27-29/30-31/32/33/34-36/37-39/40/41 已被占用
     * （JsonHook / CopyGuard / LinkOpen / ImageSave / VideoExport / DownloadThread /
     * DownloadRights / TabInject / TryWatch，见各 feature 的 KDoc）。
     */
    internal const val SITE = 42
    internal const val SIG = "roam.cover_ratio(PegasusConfigHandleKt.d)"

    internal fun coverRatioOn(): Boolean = !CoverRatioPolicy.isOff(
        CoverRatioPolicy.ratioOf(Prefs.string(Prefs.K_ROAM_COVER_RATIO, CoverRatioPolicy.OFF_VALUE)),
    )

    internal fun wantedRatio(): Float =
        CoverRatioPolicy.ratioOf(Prefs.string(Prefs.K_ROAM_COVER_RATIO, CoverRatioPolicy.OFF_VALUE))

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled()) {
            HookRegistry.register(
                F, SITE, SIG,
                resolved = true, armed = false,
                reason = "roam master/feature off (gate); cover ratio has no separate switch, value lives in roam.cover_ratio",
            )
            return
        }

        val cls = runCatching { Class.forName(CoverRatioPolicy.HOST_APPLY_CLASS, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false, reason = "PegasusConfigHandleKt not found")
            Logger.i("roam", HookRegistry.report())
            return
        }
        val method = cls.declaredMethods.firstOrNull {
            it.name == CoverRatioPolicy.HOST_APPLY_METHOD &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == Float::class.javaPrimitiveType
        }
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, resolved = false, armed = false, reason = "PegasusConfigHandleKt.d(float) not found")
            Logger.i("roam", HookRegistry.report())
            return
        }

        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val hostRatio = (chain.args.getOrNull(0) as? Float) ?: 0f
                    val want = wantedRatio()
                    val on = RoamFeature.enabled() && !CoverRatioPolicy.isOff(want)
                    if (!on) {
                        chain.proceed()
                    } else {
                        Logger.d("roam", "cover_ratio ${CoverRatioPolicy.describe(enabled = true, want = want, hostRatio = hostRatio)}")
                        chain.proceed(arrayOf<Any?>(want))
                    }
                }
        }.isSuccess

        HookRegistry.register(
            F, SITE, SIG,
            resolved = true, armed = armed,
            reason = if (armed) "cover ratio applied when roam.cover_ratio is a valid ratio" else "hook() rejected by framework",
        )
        Logger.i("roam", "cover_ratio on=${coverRatioOn()} value=${CoverRatioPolicy.label(Prefs.string(Prefs.K_ROAM_COVER_RATIO))} armed=$armed")
        Logger.i("roam", HookRegistry.report())
    }
}
