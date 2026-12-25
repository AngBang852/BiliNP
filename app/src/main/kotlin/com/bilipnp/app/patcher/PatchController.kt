package com.bilipnp.app.patcher

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 功能页「免 root 打包」的状态机：选适配目标 → 选 APK → 校验 → 后台打包 → 安装。
 *
 * 单例：离开功能页再回来时仍能看到上次进度/产物；I/O 全部在单线程执行器上跑，
 * 主线程只刷新 TextView（避免主线程重活）。流程分为选包、处理、安装三步，
 * 全部在本机完成。
 */
object PatchController {

    const val REQ_PICK_APK = 0x7A11
    const val REQ_WRITE_STORAGE = 0x7A12

    /** 选包复制的硬上限；官方 B 站 APK 约 250MB，留出后续增长空间。 */
    private const val MAX_INPUT_APK_BYTES = 600L * 1024 * 1024

    data class State(
        /** 下拉菜单当前选中的适配目标（决定校验与打包参数）。 */
        val target: PatchTarget = PatchTargets.DEFAULT,
        /** 构建共存版：改名 + 注入运行时，可与官方/补丁版 tv.danmaku.bili 并存。 */
        val coexist: Boolean = false,
        /** 共存版目标包名：必须与 tv.danmaku.bili 等长（15 个 ASCII 字符）——目前改名是等长原地替换。 */
        val coexistPackage: String = CoexistSupport.COEXIST_PACKAGE,
        /** 强制官方原版图标：清掉组件上的 icon（活动/广告变体图标的挂点），桌面只显示 application 的原版图标。 */
        val forcePureIcon: Boolean = true,
        val selectedName: String? = null,
        val info: ApkProbe.Info? = null,
        val busy: Boolean = false,
        /** busy 期间有效：true=正在重打包/签名（打包阶段），false=选包/校验阶段。UI 据此切换加载动画。 */
        val packaging: Boolean = false,
        val progress: Int = -1,
        val status: String = "选择官方哔哩哔哩 APK",
        /** 用户可读路径：`Download/BiliNP/xxx.apk`（2026-12-15 起不再是应用私有目录）。 */
        val outputPath: String? = null,
        /** 安装用 content Uri（MediaStore / FileProvider）。 */
        val outputUri: String? = null,
    ) {
        val canPatch: Boolean
            get() = !busy && info?.ok == true && (!coexist || isValidCoexistPackage(coexistPackage))
    }

    /** 共存包名校验：15 个 ASCII 字符的合法 Android 包名（每段字母开头，至少两段）。 */
    fun isValidCoexistPackage(pkg: String): Boolean =
        pkg.length == CoexistSupport.OFFICIAL_PACKAGE.length &&
            Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(pkg)

    @Volatile
    var state = State()
        private set

