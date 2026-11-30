package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 底栏「隐藏关注直播头像」+「净化红点」的 9.21 装钩层（site173）。
 *
 * 9.21 的底栏是 Compose `HomeBottomTabContainer`，不再读旧的
 * `MainResourceManager$Tab.redDot`；角标与头像都通过
 * `HomeFrameViewModel.z1(UpdateBottomTabBadgeAction)` 派发：
 * - action（默认包 `q8w2`）第 2 参 `ldd` = **数字红点 badge**；
 * - action 第 3 参 `tlp0` = **正在直播 UP 的头像 cover**；
 *
 * 本钩子在 action 构造时：
 * - 「净化红点」开启 → badge 置 null（不再显示数字角标）；
 * - 「隐藏直播头像」开启 → cover 置 null（不再显示头像）。
 *
 * 旧宿主仍走 TabResponse / MainResourceManager$Tab.redDot 兜底（见
 * [BottomBarFeature] / [JsonHookFeature]）。
 */
internal object BottomTabLiveAvatarFeature {

    internal const val SITE = 173
    internal const val SIG = "roam.bottom.badge_cover_strip(9.21 UpdateBottomTabBadgeAction)"

    /** 9.21 的 action 类（默认包，真机 dex 实测）。 */
    internal const val ACTION_CLASS = "q8w2"
    internal const val COVER_CLASS = "tlp0"
    internal const val VIEW_MODEL_CLASS = "tv.danmaku.bili.khome.vm.HomeFrameViewModel"
    internal const val VIEW_MODEL_DISPATCH = "z1"

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)

    /** 任一底栏开关开启就值得装钩；具体剥哪个回调里各自判定（开关可即时生效）。 */
    internal fun needInstall(): Boolean =
        Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR) ||
            Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)

    /** 纯判定：开关开且对应参数非空才需要剥掉。 */
    internal fun shouldStrip(enabled: Boolean, cover: Any?): Boolean = enabled && cover != null

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!needInstall()) {
            HookRegistry.register(
                F, SITE, SIG, resolved = true, armed = false,
                reason = "两个开关都没开",
            )
            return
        }
        // 直接挂 9.21 的派发点 `HomeFrameViewModel#z1(kce)`：把正在构造的 action
        // 里的 badge / cover 字段剥掉，比钩构造器可靠（R8 可能内联构造路径）。
        val vmCls = runCatching { Class.forName(VIEW_MODEL_CLASS, false, cl) }.getOrNull()
        val armOutcome = runCatching arm@{
            if (vmCls == null) return@arm OkHttpJsonRewrite.Outcome(false, false, "$VIEW_MODEL_CLASS not found")
            val method = vmCls.methods.firstOrNull {
                it.name == VIEW_MODEL_DISPATCH && it.parameterCount == 1 && !it.parameterTypes[0].isPrimitive
            } ?: return@arm OkHttpJsonRewrite.Outcome(true, false, "$VIEW_MODEL_CLASS#$VIEW_MODEL_DISPATCH(kce) not found")
            method.isAccessible = true
            val id = HookRegistry.makeId(F, SITE, "bottom_clean#${VIEW_MODEL_CLASS}.${VIEW_MODEL_DISPATCH}")
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(id)
                .intercept { chain ->
                    val arg = chain.args.getOrNull(0)
                    if (arg != null) {
                        runCatching {
                            val stripRedDot = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
                            val stripCover = Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
                            var touched = false
                            if (stripRedDot) {
                                findFieldByName(arg, "badge")?.let { f ->
                                    f.isAccessible = true
                                    if (f.get(arg) != null) {
                                        f.set(arg, null)
                                        touched = true
                                        Logger.i("roam", "bottom_clean: z1 badge stripped")
                                    }
                                }
                            }
                            if (stripCover) {
                                findFieldByType(arg, COVER_CLASS)?.let { f ->
                                    f.isAccessible = true
                                    if (f.get(arg) != null) {
                                        f.set(arg, null)
                                        touched = true
                                        Logger.i("roam", "bottom_clean: z1 cover stripped")
                                    }
                                }
                            }
                            if (touched) {
                                Logger.i("roam", "bottom_clean: dispatched=${arg.javaClass.name}")
                            }
                        }
                    }
                    chain.proceed()
                }
            OkHttpJsonRewrite.Outcome(true, true,
                "strip badge/cover on ${VIEW_MODEL_CLASS}#${VIEW_MODEL_DISPATCH}")
        }.getOrElse {
            OkHttpJsonRewrite.Outcome(true, false, "hook failed: ${it.javaClass.simpleName}")
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = armOutcome.resolved, armed = armOutcome.armed,
            reason = armOutcome.reason,
        )
        Logger.i("roam", "bottom_clean armed=${armOutcome.armed} site=$SITE reason=${armOutcome.reason}")

        if (!armOutcome.armed) installCtorFallback(xp, cl)
    }

    /** 旧路径 / 兜底：直接钩 3 参构造器。 */
    private fun installCtorFallback(xp: XposedInterface, cl: ClassLoader) {
        val actionCls = runCatching { Class.forName(ACTION_CLASS, false, cl) }.getOrNull()
        val coverCls = runCatching { Class.forName(COVER_CLASS, false, cl) }.getOrNull()
        if (actionCls == null || coverCls == null) return
        val ctor = actionCls.declaredConstructors.firstOrNull {
            it.parameterCount == 3 && it.parameterTypes[2] == coverCls
        } ?: return
        ctor.isAccessible = true
        runCatching {
            xp.hook(ctor)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "bottom_clean#q8w2.ctor"))
                .intercept { chain ->
                    val args = chain.args.toTypedArray()
                    if (args.size == 3) {
                        val stripRedDot = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
                        val stripCover = Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
                        if (stripRedDot && args[1] != null) {
                            args[1] = null
                            Logger.i("roam", "bottom_clean: ctor reddot badge stripped")
                        }
                        if (stripCover && args[2] != null) {
                            args[2] = null
                            Logger.i("roam", "bottom_clean: ctor cover stripped")
                        }
                        if (stripRedDot || stripCover) {
                            return@intercept chain.proceed(args)
                        }
                    }
                    chain.proceed()
                }
            Logger.i("roam", "bottom_clean ctor fallback armed")
        }.onFailure { Logger.w("roam", "bottom_clean ctor fallback failed: ${it.javaClass.simpleName}") }
    }

    private fun findFieldByName(target: Any, name: String): java.lang.reflect.Field? =
        runCatching {
            var c: Class<*>? = target.javaClass
            while (c != null) {
                val f = runCatching { c.getDeclaredField(name) }.getOrNull()
                if (f != null) return f
                c = c.superclass
            }
            null
        }.getOrNull()

    private fun findFieldByType(target: Any, typeName: String): java.lang.reflect.Field? =
        runCatching {
            var c: Class<*>? = target.javaClass
            while (c != null) {
                val f = c.declaredFields.firstOrNull { it.type.name == typeName || it.type.simpleName == typeName }
                if (f != null) {
                    f.isAccessible = true
                    return f
                }
                c = c.superclass
            }
            null
        }.getOrNull()

    private const val F = HookRegistry.FEATURE_ROAM
}
