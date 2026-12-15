package com.bilipnp.app.core.hook

import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.lang.reflect.Executable

/**
 * LSPosed 侧桥：把框架的 `XposedInterface` 适配成 [IHookBridge]。
 *
 * **只在 LSPosed 入口（`com.bilipnp.app.Module`）里被实例化** —— Zygisk 模式永不加载它，
 * 所以它引用的 `io.github.libxposed.*` 类型在 Zygisk 模式下不会被解析。
 *
 * 2026-12-15：接入 [HookMeter]，与 Zygisk 侧同一套口径记录「每次 hook 我们自己花多久」。
 * `proceed()` 的耗时单独扣掉，所以两模式的 `own` 可以直接对比。
 */
class LsposedHookBridge(private val fw: XposedInterface) : IHookBridge {

    override fun hook(executable: Executable): IHookBridge.HookBuilder = Builder(fw.hook(executable), executable)

    override fun deoptimize(executable: Executable): Boolean = fw.deoptimize(executable)

    override fun hookClassInitializer(clazz: Class<*>): IHookBridge.HookBuilder =
        throw UnsupportedOperationException("class initializer hook is not supported here")

    override val frameworkName: String get() = fw.frameworkName
    override val frameworkVersion: String get() = fw.frameworkVersion
    override val frameworkVersionCode: Long get() = fw.frameworkVersionCode
    override val apiVersion: Int get() = fw.apiVersion

    override fun getModuleApplicationInfo(): ApplicationInfo = fw.moduleApplicationInfo

    override fun getRemotePreferences(name: String): SharedPreferences? =
        runCatching { fw.getRemotePreferences(name) }.getOrNull()

    override fun ensureModuleClassLoader(host: ClassLoader) = Unit

    override fun modulePath(): File? = null

    private class Builder(
        private var b: XposedInterface.HookBuilder,
        private val executable: Executable,
    ) : IHookBridge.HookBuilder {

        private var priority: Int = 0
        private var id: String? = null
        private var mode: IHookBridge.ExceptionMode = IHookBridge.ExceptionMode.PROTECTIVE

        override fun setPriority(priority: Int): IHookBridge.HookBuilder = apply {
            this.priority = priority
            b = b.setPriority(priority)
        }

        override fun setExceptionMode(mode: IHookBridge.ExceptionMode): IHookBridge.HookBuilder =
            apply {
                this.mode = mode
                b = b.setExceptionMode(
                    when (mode) {
                        IHookBridge.ExceptionMode.PROTECTIVE -> XposedInterface.ExceptionMode.PROTECTIVE
                        IHookBridge.ExceptionMode.PASSTHROUGH -> XposedInterface.ExceptionMode.PASSTHROUGH
                        else -> XposedInterface.ExceptionMode.DEFAULT
                    },
                )
            }

        override fun setId(id: String?): IHookBridge.HookBuilder = apply {
            this.id = id
            b = b.setId(id)
        }

        override fun intercept(hooker: IHookBridge.Hooker): IHookBridge.HookHandle {
            val base = executable.declaringClass.simpleName + "#" + executable.name
            val hookId = id
            val label = if (hookId != null) base + " {" + hookId.take(40) + "}" else base
            val handle = b.intercept { chain ->
                val t0 = if (HookMeter.enabled) System.nanoTime() else 0L
                try {
                    hooker.intercept(Chain(chain, id, label))
                } finally {
                    if (HookMeter.enabled) {
                        HookMeter.record(id, label, System.nanoTime() - t0)
                    }
                }
            }
            return Handle(handle, id)
        }
    }

    private class Chain(
        private val c: XposedInterface.Chain,
        private val id: String?,
        private val label: String,
    ) : IHookBridge.Chain {
        override val executable: Executable get() = c.executable
        override val thisObject: Any? get() = c.thisObject
        override val args: List<Any?> get() = c.args
        override fun getArg(index: Int): Any? = c.getArg(index)

        override fun proceed(): Any? {
            val t = if (HookMeter.enabled) System.nanoTime() else 0L
            try {
                return c.proceed()
            } finally {
                if (HookMeter.enabled) HookMeter.addBackup(id, label, System.nanoTime() - t)
            }
        }

        override fun proceed(newArgs: Array<Any?>): Any? {
            val t = if (HookMeter.enabled) System.nanoTime() else 0L
            try {
                return c.proceed(newArgs)
            } finally {
                if (HookMeter.enabled) HookMeter.addBackup(id, label, System.nanoTime() - t)
            }
        }

        override fun proceedWith(result: Any): Any? = c.proceedWith(result)

        override fun proceedWith(result: Any, newArgs: Array<Any?>): Any? =
            c.proceedWith(result, newArgs)
    }

    private class Handle(
        private val h: XposedInterface.HookHandle,
        private val hookId: String?,
    ) : IHookBridge.HookHandle {
        override val executable: Executable get() = h.executable
        override val id: String? get() = hookId ?: h.id
        override fun unhook() {
            h.unhook()
        }
        override fun replaceHook(hooker: IHookBridge.Hooker): IHookBridge.HookHandle {
            val label = h.executable.declaringClass.simpleName + "#" + h.executable.name
            h.replaceHook { chain ->
                val t0 = if (HookMeter.enabled) System.nanoTime() else 0L
                try {
                    hooker.intercept(Chain(chain, hookId, label))
                } finally {
                    if (HookMeter.enabled) HookMeter.record(hookId, label, System.nanoTime() - t0)
                }
            }
            return this
        }
    }
}