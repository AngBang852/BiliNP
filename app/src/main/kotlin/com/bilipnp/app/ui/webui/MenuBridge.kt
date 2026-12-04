package com.bilipnp.app.ui.webui

import android.content.Context
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * **原 WebUI 页面的 JS 桥（1,535 行）已整体删除（2026-12-04），只留下仍在用的四个方法。**
 *
 * ## 剩下的东西是谁在用
 *
 * | 使用者 | 用到 |
 * | --- | --- |
 * | `NativeLogPage`（日志页） | [saveLog] / [clearLog] / [clearCrashLog] / [detach] |
 * | `BeautySubMenus` | [current] → [onRefreshRequested] |
 *
 * ## 删掉了什么
 *
 * `status` / `nodes` / `pickItems` / `pickWrite` / `write` / `cycle` / `appearance` /
 * `resetAppearance` / `lensParam` / `lensParamReset` / `wallpaper` / `thumbnails` /
 * `restartHost` / `exitMenu` / `fontStack` / `backupExport` / `backupImport` / `backupReset` /
 * `logEntries` / `shareLog` / `systemDark` —— 全是给那个已经不存在的 HTML 页面用的 JSON 协议。
 * 设置界面早在 2026-11 就换成了原生 View（`NativeMenuDialog` + `UiRenderer`）。
 *
 * ## 参数为什么还留着两个
 *
 * `NativeLogPage` 的调用点是 `MenuBridge(host, { emptyList() }) { }`。保留同签名可以让那处调用
 * 一行都不用改；两个参数现在没有消费者，标了 `UNUSED_PARAMETER`。
 */
internal class MenuBridge(
    private val ctx: Context,
    @Suppress("UNUSED_PARAMETER") nodesFor: (String) -> List<UiNode> = { emptyList() },
    @Suppress("UNUSED_PARAMETER") onChanged: () -> Unit = {},
) {

    companion object {
        /** 最近创建的那个实例（`BeautySubMenus` 用它拿刷新回调）。 */
        @Volatile
        var current: MenuBridge? = null
            private set
    }

    init {
        current = this
    }

    /** 用户点了「本地图片」：由持有 Activity 的一侧打开系统图片选择器。 */
    var onLocalImageRequested: (() -> Unit)? = null

    /** 字幕字体文件选择器：由持有 Activity 的一侧打开系统「文件」选择器。 */
    var onLocalFontRequested: (() -> Unit)? = null

    /**
     * 「请页面重取当前子页」。
     *
     * 原生菜单模式下这条链路没有消费者（`NativeMenuDialog` 不用本类），字段保留是为了
     * `BeautySubMenus` 那处 `current?.onRefreshRequested?.invoke()` 继续编译。
     */
    var onRefreshRequested: (() -> Unit)? = null

    /** 「退出菜单」。 */
    var onExitRequested: (() -> Unit)? = null

    /** 「确认重启宿主」。 */
    var onConfirmRestart: (() -> Unit)? = null

    private val recentPages = ArrayList<String>()

    /** 释放所有回调并解除 [current] 引用（页面关闭时调用）。 */
    fun detach() {
        onLocalImageRequested = null
        onLocalFontRequested = null
        onRefreshRequested = null
        onExitRequested = null
        onConfirmRestart = null
        if (current === this) current = null
        synchronized(recentPages) { recentPages.clear() }
    }

    fun clearLog() {
        runCatching { Logger.currentFile()?.writeText("") }
    }

    fun clearCrashLog() {
        runCatching { Logger.crashFile()?.writeText("") }
    }

    /**
     * 页头「保存」：把当前日志另存一份到宿主的外部私有目录，返回可读路径。
     *
     * 为什么不写公共 `Download/`：Android 10+ 需要 MediaStore 或 SAF，而这里只是「留个副本
     * 方便用户自己取」，写进 `getExternalFilesDir` 已足够（adb 可取，其他应用读不到，
     * 与 [Logger] 的落盘口径一致）。
     */
    fun saveLog(kind: String): String = runCatching {
        // 注意括号：`?:` 的优先级比 if 低，不括起来只会兜住 else 分支
        val src = (if (kind == "crash") Logger.crashFile() else Logger.currentFile())
            ?: return "日志未初始化"
        if (!src.exists()) return "还没有日志可保存"
        val dir = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "bilipnp")
        dir.mkdirs()
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val name = if (kind == "crash") "crash-$stamp.log" else "bilipnp-$stamp.log"
        val dst = java.io.File(dir, name)
        src.copyTo(dst, overwrite = true)
        Logger.i("webui", "log saved: ${dst.name} ${dst.length() / 1024}KB")
        dst.absolutePath
    }.getOrElse { "保存失败：${it.javaClass.simpleName}" }
}
