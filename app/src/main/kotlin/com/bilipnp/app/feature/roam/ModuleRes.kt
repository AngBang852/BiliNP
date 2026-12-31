package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.util.Logger
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把**模块自己的 drawable** 注入宿主 Resources，拿到真实资源 id —— 现有实现同款（`Tj.java:50`）：
 * ```
 * AssetManager assets = context.getResources().getAssets();
 * XposedHelpers.callMethod(assets, "addAssetPath", moduleApkPath);
 * ```
 * 拿到 id 后交给宿主控件自己画：不落盘、不走 `file://`、不自行着色，
 * 观感与宿主原生图标完全一致。
 *
 * 模块 APK 路径：宿主进程里 `PackageManager`（模块在 user 150）、`/data/app`（SELinux）、
 * `codeSource`（框架 dex 注入，为 null）三条都拿不到 ⇒ 改成**从自己 ClassLoader 的 dexElements 里取**：
 * 我们的类一定来自模块 APK，那条路径就在其中。
 */
internal object ModuleRes {

    @Volatile
    private var cachedApk: String? = null


    private val logged = AtomicBoolean(false)


    private fun apkPath(): String? {
        cachedApk?.let { return it }
        var cl: ClassLoader? = ModuleRes::class.java.classLoader
        while (cl != null) {
            val pathList = runCatching {
                Class.forName("dalvik.system.BaseDexClassLoader")
                    .getField("pathList").apply { isAccessible = true }.get(cl)
            }.getOrNull()
            if (pathList != null) {
                val elements = runCatching {
                    pathList.javaClass.getField("dexElements").apply { isAccessible = true }
                        .get(pathList) as? Array<*>
                }.getOrNull()
                val paths = elements?.mapNotNull { el ->
                    el?.let { runCatching { it.javaClass.getField("path").get(it) as? String }.getOrNull() }
                }.orEmpty()
                if (paths.isNotEmpty() && logged.compareAndSet(false, true)) {
                    Logger.i("roam", "module_res dex paths=${paths.joinToString("|")}")
                }
                paths.firstOrNull { p ->
                    p.endsWith(".apk", true) && File(p).isFile &&
                        (p.contains("angbang852", true) || p.contains("bilipnp", true))
                }?.let {
                    cachedApk = it
                    if (logged.compareAndSet(false, true)) {
                        Logger.i("roam", "module_res dex paths=${paths.joinToString("|")}")
                    }
                    return it
                }
            }
            cl = cl.parent
        }
        return null
    }
}
