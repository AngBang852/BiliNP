package com.bilipnp.app.ui.nativeui

import android.app.Activity
import android.os.Bundle
import com.bilipnp.app.core.util.Logger
import java.io.File

/** Debug-only harness; opens the exact host-dialog UI without requiring an Xposed host. */
class DockPreviewActivity : Activity() {
    private var previous: AppearanceValues? = null
    private var opened = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UiPrefs.init(this)
        // 2026-11-10：调试壳还要 `Prefs.init` —— 真实运行时由 `Module` 装钩时调，
        // 壳里没有它，于是所有 `Prefs.string/putLocal` 全部返回默认值：
        // 「装扮详情」缓存永远读不回来（一直卡在「正在加载」），主题库也恒为空。
        runCatching { com.bilipnp.app.core.config.Prefs.init(this) }
        // 2026-11-10：日志页要读 Logger 的落盘目录。真实运行时由 `Module` 在装钩时 init，
        // 这个调试壳没有走那条路，于是日志页永远「0 条」—— 没法在这儿验收日志页。
        // 这里补一次 init，目录与宿主同一套规则（external files / bilipnp）。
        runCatching {
            val dir = (getExternalFilesDir(null) ?: filesDir).let { File(it, "bilipnp") }
            Logger.init(dir)
        }
        previous = UiPrefs.values
        UiPrefs.update(persist = false) { AppearanceValues(theme = if (intent.getBooleanExtra("dark", false)) "dark" else "light") }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The menu needs an attached HWUI window; onCreate runs before that attachment.
        if (hasFocus && !opened) opened = NativeMenuDialog.show(this, classLoader)
    }

    override fun onDestroy() {
        previous?.let { saved -> UiPrefs.update(persist = false) { saved } }
        super.onDestroy()
    }
}
