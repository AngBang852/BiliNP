package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf

/**
 * 「自定义主题色」的动作层：输入一个颜色 → 存两个键（开关 + 颜色）。
 *
 * 空输入 = 清除（跟随宿主主题色），与 [ThemeColorPolicy.OFF_VALUE] 一致；
 * 非法格式明确拒绝，不写任何东西。
 */
internal object ThemeColorAction {

    const val TITLE = "自定义主题色"
    const val BUTTON_SAVE = "保存"
    const val BUTTON_CLEAR = "清除"
    const val BUTTON_CANCEL = "取消"
    const val HINT = "#FB7299"

    const val MSG_NO_ACTIVITY = "打开输入框失败：当前界面不可用，请重进设置页再试"
    const val MSG_SAVE_FAILED = "保存失败：该键未开放，请检查模块配置"

    /**
     * 打开 **B站 官方主题页**（2026-11-09 用户：「明明有官方的颜色设置页」）。
     *
     * 用宿主自己的路由 `activity://navigation/theme/`（见 [ThemeColorPolicy.UPSTREAM_ROUTE]），
     * 用户在官方页面选颜色，模块只负责抓主色并注入 Garb。
     */
    fun openHostThemePage(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                onResult("当前界面不可用，请重进设置页再试")
                return@post
            }
            val ok = runCatching {
                val intent = android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(ThemeColorPolicy.UPSTREAM_ROUTE),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                host.startActivity(intent)
                true
            }.getOrDefault(false)
            onResult(
                if (ok) "已打开官方主题页，选好颜色回来即可"
                else "打不开官方主题页（宿主未注册该路由）",
            )
        }
    }

    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "theme_color: no activity in context chain")
                onResult(MSG_NO_ACTIVITY)
                return@post
            }
            runCatching {
                val input = EditText(host).apply {
                    hint = HINT
                    inputType = InputType.TYPE_CLASS_TEXT
                    setText(ThemeColorFeature.colorRaw())
                    setSelection(text?.length ?: 0)
                }
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(TITLE)
                    .setView(input)
                    .setPositiveButton(BUTTON_SAVE) { _, _ ->
                        onResult(submit(input.text?.toString()))
                    }
                    .setNeutralButton(BUTTON_CLEAR) { _, _ ->
                        onResult(submit(ThemeColorPolicy.OFF_VALUE))
                    }
                    .setNegativeButton(BUTTON_CANCEL, null)
                    .show()
            }.onFailure {
                Logger.w("roam", "theme_color dialog failed: ${it.javaClass.simpleName}")
                onResult(MSG_NO_ACTIVITY)
            }
        }
    }

    /**
     * 校验并落盘：空 → 关闭并清空颜色；合法 → 开并写颜色；非法 → 只报错。
     *
     * 返回用户可读的一行话（`ThemeColorPolicy` 的三个文案常量）。
     */
    fun submit(raw: String?): String {
        return when (ThemeColorPolicy.parse(raw)) {
            ThemeColorPolicy.ColorVerdict.OFF -> {
                val okItems = Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, ThemeColorPolicy.OFF_VALUE)
                val okFlag = Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, false)
                if (okItems && okFlag) ThemeColorPolicy.MSG_CLEARED else MSG_SAVE_FAILED
            }
            ThemeColorPolicy.ColorVerdict.BAD -> ThemeColorPolicy.MSG_BAD_COLOR
            ThemeColorPolicy.ColorVerdict.OK -> {
                val okItems = Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, normalize(raw))
                val okFlag = Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, true)
                Logger.i("roam", ThemeColorPolicy.describe(enabled = true, raw = raw, hostFound = true))
                if (okItems && okFlag) ThemeColorPolicy.MSG_SAVED else MSG_SAVE_FAILED
            }
        }
    }

    /** 统一存成 `#` 开头的大写十六进制（用户写不写 `#` 都行）。 */
    private fun normalize(raw: String?): String {
        val hex = raw?.trim().orEmpty().removePrefix("#").uppercase()
        return "#$hex"
    }

    private fun resolveActivity(ctx: Context?): Activity? {
        var c = ctx
        var guard = 0
        while (c != null && guard++ < 8) {
            if (c is Activity) return c
            c = (c as? ContextWrapper)?.baseContext
        }
        return null
    }
}
