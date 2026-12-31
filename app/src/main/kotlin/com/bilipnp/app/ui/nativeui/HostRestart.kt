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
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * 重启方案纯策略（不触碰 Android 类静态初始化，便于 JVM 单元测试）。
 *
 * 2026-12-25 真机实证要点：
 * 1. 无 `SCHEDULE_EXACT_ALARM` 权限时，`setExact*` 与 `setAlarmClock` 都会抛 SecurityException；
 *    非精确的 `set` / `setWindow` 不需要该权限。
 * 2. `PendingIntent.getActivity` 的目标包名是宿主自己（不是模块 App），属于**同包拉起**，
 *    不会触发厂商「跨应用跳转拦截」（实测 Samsung `AppJumpBlockTool` 只对 `tv.danmaku.bili -> com.bilipnp.app`
 *    这类跨包跳转弹确认框拦截，同包 PendingIntent 不会）。
 * 3. `PendingIntentRecord.sendInner` 从 `key.options` 读取创建者侧的
 *    `pendingIntentCreatorBackgroundActivityStartMode`。
 *    `MODE_BACKGROUND_ACTIVITY_START_ALLOWED`(1) 在 AOSP 已标 @Deprecated，**不授**特权
 *    `START_ACTIVITIES_FROM_BACKGROUND`；进程被杀后宿主无可见窗口，普通闹钟拉起会被 Android 16/17 BAL 拦截。
 *    API 36+ 改用 `MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS`(3)。
 */
internal object HostRestartPolicy {
    const val SDK_CREATOR_BAL_OPTION = 34
    const val SDK_BAL_ALLOW_ALWAYS = 36

    const val BAL_MODE_ALLOWED_LEGACY = 1
    const val BAL_MODE_ALLOW_ALWAYS = 3

    const val ALARM_TRIGGER_DELAY_MS = 1_400L
    const val KILL_DELAY_MS = 650L

    /** 无精确闹钟权限时用 setWindow 的小窗口宽度（ms），缩小系统批量合并窗口。 */
    const val NONEXACT_WINDOW_MS = 200L

    fun creatorBalMode(sdkInt: Int): Int? = when {
        sdkInt >= SDK_BAL_ALLOW_ALWAYS -> BAL_MODE_ALLOW_ALWAYS
        sdkInt >= SDK_CREATOR_BAL_OPTION -> BAL_MODE_ALLOWED_LEGACY
        else -> null
    }

    enum class Path {
        EXACT_ALARM,
        NONEXACT_WINDOW_ALARM,
        SOFT_RELAUNCH,
    }

    fun pathFor(sdkInt: Int, canScheduleExact: Boolean, hasAlarm: Boolean, patchMode: Boolean): Path = when {
        patchMode || !hasAlarm -> Path.SOFT_RELAUNCH
        // 2026-12-31 真机实证（OnePlus 8 Pro / Android 17 / API 37）：AlarmManager 的 PendingIntent
        // 到点拉起 MainActivityV2 被 BAL 拦掉 —— logcat:
        //   Background activity launch blocked! ... balAllowedByPiCreator: BSP.ALLOW_BAL;
        //   resultIfPiCreatorAllowsBal: BAL_BLOCK; ... realCallerStartMode: MODE_BACKGROUND_ACTIVITY_START_DENIED
        // 精确/非精确闹钟走的是同一条 sender=AlarmManager 的路径，都会被拦 ⇒ 闹钟+自杀只会「只关闭不重启」。
        // API 37+ 改为前台软重启（清任务栈重开首页，进程保留）。
        sdkInt >= 37 -> Path.SOFT_RELAUNCH
        sdkInt < 31 || canScheduleExact -> Path.EXACT_ALARM
        else -> Path.NONEXACT_WINDOW_ALARM
    }
}

