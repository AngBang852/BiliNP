package com.bilipnp.app.ui.nativeui

import android.content.Context
import com.bilipnp.app.core.util.Logger
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.zip.ZipFile

/** Module-owned assets also work when the host cannot resolve the module's Android user. */
internal object ModuleAssets {
    private const val PACKAGE = "com.bilipnp.app"
    private data class Source(val name: String, val open: (String) -> InputStream?)
    @Volatile private var source: Source? = null

    /** 诊断只打一次（每个 path）。 */
    private val diagSeen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    fun open(ctx: Context, path: String): InputStream {
        // 只允许自有资源：内置壁纸 / WebUI 页面 / 字体 / 覆盖层播放页与 hls.js。
        // 白名单式校验，不放开任意路径。
        // ★ 2026-11-07：`player.html` 与 `hls.min.js` 之前不在白名单，而
        //   `UnlockProxy.serveAsset` 又是拿**宿主**的 `ctx.assets` 去开 —— 宿主 APK 里
        //   没有这两个文件 ⇒ 覆盖层 WebView 拿到 404 ⇒ 点线路后整屏黑（无 console、无报错）。
        require(path.matches(Regex("backgrounds/2233_[1-8]\\.jpg")) ||
            path.matches(Regex("webui/[A-Za-z0-9_.-]+")) ||
            path.matches(Regex("fonts/[A-Za-z0-9_.-]+")) ||
            path == "player.html" ||
            path == "hls.min.js" ||
            // 2026-12-31：预置索引数据（随 APK 打包，首次启动自动落盘，用户无需 adb push）。
            path == "np-skin-index.json" ||
            path == "np-mall-index.json" ||
            path == "dcard-index.json") { "unexpected asset path: $path" }
        // ★★★ 2026-11-16 06:36 **根因**：页面一直加载的是**旧版 index.html**
        //   （运行时 html len=244639，而当前 APK 里是 245312，差 673 字符）。
        //   所以这十几个小时我改的所有前端代码**从来没被加载过**。
        //   这里每次都用**模块自己的 Context**去读 assets：模块 APK 更新后立刻生效，
        //   不受 classloader / zip 路径缓存影响。
        runCatching {
            val moduleCtx = ctx.createPackageContext(PACKAGE, 0)
            moduleCtx.assets.open(path)
        }.getOrNull()?.let { return it }
        source?.let { cached ->
            runCatching { cached.open(path) }.getOrNull()?.let { return it }
            source = null
        }
        val candidates = ArrayList<Source>()
        if (ctx.packageName == PACKAGE || ctx.packageName.endsWith(".uipreview")) {
            val manager = ctx.assets
            candidates += Source("module-context") { manager.open(it) }
        }
        // BaseDexClassLoader resolves APK zip resources without PackageManager visibility.
        val loader = ModuleAssets::class.java.classLoader
        if (loader != null) {
            candidates += Source("module-classloader") { loader.getResourceAsStream("assets/$it") }
        }
        // Some injected loaders expose code but no resources. Validate the exact asset entry
        // in the APK paths belonging to our own loader; never scan /data/app or personal data.
        apkPaths(loader, ctx).forEach { apk ->
            candidates += Source("module-apk") { asset ->
                val zip = ZipFile(apk)
                try {
                    val entry = zip.getEntry("assets/$asset")
                    if (entry == null) { zip.close(); null }
                    else object : FilterInputStream(zip.getInputStream(entry)) {
                        override fun close() { try { super.close() } finally { zip.close() } }
                    }
                } catch (e: Exception) { zip.close(); throw e }
            }
        }
        // 重装后 APK 路径变了：
        //   ① dexElements 里可能是**旧路径**（文件已被替换）→ ZipFile 抛 IOException；
        //   ② `createPackageContext` 在宿主里 NameNotFoundException（包可见性限制）；
        //   ③ `PackageManager.getApplicationInfo` 同样受可见性限制，也抛 NameNotFoundException。
        //   最可靠的一条：**模块自己的类是从哪个 APK 加载的** —— protectionDomain 的 codeSource。
        candidates += Source("module-codesource") { asset ->
            val loc = ModuleAssets::class.java.protectionDomain?.codeSource?.location
                ?: return@Source null
            val file = runCatching { File(java.net.URI(loc.toString())) }.getOrNull()
            if (file == null || !file.isFile) return@Source null
            val zip = ZipFile(file)
            try {
                val entry = zip.getEntry("assets/$asset")
                if (entry == null) { zip.close(); null }
                else object : FilterInputStream(zip.getInputStream(entry)) {
                    override fun close() { try { super.close() } finally { zip.close() } }
                }
            } catch (e: Exception) { zip.close(); throw e }
        }
        // ★ 2026-11-12：**从 /proc/self/maps 里找模块 APK**。
        //   宿主里 `createPackageContext` / `getApplicationInfo` 都受包可见性限制
        //   （真机日志：`NameNotFoundException: com.bilipnp.app not found`），
        //   而 LSPosed 注入时会把模块 APK 映射进本进程 —— maps 里一定有它的路径。
        candidates += Source("proc-maps") { asset ->
            val apk = runCatching {
                java.io.File("/proc/self/maps").readLines()
                    .asSequence()
                    .map { it.substringAfter(' ') }
                    .map { it.trim() }
                    .filter { it.endsWith(".apk") && (it.contains(PACKAGE) || it.contains("bilipnp")) }
                    .firstOrNull { java.io.File(it).isFile }
            }.getOrNull() ?: return@Source null
            val zip = ZipFile(apk)
            try {
                val entry = zip.getEntry("assets/$asset")
                if (entry == null) { zip.close(); null }
                else object : FilterInputStream(zip.getInputStream(entry)) {
                    override fun close() { try { super.close() } finally { zip.close() } }
                }
            } catch (e: Exception) { zip.close(); throw e }
        }
        // ★ 2026-11-12 真正能用的通道：模块 App 的 ContentProvider（见 AssetProvider）。
        //   宿主解析不出模块 APK 路径（codeSource 非 file、包可见性拦 PackageManager），
        //   zip 直读全部失败 —— 只有 content:// 不依赖路径和可见性。
        //
        // ★★ 2026-12-04：先校验这个 authority **确实由本模块提供**，再走 content://。
        //   否则模块 App 未安装时，第三方应用可以抢先注册同名 authority
        //   （`com.bilipnp.app.assets`）并返回任意 HTML —— 而 WebUI 那条链路是挂了
        //   消息桥的，等于把页面内容交给别人控制。
        //   校验不到（provider 没注册 / resolve 返回 null）就整条候选跳过，
        //   后面还有 package-context / module-pm 两级在模块已装时接手。
        val providerOwner = runCatching {
            ctx.packageManager.resolveContentProvider("${PACKAGE}.assets", 0)?.packageName
        }.getOrNull()
        if (providerOwner == PACKAGE) {
            candidates += Source("content-provider") { asset ->
                ctx.contentResolver.openInputStream(
                    android.net.Uri.parse("content://${PACKAGE}.assets/$asset"),
                )
            }
        } else {
            Logger.w("ui", "asset source content-provider skipped: owner=$providerOwner")
        }
        // Compatibility fallback: useful in the module process and on same-user installs.
        candidates += Source("package-context") { asset ->
            ctx.createPackageContext(PACKAGE, Context.CONTEXT_IGNORE_SECURITY).assets.open(asset)
        }
        // 重装后 APK 路径变了，
        //   `apkPaths()` 里有旧路径 / dexElements 还没就绪时，ZipFile 会直接抛 IOException，
        //   而 `createPackageContext` 在宿主里常常 NameNotFoundException，于是整页只剩占位。
        //   这里补最后一条：**PackageManager 拿模块 ApplicationInfo.sourceDir** 直接开 zip。
        candidates += Source("module-pm") { asset ->
            val info = ctx.packageManager.getApplicationInfo(PACKAGE, 0)
            val zip = ZipFile(info.sourceDir)
            try {
                val entry = zip.getEntry("assets/$asset")
                if (entry == null) { zip.close(); null }
                else object : FilterInputStream(zip.getInputStream(entry)) {
                    override fun close() { try { super.close() } finally { zip.close() } }
                }
            } catch (e: Exception) { zip.close(); throw e }
        }
        var failure: Throwable? = null
        val diag = StringBuilder()
        for (candidate in candidates) {
            try {
                val stream = candidate.open(path) ?: run {
                    diag.append(candidate.name).append("=null;")
                    null
                } ?: continue
                source = candidate
                // 用 `ui` tag 而不是 `wallpaper`：后者不在明文白名单，会被打码，
                // 排查「到底走的哪一级」时看不到关键信息（2026-10-29 实测踩到）。
                Logger.i("ui", "asset source=${candidate.name} path=$path")
                return stream
            } catch (e: Exception) {
                failure = e
                diag.append(candidate.name).append("=").append(e.javaClass.simpleName).append(";")
            }
        }
        // 2026-11-12：把每一级的结果 + 实际候选路径打出来（只打一次），
        // 否则「页面资源读取失败」永远只能靠猜是哪一级挂了。
        if (diagSeen.add(path)) {
            val loc = ModuleAssets::class.java.protectionDomain?.codeSource?.location
            val pm = runCatching { ctx.packageManager.getApplicationInfo(PACKAGE, 0).sourceDir }
                .getOrNull()
            // 直接走 android.util.Log：Logger 会把含路径的消息打码/过滤，诊断信息会丢。
            android.util.Log.w(
                "BiliNP-Assets",
                "path=$path candidates=[$diag] codesource=$loc pm=$pm " +
                    "apkPaths=" + apkPaths(ModuleAssets::class.java.classLoader, ctx),
            )
        }
        Logger.w("ui", "asset open failed: ${failure?.javaClass?.simpleName ?: "missing resource"} path=$path")
        // ★ 2026-12-04：原来这里有一段「WebUI 页面编进 dex」的兜底（`WebUiPayload`，
        //   119 KB 的内嵌 HTML）。WebUI 整条链路已删除（见 `WebUiHost` 的类注释），
        //   内嵌页面一并移除 —— 直接抛给调用方，由它决定降级。
        throw java.io.IOException("Bundled asset not available: $path", failure)
    }

