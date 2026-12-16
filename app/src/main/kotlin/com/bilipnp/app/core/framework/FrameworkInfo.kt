package com.bilipnp.app.core.framework

/**
 * 框架信息（运行时探测，不是常量）。
 *
 * 宿主进程里能直接读，因为 `Module` 本身就是 `XposedModule`，而它实现了
 * `IHookBridge`，上面有：
 *
 * ```
 * IHookBridge.getFrameworkName()        -> "LSPosed" / "KernelSU" …
 * IHookBridge.getFrameworkVersion()     -> "1.9.3 (7000)"
 * IHookBridge.getApiVersion()           -> 102
 * ```
 *
 * 因此不需要写死字符串 —— [Module] 在 `onModuleLoaded` 里把框架实例交进来，
 * 这里缓存一份供界面读取。模块 App 侧（没有 Xposed 框架）读不到，
 * 就显示 [UNKNOWN]。
 *
 * ★ 2026-12-15 多注入方式显示（模块菜单「加载环境」）：
 *   同一台机器上可能同时启用 LSPosed 与打包版（打包版包名仍是 tv.danmaku.bili，
 *   LSPosed 作用域又勾了它），两个入口都会调 [bind]，后一个会把前一个覆盖掉，
 *   结果三种注入方式都显示成同一个名字（用户反馈「LSP 注入和打包版的加载环境
 *   显示一样」）。
 *   现在 [bind] 记录全部来源；读取时按**进程级实际加载方式**判定：
 *     - 有 LSPosed 来源（模块被 LSPosed 注入）   → LSPosed（最高优先级）
 *     - 否则 [com.bilipnp.app.patch.PatchRuntime.active] → 免 root 打包（Patch）
 *     - 否则 [com.bilipnp.app.zygisk.RuntimeEnv.active]   → Zygisk
 *     - 否则                                         → 最近一次 bind 的框架名
 *   这样 LSPosed / Zygisk / 打包版在模块菜单里分开显示。
 */
object FrameworkInfo {
    const val UNKNOWN = "未连接"

    @Volatile private var name: String? = null
    @Volatile private var version: String? = null
    @Volatile private var api: Int = 0

    /** 本进程所有 bind 过的来源（name/version/api），用于多注入排查。 */
    data class Source(val name: String, val version: String, val api: Int)

    private val sources = java.util.Collections.synchronizedList(ArrayList<Source>())

    /** 由 [com.bilipnp.app.Module.onModuleLoaded] / ZygiskEntry / PatchRuntime 调用。 */
    fun bind(frameworkName: String?, frameworkVersion: String?, apiVersion: Int) {
        if (!frameworkName.isNullOrBlank()) name = frameworkName
        if (!frameworkVersion.isNullOrBlank()) version = frameworkVersion
        if (apiVersion > 0) api = apiVersion
        val src = Source(frameworkName.orEmpty(), frameworkVersion.orEmpty(), apiVersion)
        synchronized(sources) {
            if (sources.none { it.name == src.name && it.version == src.version && it.api == src.api }) {
                sources.add(src)
            }
        }
    }

    /** 框架名称，例如 `LSPosed`（最近一次 bind 的原始值）。 */
    val frameworkName: String get() = name ?: UNKNOWN

    /** 框架版本，例如 `1.9.3 (7000)`。 */
    val frameworkVersion: String get() = version ?: UNKNOWN

    /** 框架实现的 libxposed API 级别，例如 `102`。 */
    val apiLevel: String get() = if (api > 0) api.toString() else UNKNOWN

    /** 是否已经拿到过框架信息（模块 App 进程里永远是 false）。 */
    val bound: Boolean get() = name != null

    /** 本进程实际注入方式名：LSPosed 注入优先，其次 Patch / Zygisk。 */
    val injectionName: String
        get() = when {
            lsposedSource() != null -> "LSPosed"
            com.bilipnp.app.patch.PatchRuntime.active -> "Patch"
            com.bilipnp.app.zygisk.RuntimeEnv.active -> "Zygisk"
            else -> frameworkName
        }

    /** 本进程实际注入方式的版本串。 */
    val injectionVersion: String
        get() {
            lsposedSource()?.let { return it.version.takeIf { v -> v.isNotBlank() } ?: frameworkVersion }
            if (com.bilipnp.app.patch.PatchRuntime.active) {
                return source("Patch")?.version?.takeIf { it.isNotBlank() } ?: "bilipnp-patch-1"
            }
            if (com.bilipnp.app.zygisk.RuntimeEnv.active) {
                return source("Zygisk")?.version?.takeIf { it.isNotBlank() } ?: "bilipnp-zygisk-1"
            }
            return frameworkVersion
        }

    /** 本进程实际注入方式的 API 级别（读不到返回 0）。 */
    val injectionApi: Int
        get() {
            lsposedSource()?.let { s -> s.api.takeIf { it > 0 }?.let { return it } }
            if (com.bilipnp.app.patch.PatchRuntime.active) {
                return source("Patch")?.api?.takeIf { it > 0 } ?: api
            }
            if (com.bilipnp.app.zygisk.RuntimeEnv.active) {
                return source("Zygisk")?.api?.takeIf { it > 0 } ?: api
            }
            return api
        }

    /** 多注入时列出全部来源名（如 `LSPosed + Patch`），用于日志/排查。 */
    val allSourceNames: String
        get() = synchronized(sources) { sources.map { it.name }.distinct().joinToString(" + ") }

    private fun source(n: String): Source? =
        synchronized(sources) { sources.lastOrNull { it.name == n } }

    private fun lsposedSource(): Source? =
        synchronized(sources) { sources.lastOrNull { it.name.contains("LSPosed", ignoreCase = true) } }
}
