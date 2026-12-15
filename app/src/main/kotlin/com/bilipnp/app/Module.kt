package com.bilipnp.app

import com.bilipnp.app.core.hook.LsposedHookBridge
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * **LSPosed 入口（只被 LSPosed 框架加载）**。
 *
 * 2026-12-14 单包双模式重构：业务逻辑全部搬进 [ModuleCore]（不继承任何框架类型，
 * Zygisk 模式直接实例化它）。这个类只剩一件事 —— 满足 LSPosed 的入口约定
 * （`META-INF/xposed/java_init.list` 里写的 `com.bilipnp.app.Module` 必须是
 * `XposedModule` 的子类），然后把框架回调翻译成 [ModuleCore] 的普通方法。
 *
 * ⚠️ 本文件引用了 `io.github.libxposed.*` 类型，**Zygisk 模式绝不能加载它**：
 * ZygiskEntry 只引用 [ModuleCore] 与 `ZygiskHookBridge`。Java 类懒解析 ⇒ 只要不碰
 * 这个类，它常量池里的框架类型就不会被解析。
 */
class Module : XposedModule() {

    private val core: ModuleCore by lazy { ModuleCore(LsposedHookBridge(this)) }

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        core.onModuleLoaded(param.processName)
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        core.onPackageLoaded(param.packageName, param.applicationInfo, param.defaultClassLoader)
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        core.onPackageReady(param.isFirstPackage)
    }
}
