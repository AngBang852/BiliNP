package com.bilipnp.app.ui.nativeui

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.Toast
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.core.util.Logger

/** In-app menu. Attach to the foreground Activity's EXISTING HWUI window, not a second fullscreen surface. */
internal class NativeMenuDialog private constructor(private val activity: Activity, private val cl: ClassLoader) {
    private val window = activity.window
    private val bars = MenuSystemBars(window)
    private val root = activity.findViewById<ViewGroup>(android.R.id.content)
    private val previousFocus = activity.currentFocus
    private val surface = FrameLayout(activity)
    private var menu: ShellView? = null
    private val checkLayout = MenuLayoutCheck(surface)
    private var closed = false
    private var backRegistration: AutoCloseable? = null
    private var previousCallback: Window.Callback? = null
    private var ourCallback: Window.Callback? = null
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = dismiss()
    }

    private fun open() {
        check(root.isAttachedToWindow && root.isHardwareAccelerated) { "Activity lacks an attached hardware window" }
        UiPrefs.init(activity)
        if (Build.VERSION.SDK_INT >= 29) surface.isForceDarkAllowed=false // Material colours are already resolved.
        surface.isClickable = true
        surface.isFocusableInTouchMode = true
        surface.setBackgroundColor(UiTheme.sheet(activity))
        // 打开动画：模块菜单挂在宿主 Activity 的现有窗口上，用 scale+fade 做一层
        // 「从宿主页面里长出来」的入场；关闭时反向收回。关闭动画由 dismiss() 负责。
        val motion = UiPrefs.motionOn()
        if (motion) {
            // 只做透明度，不做 scale/translation：ShellView.layoutWindow() 会用
            // root.getLocationOnScreen() 计算状态栏内边距，父层缩放会让首帧算错，
            // 表现为「页面整体向上移、点一下按钮才恢复」。
            surface.alpha = 0f
        }
        root.addView(surface, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        surface.addOnAttachStateChangeListener(attachment)
        bars.apply()
        val shell = ShellView(activity, cl, onThemeChanged = { bars.apply(); surface.setBackgroundColor(UiTheme.sheet(activity)) }, onCloseRequested = ::dismiss, onRestartRequested = ::confirmRestart)
        menu = shell
        surface.addView(shell.build(), ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        shell.playOpen()
        if (motion) {
            surface.animate().cancel()
            surface.animate()
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
                .start()
        }
        checkLayout.attach()
        surface.requestFocus()
        // API 33+ gestures; this host also uses compatibility-mode KEYCODE_BACK on Android 16.
        if (Build.VERSION.SDK_INT >= 33 && StyleOptions.predictiveBack(activity)) {
            backRegistration = runCatching { registerGestureBack(activity, ::back) }.getOrNull()
        }
        window.callback?.let { original ->
            val callback = object : Window.Callback by original {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (!closed && event.keyCode == KeyEvent.KEYCODE_BACK) {
                        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) back()
                        return true
                    }
                    return original.dispatchKeyEvent(event)
                }
            }
            previousCallback = original; ourCallback = callback; window.callback = callback
        }
        Logger.i("entry", "native settings mounted, existing hardware window")
    }
    private fun back() {
        if (!closed && menu?.goBack() != true) dismiss()
    }
    private fun confirmRestart() {
        if (closed || activity.isFinishing) return
        android.app.AlertDialog.Builder(UiTheme.controlContext(activity)).setMessage("要关闭并重新打开哔哩哔哩应用吗？")
            .setNegativeButton("取消",null).setPositiveButton("重新打开") { _,_ ->
                // This is the explicit restart button, never a side effect of navigation or closing.
                val intent=activity.packageManager.getLaunchIntentForPackage(activity.packageName)
                val alarm=activity.getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
                if(intent==null || alarm==null)return@setPositiveButton
                val launch=android.app.PendingIntent.getActivity(activity,0x4E58,intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                val ok=runCatching { alarm.set(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,android.os.SystemClock.elapsedRealtime()+900,launch) }.isSuccess
                if(ok) { dismiss();android.os.Handler(Looper.getMainLooper()).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) },300) }
            }.show()
    }
    private fun dismiss() {
        if (closed) return
        // 关闭动画：先让整层淡出+微缩，再真正拆监听/移除 View。
        if (activity.isFinishing || !UiPrefs.motionOn() || !surface.isAttachedToWindow) {
            finishDismiss()
            return
        }
        closed = true
        surface.animate().cancel()
        surface.animate().alpha(0f).setDuration(140L).start()
        val shell = menu
        if (shell != null) {
            shell.playClose { finishDismiss() }
        } else {
            finishDismiss()
        }
        Logger.i("entry", "native settings closing")
    }

    private fun finishDismiss() {
        if (!closed) closed = true
        surface.removeOnAttachStateChangeListener(attachment)
        if (ourCallback != null && window.callback === ourCallback) window.callback = previousCallback
        runCatching { backRegistration?.close() }; backRegistration = null
        checkLayout.close()
        menu?.close(); menu = null
        (surface.parent as? ViewGroup)?.removeView(surface)
        bars.restore()
        if (previousFocus?.isAttachedToWindow == true) previousFocus.requestFocus()
        if (active === this) active = null
        Logger.i("entry", "native settings closed")
    }

    companion object {
        private var active: NativeMenuDialog? = null
        @androidx.annotation.RequiresApi(33)
        private fun registerGestureBack(act: Activity, handler: () -> Unit): AutoCloseable {
            val dispatcher = act.onBackInvokedDispatcher
            val cb = android.window.OnBackInvokedCallback { handler() }
            dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb)
            return AutoCloseable { dispatcher.unregisterOnBackInvokedCallback(cb) }
        }
        fun show(ctx: Context?, cl: ClassLoader): Boolean {
            val act = HostActivity.usable(HostActivity.unwrap(ctx)) ?: return false
            if (Looper.myLooper() != Looper.getMainLooper()) { act.runOnUiThread { show(act, cl) }; return true }
            if (active?.surface?.isAttachedToWindow == true) return true
            return runCatching { NativeMenuDialog(act, cl).also { active = it }.open(); true }.getOrElse {
                active?.dismiss(); active = null
                Logger.w("entry", "native settings failed: ${it.javaClass.simpleName}")
                Toast.makeText(act, "原生菜单未打开：${it.javaClass.simpleName}", Toast.LENGTH_LONG).show(); false
            }
        }
    }
}
