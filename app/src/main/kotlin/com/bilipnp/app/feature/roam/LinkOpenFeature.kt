package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 在外部浏览器打开链接（批次7 E 区第 4 项，上游键 `force_browser`）。
 *
 * ## 上游语义
 * 见 [LinkOpenPolicy] 文件头（逐行核对 `Ih.java` L41 + `Q0.java` L300-312 + `C0301nf.java`）：
 * 钩 `android.app.Instrumentation#execStartActivity`，把目标是 `*MWebActivity`
 * 且 host 非 B 站域的 Intent 换成 `ACTION_VIEW`（`args[4]` 原地替换）。
 *
 * ## 本模块实现（与上游同锚点，不复刻上游的钩子库）
 * - **site30（主）**：枚举 `Instrumentation#execStartActivity` 的**全部重载**
 *   （`declaredMethods.filter { it.name == "execStartActivity" }`），逐个挂钩；
 *   Intent 参数下标**动态求**（`parameterTypes` 里 `Intent::class.java` 的位置），
 *   不硬编码 4 —— Android 各版本该方法参数个数确实不同（6 参老版 / 7 参新版），
 *   动态求下标对两者都成立；
 * - **site31（兜底）**：钩 `android.app.Activity#onCreate(Bundle)`，只对
 *   `javaClass.name` 以 `MWebActivity` 结尾的实例动作（外置 + `finish()`）。
 *   兜底**只在 site30 一个都没装上时才安装** —— 否则一次跳转会既被 site30 改写、
 *   又被 site31 处理（重复外置），这是刻意的互斥。
 *
 * ## 为什么用 `chain.proceed(newArgs)` 而不是"改 args 再 proceed()"
 * libxposed Modern API 的 `Chain` **没有 setArg**（API 102 实测：
 * `getArgs()` / `getArg(int)` / `proceed()` / `proceed(Object[])` / `proceedWith(...)`）。
 * 原地改 `getArgs()` 返回的列表**不保证**回写到底层参数数组，故走
 * `proceed(改写后的数组)` 这一有契约保证的路径（长度必须与 `args` 一致）。
 *
 * ## 诚实的边界（不粉饰）
 * - `execStartActivity` 只覆盖**从 Activity 发起**的跳转。非 Activity 上下文
 *   （Service/Application/Receiver）走 `ContextImpl` → `ActivityTaskManager`，不经过 Instrumentation；
 *   而 B 站的内置浏览器跳转都是页面内点击，出口在 Activity —— 这条覆盖是够的。
 * - 开关默认关（BLOCKER-3：装上即无行为变化）；关时**不装任何钩**。
 * - 站内域（`*.bilibili.com` / `*.b23.tv`）与深链（非 http/https）永不外置，
 *   见 [LinkOpenPolicy.decide] 的真值表。
 */
