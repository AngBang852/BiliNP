package com.bilipnp.app.ui.nativeui

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * 模块自己的**底部弹窗**（2026-12-05）。
 *
 * 为什么不用 `AlertDialog`：它的标题栏/按钮/背景由宿主主题决定，用户在菜单里
 * 切换「界面风格 / 深色 / 主题色」后，已经打开的 AlertDialog 不会跟着变
 * （2026-12-05 用户：「换界面风格后，底部弹窗没有跟着换风格」）。
 *
 * 这里用透明 `Dialog` + 纯自绘内容：
 * - 背景色、描边、文字色、按钮色全部来自 [UiTheme]；
 * - [applyThemeIfNeeded] 每帧（面板 800ms 一次）检查风格签名，变了就重刷背景；
 * - 从底部滑入/滑出，和菜单的动效一致。
 */
internal class SyncDialog(private val activity: Activity) {

    private val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
    private val wrap = FrameLayout(activity)
    val content = LinearLayout(activity)

    private var appliedKey = ""

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(18), dp(10), dp(18), dp(16))
        wrap.addView(
            content,
            FrameLayout.LayoutParams(-1, -2).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
                bottomMargin = dp(10)
            },
        )
        dialog.setContentView(wrap)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.32f)
        }
    }

    fun setDismissListener(listener: () -> Unit) {
        dialog.setOnDismissListener { listener() }
    }

    fun isShowing(): Boolean = dialog.isShowing

    fun show() {
        applyTheme()
        dialog.show()
        val start = dp(56).toFloat()
        content.translationY = start
        content.alpha = 0f
        content.animate().cancel()
        content.animate().translationY(0f).alpha(1f)
            .setDuration(230L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
            .start()
    }

    fun dismiss() {
        if (!dialog.isShowing) return
        content.animate().cancel()
        content.animate().translationY(dp(56).toFloat()).alpha(0f)
            .setDuration(160L)
            .withEndAction { runCatching { dialog.dismiss() } }
            .start()
    }

    /** 风格签名变了就重刷背景（文字颜色由调用方在 render 里刷新）。 */
    fun applyThemeIfNeeded() {
        val key = styleKey()
        if (key != appliedKey) {
            appliedKey = key
            applyTheme()
        }
    }

    private fun applyTheme() {
        content.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22).toFloat()
            setColor(UiTheme.sheet(activity))
            setStroke(dp(1), withAlpha(UiTheme.textDim(activity), 0x33))
        }
        // 顶部的小拖拽条：底部弹窗的视觉锚点
        if (content.childCount == 0 || content.getChildAt(0).tag != "handle") {
            val handle = android.view.View(activity).apply {
                tag = "handle"
                background = GradientDrawable().apply {
                    cornerRadius = dp(2).toFloat()
                    setColor(withAlpha(UiTheme.textDim(activity), 0x66))
                }
            }
            content.addView(
                handle,
                0,
                LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(10)
                },
            )
        }
    }

    fun dp(v: Int): Int = NativeUi.px(activity, v)

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

    private fun styleKey(): String =
        StyleOptions.uiStyle(activity) + "|" + UiTheme.isDark(activity) + "|" + UiTheme.accent()
}
