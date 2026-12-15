package com.bilipnp.app.core.hook

import android.content.pm.ApplicationInfo
import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Executable

/**
 * 模块自己的 hook 桥（**单 APK 双模式的基石**）。
 *
 * ## 为什么需要这一层
 *
 * 2026-12-14 事故：LSPosed 直接拒绝加载带 libxposed API 类的模块 ——
 *
 * ```
 * E LSPosedFramework: (tv.danmaku.bili) The Xposed API classes are compiled into the module's APK
 * E LSPosedFramework: (tv.danmaku.bili)   Cannot load module: com.bilipnp.app
 * ```
 *
 * 起因是"Zygisk 模式下没有框架提供 `io.github.libxposed.*`，所以把三个 jar 从
 * `compileOnly` 改成 `implementation`"。结果是同一个 APK 不可能同时被两种模式接受。
 *
 * ## 蓝本 WeKit 怎么做（`app/build.gradle.kts`）
 *
 * ```kotlin
 * compileOnly(libs.legacyxposed.api)
 * compileOnly(libs.libxposed.api)
 * implementation(libs.libxposed.service)
 * ```
 *
 * 它的业务代码**不直接依赖框架类型**，而是走自研 `IHookBridge` / `IHookChain`
 * （Xposed 与 Zygisk 各一套实现）。于是 Zygisk 模式下只加载 Zygisk 那份实现类，
 * Java 的懒解析就不会去碰引用了 `io.github.libxposed.*` 的平台入口类
 * ⇒ 一个 APK 两种模式都成立。
 *
 * ## 本文件的约定
 *
 * 成员名与 libxposed API 102 的 `IHookBridge` **逐字对齐**
 * （`hook` / `deoptimize` / `HookBuilder` / `Hooker` / `Chain` / `HookHandle` /
 * `ExceptionMode`），差别只有：`Chain` 是顶层嵌套接口、异常模式是模块自己的枚举。
 * 这样全仓 745 处调用点只是换了类型名，语义零变化。
 *
 * 实现方：
 * - LSPosed 模式 → [com.bilipnp.app.core.hook.LsposedHookBridge]（内部调框架）
 * - Zygisk 模式 → [com.bilipnp.app.zygisk.ZygiskHookBridge]（内部调 ArtHookBridge / LSPlant）
 */
interface IHookBridge {

    /** 装一条 hook；与框架 `IHookBridge#hook(Executable)` 同义。 */
    fun hook(executable: Executable): HookBuilder

    /** 让目标方法立刻放弃编译产物（之后走解释执行）；Zygisk 侧走 LSPlant。 */
    fun deoptimize(executable: Executable): Boolean

    /**
     * 钩类初始化器。
     *
     * LSPosed 支持；Zygisk 侧没有等价能力（LSPlant 不提供），实现方抛
     * [UnsupportedOperationException] —— 与旧 `ZygiskInterface` 的行为一致。
     */
    fun hookClassInitializer(clazz: Class<*>): HookBuilder

    /** 框架信息（用于运行信息展示与日志前缀）。 */
    val frameworkName: String
    val frameworkVersion: String
    val frameworkVersionCode: Long
    val apiVersion: Int

    /** 模块自身的 ApplicationInfo（配置页/资源路径要用）。 */
    fun getModuleApplicationInfo(): ApplicationInfo

    /**
     * 模块私有目录下的远端配置（LSPosed 的 RemotePreferences）。
     * Zygisk 模式没有框架侧实现，返回 null；本模块的配置一直走自己的 [com.bilipnp.app.core.config.Prefs]。
     */
    fun getRemotePreferences(name: String): SharedPreferences?

    /** 给本次宿主进程准备/修复 ClassLoader（LSPosed 侧无需动作）。 */
    fun ensureModuleClassLoader(host: ClassLoader): Unit

    /** 模块资源目录（缺省返回 null）。 */
    fun modulePath(): File?

    enum class ExceptionMode {
        /** 框架默认（等价 PROTECTIVE）。 */
        DEFAULT,

        /** 拦截器抛异常时吞掉并返回默认值 —— 本模块 294 处都用这个。 */
        PROTECTIVE,

        /** 拦截器抛异常时原样抛回宿主。 */
        PASSTHROUGH,
    }

    /** 拦截器：与框架 `IHookBridge.Hooker` 同签名（fun interface，可用 lambda）。 */
    fun interface Hooker {
        fun intercept(chain: Chain): Any?
    }

    /** 调用链：成员名对齐框架 `IHookBridge.Chain`（Kotlin 属性写法）。 */
    interface Chain {
        val executable: Executable
        val thisObject: Any?
        val args: List<Any?>
        fun getArg(index: Int): Any?
        fun proceed(): Any?
        fun proceed(newArgs: Array<Any?>): Any?
        fun proceedWith(result: Any): Any?
        fun proceedWith(result: Any, newArgs: Array<Any?>): Any?
    }

    /** 装钩构建器：与框架 `IHookBridge.HookBuilder` 对齐。 */
    interface HookBuilder {
        fun setPriority(priority: Int): HookBuilder
        fun setExceptionMode(mode: ExceptionMode): HookBuilder
        fun setId(id: String?): HookBuilder
        fun intercept(hooker: Hooker): HookHandle
    }

    /** 钩子句柄：与框架 `IHookBridge.HookHandle` 对齐。 */
    interface HookHandle {
        val executable: Executable
        val id: String?
        fun unhook()
        fun replaceHook(hooker: Hooker): HookHandle
    }
}
