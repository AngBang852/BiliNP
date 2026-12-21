package com.bilipnp.app.ui.nativeui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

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
 *
 * ## ⚠️ 为什么不能加 signature 级权限（2026-12-04 安全批1）
 *
 * 这个 provider 的**调用方是宿主进程**（`tv.danmaku.bili`），而宿主与模块**签名不同**。
 * 一旦声明 `android:permission="…signature"`，宿主立刻被系统拒掉 ⇒
 * 「页面读取失败」与「dexkit 解不出 so」会**同时复发**（2026-11-12 那个事故）。
 * 因此这里改为**在进程内做调用方判定 + 路径白名单**：
 *
 * 1. 调用方 UID 必须属于 `tv.danmaku.bili` / 本模块 / root / adb shell；
 * 2. 只放行 [ALLOWED_PATHS] 里的资源，其余一律 null（= 不存在）。
 *
 * 白名单与 [ModuleAssets.open] 的 require 校验保持一致（那边多一条 `lib/` 例外，
 * 因为 `lib/` 只走本 provider 这一条链路）。
 */
class AssetProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.bilipnp.app.assets"

        private const val MODULE_PACKAGE = "com.bilipnp.app"

        /** 允许被跨进程读取的资源路径（与 ModuleAssets 的白名单同源）。 */
        private val ALLOWED_PATHS = listOf(
            Regex("""webui/[A-Za-z0-9_.-]+"""),
            Regex("""fonts/[A-Za-z0-9_.-]+"""),
            Regex("""backgrounds/2233_[1-8]\.jpg"""),
            Regex("""lib/(arm64-v8a|armeabi-v7a|x86|x86_64)/libdexkit\.so"""),
        )

        private val EXACT_PATHS = setOf("player.html", "hls.min.js")

        /** 单次可读的最大字节数（防止被当成大文件下载器）。 */
        private const val MAX_BYTES = 8L * 1024 * 1024

        /** 路径是否在白名单内。 */
        internal fun isAllowedPath(path: String): Boolean =
            path in EXACT_PATHS || ALLOWED_PATHS.any { it.matches(path) }
    }

    override fun onCreate(): Boolean = true

    /**
     * 调用方是否可信。
     *
     * - 本模块进程自读（`Process.myUid()`）；
     * - root（0）与 adb shell（2000）—— 两者本来就能读 `/data/app`，不构成新暴露面，
     *   且真机验收脚本依赖它；
     * - 宿主包名或本模块包名（`getPackagesForUid`）。
     *
     * 其余一律拒绝。判定失败（uid 未知、PM 抛异常）按**不可信**处理（fail-closed）。
     */
    private fun callerAllowed(): Boolean {
        val uid = runCatching { Binder.getCallingUid() }.getOrDefault(-1)
        if (uid < 0) return false
        if (uid == 0 || uid == 2000) return true
        if (uid == Process.myUid()) return true
        val pkgs = runCatching {
            context?.packageManager?.getPackagesForUid(uid)
        }.getOrNull() ?: return false
        // 允许：官方包名 / 本模块 / 改名共存版。
        // 改名共存版包名可自定义（只要 15 字符等长且合法），打包器给每个改名宿主注入的
        // provider authority 是 "com.bilipnp.app.patchinit.<宿主包名>"，用它反查
        // 「该包是不是本打包器产出的补丁/共存宿主」。
        // ★ 2026-12-21：去掉「任意 tv.danmaku.bil* 前缀都放行」的宽判定 —— 第三方包名
        //   只要以该前缀开头就能读模块资源。官方宿主/未改名补丁宿主包名都精确等于
        //   HOST_PACKAGE，共存版靠下面的 authority 反查。
        val pm = context?.packageManager
        return pkgs.any { pkg ->
            pkg == HOST_PACKAGE || pkg == MODULE_PACKAGE ||
                runCatching {
                    pm?.resolveContentProvider("com.bilipnp.app.patchinit.$pkg", 0)?.packageName == pkg
                }.getOrDefault(false)
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        if (!callerAllowed()) {
            Logger.w("ui", "asset provider: rejected caller uid")
            return null
        }
        val path = uri.path?.removePrefix("/") ?: return null
        if (path.isBlank() || !isAllowedPath(path)) {
            Logger.w("ui", "asset provider: rejected path")
            return null
        }
        val file = runCatching {
            if (path.startsWith("lib/")) libFromApk(ctx, path) else assetToCache(ctx, path)
        }.getOrNull() ?: return null
        if (file.length() > MAX_BYTES) {
            Logger.w("ui", "asset provider: file too large")
            return null
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    /** 模块版本戳：缓存文件名带上它，模块 APK 更新后旧缓存自然失效。 */
    private fun moduleStamp(ctx: Context): String {
        val pkg = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        val code = when {
            pkg == null -> 0L
            Build.VERSION.SDK_INT >= 28 -> pkg.longVersionCode
            else -> @Suppress("DEPRECATION") pkg.versionCode.toLong()
        }
        val updated = pkg?.lastUpdateTime?.takeIf { it > 0L } ?: runCatching {
            File(ctx.applicationInfo.sourceDir).lastModified()
        }.getOrDefault(0L)
        return "${code}_$updated"
    }

    /**
     * 原子写入缓存：先写同目录唯一临时文件，成功后再 rename。
     * 并发 openFile 时，另一个调用要么读到完整旧文件，要么读到完整新文件，
     * 不会看到被截断的 assets/.so。
     */
    private fun writeAtomic(out: File, writer: (FileOutputStream) -> Unit) {
        out.parentFile?.mkdirs()
        val tmp = File(out.parentFile, "${out.name}.tmp-${System.nanoTime()}")
        try {
            FileOutputStream(tmp).use { fos ->
                writer(fos)
                fos.fd.sync()
            }
            if (!tmp.renameTo(out)) {
                // 目标已存在且 rename 失败时（少数文件系统）先移除再重命名。
                // 同一缓存路径的写入由本类 @Synchronized 方法串行化，不会互相踩。
                if (out.exists() && !out.delete()) throw IOException("delete old cache failed: ${out.name}")
                if (!tmp.renameTo(out)) throw IOException("rename cache failed: ${out.name}")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** assets → 缓存文件（Provider 不能用管道返回流，只能给 fd）。 */
    @Synchronized
    private fun assetToCache(ctx: Context, path: String): File {
        val safe = path.replace('/', '_')
        val out = File(File(ctx.cacheDir, "asset-serve"), "${moduleStamp(ctx)}_$safe")
        if (out.isFile && out.length() > 0) return out
        writeAtomic(out) { fos ->
            ctx.assets.open(path).use { input -> input.copyTo(fos) }
        }
        return out
    }

    /** 从模块自己的 APK 里解出 so（模块进程里 sourceDir 一定拿得到）。 */
    @Synchronized
    private fun libFromApk(ctx: Context, path: String): File {
        val apk = ctx.applicationInfo.sourceDir
        val out = File(File(ctx.cacheDir, "lib-serve"), "${moduleStamp(ctx)}_${path.replace('/', '_')}")
        val entryName = path // lib/<abi>/libdexkit.so
        java.util.zip.ZipFile(apk).use { zip ->
            val entry = zip.getEntry(entryName) ?: error("absent: $entryName")
            if (entry.size > MAX_BYTES) error("too large: $entryName")
            if (out.isFile && out.length() > 0 && entry.size >= 0L && out.length() == entry.size) return out
            writeAtomic(out) { fos ->
                zip.getInputStream(entry).use { input -> input.copyTo(fos) }
            }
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
