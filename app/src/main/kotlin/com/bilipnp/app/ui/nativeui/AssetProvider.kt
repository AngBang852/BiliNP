package com.bilipnp.app.ui.nativeui

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.patcher.PatchTargets
import com.bilipnp.app.patcher.SelfSignedKeystore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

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

        /** 本 provider 生成的缓存文件名：`<versionCode>_<lastUpdateTime>_<safePath>`（清理旧戳缓存时识别用）。 */
        private val STAMPED_CACHE_NAME = Regex("""^\d+_\d+_""")

        private const val MODULE_PACKAGE = "com.bilipnp.app"

        /** 允许被跨进程读取的资源路径（与 ModuleAssets 的白名单同源）。 */
        private val ALLOWED_PATHS = listOf(
            Regex("""webui/[A-Za-z0-9_.-]+"""),
            Regex("""fonts/[A-Za-z0-9_.-]+"""),
            Regex("""backgrounds/2233_[1-8]\.jpg"""),
            Regex("""lib/(arm64-v8a|armeabi-v7a|x86|x86_64)/libdexkit\.so"""),
        )

        private val EXACT_PATHS = setOf(
            "player.html", "hls.min.js",
            // 2026-12-31：预置索引（模块 assets 打包，首次启动由 PresetSeed 落盘）。
            "np-skin-index.json", "np-mall-index.json", "dcard-index.json",
        )

        /** 单次可读的最大字节数（防止被当成大文件下载器）。 */
        // 2026-12-31：np-skin-index.json 约 8.1MB，原 8MB 上限会把它拒掉 → 提到 16MB。
        private const val MAX_BYTES = 16L * 1024 * 1024

        /** 路径是否在白名单内。 */
        internal fun isAllowedPath(path: String): Boolean =
            path in EXACT_PATHS || ALLOWED_PATHS.any { it.matches(path) }
    }

    override fun onCreate(): Boolean = true

    /**
     * 调用方是否可信。
     *
     * - 本模块进程自读（`Process.myUid()`）；
     * - root（0）与 adb shell（2000）—— 两者本来就能读 `/data/app`，不构成新暴露面；
     * - 官方宿主：签名证书必须是官方 B 站证书；
     * - 本机免 root 打包/共存宿主：签名证书必须是本机 SelfSignedKeystore 的证书。
     *
     * 不再用调用方自己声明的 Provider authority 作为身份依据。判定失败按不可信处理。
     */
    private fun callerAllowed(): Boolean {
        val uid = runCatching { Binder.getCallingUid() }.getOrDefault(-1)
        if (uid < 0) return false
        if (uid == 0 || uid == 2000) return true
        if (uid == Process.myUid()) return true
        val ctx = context ?: return false
        val pm = ctx.packageManager
        val pkgs = runCatching { pm.getPackagesForUid(uid) }.getOrNull() ?: return false
        val allowed = HashSet<String>()
        allowed += PatchTargets.DEFAULT.signerSha256.lowercase()
        SelfSignedKeystore.certificateSha256OrNull(File(ctx.filesDir, "patcher"))?.let { allowed += it }
        return pkgs.any { pkg ->
            if (pkg == MODULE_PACKAGE) return@any true
            val digests = runCatching { signerDigests(pm, pkg) }.getOrNull() ?: return@any false
            digests.isNotEmpty() && digests.all { it in allowed }
        }
    }

    private fun signerDigests(pm: PackageManager, pkg: String): Set<String> {
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = pm.getPackageInfo(pkg, flags)
        @Suppress("DEPRECATION")
        val sigs: Array<Signature> = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners ?: emptyArray()
        } else {
            info.signatures ?: emptyArray()
        }
        val md = MessageDigest.getInstance("SHA-256")
        return sigs.map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
        }.toSet()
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

    /** 已清理过的 `目录|版本戳`（每进程每目录每戳一次，避免每次 openFile 都 listFiles）。 */
    private val prunedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 2026-12-30 审核修复（P3）：模块升级后 [moduleStamp] 变化，旧版本戳命名的缓存文件
     * （`cacheDir/asset-serve`、`cacheDir/lib-serve`）永远不会再被命中，却一直占着缓存目录。
     * 每个版本戳首次访问时清掉非当前戳的文件 —— 只删本 provider 自己写的
     * `<code>_<updated>_*` 命名与 `*.tmp-*` 残留，不动目录里的其它文件。
     */
    private fun pruneStale(dir: File, stamp: String) {
        if (!prunedKeys.add(dir.absolutePath + "|" + stamp)) return
        val prefix = "${stamp}_"
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (f in files) {
            if (!f.isFile) continue
            val n = f.name
            if (n.startsWith(prefix)) continue
            if (STAMPED_CACHE_NAME.containsMatchIn(n) || n.contains(".tmp-")) {
                runCatching { f.delete() }
            }
        }
    }

    /** assets → 缓存文件（Provider 不能用管道返回流，只能给 fd）。 */
    @Synchronized
    private fun assetToCache(ctx: Context, path: String): File {
        val safe = path.replace('/', '_')
        val stamp = moduleStamp(ctx)
        val dir = File(ctx.cacheDir, "asset-serve")
        val out = File(dir, "${stamp}_$safe")
        pruneStale(dir, stamp)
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
        val stamp = moduleStamp(ctx)
        val dir = File(ctx.cacheDir, "lib-serve")
        val out = File(dir, "${stamp}_${path.replace('/', '_')}")
        pruneStale(dir, stamp)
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