    /**
     * 诊断用：把「模块 APK 到底能不能定位」的结论压成一行。
     *
     * 2026-11-12 真机实证：宿主里 `createPackageContext` / `getApplicationInfo` 都报
     * `NameNotFoundException`，而 `codeSource` 也不是 file —— 于是模块 APK 路径解析不出来，
     * 连带 dexkit（`DexWarmUp.moduleApkPath`）也 `module apk path unresolved`。
     */
    internal fun debugApkInfo(ctx: Context): String {
        val cs = runCatching {
            ModuleAssets::class.java.protectionDomain?.codeSource?.location?.toString()
        }.getOrNull()
        val pm = runCatching { ctx.packageManager.getApplicationInfo(PACKAGE, 0).sourceDir }
            .getOrElse { "ERR:" + it.javaClass.simpleName }
        val paths = apkPaths(ModuleAssets::class.java.classLoader, ctx)
        return "cs=$cs pm=$pm dex=$paths"
    }

    private fun field(owner: Any, name: String): Any? {
        var type: Class<*>? = owner.javaClass
        while (type != null) {
            val current = type
            val found = runCatching { current.getDeclaredField(name).apply { isAccessible = true }.get(owner) }.getOrNull()
            if (found != null) return found
            type = current.superclass
        }
        return null
    }

