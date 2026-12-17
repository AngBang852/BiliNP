package com.bilipnp.app.zygisk

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.annotation.Keep
import com.bilipnp.app.ModuleCore
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zygisk 模式的 JVM 入口（native 在 postAppSpecialize 里调用）。
 *
 * 与 LSPosed 模式的唯一区别是"宿主 ClassLoader 从哪来"：
 *   · LSPosed 在 onPackageLoaded 里把 final CL 交给我们；
 *   · Zygisk 在 postAppSpecialize 时宿主还没建 CL（此刻只有系统 CL）。
 *     所以这里 hook `LoadedApk.createAppFactory` → 在返回的 AppComponentFactory 上
 *     hook `instantiateClassLoader`，从它的返回值拿到**真正的**宿主 CL，
 *     再把同一个 Module 实例 attach 到 [ZygiskInterface] 上。
 *
 * 时序要点：这两个钩子必须在 ActivityThread.handleBindApplication 之前装好 ——
 * postAppSpecialize 正好在它之前，这是 Zygisk 与 Xposed 的天然差异点。
 */
@Keep
object ZygiskEntry {

    private const val TAG = "ZygiskEntry"

    private val started = AtomicBoolean(false)
    private val classLoaderHookInstalled = AtomicBoolean(false)

    @JvmStatic
    external fun nativeTrustClassLoader(classLoader: ClassLoader): Boolean

    /**
     * 兼容在机上的旧 loader（2026-12-14 14:08 那版会注册这个方法）。
     * 新 loader 传空实现即可；保留声明只为让 RegisterNatives 成功。
     */
    @JvmStatic
    external fun nativeModulePrefs(): ByteArray?

    /** 模块 App 的 SharedPreferences XML（native 经 root companion 读到后随 init 传入）。 */
    fun modulePrefsXml(): ByteArray? = RuntimeEnv.prefsXml

    /** 兼容旧 loader 的 4 参 init。 */
    @JvmStatic
    @Keep
    fun init(
        processName: String,
        dataDir: String,
        apkPath: String,
        moduleClassLoader: ClassLoader,
    ) {
        init(processName, dataDir, apkPath, moduleClassLoader, null)
    }

    /** native 侧签名：init(processName, dataDir, apkPath, moduleClassLoader, prefsXml, uiPrefsXml) */
    @JvmStatic
    @Keep
    fun init(
        processName: String,
        dataDir: String,
        apkPath: String,
        moduleClassLoader: ClassLoader,
        prefsXml: ByteArray?,
        uiPrefsXml: ByteArray?,
    ) {
        // 任何异常都不能冒泡回 zygote：2026-12-14 真机事故里，一个
        // NoClassDefFoundError 直接把宿主进程打成了 FATAL EXCEPTION。
        try {
            RuntimeEnv.bind(processName, dataDir, apkPath, moduleClassLoader, prefsXml, uiPrefsXml)
            Log.i(TAG, "init process=$processName apk=$apkPath " +
                "prefs=${prefsXml?.size ?: 0} uiPrefs=${uiPrefsXml?.size ?: 0}")
            installClassLoaderHook()
        } catch (t: Throwable) {
            Log.e(TAG, "init failed for $processName", t)
        }
    }

    /** 兼容 5 参旧签名（无 uiPrefs）。 */
    @JvmStatic
    @Keep
    fun init(
        processName: String,
        dataDir: String,
        apkPath: String,
        moduleClassLoader: ClassLoader,
        prefsXml: ByteArray?,
    ) {
        init(processName, dataDir, apkPath, moduleClassLoader, prefsXml, null)
    }

    private fun installClassLoaderHook() {
        if (!classLoaderHookInstalled.compareAndSet(false, true)) return
        // ★ 2026-12-14 真机结论：**不要**用 instantiateClassLoader 的返回值当宿主 CL。
        //   实测它拿到的是「还没有加载宿主 dex」的 loader，Class.forName 宿主类一律
        //   ClassNotFoundException（`MenuGroupV2` / `HomeUserCenterFragment` 全挂），
        //   于是所有业务锚点 MISS、我的页入口不出来。
        //   可靠的时机是 `Instrumentation.callApplicationOnCreate(Application)`：
        //   此刻 Application 已实例化，`app.classLoader` 就是真正能加载宿主类的 PathClassLoader。
        val ok = ArtHookBridge.hook(
            android.app.Instrumentation::class.java
                .getDeclaredMethod("callApplicationOnCreate", Application::class.java),
            "bilipnp.zygisk.callApplicationOnCreate",
            0,
            ArtHookBridge.MODE_PROTECTIVE,
        ) { chain ->
            val c = chain as IHookBridge.Chain
            val app = c.getArg(0) as? Application
            if (app != null) {
                startModule(app.classLoader, runCatching { app.applicationInfo }.getOrNull(), app)
            }
            c.proceed()
        }
        if (ok == null) {
            Log.e(TAG, "hook Instrumentation.callApplicationOnCreate failed")
            classLoaderHookInstalled.set(false)
        } else {
            Log.i(TAG, "hooked Instrumentation.callApplicationOnCreate")
        }
    }