/**
 * 宿主重启（模块菜单「重启」/ 确认弹窗「重新打开」共用）。
 *
 * 冷重启路径（LSPosed / Zygisk）：
 * 1. 杀进程前同步把已排队的 apply() 写盘刷完（commit 会等待先前排队的写盘完成）；
 * 2. 排一个**同包**拉起宿主的闹钟（精确权限可用用 setExactAndAllowWhileIdle，不可用则用 setWindow 小窗口），
 *    并带创建者 BAL 授权（API 36+ 用 ALLOW_ALWAYS=3）；
 * 3. 650ms 后自杀（早于闹钟触发 750ms），闹钟到点由系统 PendingIntent 拉起干净任务栈首页 → 真冷启动。
 * 打包/共存版（PatchRuntime.active）保留软重启，避免进程被杀后重打包环境丢注入状态。
 */
object HostRestart {

    private const val TAG = "entry"

    @Volatile
    private var restartScheduled = false

    fun restart(ctx: Context, activity: Activity? = null) {
        synchronized(this) {
            if (restartScheduled) {
                Logger.i(TAG, "restart ignored: already scheduled")
                return
            }
            restartScheduled = true
        }
        val app = ctx.applicationContext ?: ctx
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        if (launch == null) {
            synchronized(this) { restartScheduled = false }
            Logger.w(TAG, "restart unavailable: launch intent missing pkg=${ctx.packageName}")
            toast(ctx, "重启失败：找不到启动入口，请手动重新打开")
            return
        }

        runCatching { UiPrefs.flushSync() }
        runCatching { Prefs.flushForRestart() }

        val patchMode = runCatching { com.bilipnp.app.patch.PatchRuntime.active }.getOrDefault(false)
        val alarm = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val sdk = Build.VERSION.SDK_INT
        val canExact = alarm != null && (sdk < 31 || runCatching { alarm.canScheduleExactAlarms() }.getOrDefault(false))
        val path = HostRestartPolicy.pathFor(sdk, canExact, alarm != null, patchMode)

        if (path != HostRestartPolicy.Path.SOFT_RELAUNCH && alarm != null) {
            val options = ActivityOptions.makeBasic()
            val balMode = HostRestartPolicy.creatorBalMode(sdk)
            if (balMode != null) {
                options.setPendingIntentCreatorBackgroundActivityStartMode(balMode)
            }
            val pi = PendingIntent.getActivity(
                app, 0x4E58, launch,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                options.toBundle(),
            )
            val triggerAt = SystemClock.elapsedRealtime() + HostRestartPolicy.ALARM_TRIGGER_DELAY_MS
            val ok = runCatching {
                if (path == HostRestartPolicy.Path.EXACT_ALARM) {
                    alarm.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                } else {
                    alarm.setWindow(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        triggerAt,
                        HostRestartPolicy.NONEXACT_WINDOW_MS,
                        pi,
                    )
                }
            }.onFailure {
                Logger.w(TAG, "restart schedule failed ($path): ${it.javaClass.simpleName}")
                android.util.Log.w("BiliNPRestart", "schedule failed $path", it)
            }.isSuccess

            if (ok) {
                val msg = "restart scheduled path=$path balMode=$balMode pid=${Process.myPid()}"
                Logger.i(TAG, msg)
                android.util.Log.i("BiliNPRestart", msg)
                toast(ctx, "正在重启哔哩哔哩…")
                Handler(Looper.getMainLooper()).postDelayed({
                    Thread({
                        runCatching { UiPrefs.flushSync() }
                        runCatching { Prefs.flushForRestart() }
                        Process.killProcess(Process.myPid())
                    }, "bilipnp-restart-kill").start()
                }, HostRestartPolicy.KILL_DELAY_MS)
                return
            }
        }

        // 打包版 / 闹钟排不上 / Android 17+（BAL 拦截闹钟拉起）→ 软重启：清任务栈重新打开首页（进程保留）
        synchronized(this) { restartScheduled = false }
        val msg = "restart soft relaunch (patch=$patchMode path=$path)"
        Logger.i(TAG, msg)
        android.util.Log.i("BiliNPRestart", msg)
        toast(ctx, "正在重新打开哔哩哔哩…")
        runCatching { (activity ?: app).startActivity(launch) }.onFailure {
            Logger.w(TAG, "restart soft relaunch failed: ${it.javaClass.simpleName}")
            toast(ctx, "重启失败，请手动重新打开")
        }
    }

    private fun toast(ctx: Context, text: String) {
        runCatching { Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show() }
    }
}
