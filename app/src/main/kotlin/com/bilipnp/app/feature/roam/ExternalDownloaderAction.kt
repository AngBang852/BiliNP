package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 批次29 · 「外部视频下载器」的包名编辑动作。
 *
 * 只做一件事：弹出单行输入框，把用户填的包名写进 [Prefs.K_ROAM_EXTERNAL_DOWNLOADER_PKG]。
 * 不内置任何下载器包名（红线：本模块不替用户选 App，也不猜测哪个包名可用）。
 */
internal object ExternalDownloaderAction {

    private const val TITLE = "外部下载器包名"
    private const val HINT = "例如 com.example.downloader（留空表示不启用）"
    private const val BUTTON_OK = "保存"
    private const val BUTTON_CANCEL = "取消"
    private const val MSG_SAVED = "已保存"
    private const val MSG_SAVE_FAILED = "保存失败：值超长或该键未开放"
    private const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"

    private val main = Handler(Looper.getMainLooper())

    fun editPackage(ctx: Context, onResult: (String) -> Unit) {
        promptSingleLine(
            ctx = ctx,
            title = TITLE,
            hintText = HINT,
            current = Prefs.string(Prefs.K_ROAM_EXTERNAL_DOWNLOADER_PKG, ""),
        ) { value ->
            val ok = Prefs.putLocal(Prefs.K_ROAM_EXTERNAL_DOWNLOADER_PKG, value.trim())
            Logger.i("roam", "external_downloader: package ${if (ok) "saved" else "rejected"}")
            onResult(if (ok) MSG_SAVED else MSG_SAVE_FAILED)
        }
    }

    private fun promptSingleLine(
        ctx: Context,
        title: String,
        hintText: String,
        current: String,
        onResult: (String) -> Unit,
    ) {
        val host = resolveActivity(ctx)
        if (host == null) {
            Logger.w("roam", "prompt($title): no activity in context chain")
            onResult(MSG_NO_ACTIVITY)
            return
        }
        main.post {
            runCatching {
                val input = EditText(host).apply {
                    inputType = InputType.TYPE_CLASS_TEXT
                    hint = hintText
                    setText(current)
                    setSelection(text.length)
                }
                val box = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    val pad = (16 * host.resources.displayMetrics.density).toInt()
                    setPadding(pad, pad / 2, pad, 0)
                    addView(input)
                    addView(TextView(host).apply {
                        text = hintText
                        textSize = 11f
                        alpha = 0.7f
                    })
                }
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(title)
                    .setView(box)
                    .setPositiveButton(BUTTON_OK) { _, _ -> onResult(input.text?.toString().orEmpty()) }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "prompt($title) failed: ${it.javaClass.simpleName}")
                onResult("$MSG_NO_ACTIVITY（${it.javaClass.simpleName}）")
            }
        }
    }

    private fun resolveActivity(ctx: Context?): Activity? {
        var cur: Context? = ctx
        var depth = 0
        while (cur is ContextWrapper && depth < 8) {
            if (cur is Activity) return cur
            cur = cur.baseContext
            depth++
        }
        return cur as? Activity
    }
}
