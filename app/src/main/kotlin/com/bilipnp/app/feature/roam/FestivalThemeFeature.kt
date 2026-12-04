package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「禁用节日主题」的装钩层（site 218）。
 *
 * ## 这一项为什么没有自己的 hook
 * 语义来自漫游X 整合包的逆向取证（见 [FestivalThemePolicy] 的 KDoc）：
 * 它就是在**空间接口 JSON 改写**里删掉 `data.common_equip`，没有独立的宿主方法可钩。
 *
 * 本模块已经有一条成熟的空间 JSON 通道（[SpaceJsonPolicy.rewrite]，由
 * [SpaceJsonFeature] site105/112 与 [SpaceOkRetroHook] site174 两处调用），
 * 删除逻辑直接挂在那里，**不需要也不应该**再单独 hook 一个方法 ——
 * 多挂一处只会多一个漂移点。
 *
 * 所以这个类只做两件事：
 * 1. 在 `HookRegistry` 里登记 site 218，让报告里能看出这项是否接线；
 * 2. 检查宿主是否真的带 `common_equip` 字段（`classes10` / `classes30` 实测有），
 *    没有就如实标 MISS —— 不假装成功。
 *
 * 开关**每次改写现查**（[FestivalThemePolicy.enabled]），菜单里改完免重启。
 */
internal object FestivalThemeFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 9.21 里带 `common_equip` 的类（`classes30` 的皮肤模型，用于探测字段是否还在）。 */
    private const val CLS_SKIN = "tv.danmaku.bili.ui.theme.api.BiliSkin"

    /**
     * 幂等守卫：`Module.kt` 的 `roam.festival` 与 `RoamFeature.installMiscOnly`
     * 都会调本方法（entryOnly 走后者，完整模式走前者），不加守卫会重复注册 site 218。
     */
    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        if (!RoamFeature.enabled()) {
            HookRegistry.register(
                F, FestivalThemePolicy.SITE, FestivalThemePolicy.SIG,
                resolved = true, armed = false, reason = "roam master/feature off (gate)",
            )
            return
        }

        // 探测：宿主模型里还有没有 common_equip 这个字段的载体。
        // 拿不到类不算失败（字段可能在别的模型上），只作为 reason 里的说明。
        val skinCls = runCatching { Class.forName(CLS_SKIN, false, cl) }.getOrNull()
        val hasCarrier = skinCls != null

        HookRegistry.register(
            F, FestivalThemePolicy.SITE, FestivalThemePolicy.SIG,
            resolved = true,
            armed = true,
            reason = if (hasCarrier) {
                "strip data.${FestivalThemePolicy.FIELD_COMMON_EQUIP} in space json rewrite " +
                    "(carrier=$CLS_SKIN, switch read per call)"
            } else {
                "strip data.${FestivalThemePolicy.FIELD_COMMON_EQUIP} in space json rewrite " +
                    "(carrier class not found, field may still exist elsewhere)"
            },
        )
        Logger.i(
            "roam",
            "festival_theme wired: strip ${FestivalThemePolicy.FIELD_COMMON_EQUIP} " +
                "(carrier=${if (hasCarrier) "ok" else "missing"})",
        )
    }
}
