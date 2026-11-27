package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 清单行 142「强制开启泰区评论弹幕」的装钩层（site 56）。
 *
 * 钩 `Lcom/bilibili/bangumi/data/page/detail/entity/e;-><init>(ZZZ)V` 的**前置**：
 * 第 0 个实参（`allow_dm`）是 `false` 时换成 `true`，其余两个参数（`allow_download` /
 * `area_limit`）原样透传。语义与偏离理由见 [ForceCommentPolicy] 的类注释。
 *
 * 三条口径：
 * 1. 只把 `false` 改 `true`（[ForceCommentPolicy.forcedArgs] 已挡住其余情况），
 *    形状不对（参数个数不是 3）一律原样 `proceed`；
 * 2. 该 bean 只在番剧分集详情里构造，因此影响面天然限于番剧；
 * 3. 构造器是 public（`access_flags=65537`），仍按项目惯例先 `isAccessible = true`。
 */
internal object ForceCommentFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val GATE_OFF = "master/roam feature off or 强制开启泰区评论弹幕关"
    private const val CLASS_MISSING = "com.bilibili.bangumi.data.page.detail.entity.e not found"
    private const val METHOD_MISSING = "entity.e#<init>(ZZZ)V not found"

    internal fun enabled(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_FORCE_TH_COMMENT)

    internal fun summary(): String = ForceCommentPolicy.describe(enabled(), null)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = ForceCommentPolicy.SIG
        if (!enabled()) {
            register(sig, false, false, GATE_OFF)
            return
        }
        val hostClass = runCatching { Class.forName(ForceCommentPolicy.HOST_CLASS, false, cl) }.getOrNull()
        if (hostClass == null) {
            register(sig, false, false, CLASS_MISSING)
            return
        }
        val method = hostClass.declaredConstructors.firstOrNull {
            it.parameterCount == ForceCommentPolicy.ARG_COUNT &&
                it.parameterTypes.all { p -> p == java.lang.Boolean.TYPE }
        }
        if (method == null) {
            register(sig, false, false, METHOD_MISSING)
            return
        }
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, ForceCommentPolicy.SITE, sig))
                .intercept { chain ->
                    val forced = ForceCommentPolicy.forcedArgs(chain.args)
                    if (forced == null) {
                        chain.proceed()
                    } else {
                        Logger.i("roam", "force th comment: allow_dm false -> true")
                        chain.proceed(forced)
                    }
                }
        }.exceptionOrNull()
        val armed = failure == null
        register(
            sig, true, armed,
            if (armed) {
                "armed on ${ForceCommentPolicy.HOST_CLASS}#${ForceCommentPolicy.METHOD_INIT}(${ForceCommentPolicy.ARG_COUNT} booleans)"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}"
            },
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun register(sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, ForceCommentPolicy.SITE, sig, resolved, armed, reason)
    }
}
