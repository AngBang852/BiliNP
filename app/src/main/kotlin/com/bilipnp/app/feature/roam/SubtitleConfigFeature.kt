package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 字幕配置级控制的装钩层：钩 `tv.danmaku.biliplayerimpl.setting.b`（播放器设置接口唯一实现）
 * 的 `getString(String,String)` 与 `getBoolean(String,Boolean)`，按开关替换返回值。
 *
 * 两个方法与三个开关的语义、以及这一项与 site49（`SubtitleInjectFeature` 合成 zh-CN 轨道）
 * 的分工，见 [SubtitleConfigPolicy] 文件头。
 */
internal object SubtitleConfigFeature {
    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 46

    internal fun forceHansOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SUBTITLE_FORCE_HANS)
    internal fun forceMultiOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SUBTITLE_FORCE_MULTI)
    internal fun lockPositionOn(): Boolean = Prefs.bool(Prefs.K_ROAM_SUBTITLE_LOCK_POSITION)

    /**
     * 「强制简中」是否真的下发给宿主：开关 + **本条视频确实有 zh-CN 轨**（site49 观察）。
     * 无条件下发会把只有英文字幕的视频切到不存在的轨道上，见
     * [SubtitleConfigPolicy.effectiveForceHans]。
     */
    private fun effectiveForceHans(): Boolean =
        SubtitleConfigPolicy.effectiveForceHans(forceHansOn(), SubtitleInjectFeature.zhCnSeen())

    internal fun anyOn(): Boolean = forceHansOn() || forceMultiOn() || lockPositionOn()

    internal fun summary(): String = SubtitleConfigPolicy.summaryOf(
        forceHans = forceHansOn(),
        observed = SubtitleInjectFeature.observed(),
        zhCnSeen = SubtitleInjectFeature.zhCnSeen(),
        forceMulti = forceMultiOn(),
        lockPosition = lockPositionOn(),
    )

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled() || !anyOn()) {
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_STRING,
                resolved = true, armed = false,
                reason = "roam master/feature off or subtitle switches all off (gate)",
            )
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_BOOLEAN,
                resolved = true, armed = false,
                reason = "roam master/feature off or subtitle switches all off (gate)",
            )
            return
        }

        val hostClass = runCatching { Class.forName(SubtitleConfigPolicy.HOST_IMPL_CLASS, false, cl) }.getOrNull()
        if (hostClass == null) {
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_STRING,
                resolved = false, armed = false,
                reason = "${SubtitleConfigPolicy.HOST_IMPL_CLASS} not found",
            )
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_BOOLEAN,
                resolved = false, armed = false,
                reason = "${SubtitleConfigPolicy.HOST_IMPL_CLASS} not found",
            )
            Logger.i("roam", HookRegistry.report())
            return
        }

        var armedCount = 0

        // getString(String,String) → 只可能改主字幕语言键。
        val stringMethod = hostClass.declaredMethods.firstOrNull {
            it.name == SubtitleConfigPolicy.METHOD_GET_STRING &&
                it.parameterCount == 2 &&
                it.returnType == String::class.java
        }
        if (stringMethod == null) {
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_STRING,
                resolved = false, armed = false,
                reason = "setting.b#getString(String,String) not found",
            )
        } else {
            val armed = runCatching {
                xp.hook(stringMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SubtitleConfigPolicy.SIG_STRING))
                    .intercept { chain ->
                        chain.proceed().also { original ->
                            val key = chain.args.getOrNull(0) as? String
                            SubtitleConfigPolicy.overrideString(key, forceHansOn()) ?: original
                        }
                    }
            }.isSuccess
            if (armed) armedCount++
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_STRING,
                resolved = true, armed = armed,
                reason = if (armed) "force ${SubtitleConfigPolicy.KEY_LAN_MAIN} = ${SubtitleConfigPolicy.ZH_CN}" else "hook() rejected by framework",
            )
        }

        // getBoolean(String,Boolean) → 双语开关强制 true / 拖拽强制 false。
        val booleanMethod = hostClass.declaredMethods.firstOrNull {
            it.name == SubtitleConfigPolicy.METHOD_GET_BOOLEAN &&
                it.parameterCount == 2 &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
        if (booleanMethod == null) {
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_BOOLEAN,
                resolved = false, armed = false,
                reason = "setting.b#getBoolean(String,Boolean) not found",
            )
        } else {
            val armed = runCatching {
                xp.hook(booleanMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SubtitleConfigPolicy.SIG_BOOLEAN))
                    .intercept { chain ->
                        chain.proceed().also { original ->
                            val key = chain.args.getOrNull(0) as? String
                            SubtitleConfigPolicy.overrideBoolean(key, forceMultiOn(), lockPositionOn()) ?: original
                        }
                    }
            }.isSuccess
            if (armed) armedCount++
            HookRegistry.register(
                F, SITE, SubtitleConfigPolicy.SIG_BOOLEAN,
                resolved = true, armed = armed,
                reason = if (armed) "force multi/lock flags on read" else "hook() rejected by framework",
            )
        }

        Logger.i(
            "roam",
            SubtitleConfigPolicy.describe(forceHansOn(), forceMultiOn(), lockPositionOn(), any = armedCount > 0),
        )
        Logger.i("roam", "subtitle_config armed $armedCount/2")
        Logger.i("roam", HookRegistry.report())
    }
}
