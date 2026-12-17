package com.bilipnp.app.ui.nativeui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * 模块风格的提示弹窗（2026-12-17）：公告 / 更新弹窗统一用它。
 *
 * 不用系统 `AlertDialog`：标题栏/按钮/背景由宿主主题决定，用户切了模块的
 * 「界面风格 / 深色 / 主题色 / 字体大小」后 AlertDialog 不跟着变；这里全部取自
 * [UiTheme] + [NativeUi]（卡片圆角、底色、文字层级、按钮样式与模块菜单一致）。
 *
 * 结构：透明 Dialog + 居中卡片（标题 + 可滚动正文 + 最多两个按钮）。
 * 正文过长时内部滚动（最多占屏幕约 45% 高度），不会把弹窗撑出屏幕。
 */
internal object NoticeDialog {

    /**
     * @param positive 主按钮（强调色）
     * @param negative 次按钮（可空）；点任意按钮都会先 dismiss 再回调
     */
    fun show(
        ctx: Context?,
        title: String,
        body: String,
        positive: String,
        onPositive: () -> Unit,
        negative: String? = null,
        onNegative: (() -> Unit)? = null,
    ): Dialog? {
        val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx) ?: return null
        if (act.isFinishing || act.isDestroyed) return null
        val dialog = Dialog(act, android.R.style.Theme_Translucent_NoTitleBar)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = FrameLayout(act)
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 20), dp(act, 18), dp(act, 20), dp(act, 16))
            background = GradientDrawable().apply {
                cornerRadius = dp(act, 22).toFloat()
                setColor(UiTheme.sheet(act))
                setStroke(dp(act, 1).coerceAtLeast(1), UiTheme.withAlpha(UiTheme.textDim(act), 0x33))
            }
        }
        card.addView(
            NativeUi.text(act, title, 18f, NativeUi.Tone.MAIN, true).apply {
                setPadding(0, 0, 0, dp(act, 8))
            },
        )
        val scroll = ScrollView(act).apply { isVerticalScrollBarEnabled = false }
        val text = NativeUi.text(act, body, 14f, NativeUi.Tone.MUTED)
        scroll.addView(text, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(scroll, LinearLayout.LayoutParams(-1, -2))
        // 正文过长时限制高度内部滚动；短文本保持自然高度。
        text.post {
            val maxH = (act.resources.displayMetrics.heightPixels * 0.45f).toInt()
            if (text.height > maxH) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxH }
                scroll.requestLayout()
            }
        }
        val buttons = NativeUi.row(act).apply { setPadding(0, dp(act, 12), 0, 0) }
        if (!negative.isNullOrEmpty()) {
            buttons.addView(
                NativeUi.button(act, negative, false) {
                    dialog.dismiss()
                    onNegative?.invoke()
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        buttons.addView(
            NativeUi.button(act, positive, true) {
                dialog.dismiss()
                onPositive()
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!negative.isNullOrEmpty()) marginStart = dp(act, 8)
            },
        )
        card.addView(buttons)
        root.addView(
            card,
            FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
                marginStart = dp(act, 20)
                marginEnd = dp(act, 20)
            },
        )
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }
        runCatching { dialog.show() }.onFailure { return null }
        return dialog
    }

    private fun dp(ctx: Context, v: Int): Int = NativeUi.px(ctx, v)
}