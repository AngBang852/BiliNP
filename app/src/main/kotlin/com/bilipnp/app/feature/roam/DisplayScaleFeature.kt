package com.bilipnp.app.feature.roam

import android.content.res.Resources
import android.util.DisplayMetrics
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.WeakHashMap

/**
 * 「调整显示大小」（site 114）的装钩层。
 *
 * 唯一锚点是框架方法 `android.content.res.Resources#getDisplayMetrics()`：
 * 宿主里所有 `dp/sp → px` 的换算最终都读这份 metrics，所以在它上面按比例缩放即可
 * 整体放大/缩小 APP 内显示内容（半装边界见 [DisplayScalePolicy] 的 KDoc）。
 *
 * **不重复缩放**：每个 `DisplayMetrics` 实例第一次被看到时记下原始三元组，
 * 之后切档一律从原始值重算；关闭时把原始值写回去。用 `WeakHashMap` 记账，
 * 宿主自己新建/丢弃的 metrics 不会被本模块长期持有。
 */
internal object DisplayScaleFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    internal const val TAG = "display_scale"

    /** `DisplayMetrics` 实例 → 最近一次施加的比例。 */
    private val applied = WeakHashMap<DisplayMetrics, Float>()

    /** `DisplayMetrics` 实例 → 原始 `[density, scaledDensity, densityDpi]`。 */
    private val base = WeakHashMap<DisplayMetrics, FloatArray>()

    internal fun configured(): Float? =
        DisplayScalePolicy.parse(Prefs.string(DisplayScalePolicy.KEY, DisplayScalePolicy.OFF))

    internal fun enabled(): Boolean = RoamFeature.enabled() && configured() != null

    internal fun install(xp: XposedInterface) {
        applied.clear()
        base.clear()
        var resolved = false
        var armed = false
        val method = runCatching {
            Resources::class.java.getDeclaredMethod(DisplayScalePolicy.METHOD_GET_DISPLAY_METRICS)
        }.getOrNull()
        if (method != null) {
            resolved = true
            if (enabled()) {
                armed = runCatching {
                    xp.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, DisplayScalePolicy.SITE, DisplayScalePolicy.SIG))
                        .intercept { chain ->
                            val metrics = chain.proceed()
                            runCatching { apply(metrics as? DisplayMetrics, configured()) }
                            metrics
                        }
                    true
                }.getOrElse { false }
            }
        }
        HookRegistry.register(
            F,
            DisplayScalePolicy.SITE,
            DisplayScalePolicy.SIG,
            resolved = resolved,
            armed = armed,
            reason = when {
                !resolved -> "${DisplayScalePolicy.HOST_RESOURCES}#" +
                    "${DisplayScalePolicy.METHOD_GET_DISPLAY_METRICS}() not resolvable"
                !enabled() -> "开关关闭（取值 " +
                    "${Prefs.string(DisplayScalePolicy.KEY, DisplayScalePolicy.OFF)}）"
                !armed -> "hook rejected"
                else -> DisplayScalePolicy.describe(configured())
            },
        )
        val state = if (armed) "ARMED" else "MISSED"
        val scaleText = configured()?.let { DisplayScalePolicy.trim(it) } ?: DisplayScalePolicy.OFF
        Logger.i(
            "roam",
            "display_scale batch24: ${DisplayScalePolicy.SITE}=$state" +
                "  [site${DisplayScalePolicy.SITE} " +
                "${DisplayScalePolicy.HOST_RESOURCES}#${DisplayScalePolicy.METHOD_GET_DISPLAY_METRICS}]" +
                " scale=$scaleText",
        )
    }

    /**
     * 把比例施加到一份 metrics 上；`scale == null` 时还原原始值。
     *
     * 幂等：同一个实例 + 同一个比例只施加一次，切换档位从原始值重算。
     */
    @Suppress("DEPRECATION") // scaledDensity 在新 SDK 被标 deprecated，但 7.4.0 宿主仍按它算 sp
    internal fun apply(metrics: DisplayMetrics?, scale: Float?) {
        if (metrics == null) return
        if (scale == null) {
            val orig = base.remove(metrics) ?: return
            metrics.density = orig[0]
            metrics.scaledDensity = orig[1]
            metrics.densityDpi = orig[2].toInt()
            applied.remove(metrics)
            return
        }
        if (applied[metrics] == scale) return
        val orig = base.getOrPut(metrics) {
            floatArrayOf(metrics.density, metrics.scaledDensity, metrics.densityDpi.toFloat())
        }
        val next = DisplayScalePolicy.scaled(orig[0], orig[1], orig[2].toInt(), scale)
        metrics.density = next[0]
        metrics.scaledDensity = next[1]
        metrics.densityDpi = next[2].toInt()
        applied[metrics] = scale
    }

    /** 只给单测/诊断用：当前被记账的实例数。 */
    internal fun trackedCount(): Int = applied.size
}
