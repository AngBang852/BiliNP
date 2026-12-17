package com.bilipnp.app.core.resolve

import android.content.Context
import android.os.Build
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * DexKit 预热与结构解析入口（技术方案 §3.2.3 / A8）。
 *
 * 为什么必须预热：**native 库首次装载约 1 秒**，
 * 若把结构发现放在装钩路径上，会因 `.so` 未就绪而 `target MISS`。
 *
 * 线程预算：32 位进程下 DexKit 自身会约束为 `threads=2; concurrentQueries=1`
 * （来源 `PlayerHook.kt:48` 已实测记录），因此解析**一律在后台线程**，
 * 主线程只做"读缓存 + 装钩"。
 *
 * ⚠️ 装载方式：来源 `PlayerHook.kt:44` / `InteractivePlayerNotice.kt:55` 用的是
 * `DexKitBridge.create(apkPath).use{...}`（**用完即关**）。本模块改为
 * **常驻单例 + 显式 close**，避免反复装载 native 库的 1s 税。
 *
 * ★ 2026-10-13 真机修正（必须保留）：在宿主进程里 `System.loadLibrary("dexkit")`
 * 是按**宿主 APK** 的原生库目录解析的，宿主的 lib 里当然没有 `libdexkit.so`，
 * 于是 DexKit 的静态初始化静默失败，`DexKitBridge.create()` 抛
 * `UnsatisfiedLinkError: No implementation found for long
 * org.luckypray.dexkit.DexKitBridge.nativeInitDexKit(java.lang.String)`。
 * 实测宿主主进程是 **32 位**（B站 7.4.0 只带 armeabi-v7a/x86），所以必须
 * **按当前进程位数挑 ABI，从本模块自己的 APK 里解出对应 .so 再 System.load**。
 */
object DexWarmUp {


    private val started = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val nativeLoaded = AtomicBoolean(false)

    /** 就绪/失败后放行 [awaitReady] 的等待者。 */
    private val settled = java.util.concurrent.CountDownLatch(1)

    @Volatile
    private var bridge: DexKitBridge? = null

    @Volatile
    var lastError: String? = null
        private set


    /**
     * 在后台线程装载 DexKit 并建立 bridge。
     * 失败**不抛**：功能层会因 [isReady] == false 而整包不装（技术方案 §7.2）。
     */
    fun warmUp(ctx: Context) {
        if (!started.compareAndSet(false, true)) return
        Thread({
            runCatching {
                val is64 = is64Bit()
                Logger.i("resolve", "dexkit loading abi=${if (is64) "64" else "32"}")
                val abi = loadNative(ctx)
                Logger.i("resolve", "dexkit native loaded abi=$abi")
                // bridge 检索的目标是**宿主 APK**（要找的是宿主的类）
                val hostApk = File(ctx.applicationInfo.sourceDir)
                val b = DexKitBridge.create(hostApk.absolutePath)
                bridge = b
                ready.set(true)
                Logger.i("resolve", "dexkit ready")
            }.onFailure {
                lastError = it.javaClass.simpleName + ": " + it.message
                Logger.e("resolve", "dexkit load failed", it)
            }.also {
                settled.countDown()
            }
        }, "bilipnp-dex").apply { isDaemon = true }.start()
    }