internal object LinkOpenFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 站点号：site27/28/29 已被 CopyGuardFeature 占用，site26 被 JsonHookFeature 占用。 */
    internal const val SITE_INSTRUMENT = 30
    internal const val SITE_FALLBACK = 31

    internal const val SIG_INSTRUMENT = "roam.force_browser(Instrumentation.execStartActivity)"
    internal const val SIG_FALLBACK = "roam.force_browser(Activity.onCreate fallback)"

    // ------------------------------------------------------------------ 开关

    internal fun linkOpenOn(): Boolean = Prefs.bool(Prefs.K_ROAM_FORCE_BROWSER)

    // ------------------------------------------------------------------ 安装

    fun install(xp: XposedInterface, @Suppress("UNUSED_PARAMETER") cl: ClassLoader) {
        // 框架锚点，不需要宿主 ClassLoader（`Instrumentation`/`Activity` 都在 bootclasspath）。
        if (!RoamFeature.enabled()) {
            registerBoth(resolved = true, armed = false, reason = "roam master/feature off (gate)")
            return
        }
        if (!linkOpenOn()) {
            registerBoth(resolved = true, armed = false, reason = "roam.force_browser off (default false)")
            return
        }
        val primaryArmed = installInstrumentHook(xp)
        if (primaryArmed) {
            // 主锚点已就位 → 刻意不装兜底（避免同一次跳转被处理两遍）。
            HookRegistry.register(
                F, SITE_FALLBACK, SIG_FALLBACK, resolved = true, armed = false,
                reason = "primary anchor (Instrumentation.execStartActivity) armed; fallback intentionally skipped",
            )
        } else {
            installActivityFallback(xp)
        }
        Logger.i("roam", "force_browser install primary=$primaryArmed")
        Logger.i("roam", HookRegistry.report())
    }

    private fun registerBoth(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE_INSTRUMENT, SIG_INSTRUMENT, resolved, armed, reason)
        HookRegistry.register(F, SITE_FALLBACK, SIG_FALLBACK, resolved, armed, reason)
    }

    // ------------------------------------------------------------------ site30

    /** @return 是否至少挂上一个 `execStartActivity` 重载。 */
    private fun installInstrumentHook(xp: XposedInterface): Boolean {
        val overloads = runCatching {
            Instrumentation::class.java.declaredMethods
                .filter { it.name == "execStartActivity" }
                .sortedBy { it.parameterCount }
        }.getOrNull().orEmpty()

        if (overloads.isEmpty()) {
            HookRegistry.register(
                F, SITE_INSTRUMENT, SIG_INSTRUMENT, resolved = false, armed = false,
                reason = "Instrumentation#execStartActivity not resolvable (no overload declared)",
            )
            return false
        }

        var armed = 0
        for (method in overloads) {
            // F11：每个重载一条登记（签名带参数个数），report() 才能如实反映「挂了几条」。
            // 此前把 id 手工拼成 "<makeId>#<intentIndex>"、最后只登记 1 条汇总，于是 HookRegistry
            // 的唯一性断言形同虚设，日志口径（armed N/M）也和真实钩数不符。
            val sig = sigOf(method.parameterCount)
            val intentIndex = method.parameterTypes.indexOfFirst { it == Intent::class.java }
            if (intentIndex < 0) {
                HookRegistry.register(
                    F, SITE_INSTRUMENT, sig, resolved = true, armed = false,
                    reason = "overload has no Intent parameter (nothing to rewrite)",
                )
                continue
            }
            val ok = runCatching {
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_INSTRUMENT, sig))
                    .intercept { chain -> interceptStartActivity(chain, intentIndex) }
                true
            }.getOrElse {
                Logger.w("roam", "force_browser hook(${method.parameterCount}args) failed: ${it.javaClass.simpleName}")
                false
            }
            if (ok) armed++
            HookRegistry.register(
                F, SITE_INSTRUMENT, sig, resolved = true, armed = ok,
                reason = if (ok) {
                    "rewrites external MWebActivity intents to ACTION_VIEW (Intent arg #$intentIndex)"
                } else {
                    "hook() rejected by framework for this overload"
                },
            )
        }
        return armed > 0
    }

    /** 重载级签名（F11）：`roam.force_browser(Instrumentation.execStartActivity)/<参数个数>`。 */
    private fun sigOf(paramCount: Int): String = "$SIG_INSTRUMENT/$paramCount"

    /** 单次 `execStartActivity` 调用的改写逻辑（与上游 `Q0` case11 一一对应）。 */
    private fun interceptStartActivity(chain: XposedInterface.Chain, intentIndex: Int): Any? {
        val intent = chain.args.getOrNull(intentIndex) as? Intent ?: return chain.proceed()
        val uri = intent.data
        val action = LinkOpenPolicy.decide(
            forceBrowserOn = linkOpenOn(),
            componentClassName = intent.component?.className,
            scheme = uri?.scheme,
            authority = uri?.authority,
        )
        if (action != LinkOpenAction.OPEN_EXTERNAL || uri == null) return chain.proceed()

        Logger.d(
            "roam",
            LinkOpenPolicy.describe(intent.component?.className, uri.scheme, uri.authority, action),
        )
        val rewritten = Intent(LinkOpenPolicy.EXTERNAL_ACTION).setData(uri)
        val newArgs = chain.args.toMutableList().also { it[intentIndex] = rewritten }
        return chain.proceed(newArgs.toTypedArray())
    }

    // ------------------------------------------------------------------ site31

    /**
     * 兜底路径：内置浏览器 Activity 已经建起来了，就在 `onCreate` 之后把用户送出门再关掉自己。
     * 只在 site30 完全没挂上时安装。
     */
    private fun installActivityFallback(xp: XposedInterface) {
        val onCreate = runCatching {
            Activity::class.java.getDeclaredMethod("onCreate", Bundle::class.java)
        }.getOrNull()
        if (onCreate == null) {
            HookRegistry.register(
                F, SITE_FALLBACK, SIG_FALLBACK, resolved = false, armed = false,
                reason = "Activity#onCreate(Bundle) not resolvable",
            )
            return
        }
        val armed = runCatching {
            xp.hook(onCreate)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_FALLBACK, SIG_FALLBACK))
                .intercept { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? Activity)?.let { rewriteHostActivity(it) }
                    result
                }
            true
        }.getOrElse {
            Logger.w("roam", "force_browser activity fallback failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE_FALLBACK, SIG_FALLBACK, resolved = true, armed = armed,
            reason = if (armed) "fallback: Activity#onCreate → external + finish() for *MWebActivity (used only when Instrumentation anchor missed)"
            else "hook() rejected by framework",
        )
    }

    private fun rewriteHostActivity(activity: Activity) {
        val hostName = activity.javaClass.name
        if (!LinkOpenPolicy.isWebActivity(hostName)) return
        val uri = activity.intent?.data ?: return
        val action = LinkOpenPolicy.decide(
            forceBrowserOn = linkOpenOn(),
            componentClassName = hostName,
            scheme = uri.scheme,
            authority = uri.authority,
        )
        if (action != LinkOpenAction.OPEN_EXTERNAL) return
        runCatching {
            activity.startActivity(Intent(LinkOpenPolicy.EXTERNAL_ACTION).setData(uri))
            activity.finish()
            Logger.i("roam", "force_browser fallback " + LinkOpenPolicy.describe(hostName, uri.scheme, uri.authority, action))
        }.onFailure {
            Logger.w("roam", "force_browser fallback start failed: ${it.javaClass.simpleName}")
        }
    }
}
