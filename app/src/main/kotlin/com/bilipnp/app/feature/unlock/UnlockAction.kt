package com.bilipnp.app.feature.unlock

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「解锁番剧」的动作层（2026-11-05）：编辑源规则 JSON。
 *
 * ## 2026-11-06 用户反馈后的重做
 *
 * 原版是一个裸 `AlertDialog.setView(EditText)`：
 * - 输入框**拿不到焦点**、也不弹键盘 ⇒ 用户看到的就是「只能点保存，改不了」；
 * - 没有边距、没有等宽字体，长 JSON 挤成一团；
 * - 贴错了也没法一键清空。
 *
 * 现在：
 * 1. 输入框放进 `ScrollView` 并加 16dp 内边距；
 * 2. `requestFocus()` + 强制弹出软键盘（`SOFT_INPUT_STATE_ALWAYS_VISIBLE`）；
 * 3. 等宽字体，行高加大，便于看 JSON；
 * 4. 顶部加一行灰字说明「内置源不受影响，这里只填你自己加的源」；
 * 5. 加「清空」中性按钮，一键恢复成「只用内置源」。
 */
internal object UnlockAction {

    /** 由菜单注入的 toast 回调（保持本对象不依赖菜单层）。 */
    @Volatile
    private var toast: ((String) -> Unit)? = null

    fun attachToast(f: (String) -> Unit) {
        toast = f
    }


    const val TITLE_SOURCES = "自定义源（JSON）"
    const val BUTTON_SAVE = "保存"
    const val BUTTON_CANCEL = "取消"
    const val BUTTON_CLEAR = "清空"
    const val HINT = """[{"api":"2","name":"示例", "baseUrl":"https://example.com", ...}]"""
    const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"
    const val MSG_CLEARED = "已清空自定义源，只使用内置源"

    private const val PAD_DP = 16
    private const val TIP = "内置源始终生效，这里只填你自己加的源；留空 = 只用内置源。"

    fun editSources(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("unlock", "editSources: no activity in context chain")
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching {
                val pad = (PAD_DP * host.resources.displayMetrics.density).toInt()

                val tip = TextView(host).apply {
                    text = TIP
                    textSize = 12f
                    setPadding(pad, pad, pad, pad / 2)
                    setTextColor(0xFF888888.toInt())
                }

                val input = EditText(host).apply {
                    hint = HINT
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                        InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    typeface = Typeface.MONOSPACE
                    textSize = 12f
                    minLines = 8
                    maxLines = 20
                    gravity = Gravity.TOP or Gravity.START
                    isFocusableInTouchMode = true
                    isFocusable = true
                    setText(UnlockSources.userJson())
                    setSelection(text?.length ?: 0)
                }

                val scroll = ScrollView(host).apply {
                    addView(
                        input,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                    setPadding(pad, 0, pad, 0)
                }

                val root = LinearLayout(host).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(tip)
                    addView(
                        scroll,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            0,
                            1f,
                        ),
                    )
                }

                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(TITLE_SOURCES)
                    .setView(root)
                    .setPositiveButton(BUTTON_SAVE) { _, _ ->
                        onResult(UnlockSources.saveUserJson(input.text?.toString().orEmpty()))
                    }
                    .setNeutralButton(BUTTON_CLEAR) { _, _ ->
                        onResult(UnlockSources.saveUserJson("").let { MSG_CLEARED })
                    }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .create()
                    .apply {
                        // 关键：让输入框真正拿到焦点并弹出键盘，否则用户会以为「改不了」
                        setOnShowListener {
                            input.requestFocus()
                            window?.setSoftInputMode(
                                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE,
                            )
                        }
                    }
                    .show()
            }.onFailure {
                Logger.w("unlock", "editSources dialog failed: ${it.javaClass.simpleName}")
                onResult("打开输入框失败：" + it.javaClass.simpleName)
            }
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
