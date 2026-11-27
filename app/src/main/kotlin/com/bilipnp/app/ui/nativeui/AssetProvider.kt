package com.bilipnp.app.ui.nativeui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * **模块资源通道**（2026-11-12）。
 *
 * ## 为什么需要它
 *
 * 宿主进程（B站）里拿不到模块 APK 的路径：
 *
 * - `ModuleAssets::class.java.protectionDomain.codeSource` → 不是 file（LSPosed 内存加载）；
 * - `ctx.packageManager.getApplicationInfo(模块包名, 0)` → `NameNotFoundException`
 *   （Android 11+ 包可见性：宿主没有 `<queries>` 声明模块包）；
 * - `createPackageContext(...)` → 同一个异常。
 *
 * 结果就是 WebUI 读不到 `webui/index.html`（整页「页面资源读取失败」），
 * 而且 dexkit 也报 `module apk path unresolved`（它要从 APK 里解 `libdexkit.so`）。
 *
 * ## 怎么解决
 *
 * 让**模块 App 自己**（它的进程里一切都能读）当搬运工：这里是一个 exported 的
 * ContentProvider，宿主用 `content://` 直接读字节，完全绕开 APK 路径与包可见性。
 *
 * ```
 * content://com.bilipnp.app.assets/webui/index.html
 * content://com.bilipnp.app.assets/lib/arm64-v8a/libdexkit.so
 * ```
 */
class AssetProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.bilipnp.app.assets"
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        val path = uri.path?.removePrefix("/") ?: return null
        if (path.isBlank()) return null
        val file = runCatching {
            if (path.startsWith("lib/")) libFromApk(ctx, path) else assetToCache(ctx, path)
        }.getOrNull() ?: return null
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** assets → 缓存文件（Provider 不能用管道返回流，只能给 fd）。 */
    private fun assetToCache(ctx: Context, path: String): File {
        val safe = path.replace('/', '_')
        val out = File(File(ctx.cacheDir, "asset-serve"), safe)
        val assets = ctx.assets
        val stamp = runCatching {
            assets.open(path).use { it.available().toLong() }
        }.getOrDefault(0L)
        if (out.isFile && out.length() > 0 && stamp > 0 && out.length() == stamp) return out
        out.parentFile?.mkdirs()
        assets.open(path).use { input -> out.outputStream().use { input.copyTo(it) } }
        return out
    }

    /** 从模块自己的 APK 里解出 so（模块进程里 sourceDir 一定拿得到）。 */
    private fun libFromApk(ctx: Context, path: String): File {
        val apk = ctx.applicationInfo.sourceDir
        val out = File(File(ctx.cacheDir, "lib-serve"), path.replace('/', '_'))
        out.parentFile?.mkdirs()
        val entryName = path // lib/<abi>/libdexkit.so
        java.util.zip.ZipFile(apk).use { zip ->
            val entry = zip.getEntry(entryName) ?: error("absent: $entryName")
            zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
        }
        return out
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String = "application/octet-stream"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}