    private val listener = AtomicReference<((State) -> Unit)?>(null)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "bilipnp-patch").apply { isDaemon = true }
    }

    /** 功能页构建时注册；回调一定在主线程。 */
    fun setListener(l: (State) -> Unit) {
        listener.set(l)
        main.post { if (listener.get() === l) l(state) }
    }

    fun clearListener(l: (State) -> Unit) {
        listener.compareAndSet(l, null)
    }

    private fun update(s: State) {
        state = s
        main.post { listener.get()?.invoke(s) }
    }

    private fun toast(ctx: Context, msg: String) {
        main.post { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun statusFor(info: ApkProbe.Info): String =
        if (info.ok) "已通过校验：官方哔哩哔哩，可以打包"
        else "不能打包：${info.errors.joinToString("；")}"

    /** 切换「构建共存版」开关（打包中不允许改）。 */
    fun setCoexist(enabled: Boolean) {
        if (state.busy || state.coexist == enabled) return
        update(state.copy(coexist = enabled))
    }

    /** 自定义共存包名（15 字符等长；非法值允许留在输入框里，canPatch 会拦住开始打包）。 */
    fun setCoexistPackage(pkg: String) {
        if (state.busy || state.coexistPackage == pkg) return
        update(state.copy(coexistPackage = pkg))
    }

    /**
     * 上次成功打包出来的包名（模块 App 进程自己的私有文件）。
     *
     * 用途：开关「桌面不显示图标」打开时桌面点不到补丁版；模块 App 首页的「打开哔哩哔哩」
     * 需要知道该拉起哪个包（官方包名，还是共存版的 tv.danmaku.bil2 之类）。
     */
    fun lastPatchedPackage(ctx: Context): String = runCatching {
        File(ctx.filesDir, "patch/last-package.txt").readText().trim()
    }.getOrDefault("")

    private fun rememberPatchedPackage(ctx: Context, pkg: String) {
        if (pkg.isBlank()) return
        runCatching {
            val f = File(ctx.filesDir, "patch/last-package.txt")
            f.parentFile?.mkdirs()
            f.writeText(pkg)
        }
    }

    /**
     * 强制官方原版图标（默认开）。
     *
     * 关掉时打包不去碰任何 icon 声明；开着时删掉所有组件上的 `android:icon`/`android:roundIcon`，
     * 桌面图标只能回落到 `<application>` 的 B 站官方原版，活动/广告变体（双 11 那种）切不过去。
     */
    fun setForcePureIcon(enabled: Boolean) {
        if (state.busy || state.forcePureIcon == enabled) return
        update(state.copy(forcePureIcon = enabled))
    }

    /** 下拉菜单切换适配目标；已选过 APK 就按新目标重新校验一次。 */
    fun selectTarget(ctx: Context, target: PatchTarget) {
        if (state.busy) {
            toast(ctx, "正在打包，请稍候")
            return
        }
        val cur = state
        if (cur.target == target) return
        val file = cur.info?.file
        if (file == null || !file.isFile) {
            update(cur.copy(target = target, info = null, status = "选择官方哔哩哔哩 APK", outputPath = null, outputUri = null, packaging = false))
            return
        }
        update(
            cur.copy(
                target = target, busy = true, packaging = false, progress = 0, status = "校验中…", outputPath = null, outputUri = null,
            )
        )
        io.execute {
            try {
                val info = ApkProbe.probe(ctx, file, target)
                // 用 cur.copy 保留 coexist/coexistPackage；不能重建 State，
                // 否则切换适配目标会把用户已勾选的共存版配置静默清掉。
                update(
                    cur.copy(
                        target = target,
                        info = info,
                        busy = false,
                        packaging = false,
                        status = statusFor(info),
                        outputPath = null,
                        outputUri = null,
                    )
                )
            } catch (t: Throwable) {
                update(
                    cur.copy(
                        target = target,
                        info = null,
                        busy = false,
                        packaging = false,
                        status = "校验失败：${t.javaClass.simpleName}",
                        outputPath = null,
                        outputUri = null,
                    )
                )
            }
        }
    }

    /** 拉起系统 SAF 文件选择器挑 APK。 */
    fun requestPick(activity: Activity) {
        if (state.busy) {
            toast(activity, "正在打包，请稍候")
            return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/vnd.android.package-archive", "application/octet-stream"),
            )
        }
        runCatching { activity.startActivityForResult(intent, REQ_PICK_APK) }
            .onFailure { toast(activity, "打不开系统文件选择器：${it.javaClass.simpleName}") }
    }

    fun handlePickResult(activity: Activity, resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK) {
            update(state.copy(status = "已取消选择"))
            return
        }
        val uri = data?.data ?: return
        pick(activity.applicationContext, uri, uri.lastPathSegment ?: "selected.apk")
    }

    private fun pick(ctx: Context, uri: Uri, displayName: String) {
        val base = state
        val target = base.target
        // 新选一个文件就清掉上一次的产物显示，避免误装旧包；用 base.copy
        // 保留 coexist/coexistPackage，选包不能把共存版开关重置掉。
        update(
            base.copy(
                busy = true,
                packaging = false,
                status = "读取并校验 APK…",
                progress = 0,
                selectedName = displayName,
                info = null,
                outputPath = null,
                outputUri = null,
            )
        )
        io.execute {
            val dir = File(ctx.cacheDir, "bilipnp-patch/input").apply { mkdirs() }
            val dst = File(dir, "source.apk")
            try {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    dst.outputStream().use { out ->
                        com.bilipnp.app.core.util.SafeIo.copyCapped(input, out, MAX_INPUT_APK_BYTES)
                    }
                } ?: throw IOException("无法读取选中的文件")
                val info = ApkProbe.probe(ctx, dst, target)
                update(
                    base.copy(
                        target = target,
                        selectedName = displayName,
                        info = info,
                        busy = false,
                        packaging = false,
                        status = statusFor(info),
                        outputPath = null,
                        outputUri = null,
                    )
                )
            } catch (t: Throwable) {
                // 超限/读取失败时清掉半截 source.apk，避免把 cache 留下大文件。
                runCatching { dst.delete() }
                update(
                    base.copy(
                        target = target,
                        selectedName = displayName,
                        info = null,
                        busy = false,
                        packaging = false,
                        status = "读取失败：${t.javaClass.simpleName} ${t.message ?: ""}",
                        outputPath = null,
                        outputUri = null,
                    )
                )
            }
        }
    }

    /** 开始打包（后台线程），进度通过 [State] 回传。 */
    fun startPatch(activity: Activity) {
        if (state.busy) return
        val info = state.info
        if (info == null || !info.ok) {
            toast(activity, "先选择适配目标并通过校验的官方 APK")
            return
        }
        // Android 9 及以下写公共下载目录需要存储权限（Android 10+ 走 MediaStore 不需要）。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_WRITE_STORAGE)
            toast(activity, "授予存储权限后自动开始打包")
            return
        }
        val target = state.target
        val coexist = state.coexist
        val coexistPkg = state.coexistPackage.trim()
        if (coexist && !isValidCoexistPackage(coexistPkg)) {
            toast(activity, "共存包名须为 15 个字符的合法包名（如 tv.danmaku.bil2）")
            return
        }
        val ctx = activity.applicationContext
        // 2026-12-15：先在 cache 里生成签名包，再发布到公共下载目录 Download/BiliNP/。
        val name = "bilibili-${target.versionName}-${target.abi}-" +
            (if (coexist) "coexist-$coexistPkg" else "bilipnp") + ".apk"
        val tmp = File(File(ctx.cacheDir, "bilipnp-patch/out"), name)
        update(state.copy(busy = true, packaging = true, progress = 0, status = "开始打包…", outputPath = null, outputUri = null))
        io.execute {
            try {
                PatchEngine.patch(ctx, info.file, tmp, target, if (coexist) coexistPkg else null, state.forcePureIcon) { step ->
                    android.util.Log.i("BiliNP-Patch", "step ${step.percent}% ${step.message}")
                    update(state.copy(busy = true, progress = step.percent, status = step.message))
                }
                update(state.copy(busy = true, progress = 98, status = "保存到下载目录…"))
                val size = tmp.length()
                val artifact = PatchOutput.write(ctx, tmp, name)
                runCatching { tmp.delete() }
                runCatching { rememberPatchedPackage(ctx, info.packageName) }
                val mb = String.format(java.util.Locale.US, "%.1f", size / 1048576.0)
                update(
                    state.copy(
                        busy = false,
                        packaging = false,
                        progress = 100,
                        status = "打包完成（$mb MB）",
                        outputPath = artifact.displayPath,
                        outputUri = artifact.uri.toString(),
                    )
                )
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                // 2026-12-20：把完整异常链打进日志（状态栏只显示类名+message，
                // 真机排查「Failed to sign using signer」这类外层包装异常时需要内层原因）。
                com.bilipnp.app.core.util.Logger.e("patch", "打包失败", t)
                android.util.Log.e("BiliNP-Patch", "patch failed", t)
                update(
                    state.copy(
                        busy = false,
                        packaging = false,
                        progress = -1,
                        status = "打包失败：${t.javaClass.simpleName} ${t.message ?: ""}",
                    )
                )
            }
        }
    }

    /** Android 9 及以下的存储权限回调：授权后自动继续打包。 */
    fun handlePermissionResult(activity: Activity, requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQ_WRITE_STORAGE) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startPatch(activity)
        } else {
            toast(activity, "未授予存储权限，无法写入下载目录")
        }
    }

    /** 拉起系统安装器安装补丁版（需要「安装未知应用」权限）。 */
    fun install(activity: Activity) {
        val uri = state.outputUri?.let(Uri::parse)
        if (uri == null) {
            toast(activity, "安装包不存在，请重新打包")
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            toast(activity, "请允许本应用安装未知应用，然后再次点安装")
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${activity.packageName}"),
                    )
                )
            }.onFailure { toast(activity, "无法打开安装权限设置：${it.javaClass.simpleName}") }
            return
        }
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(intent)
            toast(activity, "重签名包与官方证书不同：需先卸载官方 B 站再安装")
        }.onFailure { toast(activity, "拉起安装器失败：${it.javaClass.simpleName}") }
    }
}
