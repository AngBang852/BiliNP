package com.bilipnp.app.core.framework

import android.content.Context
import android.os.Build
import com.bilipnp.app.core.config.Prefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「系统信息卡」六项字段的**唯一计算处**。
 *
 * ★ 2026-10-29 用户：「模块端和 App 端显示的信息能不能对齐」。
 *
 * 两端原来各写一份，语义慢慢跑偏了：
 * - 模块端（宿主菜单）：框架版本 = `LSPosed 2.2.1`、框架 API = `102`、构建时间 = APK 编译时间；
 * - App 端：框架版本 = `LSPosed 2.2.1 (API 102)`、框架 API = `作用域已包含`、
 *   构建时间 = `运行中 · 已生效` —— 同一张卡三个字段含义都不一样。
 *
 * 现在统一在这里算，两端只负责把「框架名/版本/API」这三样运行时值喂进来。
 */
object SysInfoFields {

    /** 读不到时的占位（两端一致）。 */
    const val UNKNOWN = "未连接"

    /** 框架版本：`名称 版本`，例如 `LSPosed 2.2.1`。API 级别不放这里（那是下一行）。 */
    fun frameworkVersion(name: String?, version: String?): String {
        val n = name?.trim().orEmpty()
        val v = version?.trim().orEmpty()
        return when {
            n.isEmpty() && v.isEmpty() -> UNKNOWN
            v.isEmpty() -> n
            n.isEmpty() -> v
            else -> "$n $v"
        }
    }

    /** 框架 API 级别：纯数字（`102`），读不到就是 `未连接`。 */
    fun frameworkApi(api: Int?): String =
        if (api != null && api > 0) api.toString() else UNKNOWN

    /**
     * 构建时间：**模块 APK 的编译时间戳**（不是安装时间、不是运行状态）。
     *
     * ★ 2026-10-29 用户：「模块端没显示构建时间」。
     *
     * 根因：宿主进程里 `ctx.packageManager` 是**宿主自己的** PackageManager，
     * 而模块 APK 装在另一个 Android 用户下（user 150 / 分身）—— `getPackageInfo` 抛
     * `NameNotFoundException`，于是回退成 `--`。App 进程里同一个调用是好的，
     * 这就是「App 有、模块端没有」的原因。
     *
     * 三级回退，任何一级拿到就够：
     * 1. `PackageManager`（App 进程命中）；
     * 2. **自己的 ClassLoader** 的 `dexElements` 里找 `.apk` 路径（宿主进程命中 —— 我们的类
     *    一定来自模块 APK，那条路径就在其中；这正是 [com.bilipnp.app.ui.nativeui.ModuleAssets]
     *    定位资源用的同一条链路）；
     * 3. `codeSource` 的 location（部分加载器会给）。
     */
    fun buildTime(ctx: Context): String {
        // ⓪ 编译期常量（最可靠：两端都直接读到，且必然一致）
        runCatching {
            val v = com.bilipnp.app.BuildConfig.BUILD_TIME
            if (v.isNotBlank()) return v
        }
        val millis = moduleApkMillis(ctx)
        if (millis == null) {
            return "--"
        }
        com.bilipnp.app.core.util.Logger.i("ui", "build_time: $millis")
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
    }

    /** 模块 APK 的 mtime（毫秒）；拿不到返回 null。 */
    private fun moduleApkMillis(ctx: Context): Long? {
        // ① PackageManager
        runCatching {
            val info = ctx.packageManager.getPackageInfo(Prefs.MODULE_PACKAGE, 0)
            val dir = info.applicationInfo?.sourceDir ?: return@runCatching
            File(dir).takeIf { it.isFile }?.let { return it.lastModified() }
        }
        // ② 自己 ClassLoader 的 dexElements
        moduleApkFromLoader()?.let { return it }
        // ③ codeSource
        runCatching {
            val loc = SysInfoFields::class.java.protectionDomain?.codeSource?.location
            val f = loc?.let { File(it.toURI()) }
            if (f != null && f.isFile) return f.lastModified()
        }
        return null
    }

    /** 沿 ClassLoader 链找 dexElements 里的 `.apk`（与 ModuleAssets 同算法，但只取第一个）。 */
    private fun moduleApkFromLoader(): Long? {
        var loader: ClassLoader? = SysInfoFields::class.java.classLoader
        repeat(12) {
            val current = loader ?: return null
            runCatching {
                val pathList = fieldOf(current, "pathList")
                val elements = pathList?.let { fieldOf(it, "dexElements") } as? Array<*>
                elements?.forEach { element ->
                    if (element == null) return@forEach
                    val raw = listOfNotNull(
                        fieldOf(element, "path")?.toString(),
                        fieldOf(element, "file")?.toString(),
                    )
                    for (name in raw) {
                        if (name.endsWith(".apk", true)) {
                            val f = File(name)
                            if (f.isFile) return f.lastModified()
                        }
                    }
                }
            }
            loader = current.parent
        }
        return null
    }

    private fun fieldOf(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            val found = runCatching {
                type!!.getDeclaredField(name).apply { isAccessible = true }.get(owner)
            }.getOrNull()
            if (found != null) return found
            type = type.superclass
        }
        return null
    }

    /** 设备型号：`厂商 型号`。 */
    fun deviceModel(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    /** 安卓版本：`Android 16 (API 36)`。 */
    fun deviceAndroid(): String =
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    /**
     * 系统架构：**设备**架构 + 位数，进程位数不同时在括号里注明。
     *
     * ★ 2026-10-29 用户：「App 端一个显示 64 位，模块端显示 32 位？」
     *
     * 两个值本身都对，但旧实现把两件事拼成一行，看着像 bug：
     * - `Build.SUPPORTED_ABIS.first()` 是**设备**的首选 ABI，恒为 `arm64-v8a`；
     * - `Process.is64Bit()` 是**当前进程**的位数。
     * 于是宿主进程显示成 `arm64-v8a · 32 位` —— 自相矛盾。
     *
     * 实际情况：宿主（哔哩哔哩）APK 只带 `armeabi-v7a` 的 so（`dumpsys package` 里
     * `primaryCpuAbi=armeabi-v7a`），所以它必然跑 32 位进程；模块 App 是纯 Kotlin 无 so，
     * 系统按设备的 64 位能力起 64 位进程（`primaryCpuAbi=arm64-v8a`）。
     *
     * ⇒ 这一项现在描述**设备**（两端必然一致，满足「对齐」），
     *   进程位数仅在两者不同时追加说明，方便排查。
     */
    fun deviceAbi(): String {
        val first = Build.SUPPORTED_ABIS.firstOrNull() ?: return "--"
        // This row describes the device, not the host process. Bilibili may run a 32-bit process
        // on a 64-bit phone; appending that fact here made the device architecture look wrong.
        return "$first · ${if (is64BitAbi(first)) "64 位" else "32 位"}"
    }

    /** ABI 名是否 64 位（Android 的 ABI 命名里只有这几种是 64 位）。 */
    private fun is64BitAbi(abi: String): Boolean =
        abi == "arm64-v8a" || abi == "x86_64" || abi == "mips64" || abi.endsWith("64")
}