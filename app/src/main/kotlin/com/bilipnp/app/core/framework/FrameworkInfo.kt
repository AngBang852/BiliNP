package com.bilipnp.app.core.framework

/**
 * 框架信息（运行时探测，不是常量）。
 *
 * 宿主进程里能直接读，因为 `Module` 本身就是 `XposedModule`，而它实现了
 * `XposedInterface`，上面有：
 *
 * ```
 * XposedInterface.getFrameworkName()        -> "LSPosed" / "KernelSU" …
 * XposedInterface.getFrameworkVersion()     -> "1.9.3 (7000)"
 * XposedInterface.getApiVersion()           -> 102
 * ```
 *
 * 因此不需要写死字符串 —— [Module] 在 `onModuleLoaded` 里把框架实例交进来，
 * 这里缓存一份供界面读取。模块 App 侧（没有 Xposed 框架）读不到，
 * 就显示 [UNKNOWN]。
 */
object FrameworkInfo {
    const val UNKNOWN = "未连接"

    @Volatile private var name: String? = null
    @Volatile private var version: String? = null
    @Volatile private var api: Int = 0

    /** 由 [com.bilipnp.app.Module.onModuleLoaded] 调用。 */
    fun bind(frameworkName: String?, frameworkVersion: String?, apiVersion: Int) {
        if (!frameworkName.isNullOrBlank()) name = frameworkName
        if (!frameworkVersion.isNullOrBlank()) version = frameworkVersion
        if (apiVersion > 0) api = apiVersion
    }

    /** 框架名称，例如 `LSPosed`。 */
    val frameworkName: String get() = name ?: UNKNOWN

    /** 框架版本，例如 `1.9.3 (7000)`。 */
    val frameworkVersion: String get() = version ?: UNKNOWN

    /** 框架实现的 libxposed API 级别，例如 `102`。 */
    val apiLevel: String get() = if (api > 0) api.toString() else UNKNOWN

    /** 是否已经拿到过框架信息（模块 App 进程里永远是 false）。 */
    val bound: Boolean get() = name != null
}
