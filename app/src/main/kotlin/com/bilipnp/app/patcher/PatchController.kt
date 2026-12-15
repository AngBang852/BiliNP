package com.bilipnp.app.patcher

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * 功能页「免 root 打包」的状态机：选适配目标 → 选 APK → 校验 → 后台打包 → 安装。
 *
 * 单例：离开功能页再回来时仍能看到上次进度/产物；I/O 全部在单线程执行器上跑，
 * 主线程只刷新 TextView（避免主线程重活）。流程参考 SBPlus 的 PatchActivity/PatchEngine
 * 与 Morphe Manager 的「选 APK → 本机 patch → 安装」。
 */
object PatchController {

    const val REQ_PICK_APK = 0x7A11

    data class State(
        /** 下拉菜单当前选中的适配目标（决定校验与打包参数）。 */
        val target: PatchTarget = PatchTargets.DEFAULT,
        val selectedName: String? = null,
        val info: ApkProbe.Info? = null,
        val busy: Boolean = false,
        val progress: Int = -1,
        val status: String = "选择官方哔哩哔哩 APK",
        val outputPath: String? = null,
    ) {
        val canPatch: Boolean get() = !busy && info?.ok == true
    }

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
            update(cur.copy(target = target, info = null, status = "选择官方哔哩哔哩 APK"))
            return
        }
        update(
            cur.copy(
                target = target, busy = true, progress = 0, status = "校验中…", outputPath = null,
            )
        )
        io.execute {
            try {
                val info = ApkProbe.probe(ctx, file, target)
                update(
                    State(
                        target = target,
                        selectedName = cur.selectedName,
                        info = info,
                        busy = false,
                        status = statusFor(info),
                    )
                )
            } catch (t: Throwable) {
                update(
                    State(
                        target = target,
                        selectedName = cur.selectedName,
                        busy = false,
                        status = "校验失败：${t.javaClass.simpleName}",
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
        val target = state.target
        // 新选一个文件就清掉上一次的产物显示，避免误装旧包。
        update(
            State(
                target = target,
                busy = true,
                status = "读取并校验 APK…",
                progress = 0,
                selectedName = displayName,
            )
        )
        io.execute {
            try {
                val dir = File(ctx.cacheDir, "bilipnp-patch/input").apply { mkdirs() }
                val dst = File(dir, "source.apk")
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    dst.outputStream().use { input.copyTo(it) }
                } ?: throw IOException("无法读取选中的文件")
                val info = ApkProbe.probe(ctx, dst, target)
                update(
                    State(
                        target = target,
                        selectedName = displayName,
                        info = info,
                        busy = false,
                        status = statusFor(info),
                    )
                )
            } catch (t: Throwable) {
                update(
                    State(
                        target = target,
                        selectedName = displayName,
                        busy = false,
                        status = "读取失败：${t.javaClass.simpleName} ${t.message ?: ""}",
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
        val target = state.target
        val ctx = activity.applicationContext
        val out = File(
            ctx.getExternalFilesDir(null) ?: ctx.filesDir,
            "bilipnp-patch/bilibili-${target.versionName}-${target.abi}-bilipnp.apk",
        )
        update(state.copy(busy = true, progress = 0, status = "开始打包…", outputPath = null))
        io.execute {
            try {
                PatchEngine.patch(ctx, info.file, out, target) { step ->
                    update(state.copy(busy = true, progress = step.percent, status = step.message))
                }
                val mb = String.format(java.util.Locale.US, "%.1f", out.length() / 1048576.0)
                update(
                    state.copy(
                        busy = false,
                        progress = 100,
                        status = "打包完成（$mb MB）",
                        outputPath = out.absolutePath,
                    )
                )
            } catch (t: Throwable) {
                update(
                    state.copy(
                        busy = false,
                        progress = -1,
                        status = "打包失败：${t.javaClass.simpleName} ${t.message ?: ""}",
                    )
                )
            }
        }
    }

    /** 拉起系统安装器安装补丁版（需要「安装未知应用」权限）。 */
    fun install(activity: Activity) {
        val path = state.outputPath ?: return
        val file = File(path)
        if (!file.isFile) {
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
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(intent)
            toast(activity, "重签名包与官方证书不同：需先卸载官方 B 站再安装")
        }.onFailure { toast(activity, "拉起安装器失败：${it.javaClass.simpleName}") }
    }
}
