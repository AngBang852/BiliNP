package com.bilipnp.app.zygisk

import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import com.bilipnp.app.core.hook.IHookBridge
import java.io.File
import java.lang.reflect.Executable

/**
 * Zygisk 侧的 [IHookBridge] 实现：内部走 [ArtHookBridge]（LSPlant）。
 *
 * **这个类里不出现任何 `io.github.libxposed.*` 类型** —— 它是 Zygisk 模式下会被加载的
 * 那一半。LSPosed 模式的对应实现是 `core/hook/LsposedHookBridge`，两半互不引用，
 * 于是同一个 APK 里 `io.github.libxposed.api` 可以保持 `compileOnly`（不打包），
 * LSPosed 的 "Xposed API classes are compiled into the module's APK" 检查也就不再触发。
 */
class ZygiskHookBridge(
    label: String = "Zygisk",
    version: String = "bilipnp-zygisk-1",
) : IHookBridge {

    override fun hook(executable: Executable): IHookBridge.HookBuilder = Builder(executable)

    override fun deoptimize(executable: Executable): Boolean = ArtHookBridge.deoptimize(executable)

    override fun hookClassInitializer(clazz: Class<*>): IHookBridge.HookBuilder =
        throw UnsupportedOperationException("class initializer hook is not supported in Zygisk mode")

    override val frameworkName: String = label
    override val frameworkVersion: String = version
    override val frameworkVersionCode: Long = 1L
    override val apiVersion: Int = 102

    override fun getModuleApplicationInfo(): ApplicationInfo = ApplicationInfo()

    override fun getRemotePreferences(name: String): SharedPreferences? = null

    override fun ensureModuleClassLoader(host: ClassLoader) = Unit

    override fun modulePath(): File? = null

    private class Builder(private val executable: Executable) : IHookBridge.HookBuilder {
        private var priority: Int = 0
        // 与 LSPosed 桥和 IHookBridge.ExceptionMode.DEFAULT 的契约保持一致：
        // 默认保护模式，拦截器抛异常时吞掉并返回默认值，不让异常穿透宿主。
        private var mode: Int = ArtHookBridge.MODE_PROTECTIVE
        private var id: String? = null

        override fun setPriority(priority: Int): IHookBridge.HookBuilder = apply {
            this.priority = priority
        }

        override fun setExceptionMode(mode: IHookBridge.ExceptionMode): IHookBridge.HookBuilder =
            apply {
                this.mode = when (mode) {
                    IHookBridge.ExceptionMode.DEFAULT,
                    IHookBridge.ExceptionMode.PROTECTIVE -> ArtHookBridge.MODE_PROTECTIVE
                    IHookBridge.ExceptionMode.PASSTHROUGH -> ArtHookBridge.MODE_PASSTHROUGH
                }
            }

        override fun setId(id: String?): IHookBridge.HookBuilder = apply { this.id = id }

        override fun intercept(hooker: IHookBridge.Hooker): IHookBridge.HookHandle {
            val registration = ArtHookBridge.hookWithHooker(executable, id, priority, mode, hooker)
                ?: throw IllegalStateException("hook failed: $executable")
            return Handle(executable, registration)
        }
    }

    private class Handle(
        private val exe: Executable,
        private val registration: ArtHookBridge.HookEntry.Registration,
    ) : IHookBridge.HookHandle {
        override val executable: Executable get() = exe
        override val id: String? get() = registration.id

        override fun unhook() {
            // 逻辑摘钩：只移除回调，LSPlant hook 保留到进程结束。
            ArtHookBridge.remove(exe, registration)
        }

        override fun replaceHook(hooker: IHookBridge.Hooker): IHookBridge.HookHandle {
            ArtHookBridge.replaceWithHooker(exe, registration, hooker)
            return this
        }
    }
}
