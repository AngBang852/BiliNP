package com.bilipnp.app.ui.nativeui

import android.app.Activity
import android.app.ActivityOptions
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import com.bilipnp.app.core.util.Logger

/**
 * 宿主重启（模块菜单「重启」/ 确认弹窗「重新打开」共用）。
 *
 * 2026-12-15 共存版修复：Android 14+ 默认拒绝 SCHEDULE_EXACT_ALARM，
 * [AlarmManager.canScheduleExactAlarms] 为 false 时只能排**非精确**闹钟，
 * 系统可能把它批处理到很久以后才触发；我们 500ms 后已经 killProcess ⇒
 * 共存版（改名包）表现为「点重启只退出、不回来」。
 *
 * 2026-12-16 回归：12-15 的修复把「精确闹钟不可用」的**所有模式**都退成了软重启
 * （只 startActivity，不杀进程），结果 LSPosed 模式也从冷重启变成了热重启 ——
 * 静态单例、已装钩子、Prefs 缓存都在，一部分设置改完不生效。
 * 现在按注入方式分开：
 *
 *  - 精确闹钟可用（Android <12 或用户授予了闹钟权限）→ 精确闹钟 + 杀进程；
 *  - 免 root 打包（PatchRuntime.active）→ 软重启（清任务栈重开首页，进程保留），
 *    12-15 实测这条路在改名包上冷重启拉不回来；
 *  - LSPosed / Zygisk（官方包名）→ 沿用 12-15 之前验证过的老路：
 *    `AlarmManager.set`（非精确，900ms 后拉起）+ 300ms 后 killProcess。
 *    官方包在前台活跃状态下非精确闹钟会按时触发 ⇒ 进程重建，真·冷启动。
 */
internal object HostRestart {
    private const val TAG = "entry"

    fun restart(ctx: Context, activity: Activity? = null) {
        val app = ctx.applicationContext ?: ctx
        val launch = runCatching { app.packageManager.getLaunchIntentForPackage(app.packageName) }
            .getOrNull()
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (launch == null) {
            Logger.w(TAG, "restart unavailable: launch intent missing pkg=${ctx.packageName}")
            toast(ctx, "重启失败：找不到启动入口，请手动重新打开")
            return
        }
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val exact = alarm != null && (Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms())
        if (alarm != null && exact) {
            // Android 14+ 限制后台启动 Activity；Android 15+ 要求 PendingIntent 创建者显式授权。
            val options = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 35) {
                options.setPendingIntentCreatorBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                )
            }
            val pi = PendingIntent.getActivity(
                app, 0x4E58, launch,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                options.toBundle(),
            )
            val triggerAt = SystemClock.elapsedRealtime() + 1_200L
            val ok = runCatching {
                alarm.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }.onFailure {
                Logger.w(TAG, "restart schedule failed: ${it.javaClass.simpleName}")
            }.isSuccess
            if (ok) {
                Logger.i(TAG, "restart scheduled exact=true")
                toast(ctx, "正在重启哔哩哔哩…")
                Handler(Looper.getMainLooper()).postDelayed({
                    runCatching { Process.killProcess(Process.myPid()) }
                }, 500L)
                return
            }
        }
        val patchMode = runCatching { com.bilipnp.app.patch.PatchRuntime.active }.getOrDefault(false)
        if (!patchMode && alarm != null) {
            // LSPosed / Zygisk：非精确闹钟 + 杀进程（12-15 之前 LSPosed 验证可用的路径）。
            // ★ Android 15+ 的 PendingIntent 后台启动 Activity 必须由创建者显式授权，
            //   否则闹钟按时响了、Activity 也被 BAL 拦掉 —— 表现同样是「只退出不回来」。
            //   精确闹钟分支一直带着这个 options，非精确分支之前漏了。
            val options = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 35) {
                options.setPendingIntentCreatorBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                )
            }
            val pi = PendingIntent.getActivity(
                app, 0x4E58, launch,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                options.toBundle(),
            )
            val triggerAt = SystemClock.elapsedRealtime() + 900L
            val ok = runCatching {
                alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }.onFailure {
                Logger.w(TAG, "restart inexact schedule failed: ${it.javaClass.simpleName}")
            }.isSuccess
            if (ok) {
                Logger.i(TAG, "restart scheduled exact=false (inexact alarm + killProcess)")
                toast(ctx, "正在重启哔哩哔哩…")
                Handler(Looper.getMainLooper()).postDelayed({
                    runCatching { Process.killProcess(Process.myPid()) }
                }, 300L)
                return
            }
        }
        // 打包版 / 闹钟排不上 → 软重启：清任务栈重新打开首页（进程保留）
        Logger.i(TAG, "restart soft relaunch (patch=" + patchMode + ")")
        val soft = launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val starter = activity ?: app
        runCatching { starter.startActivity(soft) }
            .onFailure {
                Logger.w(TAG, "soft relaunch failed: ${it.javaClass.simpleName}")
                toast(ctx, "重启失败，请手动重新打开")
            }
    }

    private fun toast(ctx: Context, msg: String) {
        runCatching {
            android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
