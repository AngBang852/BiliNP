package com.bilipnp.app.ui.nativeui

import android.content.Context
import com.bilipnp.app.core.util.Logger

/**
 * 原生设置界面的**页头动作**（日志另存 / 清空 / 刷新回调）。
 *
 * ## 来历
 *
 * 2026-12-04 WebUI 链路整体删除后，原来的 JS 桥 `MenuBridge`（1,535 行）只剩
 * 「日志页要用的三个动作 + 一个刷新回调」。类名和 `ui/webui` 包名已经完全不成立
 * （没有 WebUI，也没有 JS 桥），2026-12-12 审核 P3-4 一并改名搬家：
 *
 * | 旧 | 新 |
 * | --- | --- |
 * | `com.bilipnp.app.ui.webui.MenuBridge` | `com.bilipnp.app.ui.nativeui.NativeMenuActions` |
 *
 * 同时删掉从未有人赋值的 `onLocalImageRequested` / `onLocalFontRequested` /
 * `onExitRequested` / `onConfirmRestart` 与 `recentPages`（全仓 grep 只在本文件出现），
 * 以及构造参数 `nodesFor` / `onChanged`（唯一调用点传的是空 lambda）。
 *
 * ## 谁在用
 *
 * - [NativeLogPage]：`saveLog` / `clearLog` / `clearCrashLog`
 * - `BeautySubMenus`：`current?.onRefreshRequested`
 */
internal class NativeMenuActions(private val ctx: Context) {

    companion object {
        /** 公共下载目录下的模块专属子目录（与保存封面共用）。 */
        private const val LOG_FOLDER = "BiliNP"
        /** 最近创建的那个实例（`BeautySubMenus` 用它拿刷新回调）。 */
        @Volatile
        var current: NativeMenuActions? = null
            private set
    }

    init {
        current = this
    }

    /**
     * 「请页面重取当前子页」。
     *
     * 原生菜单模式下这条链路没有消费者（`NativeMenuDialog` 不用本类），字段保留是为了
     * `BeautySubMenus` 那处 `current?.onRefreshRequested?.invoke()` 继续编译。
     */
    var onRefreshRequested: (() -> Unit)? = null

    /** 释放回调并解除 [current] 引用（页面关闭时调用）。 */
    fun detach() {
        onRefreshRequested = null
        if (current === this) current = null
    }

    fun clearLog() {
        runCatching { Logger.currentFile()?.writeText("") }
    }

    fun clearCrashLog() {
        runCatching { Logger.crashFile()?.writeText("") }
    }

    /**
     * 「更多 → 保存当前日志」：把当前日志另存一份到**公共下载目录的模块专属目录**
     * `Download/BiliNP/`（与保存封面同一个目录），返回可读结果文案。
     *
     * - Android 10+（API 29+）：走 `MediaStore.Downloads` 插入 `Download/BiliNP/<name>`，无需存储权限；
     * - 旧系统：直接写 `Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/BiliNP/`。
     * 不再写 `getExternalFilesDir()`（应用外部私有目录，用户在文件管理器里不好找）。
     */
    fun saveLog(kind: String): String = runCatching {
        // 注意括号：`?:` 的优先级比 if 低，不括起来只会兜住 else 分支
        val src = (if (kind == "crash") Logger.crashFile() else Logger.currentFile())
            ?: return "日志未初始化"
        if (!src.exists()) return "还没有日志可保存"
        val bytes = src.readBytes()
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val name = if (kind == "crash") "crash-$stamp.log" else "bilipnp-$stamp.log"
        if (!writeLogToDownloads(name, bytes)) return "保存失败：无法写入下载目录"
        Logger.i("ui", "log saved: $name ${bytes.size / 1024}KB -> Download/$LOG_FOLDER")
        "已保存到下载/$LOG_FOLDER：$name"
    }.getOrElse { "保存失败：${it.javaClass.simpleName}" }

    /** 写入公共下载目录的模块专属目录；成功返回 true。 */
    private fun writeLogToDownloads(name: String, bytes: ByteArray): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "text/x-log")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "${android.os.Environment.DIRECTORY_DOWNLOADS}/$LOG_FOLDER")
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
            val out = resolver.openOutputStream(uri) ?: return false
            out.use { it.write(bytes) }
            values.clear()
            values.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return true
        }
        val dir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), LOG_FOLDER)
        if (!dir.exists() && !dir.mkdirs()) return false
        java.io.File(dir, name).writeBytes(bytes)
        return true
    }
}
