package com.bilipnp.app.patch

import android.app.Application
import android.content.Context
import android.util.Log
import com.bilipnp.app.BuildConfig
import com.bilipnp.app.ModuleCore
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.zygisk.ArtHookBridge
import com.bilipnp.app.zygisk.RuntimeEnv
import com.bilipnp.app.zygisk.ZygiskHookBridge
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 第三种注入方式：免 root 打包（patch APK）模式的运行时入口。
 *
 * 与另外两种模式的差异只在于「谁把模块代码加载进宿主进程」：
 *   · LSPosed 模式：框架加载模块 APK 并回调 [com.bilipnp.app.Module]；
 *   · Zygisk 模式：zygisk 加载器 fork 出模块 dex（InMemoryDexClassLoader）+ 回调 [com.bilipnp.app.zygisk.ZygiskEntry]；
 *   · 免 root 打包：模块 dex 被追加进宿主 APK 的 classesN.dex，由宿主自己的
 *     PathClassLoader 加载；[PatchInitProvider] 在 Application.onCreate 前调 [bootstrap]。
 *
 * 装钩引擎与原 Zygisk 模式完全一致（LSPlant + [ArtHookBridge] + [ZygiskHookBridge]），
 * 所以业务代码零改动。区别：本模式下模块类与宿主类在同一个 ClassLoader 里（与 LSPosed
 * parent-first 查找顺序语义一致），不再需要额外的宿主 ClassLoader 钩子。
 */
object PatchRuntime {

    private const val TAG = "BiliNP-Patch"
    private val bootstrapped = AtomicBoolean(false)

    /** 宿主签名闸门据此跳过（重签名包必然与官方证书不同，见 HostSignature.verify）。 */
    @Volatile
    var active: Boolean = false
        private set

    /**
     * 在补丁版宿主进程内启动模块。
     *
     * @return true = 已启动（或本进程已启动过）
     */
    fun bootstrap(ctx: Context): Boolean {
        if (!bootstrapped.compareAndSet(false, true)) return true
        try {
            val app = ctx.applicationContext ?: ctx
            val proc = processName()
            val hostPkg = app.packageName.takeIf { !it.isNullOrEmpty() } ?: HOST_PACKAGE
            if (!proc.startsWith(hostPkg)) return false
            // 与 Zygisk 加载器同口径：只注入主进程与 :web（其余子进程不装业务钩子）。
            val colon = proc.indexOf(':')
            if (colon >= 0 && proc.substring(colon + 1) != "web") return false

            active = true
            val appInfo = app.applicationInfo
            val libDir = appInfo.nativeLibraryDir ?: ""
            // 先让 linker 按宿主 ClassLoader 的库搜索路径加载 LSPlant（APK 内直读场景），
            // nativeInit 里的 dlopen("liblsplant.so") 会命中已加载的那份；失败时 native 再按路径重试。
            runCatching { System.loadLibrary("lsplant") }
                .onFailure { Log.w(TAG, "preload liblsplant failed: ${it.javaClass.simpleName}") }
            System.loadLibrary("bilipnp_patch")
            val ok = PatchNative.nativeInit(libDir)
            Log.i(TAG, "nativeInit=$ok libDir=$libDir process=$proc")
            if (!ok) {
                active = false
                return false
            }

            // 1) 绑定运行时环境：apkPath 指向宿主（补丁）APK —— DexWarmUp 从这里解 libdexkit.so；
            //    classLoader 就是宿主 ClassLoader，模块类与宿主类都在里面。
            RuntimeEnv.hostPackage = hostPkg
            RuntimeEnv.bind(proc, appInfo.dataDir, appInfo.sourceDir, app.classLoader, null, null)

            // 2) 走与 ZygiskEntry 完全相同的 ModuleCore 生命周期。
            val core = ModuleCore(ZygiskHookBridge(label = "Patch", version = "bilipnp-patch-1"))
            core.onModuleLoaded(proc)
            core.onPackageLoaded(hostPkg, appInfo, app.classLoader)
            core.onPackageReady(true)
            Log.i(TAG, "Module started (root-free patch mode) process=$proc host=$hostPkg")
            // 共存版：后台从原补丁宿主的数据共享 provider 复制装扮/收藏集索引缓存（文件已存在则跳过）
            runCatching { SiblingDataImporter.importAsync(app) }
                .onFailure { Log.w(TAG, "sibling data importer failed: ${it.javaClass.simpleName}") }
            runCatching { ArtHookBridge.setProfiling(com.bilipnp.app.core.util.DebugMode.on) }
            runCatching { ArtHookBridge.startPeriodicReport() }
            if (com.bilipnp.app.core.util.DebugMode.on && proc == hostPkg) {
                runCatching { com.bilipnp.app.zygisk.DispatchBench.runOnceAsync() }
            }
            return true
        } catch (t: Throwable) {
            active = false
            Log.e(TAG, "bootstrap failed", t)
            return false
        } finally {
            // 失败后不重试（LSPlant 初始化失败再试无意义，重复失败只会刷日志）。
        }
    }

    private fun processName(): String {
        val fromApi = runCatching { Application.getProcessName() }.getOrNull()
        if (!fromApi.isNullOrEmpty()) return fromApi
        return runCatching {
            Class.forName("android.app.ActivityThread")
                .getDeclaredMethod("currentProcessName")
                .invoke(null) as? String
        }.getOrNull().orEmpty()
    }
}
