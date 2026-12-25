package com.bilipnp.app.core.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.bilipnp.app.zygisk.RuntimeEnv

/**
 * 「打开哔哩哔哩」统一入口（2026-12-25）。
 *
 * 背景：免 root 打包支持「去掉桌面图标」——manifest 里摘掉 `LAUNCHER` category 后，
 * `PackageManager#getLaunchIntentForPackage` 会返回 **null**（它只按 MAIN+LAUNCHER 解析），
 * 于是所有依赖它的代码都会静默失效：
 * - `ui/nativeui/HostRestart`（菜单里的「重启哔哩哔哩」）；
 * - `feature/music/MusicPlayback`（媒体通知点开回到 App）；
 * - 模块 App 里的「打开哔哩哔哩」入口。
 *
 * 这里按「launcher 入口 → 已知主 Activity 显式组件」的顺序解析，两条路径都覆盖。
 * 显式组件用的是宿主的 `MainActivityV2`（9.21 / 9.24 / 9.25 都是这个名字），
 * 拿不到时退回旧名 `MainActivity`。
 */
object HostLaunch {

    /** 已适配版本的主 Activity（按优先级）。 */
    private val MAIN_ACTIVITIES = arrayOf(
        "tv.danmaku.bili.MainActivityV2",
        "tv.danmaku.bili.MainActivity",
    )

    /** 被注入宿主的包名：注入进程里是真实包名（共存版为改名后的包名），模块自身进程回落到官方包名。 */
    fun hostPackage(ctx: Context): String {
        val fromEnv = runCatching { RuntimeEnv.hostPackage }.getOrNull()
        return fromEnv?.takeIf { it.isNotBlank() } ?: ctx.packageName
    }

    /**
     * 打开宿主的 Intent。
     *
     * @param flags 默认 `NEW_TASK | CLEAR_TASK`（重启语义）；通知点击传 `NEW_TASK | SINGLE_TOP`。
     * @return null = 宿主既没有 launcher 入口、也没有已知主 Activity（真的打不开）
     */
    fun intent(ctx: Context, flags: Int = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK): Intent? =
        intent(ctx, hostPackage(ctx), flags)

    /**
     * 指定包名（模块 App 里打开某个补丁版/共存版时用）。
     *
     * @param bestEffort true = 查不到组件信息时也按 `MainActivityV2` 拼一个显式 Intent
     *   （共存版包名不在本模块的 `<queries>` 里，`getActivityInfo` 会被包可见性拦掉，
     *   但显式 `startActivity` 本身不受影响，调用方 catch ActivityNotFoundException 即可）。
     */
    fun intent(
        ctx: Context,
        packageName: String,
        flags: Int = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
        bestEffort: Boolean = false,
    ): Intent? {
        if (packageName.isBlank()) return null
        val pm = ctx.packageManager
        runCatching { pm.getLaunchIntentForPackage(packageName) }.getOrNull()
            ?.let { return it.addFlags(flags) }
        for (className in MAIN_ACTIVITIES) {
            val component = ComponentName(packageName, className)
            val exists = runCatching {
                pm.getActivityInfo(component, 0)
                true
            }.getOrDefault(false)
            if (exists) return Intent().setComponent(component).addFlags(flags)
        }
        if (!bestEffort) return null
        return Intent().setComponent(ComponentName(packageName, MAIN_ACTIVITIES[0])).addFlags(flags)
    }

    /** 组件是否真的可以拉起（给 UI 决定要不要显示入口）。 */
    fun canOpen(ctx: Context, packageName: String): Boolean =
        runCatching { intent(ctx, packageName, Intent.FLAG_ACTIVITY_NEW_TASK) != null }.getOrDefault(false)

    /** 包是否装着（包可见性受限时返回 false，调用方按 false 处理即可）。 */
    fun installed(ctx: Context, packageName: String): Boolean = runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(packageName, 0)
        true
    }.getOrDefault(false)

    @Suppress("unused")
    private fun isEnabled(ctx: Context, component: ComponentName): Boolean = runCatching {
        ctx.packageManager.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }.getOrDefault(true)
}
