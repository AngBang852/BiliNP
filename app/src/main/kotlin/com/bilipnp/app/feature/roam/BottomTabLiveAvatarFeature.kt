package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field

/**
 * 底栏「隐藏关注直播头像」+「净化红点」的 9.21 装钩层（site173）。
 *
 * 9.21 的底栏是 Compose `HomeBottomTabContainer`，不再读旧的
 * `MainResourceManager$Tab.redDot`；角标与头像都通过
 * `HomeFrameViewModel.z1(UpdateBottomTabBadgeAction)` 派发：
 * - action（默认包 `q8w2`）第 2 参 `ldd` = **数字红点 badge**；
 * - action 第 3 参 `tlp0` = **正在直播 UP 的头像 cover**。
 *
 * ## 2026-12-05 修复（用户：「净化红点、隐藏直播头像没有生效，有时还会出现」）
 *
 * 原来只钩 `z1(kce)` 并按**字段名** `"badge"` 去剥 —— 但 `q8w2` 的真实字段名是
 * **`a`(key) / `b`(badge) / `c`(cover)**（9.21.0 classes30 反编译：
 * `public final ldd b; public final tlp0 c;`），`"badge"`/`"cover"` 只出现在 `toString()` 的
 * 文案里。于是 `getDeclaredField("badge")` 恒为 null，红点从没被剥掉；日志里
 * `bottom_clean armed=true` 之后再无 `stripped` 一行，就是这条静默失效的证据。
 *
 * 现在改成**按类型剥**（不认字段名，R8 改名字也不影响）：
 * - 字段类型是 `ldd`（BadgeData）⇒ 是红点；
 * - 字段类型是 `tlp0`（HomeBottomTabCoverState）⇒ 是头像 cover。
 *
 * 同时保留两条钩点：
 * 1. **`q8w2` 的 3 参构造器**（首选）：action 刚构造出来、还没投递，直接换参数最干净；
 * 2. **`HomeFrameViewModel.z1(kce)`**（兜底）：构造器内联或被别处复用时仍能剥。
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
    internal const val BADGE_CLASS = "ldd"
    internal const val VIEW_MODEL_CLASS = "tv.danmaku.bili.khome.vm.HomeFrameViewModel"
    internal const val VIEW_MODEL_DISPATCH = "z1"

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)

    /** 纯判定：开关开且对应参数非空才需要剥掉。 */
    internal fun shouldStrip(enabled: Boolean, cover: Any?): Boolean = enabled && cover != null

    /** 只装一次（早装 + 之后任何兜底入口都调这里，重复调用直接返回）。 */
    private val guard = java.util.concurrent.atomic.AtomicBoolean(false)
    private val dbgCtor = java.util.concurrent.atomic.AtomicInteger(0)
    private val dbgDispatch = java.util.concurrent.atomic.AtomicInteger(0)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!guard.compareAndSet(false, true)) return
        // ★ 2026-12-05：不在装钩阶段按开关早退。
        //   早装发生在 `onPackageLoaded`（Prefs 还没 init），读开关只会拿到默认 false；
        //   而且开关是运行时可切换的，装钩阶段就该无条件挂上，由拦截器逐次现查。
        val ctorArmed = installActionCtor(xp, cl)
        val dispatchArmed = installDispatch(xp, cl)
        val armed = ctorArmed || dispatchArmed
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = when {
                ctorArmed && dispatchArmed -> "strip badge/cover on $ACTION_CLASS.<init> + $VIEW_MODEL_CLASS#$VIEW_MODEL_DISPATCH"
                ctorArmed -> "strip badge/cover on $ACTION_CLASS.<init>"
                dispatchArmed -> "strip badge/cover on $VIEW_MODEL_CLASS#$VIEW_MODEL_DISPATCH"
                else -> "$ACTION_CLASS.<init> / $VIEW_MODEL_CLASS#$VIEW_MODEL_DISPATCH not found"
            },
        )
        Logger.i("roam", "bottom_clean armed=$armed ctor=$ctorArmed dispatch=$dispatchArmed site=$SITE")
    }

    /**
     * 首选钩点：`q8w2` 的 `(String key, ldd badge, tlp0 cover)` 构造器。
     *
     * 命中时直接替换 `chain.args`：第 2 参（badge）置 null、第 3 参（cover）置 null。
     * 按**参数类型**定位而不是下标 —— 参数顺序被 R8 调整也不会误伤 key。
     */
    private fun installActionCtor(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val actionCls = Class.forName(ACTION_CLASS, false, cl)
        val bagdeIdx = IntArray(1) { -1 }
        val coverIdx = IntArray(1) { -1 }
        val ctor = actionCls.declaredConstructors.firstOrNull { c ->
            // 3 参：String + ldd + tlp0（类型名匹配，宿主 ClassLoader 下别比较 Class 身份）
            if (c.parameterCount != 3) return@firstOrNull false
            val names = c.parameterTypes.map { it.name }
            val hasBadge = names.any { it == BADGE_CLASS || it.endsWith(".$BADGE_CLASS") }
            val hasCover = names.any { it == COVER_CLASS || it.endsWith(".$COVER_CLASS") }
            if (hasBadge) bagdeIdx[0] = names.indexOfFirst { it == BADGE_CLASS || it.endsWith(".$BADGE_CLASS") }
            if (hasCover) coverIdx[0] = names.indexOfFirst { it == COVER_CLASS || it.endsWith(".$COVER_CLASS") }
            hasBadge || hasCover
        } ?: return false
        ctor.isAccessible = true
        val id = HookRegistry.makeId(F, SITE, "bottom_clean#$ACTION_CLASS.<init>")
        xp.hook(ctor).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
            .intercept { chain ->
                val stripRedDot = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
                val stripCover = Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
                // ★ 2026-12-07 诊断：用户报「底栏去头像和红点没生效」，但
                //   `bottom_clean armed=true` 说明钩子装上了。先看这条到底有没有被调到、
                //   以及开关读到什么值 —— 分清「钩点没命中」与「开关没开」两种根因。
                if (dbgCtor.incrementAndGet() <= 5) {
                    Logger.i(
                        "roam",
                        "bottom_clean: ctor CALLED reddot=$stripRedDot cover=$stripCover args=" +
                            chain.args.joinToString(",") { it?.javaClass?.simpleName ?: "null" },
                    )
                }
                if (!stripRedDot && !stripCover) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                var touched = false
                if (stripRedDot && bagdeIdx[0] >= 0 && bagdeIdx[0] < args.size && args[bagdeIdx[0]] != null) {
                    args[bagdeIdx[0]] = null
                    touched = true
                }
                if (stripCover && coverIdx[0] >= 0 && coverIdx[0] < args.size && args[coverIdx[0]] != null) {
                    args[coverIdx[0]] = null
                    touched = true
                }
                if (touched) {
                    Logger.i("roam", "bottom_clean: ctor badge=${stripRedDot} cover=${stripCover}")
                    chain.proceed(args)
                } else {
                    chain.proceed()
                }
            }
        Logger.i("roam", "bottom_clean ctor armed badge=${bagdeIdx[0]} cover=${coverIdx[0]}")
        true
    }.getOrElse {
        Logger.w("roam", "bottom_clean ctor failed: ${it.javaClass.simpleName}")
        false
    }

    /**
     * 兜底钩点：`HomeFrameViewModel#z1(kce)`。
     *
     * 直接按**字段类型**剥（不认字段名）：`ldd` = 红点、`tlp0` = 头像。
     * 2026-12-05 之前这里按 `"badge"` 找字段，恒 null，从未生效。
     */
    private fun installDispatch(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val vmCls = Class.forName(VIEW_MODEL_CLASS, false, cl)
        val method = vmCls.methods.firstOrNull {
            it.name == VIEW_MODEL_DISPATCH && it.parameterCount == 1 && !it.parameterTypes[0].isPrimitive
        } ?: return false
        method.isAccessible = true
        val id = HookRegistry.makeId(F, SITE, "bottom_clean#${VIEW_MODEL_CLASS}.${VIEW_MODEL_DISPATCH}")
        xp.hook(method).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
            .intercept { chain ->
                val arg = chain.args.getOrNull(0)
                // ★ 2026-12-07 诊断：同上，先确认这条兜底钩点有没有被调到。
                if (dbgDispatch.incrementAndGet() <= 5) {
                    Logger.i(
                        "roam",
                        "bottom_clean: z1 CALLED arg=" + (arg?.javaClass?.simpleName ?: "null"),
                    )
                }
                if (arg != null) {
                    runCatching {
                        val stripRedDot = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
                        val stripCover = Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
                        if (stripRedDot || stripCover) {
                            var touched = false
                            if (stripRedDot && clearFieldByType(arg, BADGE_CLASS) != null) touched = true
                            if (stripCover && clearFieldByType(arg, COVER_CLASS) != null) touched = true
                            if (touched) {
                                Logger.i("roam", "bottom_clean: z1 stripped dispatched=${arg.javaClass.name}")
                            }
                        }
                    }
                }
                chain.proceed()
            }
        true
    }.getOrElse {
        Logger.w("roam", "bottom_clean dispatch failed: ${it.javaClass.simpleName}")
        false
    }

    /**
     * 把对象里**类型名匹配**的那个字段置 null。
     *
     * @return "badge"/"cover" 之一表示已清空；null 表示没找到该类型字段、字段本来就是 null、
     *         或反射写失败。
     */
    private fun clearFieldByType(target: Any, typeName: String): String? {
        val f: Field = findFieldByType(target, typeName) ?: return null
        return runCatching {
            if (f.get(target) == null) return null
            f.set(target, null)
            typeName
        }.getOrNull()
    }

    private fun findFieldByType(target: Any, typeName: String): Field? =
        runCatching {
            var c: Class<*>? = target.javaClass
            while (c != null) {
                val f = c.declaredFields.firstOrNull {
                    it.type.name == typeName || it.type.simpleName == typeName
                }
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
