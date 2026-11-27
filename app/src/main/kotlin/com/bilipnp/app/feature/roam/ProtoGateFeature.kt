package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/**
 * 「把宿主某个零参 boolean getter 恒置为固定值」的**表驱动**装钩层。
 *
 * 参考实现 里有一整类补丁是同一形状：在 protobuf 生成的 `getXxx()Z` 的 `return` 前插两条指令，
 * 把返回值换成常量（`HideFollowButtonPatch` / `TeenagerModePatch` / 若干 `CustomizeXxx` 开关）。
 * 那是**编译期改 const**；LSPosed 模块改不了 const-string，但**后置覆盖 getter 返回值语义等价**
 * —— 调用方拿到的都是同一个布尔，而 getter 本身是纯读字段的叶子方法，覆盖它不会破坏别的逻辑。
 *
 * 因此把这类开关收进一张表：新增一项功能只需在 [GATES] 里加一行。
 *
 * ⚠️ 口径：
 * - 只在对应 `Prefs` 开关**打开**时才解析与装钩；关闭时如实登记 `resolved=false/armed=false`，
 *   不假装已装（评审 2.2 的教训）。
 * - 解析失败（宿主升级换了类名/方法名）**不抛异常**，只把真实原因写进 `HookRegistry`。
 * - 用后置改写（`chain.proceed()` 之后覆盖），不阻止原实现执行 —— 宿主自己的埋点、
 *   懒初始化都照常发生。
 */
internal object ProtoGateFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    /** 站点号基数。避开既有 site 0..9 / 10..30 / 51/52/61.. 的占用区。 */
    internal const val SITE_BASE = 70

    /**
     * 一条「getter 恒置」规则。
     *
     * @param key       `Prefs` 开关（决定这一条是否生效）
     * @param label     诊断用中文名（只出现在日志与 `HookRegistry` 报告里）
     * @param className 宿主类名（dex 描述符的点号写法）
     * @param methodName 零参 getter 名
     * @param desired   期望返回值
     */
    internal data class Gate(
        val key: String,
        val label: String,
        val className: String,
        val methodName: String,
        val desired: Boolean,
    )

    /**
     * 全部规则。
     *
     * 「隐藏关注按钮」（`roam.hide_follow_button`）对应参考实现 `HideFollowButtonPatch` 的三处锚点；
     * 三个宿主类已在本地 7.4.0 dex 中核验在位：
     * `ReplyControl` → classes13.dex、`ModuleAuthor` / `ModuleAuthorForward` → classes11.dex。
     */
    internal val GATES: List<Gate> = listOf(
        Gate(
            Prefs.K_ROAM_HIDE_FOLLOW_BUTTON, "隐藏关注按钮（评论区）",
            "com.bapis.bilibili.main.community.reply.v1.ReplyControl", "getShowFollowBtn", false,
        ),
        Gate(
            Prefs.K_ROAM_HIDE_FOLLOW_BUTTON, "隐藏关注按钮（动态）",
            "com.bapis.bilibili.app.dynamic.v2.ModuleAuthor", "getShowFollow", false,
        ),
        Gate(
            Prefs.K_ROAM_HIDE_FOLLOW_BUTTON, "隐藏关注按钮（转发动态）",
            "com.bapis.bilibili.app.dynamic.v2.ModuleAuthorForward", "getShowFollow", false,
        ),
    )

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        GATES.forEachIndexed { i, gate -> arm(xp, cl, SITE_BASE + i, gate) }
        Logger.i("roam", HookRegistry.report())
    }

    private fun arm(xp: XposedInterface, cl: ClassLoader, site: Int, gate: Gate) {
        val sig = "${gate.className}#${gate.methodName}()Z"
        if (!Prefs.bool(gate.key)) {
            HookRegistry.register(F, site, sig, false, false, "${gate.key}=false（开关关闭，未装钩）")
            return
        }
        val method = resolve(cl, gate)
        if (method == null) {
            HookRegistry.register(F, site, sig, false, false, "$sig not found on host")
            return
        }
        method.isAccessible = true
        val failure = runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sig))
                .intercept { chain ->
                    val original = chain.proceed()
                    if (original == gate.desired) original else gate.desired
                }
        }.exceptionOrNull()
        val armed = failure == null
        HookRegistry.register(
            F, site, sig, true, armed,
            if (armed) {
                "${gate.label}: $sig -> ${gate.desired}"
            } else {
                "hook() failed: ${failure?.javaClass?.simpleName}: ${failure?.message}"
            },
        )
    }

    private fun resolve(cl: ClassLoader, gate: Gate): Method? {
        val hostClass = runCatching { Class.forName(gate.className, false, cl) }.getOrNull() ?: return null
        return hostClass.methods.firstOrNull {
            it.name == gate.methodName &&
                it.parameterCount == 0 &&
                it.returnType == Boolean::class.javaPrimitiveType
        }
    }

    /** 菜单行摘要：哪几处锚点已就位（不用等真机，静态就能报）。 */
    internal fun summary(key: String): String {
        val mine = GATES.filter { it.key == key }
        if (mine.isEmpty()) return ""
        return mine.joinToString(" / ") { "${it.label.removePrefix("隐藏关注按钮")}→${it.desired}" }
    }
}
