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
 * [AlarmManager.canScheduleExactAlarms] 为 false 时只能排**非精确**闹钟
 * （setAndAllowWhileIdle），系统会把它批处理到很久以后才触发；我们 500ms 后已经
 * killProcess ⇒ 表现为「点重启只退出、不回来」（logcat 实证：
 * `restart scheduled ok=true exact=false` + 进程消失后无新进程）。
 *
 * 现在的策略：
 *  - 精确闹钟可用（Android <12 或用户授予了闹钟权限）→ 精确闹钟 + 杀进程，真·冷启动；
 *  - 精确闹钟不可用 → **软重启**：清任务栈直接重新打开宿主主页（不杀进程），
 *    界面与状态重新初始化，至少立刻回到首页；不会出现「只退出」。
 */
internal object HostRestart {
    private const val TAG = "entry"

    fun restart(ctx: Context, activity: Activity? = null) {
        val app = ctx.applicationContext ?: ctx
        val launch = runCatching { app.packageManager.getLaunchIntentForPackage(app.packageName) }
            .getOrNull()
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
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
        // 非精确闹钟不可靠 → 软重启：清任务栈重新打开首页（进程保留）
        Logger.i(TAG, "restart soft relaunch (exact alarm unavailable)")
        val starter = activity ?: app
        runCatching { starter.startActivity(launch) }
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