    /** dexElements 反射结果缓存：每进程只探一次（App 端用不到，宿主端每次读壁纸都要它）。 */
    @Volatile
    private var apkPathsCache: List<String>? = null

    /**
     * 找模块自己 APK 的路径（供 ZipFile 直接读 assets）。
     *
     * ★ 2026-11-10 根因修复：
     * 旧实现**把空结果也缓存**了。宿主进程刚启动、dexElements 还没就绪时第一次调用会拿到
     * 空列表 → `apkPathsCache = []` 永久钉死 → 之后所有资源读取都只剩
     * `package-context` 这一级，而它要 `createPackageContext`，在宿主里经常抛
     * `NameNotFoundException`（实测日志：`asset open failed: NameNotFoundException
     * path=webui/index.html`）⇒ 整页变成「页面资源读取失败」。
     * 现在：① 空结果不缓存；② 再补一条「用模块自己的 ApplicationInfo.sourceDir」
     * 兜底（通过 package-context 拿，拿不到就跳过）。
     */
    private fun apkPaths(first: ClassLoader?, ctx: Context): List<String> {
        apkPathsCache?.let { if (it.isNotEmpty()) return it }
        val paths = LinkedHashSet<String>()
        var loader = first
        repeat(12) {
            val current = loader ?: return@repeat
            val pathList = field(current, "pathList")
            val elements = pathList?.let { field(it, "dexElements") } as? Array<*>
            elements?.forEach { element ->
                if (element != null) {
                    val path = field(element, "path")
                    val file = field(element, "file")
                    val dex = field(element, "dexFile")
                    val dexName = dex?.let {
                        runCatching { it.javaClass.getMethod("getName").invoke(it) as? String }.getOrNull()
                    }
                    listOfNotNull(path?.toString(), file?.toString(), dexName).forEach { name ->
                        if (name.endsWith(".apk", true) && File(name).isFile) paths += name
                    }
                }
            }
            loader = current.parent
        }
        // 兜底：模块自己的 ApplicationInfo.sourceDir（宿主里可能抛 NameNotFoundException）
        runCatching {
            val ai = ctx.packageManager.getApplicationInfo(PACKAGE, 0)
            ai.sourceDir?.let { if (File(it).isFile) paths += it }
            ai.splitSourceDirs?.forEach { if (File(it).isFile) paths += it }
        }
        val out = paths.toList()
        // ★ 只有真正找到 APK 才缓存 —— 空结果缓存会让整个进程永久读不到资源。
        if (out.isNotEmpty()) apkPathsCache = out
        return out
    }
}
