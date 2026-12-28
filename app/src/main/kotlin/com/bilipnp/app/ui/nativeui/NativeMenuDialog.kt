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
        // 模块风格弹窗（NoticeDialog，2026-12-26）：跟随模块的界面风格（Material / MIUIX）、深浅、主题色、
        // 字体大小；不再用系统 AlertDialog —— 它的标题栏/按钮/底色由宿主主题决定，和模块菜单不搭。
        val dialog = NoticeDialog.show(
            activity,
            title = "重启哔哩哔哩",
            body = "要关闭并重新打开哔哩哔哩吗？",
            positive = "重新打开",
            onPositive = { scheduleRestart() },
            negative = "取消",
        )
        if (dialog == null) {
            // 极少数弹不出模块弹窗的情况兜底：保留原来的确认流程，避免按钮点了没反应。
            android.app.AlertDialog.Builder(UiTheme.controlContext(activity))
                .setTitle("重启哔哩哔哩")
                .setMessage("要关闭并重新打开哔哩哔哩吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("重新打开") { _, _ -> scheduleRestart() }
                .show()
                .apply { setCanceledOnTouchOutside(true) }
        }
    }

    private fun scheduleRestart() {
        // 精确定时可用才「杀进程 + 闹钟拉起」；否则（Android 14+ 默认无 SCHEDULE_EXACT_ALARM）
        // 本机实测非精确闹钟不按时触发 → 退化为软重启（清任务栈重开首页），不再只退不启。
        dismiss()
        HostRestart.restart(activity, activity)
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
        internal fun isShowing(activity: Activity): Boolean =
            active?.let { it.activity === activity && it.surface.isAttachedToWindow } == true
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
            val content = act.findViewById<View>(android.R.id.content)
            if (content == null || !content.isAttachedToWindow || !content.isHardwareAccelerated) {
                // Activity 还在 onCreatePreferences 阶段，窗口尚未 attach：
                // open() 里的 check(root.isAttachedToWindow && root.isHardwareAccelerated)
                // 必然抛 IllegalStateException（2026-12-17 真机：EXTRA_OPEN_MENU 首次打开失败）。
                // 等窗口就绪后再挂菜单，避免把「时机没到」误报成「打开失败」。
                scheduleShowWhenAttached(act, cl, 0)
                return true
            }
            return runCatching { NativeMenuDialog(act, cl).also { active = it }.open(); true }.getOrElse {
                active?.dismiss(); active = null
                Logger.w("entry", "native settings failed: ${it.javaClass.simpleName}")
                Toast.makeText(act, "原生菜单未打开：${it.javaClass.simpleName}", Toast.LENGTH_LONG).show(); false
            }
        }

        private fun scheduleShowWhenAttached(act: Activity, cl: ClassLoader, attempt: Int) {
            if (attempt >= 80 || act.isFinishing || act.isDestroyed) {
                Logger.w("entry", "native menu: window never became attached (attempt=$attempt)")
                return
            }
            val handler = android.os.Handler(Looper.getMainLooper())
            handler.postDelayed({
                if (active?.surface?.isAttachedToWindow == true) return@postDelayed
                val content = act.findViewById<View>(android.R.id.content)
                if (content != null && content.isAttachedToWindow && content.isHardwareAccelerated) {
                    show(act, cl)
                } else {
                    scheduleShowWhenAttached(act, cl, attempt + 1)
                }
            }, if (attempt == 0) 80L else 50L)
        }
    }
}
