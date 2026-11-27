package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「启用隐藏功能」总闸（site47）：**不装任何钩子**，只登记一条状态。
 *
 * 上游 `hidden` 是「一堆功能的 AND 条件」（见 [HiddenGatePolicy] 类注释），
 * 所以本模块的实现落在**各 feature 的判定处**（`AdblockFeature` 的三处、`JsonHookFeature` 的首页游戏入口、
 * `BottomBarFeature` 的抽屉反向条件），本对象只负责：
 * 1. 在漫游总开关打开时把**总闸状态**登记进 [HookRegistry]（真机验证脚本据此看到它，
 *    否则「明明开了总闸却没生效」会变成无法排查的问题）；
 * 2. 打出与实际门控一致的日志（哪几项正在被门控、哪几项上游门控但本模块没移植）。
 *
 * `armed=false`（没有钩子可装）是如实登记，不是失败。
 */
internal object HiddenGateFeature {
    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 47
    internal const val SIG = "roam.hidden(gate)"

    /** 总闸是否打开（唯一读取入口，其他 feature 一律走这里）。 */
    internal fun on(): Boolean = Prefs.bool(Prefs.K_ROAM_HIDDEN)

    /** 门控判定：`hidden && 该项开关`（上游写法）。 */
    internal fun gate(switchOn: Boolean): Boolean =
        HiddenGatePolicy.isActive(on(), switchOn)


    internal fun activeCount(): Int = HiddenGatePolicy.activeCount(on()) { Prefs.bool(it) }

    internal fun activeRuntimeCount(): Int = HiddenGatePolicy.activeRuntimeCount(on()) { Prefs.bool(it) }

    internal fun summary(): String = HiddenGatePolicy.summary(on()) { Prefs.bool(it) }

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val hidden = on()
        val detail = "${HiddenGatePolicy.describe(hidden, activeCount())} runtimeBlocked=${activeRuntimeCount()}"
        HookRegistry.register(
            F, SITE, SIG,
            resolved = true, armed = false,
            reason = if (!RoamFeature.enabled()) {
                "roam master/feature off (gate); $detail"
            } else {
                "gate-only (no hook); $detail"
            },
        )
        if (RoamFeature.enabled()) {
            Logger.i("roam", HiddenGatePolicy.describe(hidden, activeCount()))
            Logger.i("roam", HiddenGatePolicy.summary(hidden) { Prefs.bool(it) })
            HiddenGatePolicy.NOT_PORTED.forEach {
                Logger.d("roam", "hidden gate not ported: ${it.upstreamKey} (${it.site})")
            }
        }
    }
}
