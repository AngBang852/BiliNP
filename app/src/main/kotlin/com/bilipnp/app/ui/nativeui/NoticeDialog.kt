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
import android.widget.TextView

/**
 * 模块风格的提示弹窗（2026-12-17）：公告 / 更新弹窗统一用它。
 *
 * 不用系统 `AlertDialog`：标题栏/按钮/背景由宿主主题决定，用户切了模块的
 * 「界面风格 / 深色 / 主题色 / 字体大小」后 AlertDialog 不跟着变；这里全部取自
 * [UiTheme] + [NativeUi]，并区分两种菜单风格：
 *
 * | 风格 | 卡片 | 主按钮 |
 * | --- | --- | --- |
 * | Material | `container` 底 + `radiusCardDp` 圆角 + 1dp 细描边 | 描边小按钮（强调色字） |
 * | MIUIX | `container` 底 + `groupRadius` 大圆角、无描边 | 胶囊填充（强调色 12% 底 + 强调色字） |
 *
 * 按钮不再占满整行：右下角一行小按钮（高 36dp、wrap 宽度），次按钮为无底文字按钮。
 * 结构：透明 Dialog + 居中卡片（标题 + 可滚动正文 + 按钮行）。
 * 正文过长时内部滚动（最多占屏幕约 45% 高度），不会把弹窗撑出屏幕。
 */
internal object NoticeDialog {

    /**
     * @param positive 主按钮（强调色）
     * @param negative 次按钮（可空）；点任意按钮都会先 dismiss 再回调
     * @param selectable 正文可长按选中、自由选择（自由复制框用；默认 false 保持公告样式）
     * @param onDismiss 2027-01-02：不是点按钮、而是点遮罩/返回键把弹窗关掉时回调（调用方要收尾会话用；
     *                  点按钮不会触发它，按钮走 onPositive / onNegative）
     */
    fun show(
        ctx: Context?,
        title: String,
        body: String,
        positive: String,
        onPositive: () -> Unit,
        negative: String? = null,
        onNegative: (() -> Unit)? = null,
        selectable: Boolean = false,
        onDismiss: (() -> Unit)? = null,
    ): Dialog? {
        val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx) ?: return null
        if (act.isFinishing || act.isDestroyed) return null
        val miuix = UiTheme.isMiuix(act)
        val dialog = Dialog(act, android.R.style.Theme_Translucent_NoTitleBar)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        // 点按钮关窗不算「用户点遮罩/返回键取消」：viaButton 用来区分，避免 onDismiss 把按钮回调的会话提前收掉。
        var viaButton = false
        val root = FrameLayout(act)
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(act, 20), dp(act, 18), dp(act, 20), dp(act, 14))
            background = GradientDrawable().apply {
                cornerRadius = UiTheme.dp(act, UiTheme.groupRadius(act))
                setColor(UiTheme.container(act))
                if (!miuix) setStroke(dp(act, 1).coerceAtLeast(1), UiTheme.withAlpha(UiTheme.textDim(act), 0x33))
            }
        }
        card.addView(
            NativeUi.text(act, title, if (miuix) 17f else 18f, NativeUi.Tone.MAIN, true).apply {
                setPadding(0, 0, 0, dp(act, 8))
            },
        )
        val scroll = ScrollView(act).apply { isVerticalScrollBarEnabled = false }
        val text = NativeUi.text(act, body, 14f, NativeUi.Tone.MUTED)
        if (selectable) {
            // 自由复制框（2026-12-27）：正文可长按选中、自由选择；滚动仍由外层 ScrollView 负责。
            text.setTextIsSelectable(true)
        }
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
        val buttons = NativeUi.row(act).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(0, dp(act, 12), 0, 0)
        }
        if (!negative.isNullOrEmpty()) {
            buttons.addView(
                actionButton(act, negative, primary = false) {
                    viaButton = true
                    dialog.dismiss()
                    onNegative?.invoke()
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(act, 8) },
            )
        }
        buttons.addView(
            actionButton(act, positive, primary = true) {
                viaButton = true
                dialog.dismiss()
                onPositive()
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        card.addView(buttons)
        root.addView(
            card,
            FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
                marginStart = dp(act, 24)
                marginEnd = dp(act, 24)
            },
        )
        // 2026-12-28：窗口铺满全屏，点卡片以外的遮罩区域也要能关闭弹窗（不再只能点取消按钮）。
        // 卡片自身消费点击，避免点卡片空白处误触关闭。
        card.isClickable = true
        card.setOnClickListener { }
        root.setOnClickListener { dialog.dismiss() }
        dialog.setContentView(root)
        dialog.setCanceledOnTouchOutside(true)
        if (onDismiss != null) {
            // 点遮罩 / 返回键关窗 → 通知调用方收尾（点按钮的路径 viaButton=true，不触发）。
            dialog.setOnDismissListener { if (!viaButton) onDismiss() }
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.CENTER)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.45f)
        }
        runCatching { dialog.show() }.onFailure { return null }
        // 部分 ROM 在 show 之前设的 MATCH_PARENT 会被主题的 wrap_content 覆盖，show 后再设一次。
        runCatching {
            dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        return dialog
    }

    /** 小按钮：高 36dp、wrap 宽度；Material 描边 / MIUIX 胶囊填充（主），次按钮无底文字。 */
    private fun actionButton(ctx: Context, label: String, primary: Boolean, onClick: () -> Unit): TextView {
        val miuix = UiTheme.isMiuix(ctx)
        val accent = UiTheme.primary(ctx)
        val btn = NativeUi.text(
            ctx, label, 14f,
            if (primary) NativeUi.Tone.ACCENT else NativeUi.Tone.MUTED, true,
        ).apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(ctx, 36)
            setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8))
            background = when {
                miuix && primary -> GradientDrawable().apply {
                    cornerRadius = dp(ctx, 18).toFloat()
                    setColor(UiTheme.withAlpha(accent, 0x1F))
                }
                miuix -> GradientDrawable().apply {
                    cornerRadius = dp(ctx, 18).toFloat()
                    setColor(Color.TRANSPARENT)
                }
                primary -> GradientDrawable().apply {
                    cornerRadius = dp(ctx, 10).toFloat()
                    setColor(UiTheme.sheet(ctx))
                    setStroke(dp(ctx, 1).coerceAtLeast(1), UiTheme.withAlpha(accent, 200))
                }
                else -> GradientDrawable().apply {
                    cornerRadius = dp(ctx, 10).toFloat()
                    setColor(Color.TRANSPARENT)
                }
            }
            foreground = UiTheme.rowRipple(ctx)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        return btn
    }

    private fun dp(ctx: Context, v: Int): Int = NativeUi.px(ctx, v)
}