package com.bilipnp.app.core.util

/**
 * 调试模式总闸（2026-12-16）。
 *
 * 一个开关管所有「调试相关」：
 * - [Logger.d]（DEBUG 级别详细日志）；
 * - [com.bilipnp.app.core.hook.HookMeter]（hook 计量 + 每 10s 窗口报表）；
 * - [com.bilipnp.app.zygisk.ArtHookBridge.setProfiling]（逐 hook 计时）与周期报表；
 * - 各功能里原本 `if (BuildConfig.DEBUG)` 的诊断探针 / 转储；
 * - 启动时弹一条运行信息（原 `K_MAINT_TOAST_RUN_INFO`，已并入本开关）。
 *
 * 默认 **false**：关掉只停调试设施，[Logger.i] / w / e 基础运行日志照常写
 * （「开关不开就什么都看不到」不会发生）。
 *
 * 值由 `Prefs.K_MAINT_DEBUG`（`maint.debug`）驱动：
 * - 主进程 / `:web`：`Prefs.init` 末尾 + 写路径（write/applyBatch/import/remove/reset）同步；
 * - 被门 3 拒绝的子进程：启动时 `Prefs.readDebugModeDirect(ctx)` 读一次，常驻期间不追踪。
 */
object DebugMode {

    @Volatile
    var on: Boolean = false
        private set

    fun set(on: Boolean) {
        this.on = on
    }
}
