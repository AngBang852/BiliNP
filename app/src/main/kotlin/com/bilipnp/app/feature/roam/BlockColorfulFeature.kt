package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 清单行 200「过滤渐变色弹幕」的装钩层（site 52）。
 *
 * 钩 `DanmuPlayerConfig;->getPlayerDanmakuBlockcolorful()Z`（零参、返回 boolean）并恒返回
 * [BlockColorfulPolicy.DESIRED]；主类找不到时退到 `DanmuDefaultPlayerConfig` 的同名方法。
 *
 * 口径：后置改写（`chain.proceed()` 之后覆盖），只覆盖这一个布尔；
 * 取不到类/方法一律 fail-soft 并如实登记 reason。
 */
internal object BlockColorfulFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val GATE_OFF = "master/roam feature off or 过滤渐变色弹幕关"

    internal fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_BLOCK_COLORFUL_DM)

    internal fun summary(): String = BlockColorfulPolicy.describe(enabled())

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(BlockColorfulPolicy.SIG, false, false, GATE_OFF)
            register(BlockColorfulPolicy.SIG_FALLBACK, false, false, GATE_OFF)
            return
        }
        val primary = resolve(cl, BlockColorfulPolicy.HOST_CLASS)
        val fallback = if (primary == null) resolve(cl, BlockColorfulPolicy.HOST_CLASS_FALLBACK) else null
        arm(xp, primary, BlockColorfulPolicy.SIG, BlockColorfulPolicy.HOST_CLASS)
        arm(xp, fallback, BlockColorfulPolicy.SIG_FALLBACK, BlockColorfulPolicy.HOST_CLASS_FALLBACK)
        Logger.i("roam", HookRegistry.report())
    }

    private fun resolve(cl: ClassLoader, className: String): java.lang.reflect.Method? {
        val hostClass = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return null
        return hostClass.declaredMethods.firstOrNull {
            it.name == BlockColorfulPolicy.METHOD_GET_BLOCK_COLORFUL &&
                it.parameterCount == 0 &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
    }

    private fun arm(
        xp: XposedInterface,
        method: java.lang.reflect.Method?,
        sig: String,
        className: String,
    ) {
        if (method == null) {
            register(sig, false, false, "$className#${BlockColorfulPolicy.METHOD_GET_BLOCK_COLORFUL}()Z not found")
            return
        }
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, BlockColorfulPolicy.SITE, sig))
                .intercept { chain ->
                    val original = chain.proceed()
                    if (original == BlockColorfulPolicy.DESIRED) {
                        original
                    } else {
                        BlockColorfulPolicy.DESIRED
                    }
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            sig, true, armed,
            if (armed) {
                "armed on $className#${BlockColorfulPolicy.METHOD_GET_BLOCK_COLORFUL}()Z -> ${BlockColorfulPolicy.DESIRED}"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, BlockColorfulPolicy.SITE, sig, resolved, armed, reason)
    }
}