    private fun startModule(hostClassLoader: ClassLoader, appInfo: ApplicationInfo?, app: Application? = null) {
        if (!started.compareAndSet(false, true)) return
        runCatching {
            // 选一个「真的能看见宿主类」的 ClassLoader：拿错会让几十个 feature 全部
            // ClassNotFoundException，而日志里只表现为「锚点未命中」，极难反查。
            val candidates = listOfNotNull(hostClassLoader, appInfo?.let { null })
            var chosen = hostClassLoader
            var visible = canSeeHostClasses(chosen)
            if (!visible) {
                Log.w(TAG, "host ClassLoader cannot see host classes: $chosen")
            }
            // 内存 DEX 的信任在 native 侧对**模块自己的** InMemoryDexClassLoader 做过；
            // 宿主 CL 的 DexFile 是系统/宿主自己加载的，不需要也不应该被我们标记 trusted。
            // ★★ 2026-12-14 单包双模式重构：Zygisk 直接实例化 ModuleCore，**不再 new Module()**
            //   （Module 继承 XposedModule，会强制解析 libxposed 类型 —— 那正是单包双模式要断开的依赖）。
            //
            // 原生 loader 按包名前缀把模块注入 tv.danmaku.bili*（含共存版 tv.danmaku.bil2）。
            // 必须在 onModuleLoaded 之前把实际宿主包名交给 ProcessPolicy；否则
            // classify("tv.danmaku.bil2", "tv.danmaku.bili") 会落成 OTHER，整个主进程静默零 Hook。
            val hostPkg = appInfo?.packageName?.takeIf { it.isNotBlank() }
                ?: app?.packageName?.takeIf { it.isNotBlank() }
                ?: HOST_PACKAGE
            RuntimeEnv.hostPackage = hostPkg
            val core = ModuleCore(ZygiskHookBridge())
            core.onModuleLoaded(RuntimeEnv.processName)
            core.onPackageLoaded(
                hostPkg,
                appInfo ?: ApplicationInfo().apply { packageName = hostPkg },
                chosen,
            )
            core.onPackageReady(true)
            // 2026-12-16：此时正处在 callApplicationOnCreate 钩子内，刚挂的兜底钩不会参与本次调用，
            // 而 B 站 Application.onCreate 不一定走 super ⇒ 直接驱动 onHostReady（CAS 幂等）。
            if (app != null) runCatching { core.onHostReadyFromZygisk(app) }
                .onFailure { Log.e(TAG, "onHostReadyFromZygisk failed", it) }
            Log.i(TAG, "Module started with host ClassLoader=$chosen hostClassesVisible=$visible candidates=${candidates.size}")
            // 2026-12-14 性能取证：每 10 秒打一次「本窗口最热的 hook」。
            // 2026-12-16：改由「调试模式」总闸控制（maint.debug），不再看 BuildConfig.DEBUG。
            runCatching { ArtHookBridge.setProfiling(com.bilipnp.app.core.util.DebugMode.on) }
            runCatching { ArtHookBridge.startPeriodicReport() }
            // 引擎层基准：量化「每触发一次 hook 的固定成本」。
            // 只在主进程、只在调试模式跑一次，后台线程，不影响首帧。
            if (com.bilipnp.app.core.util.DebugMode.on && RuntimeEnv.processName == RuntimeEnv.hostPackage) {
                runCatching { DispatchBench.runOnceAsync() }
            }
        }.onFailure {
            started.set(false)
            Log.e(TAG, "Module startup failed", it)
        }
    }

    private fun canSeeHostClasses(cl: ClassLoader): Boolean = runCatching {
        Class.forName("com.bilibili.lib.homepage.mine.MenuGroupV2", false, cl) != null
    }.getOrDefault(false)
}