package com.bilipnp.app.feature.music

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.ui.nativeui.NativeUi
import com.bilipnp.app.ui.nativeui.UiTheme

/**
 * 音乐播放器的模块风格浮层（2026-12-19）。
 *
 * 不用系统 `AlertDialog`，也**不用 `Dialog` 窗口**：宿主 Activity 的窗口被模块自己的
 * 全屏 overlay 接管过 `Window.Callback`，额外的 Dialog 子窗口在这台机器上收不到触摸事件
 * （点了没反应）。所以这里直接把「遮罩 + 卡片」作为一层 View 加进播放器自己的 root，
 * 视觉与交互都跟模块菜单一致，也不存在窗口层级问题。
 */
internal object MusicDialog {

    /** 一行可选项；[checked] 为 true 时前面画 ✓。 */
    data class Item(val label: String, val sub: String = "", val checked: Boolean = false, val onClick: () -> Unit)

    /** 当前正在显示的一层（同一时间只留一层，重复点不会叠）。 */
    private var current: View? = null

    fun dismissCurrent() {
        val v = current ?: return
        current = null
        (v.parent as? ViewGroup)?.removeView(v)
    }

    /** 判断某个弹窗实例是否仍是当前显示的一层（后台任务回填前用）。 */
    fun isCurrent(v: View?): Boolean = v != null && current === v

    fun list(host: FrameLayout, ctx: Context, title: String, items: List<Item>): View? =
        show(host, ctx, title, body = { c, content ->
            for (it in items) content.addView(rowItem(c, it))
        })

    fun show(
        host: FrameLayout,
        ctx: Context,
        title: String,
        body: (Context, LinearLayout) -> Unit,
        positive: String? = null,
        onPositive: () -> Unit = {},
        negative: String? = "关闭",
        neutral: String? = null,
        onNeutral: (() -> Unit)? = null,
    ): View? {
        if (host.parent == null && host.width == 0) return null
        dismissCurrent()

        val scrim = FrameLayout(ctx).apply {
            setBackgroundColor(0x99000000.toInt())
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            setOnClickListener { dismissCurrent() }
        }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 20), dp(ctx, 18), dp(ctx, 20), dp(ctx, 14))
            background = GradientDrawable().apply {
                cornerRadius = UiTheme.dp(ctx, UiTheme.groupRadius(ctx))
                setColor(UiTheme.container(ctx))
                if (!UiTheme.isMiuix(ctx)) {
                    setStroke(dp(ctx, 1), UiTheme.withAlpha(UiTheme.textDim(ctx), 0x33))
                }
            }
            isClickable = true
        }
        card.addView(
            NativeUi.text(ctx, title, if (UiTheme.isMiuix(ctx)) 17f else 18f, NativeUi.Tone.MAIN, true)
                .apply { setPadding(0, 0, 0, dp(ctx, 8)) },
        )
        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        val content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body(ctx, content)
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(scroll)
        content.post {
            val maxH = (host.height * 0.62f).toInt().coerceAtLeast(dp(ctx, 200))
            if (content.height > maxH) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxH }
                scroll.requestLayout()
            }
        }

        if (positive != null || negative != null || neutral != null) {
            val buttons = NativeUi.row(ctx).apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                setPadding(0, dp(ctx, 12), 0, 0)
            }
            neutral?.let {
                buttons.addView(button(ctx, it, false) { dismissCurrent(); onNeutral?.invoke() },
                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(ctx, 4) })
            }
            negative?.let {
                buttons.addView(button(ctx, it, false) { dismissCurrent() },
                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(ctx, 4) })
            }
            positive?.let {
                buttons.addView(button(ctx, it, true) { dismissCurrent(); onPositive() },
                    LinearLayout.LayoutParams(-2, -2))
            }
            card.addView(buttons)
        }

        scrim.addView(
            card,
            FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
                marginStart = dp(ctx, 20)
                marginEnd = dp(ctx, 20)
            },
        )
        host.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        current = scrim
        return scrim
    }

    /** 输入框（模块风格）。 */
    fun input(ctx: Context, hint: String, value: String): EditText = EditText(ctx).apply {
        this.hint = hint
        setText(value)
        setSingleLine()
        textSize = 14f
        setTextColor(UiTheme.text(ctx))
        setHintTextColor(UiTheme.textDim(ctx))
        background = GradientDrawable().apply {
            cornerRadius = UiTheme.dp(ctx, 10f)
            setColor(UiTheme.sheet(ctx))
            setStroke(dp(ctx, 1), UiTheme.withAlpha(UiTheme.textDim(ctx), 0x33))
        }
        setPadding(dp(ctx, 12), dp(ctx, 10), dp(ctx, 12), dp(ctx, 10))
        inputType = InputType.TYPE_CLASS_TEXT
    }

    /** 小胶囊按钮（副操作）。 */
    fun chip(ctx: Context, label: String, onClick: () -> Unit): TextView =
        NativeUi.text(ctx, label, 12f, NativeUi.Tone.ACCENT, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 12), dp(ctx, 7))
            background = GradientDrawable().apply {
                cornerRadius = UiTheme.dp(ctx, 14f)
                setColor(UiTheme.withAlpha(UiTheme.primary(ctx), 0x1F))
            }
            isClickable = true
            setOnClickListener { onClick() }
        }

    // ---------------------------------------------------------------- 内部

    private fun rowItem(ctx: Context, item: Item): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 4), dp(ctx, 12), dp(ctx, 4), dp(ctx, 12))
            isClickable = true
            foreground = UiTheme.rowRipple(ctx)
            setOnClickListener {
                dismissCurrent()
                item.onClick()
            }
        }
        row.addView(
            NativeUi.text(ctx, if (item.checked) "✓" else "", 14f, NativeUi.Tone.ACCENT, true).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 22), ViewGroup.LayoutParams.WRAP_CONTENT)
            },
        )
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(NativeUi.text(ctx, item.label, 14f, NativeUi.Tone.MAIN).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (item.sub.isNotBlank()) {
            col.addView(NativeUi.text(ctx, item.sub, 11.5f, NativeUi.Tone.MUTED).apply {
                setPadding(0, dp(ctx, 4), 0, 0)
            })
        }
        row.addView(col)
        return row
    }

    private fun button(ctx: Context, label: String, primary: Boolean, onClick: () -> Unit): TextView {
        val miuix = UiTheme.isMiuix(ctx)
        val accent = UiTheme.primary(ctx)
        return NativeUi.text(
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
                    setStroke(dp(ctx, 1), UiTheme.withAlpha(accent, 200))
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
    }

    private fun dp(ctx: Context, v: Int): Int = NativeUi.px(ctx, v)
}
