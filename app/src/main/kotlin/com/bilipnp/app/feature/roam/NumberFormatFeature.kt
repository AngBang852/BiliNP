package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「数量精确展示」（site 106）的装钩层。
 *
 * 钩宿主格式化工具 `com.bilibili.base.util.NumberFormat` 的「数量」方法（首参 int/long、返回 String），
 * 直接返回原样数字。语义与取舍见 [NumberFormatPolicy]。
 */
internal object NumberFormatFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 短状态行（`HookRegistry.report()` 超 8192 字符会被 Logger 脱敏，见批次13 教训）。 */
    private val statuses = linkedMapOf<Int, String>()

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(NumberFormatPolicy.KEY)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        if (!enabled()) {
            register(resolved = false, armed = false, reason = "开关关闭，未钩", armedMethods = 0, candidates = 0)
            log()
            return
        }
        val cls = runCatching { Class.forName(NumberFormatPolicy.HOST_CLASS, false, cl) }.getOrNull()
        if (cls == null) {
            register(false, false, "${NumberFormatPolicy.HOST_CLASS} not found", 0, 0)
            log()
            return
        }
        var candidates = 0
        var armed = 0
        for (m in cls.declaredMethods) {
            val pts = m.parameterTypes
            if (!NumberFormatPolicy.isCountTarget(m.name, pts.getOrNull(0), m.returnType)) continue
            candidates++
            val hooked = runCatching {
                val types = pts.joinToString(",") { it.name }
                val id = HookRegistry.makeId(F, NumberFormatPolicy.SITE, "NumberFormat#${m.name}($types)")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(id)
                    .intercept { chain ->
                        NumberFormatPolicy.exact(chain.args.getOrNull(0)) ?: chain.proceed()
                    }
                true
            }.getOrElse { false }
            if (hooked) armed++
        }
        register(
            resolved = candidates > 0,
            armed = armed > 0,
            reason = if (candidates == 0) {
                "NumberFormat 无 int/long→String 数量方法（宿主改版？）"
            } else {
                "exact-number rewrite armed on $armed/${candidates} count method(s)（比上游宽：不只我的页/空间页）"
            },
            armedMethods = armed,
            candidates = candidates,
        )
        log()
    }

    private fun register(
        resolved: Boolean,
        armed: Boolean,
        reason: String,
        armedMethods: Int,
        candidates: Int,
    ) {
        val ok = HookRegistry.register(F, NumberFormatPolicy.SITE, NumberFormatPolicy.SIG, resolved, armed, reason)
        statuses[NumberFormatPolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED($armedMethods/$candidates)"
            else -> "MISSED"
        }
    }

    private fun log() {
        Logger.i(
            "roam",
            "number_exact batch18: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site${NumberFormatPolicy.SITE} ${NumberFormatPolicy.HOST_CLASS}]",
        )
        Logger.i("roam", HookRegistry.report())
    }
}
