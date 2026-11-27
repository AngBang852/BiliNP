package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「导入主题」的动作层（2026-11-05）：弹一个多行输入框，粘贴主题 JSON → [ThemeImportPolicy.apply]。
 *
 * 与 [ThemeColorAction] 同一套写法（取 Activity、套宿主对话框主题、失败只记日志不抛）。
 */
internal object ThemeImportAction {

    const val TITLE = ThemeImportPolicy.DIALOG_TITLE

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "theme_import: no activity in context chain")
                onResult("打开输入框失败：当前界面不可用，请重进设置页再试")
                return@post
            }
            runCatching {
                // 2026-11-08 用户：「导入只起导入作用，导入后不显示任何数据，切换在我的主题里」——
                // 所以输入框默认**空白**，不再回显已存的 JSON。
                val input = EditText(host).apply {
                    hint = ThemeImportPolicy.HINT
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    minLines = 4
                    maxLines = 8
                }
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(TITLE)
                    .setView(input)
                    // 2026-11-08 用户：「导入自制主题要能选着文件导入」
                    .setNeutralButton("选文件") { _, _ -> pickFile(host, input, onResult) }
                    .setPositiveButton(ThemeImportPolicy.BUTTON_OK) { _, _ ->
                        onResult(ThemeImportPolicy.apply(input.text?.toString()))
                    }
                    .setNegativeButton(ThemeImportPolicy.BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "theme_import dialog failed: ${it.javaClass.simpleName}")
                onResult("打开输入框失败：" + it.javaClass.simpleName)
            }
        }
    }

    /**
     * 选一份主题 JSON 文件：读完直接填进输入框（不立刻应用），
     * 用户可以在框里核对/微调后再点「确定」。
     */
    private fun pickFile(host: Activity, input: EditText, onResult: (String) -> Unit) {
        runCatching {
            com.bilipnp.app.feature.picker.ThemeFilePicker.request(host) { text ->
                Handler(Looper.getMainLooper()).post {
                    if (text == null) {
                        onResult("没有读到文件内容（取消或不是文本文件）")
                        return@post
                    }
                    val trimmed = text.trim()
                    if (trimmed.isEmpty()) {
                        onResult("文件是空的")
                        return@post
                    }
                    runCatching {
                        input.setText(trimmed)
                        input.setSelection(trimmed.length)
                    }
                    onResult("已读入文件（" + trimmed.length + " 字符），点「确定」应用")
                }
            }
        }.onFailure {
            Logger.w("roam", "theme_import pick failed: ${it.javaClass.simpleName}")
            onResult("打开文件选择器失败：" + it.javaClass.simpleName)
        }
    }

    private fun resolveActivity(ctx: Context): Activity? {
        var c: Context? = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return null
    }
}