    /**
     * 等待 bridge 就绪（或确定失败）。
     *
     * ★ 2026-10-13 真机修正（必须保留）：宿主主进程在 `Application.onCreate` 里就装钩，
     * 而 DexKit native 首次装载约 1 秒。实测日志顺序是
     * `[sponsor] armed=1/3 ... - 1 MISSED : state anchor unresolved by DexKit`
     * 之后才出现 `[resolve] resolve: dexkit ready` —— 即装钩时 bridge 还没好，
     * 而站点判定是**一次性的**，之后不会重试，于是 sponsor 的 seek/state、
     * roam 的 live_float 全部被**永久**记成 MISSED（功能实际不可用）。
     * 因此装钩必须先等 bridge；等待**只允许发生在后台线程**，绝不能阻塞主线程。
     *
     * @return true = bridge 可用
     */
    fun awaitReady(timeoutMs: Long): Boolean {
        if (ready.get()) return true
        if (!started.get()) return false
        runCatching { settled.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        return ready.get()
    }

    /**
     * 把本模块 APK 里匹配当前进程位数的 `libdexkit.so` 解出来并 `System.load`。
     *
     * @return 实际装载的 ABI 目录名；失败抛异常（由 [warmUp] 统一捕获记录）。
     */
    private fun loadNative(ctx: Context): String {
        // 1) 先试常规路径：万一宿主或框架已经把 dexkit 放进原生库搜索路径
        if (runCatching { System.loadLibrary("dexkit") }.isSuccess) {
            nativeLoaded.set(true)
            return "loadLibrary"
        }

        // 2) 常规路径失败 → 从模块自己的 APK 里解 .so
        val abi = pickAbi()
            ?: throw IllegalStateException(
                "no matching abi; process64=${is64Bit()} 32bitAbis=${Build.SUPPORTED_32_BIT_ABIS.joinToString()}"
            )
        val apk = moduleApkPath(ctx)
            ?: throw IllegalStateException("module apk path unresolved")

        // 解到宿主的 codeCacheDir：同一 uid 可写，且不污染宿主的私有数据目录。
        // 缓存名带模块 APK 的长度+修改时间：模块更新后不会继续加载旧 libdexkit.so。
        val apkFile = File(apk)
        if (!apkFile.isFile) throw IllegalStateException("module apk missing: $apk")
        val stamp = "${apkFile.length()}_${apkFile.lastModified()}"
        val out = File(ctx.codeCacheDir, "libdexkit-$abi-$stamp.so")
        if (!out.isFile || out.length() == 0L) {
            extractNative(apk, abi, out)
        }
        try {
            System.load(out.absolutePath)
        } catch (t: Throwable) {
            // 缓存损坏（例如旧版本写入中断）时删除并重解一次；仍失败则交给上层记录。
            Logger.w("resolve", "dexkit native load retry abi=$abi reason=${t.javaClass.simpleName}")
            runCatching { out.delete() }
            extractNative(apk, abi, out)
            System.load(out.absolutePath)
        }
        nativeLoaded.set(true)
        return abi
    }

    /** 解出 libdexkit.so 到唯一临时文件，再 rename 到最终缓存路径。 */
    private fun extractNative(apk: String, abi: String, out: File) {
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, "${out.name}.tmp-${System.nanoTime()}")
        try {
            ZipFile(apk).use { zip ->
                val entry = zip.getEntry("lib/$abi/libdexkit.so")
                    ?: throw IllegalStateException("lib/$abi/libdexkit.so absent in $apk")
                if (entry.size > 64L * 1024 * 1024) throw IOException("libdexkit.so too large")
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(tmp).use { fos ->
                        input.copyTo(fos)
                        fos.fd.sync()
                    }
                }
            }
            if (!tmp.renameTo(out)) {
                if (out.exists() && !out.delete()) throw IOException("delete old dexkit cache failed")
                if (!tmp.renameTo(out)) throw IOException("rename dexkit cache failed")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** 按进程位数挑设备实际支持的 ABI。 */
    private fun pickAbi(): String? {
        val shipped = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        val supported = if (is64Bit()) {
            Build.SUPPORTED_64_BIT_ABIS.toList()
        } else {
            Build.SUPPORTED_32_BIT_ABIS.toList()
        }
        return supported.firstOrNull { it in shipped }
    }

    /** 模块 APK 路径：优先用加载本类的 codeSource，退回 PackageManager。 */
    private fun moduleApkPath(ctx: Context): String? {
        // ★ Zygisk 模式：模块 dex 由 InMemoryDexClassLoader 加载，codeSource 没有文件路径，
        //   宿主进程也查不到模块包（包可见性只声明了宿主）——路径只能由 native 侧交过来。
        com.bilipnp.app.zygisk.RuntimeEnv.moduleApkPath.takeIf { it.isNotEmpty() }?.let { return it }
        runCatching {
            val cs = DexWarmUp::class.java.protectionDomain?.codeSource?.location ?: return@runCatching
            if (cs.protocol == "file") {
                val p = File(cs.path).absolutePath
                if (File(p).exists()) return p
            }
        }
        runCatching {
            return ctx.packageManager.getApplicationInfo(Prefs.MODULE_PACKAGE, 0).sourceDir
        }
        return null
    }

    fun bridgeOrNull(): DexKitBridge? = bridge

    fun close() {
        runCatching { bridge?.close() }
        bridge = null
        ready.set(false)
    }

    private fun is64Bit(): Boolean = runCatching {
        android.os.Process.is64Bit()
    }.getOrDefault(false)
}
