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
     * 页头「保存」：把当前日志另存一份到宿主的外部私有目录，返回可读路径。
     *
     * 为什么不写公共 `Download/`：Android 10+ 需要 MediaStore 或 SAF，而这里只是「留个副本
     * 方便用户自己取」，写进 `getExternalFilesDir` 已足够。Logger 日常只写宿主内部
     * filesDir，这里由用户显式导出到外部私有目录，便于 adb 取证。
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
        Logger.i("ui", "log saved: ${dst.name} ${dst.length() / 1024}KB")
        dst.absolutePath
    }.getOrElse { "保存失败：${it.javaClass.simpleName}" }
}
