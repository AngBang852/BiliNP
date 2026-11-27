package com.bilipnp.app.feature.roam

import android.app.Activity
import android.os.Bundle
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.Collections
import java.util.WeakHashMap

/**
 * 跳过视频激励广告的装钩层：`Activity#onCreate(Bundle)` after → 命中激励视频页则 `finish()`。
 *
 * 为什么用框架锚：目标类在 7.4.0 的随包 dex 里不存在（由运行时装配的广告 SDK 提供），
 * 槽位解析拿不到类 —— 证据与取舍见 [RewardAdPolicy] 文件头。
 *
 * 已处理集合用 `WeakHashMap` 支撑的同步集：同一个 Activity 实例只结束一次，
 * 且不阻止实例被回收（不会造成泄漏）。
 */
internal object RewardAdFeature {
    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 45
    internal const val SIG = RewardAdPolicy.SIG

    private val handled: MutableSet<Activity> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap<Activity, Boolean>()))

    private fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_SKIP_REWARD_AD)

    internal fun summary(): String = RewardAdPolicy.summary(enabled())

    internal fun install(xp: XposedInterface, @Suppress("UNUSED_PARAMETER") cl: ClassLoader) {
        if (!RoamFeature.enabled() || !enabled()) {
            HookRegistry.register(
                F, SITE, SIG,
                resolved = true, armed = false,
                reason = if (!RoamFeature.enabled()) {
                    "roam master/feature off (gate)"
                } else {
                    "roam.skip_reward_ad off (gate; target class ships at runtime, only name matching is possible)"
                },
            )
            return
        }

        val method = runCatching {
            Activity::class.java.getDeclaredMethod(RewardAdPolicy.HOST_METHOD, Bundle::class.java)
        }.getOrNull()
        if (method == null) {
            HookRegistry.register(
                F, SITE, SIG,
                resolved = false, armed = false,
                reason = "Activity#onCreate(Bundle) not found",
            )
            Logger.i("roam", HookRegistry.report())
            return
        }

        val armed = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val result = chain.proceed()
                    val activity = chain.thisObject as? Activity
                    if (activity != null) {
                        runCatching { maybeFinish(activity) }
                            .onFailure { Logger.w("roam", "skip_reward_ad failed: ${it.javaClass.simpleName}: ${it.message}") }
                    }
                    result
                }
        }.isSuccess

        HookRegistry.register(
            F, SITE, SIG,
            resolved = true, armed = armed,
            reason = if (armed) "finish rewardvideo activity on create (by class name)" else "hook() rejected by framework",
        )
        Logger.i("roam", "skip_reward_ad armed=$armed")
        Logger.i("roam", HookRegistry.report())
    }

    private fun maybeFinish(activity: Activity) {
        val already = handled.contains(activity)
        if (!RewardAdPolicy.shouldFinish(enabled(), activity.javaClass.name, already)) {
            Logger.d("roam", RewardAdPolicy.describe(enabled(), activity.javaClass.name, finished = false))
            return
        }
        handled.add(activity)
        val finished = runCatching {
            activity.finish()
            true
        }.getOrElse { false }
        Logger.i("roam", RewardAdPolicy.describe(enabled(), activity.javaClass.name, finished))
    }
}
