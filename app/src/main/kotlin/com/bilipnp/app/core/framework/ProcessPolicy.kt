package com.bilipnp.app.core.framework

/**
 * 进程矩阵（技术方案 §3.2.1）。
 *
 * 宿主 7.4.0 的 `AndroidManifest.xml` 声明 **≥11 个进程**：
 * 主进程、`:ijkservice`、`:lelinkps`、`:web`、`:widgetProvider`、`:download`、
 * `:x5loader`、`:pushservice`、`:heap_analysis`、`:safemode`、`:wallpaper`。
 * 且带自定义 `TribeAppComponentFactory`。
 *
 * 三个来源的进程策略**互相冲突**：
 * - bili-hook：非主进程 `detach()`
 * - bili-part-fix：主进程或 `:web`（`:web` 只装 Eva3ArticleFix）
 * - 空降助手：仅主进程
 *
 * 每个被注入进程都要付 DexKit 预热 + 装钩成本（参考实现已实测子进程注入
 * 带来启动变慢 / 内存 / ANR），所以默认只做主进程。
 */
object ProcessPolicy {

    enum class Proc {
        /** 宿主主进程。 */
        MAIN,

        /** `tv.danmaku.bili:web` —— 仅承载 compat 的图文/EVA3 子集。 */
        WEB,

        /** 其余全部：零业务 hook，只记诊断。 */
        OTHER,
    }

    /**
     * 判定进程类别。
     *
     * 以 libxposed 的 `ModuleLoadedParam.processName` 为准 ——
     * `applicationInfo.processName` 在子进程里会错误地返回主包名，
     * 导致"仅主进程注入"判定失效（参考实现实测踩过）。
     */
    fun classify(procName: String?, hostPackage: String = HOST_PACKAGE): Proc {
        val name = procName ?: return Proc.OTHER
        // 主进程：等于包名本身，或不带 ':' 的其它形式
        if (name == hostPackage) return Proc.MAIN
        if (!name.contains(':')) return Proc.OTHER
        return when (name.substringAfterLast(':')) {
            "web" -> Proc.WEB
            else -> Proc.OTHER
        }
    }

    /**
     * 允许在该进程安装的 feature 集合。
     *
     * ★ 注意这里返回的是**允许清单**，不是"要不要 detach"。
     * `detach()` 是**模块级**操作（技术方案 §3.2.2）：一旦调用，本模块在
     * **所有**进程的生命周期回调都会停。合并后若任一 feature 沿用来源的
     * "版本不支持就 detach()"写法，等于把整个合并模块一起关掉。
     * ⇒ 非允许进程的做法是**不注册 hook**，不是 detach。
     */
    fun allowedFeatures(proc: Proc): Set<String> = when (proc) {
        Proc.MAIN -> HookRegistry.ALL_FEATURES
        Proc.WEB -> setOf(HookRegistry.FEATURE_COMPAT, HookRegistry.FEATURE_ENTRY)
        Proc.OTHER -> emptySet()
    }
}
