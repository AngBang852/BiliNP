package com.bilipnp.app.feature.music

import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import com.bilipnp.app.ui.nativeui.NativeUi
import com.bilipnp.app.ui.nativeui.UiTheme

/**
 * 音乐播放器的下拉菜单（PopupWindow，2026-12-19 恢复为下拉形态）。
 *
 * 支持两级：主菜单 → 子菜单（左上角「‹ 标题」返回）。子菜单用来放「歌词来源」「歌词偏移」
 * 这类需要列表的地方，避免再开弹窗。
 */
internal object MusicMenu {

    class Entry(val label: String, val value: String = "", val checked: Boolean = false, val onClick: () -> Unit)

    private var current: PopupWindow? = null
    private var pendingToken: Any? = null
    private var pendingRunnable: Runnable? = null
    private var pendingAnchor: View? = null

    fun dismiss() {
        pendingRunnable?.let { r -> pendingAnchor?.removeCallbacks(r) }
        pendingRunnable = null
        pendingAnchor = null
        pendingToken = null
        current?.dismiss()
        current = null
    }

    /** 一级菜单（宽度按文字自适应，2026-12-19）。[title] 可自定义（设置页复用它做选项下拉）。 */
    fun show(ctx: Context, anchor: View, items: List<Entry>, title: String = "更多") {
        popup(ctx, anchor, buildList(ctx, title, items, null))
    }

    /** 二级菜单（带返回，标题下可显示一行当前状态）。 */
    fun showSub(
        ctx: Context,
        anchor: View,
        title: String,
        items: List<Entry>,
        onBack: () -> Unit,
        subtitle: String = "",
    ) {
        popup(ctx, anchor, buildList(ctx, title, items, onBack, subtitle))
    }

    /**
     * 宽度 = 内容自适应：PopupWindow 用 WRAP_CONTENT，内容根是 [BoundedColumn]
     * （min 152dp / max 300dp，超出才省略号截断）。
     */
    private fun popup(ctx: Context, anchor: View, content: View) {
        dismiss()
        if (!anchor.isAttachedToWindow) return

        val popup = PopupWindow(content, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(0x00000000))
            elevation = NativeUi.px(ctx, 10).toFloat()
        }
        current = popup
        val token = Any()
        val show = Runnable {
            if (pendingToken !== token) return@Runnable
            pendingToken = null
            pendingRunnable = null
            pendingAnchor = null
            if (current !== popup) return@Runnable
            if (!anchor.isAttachedToWindow) {
                current = null
                return@Runnable
            }
            val shown = runCatching {
                // Gravity.END：菜单右边缘对齐锚点右边缘 —— 从行尾「值/箭头」那一侧展开（2026-12-19）
                popup.showAsDropDown(anchor, 0, NativeUi.px(ctx, 6), Gravity.END)
            }.isSuccess
            if (!shown) current = null
        }
        pendingToken = token
        pendingRunnable = show
        pendingAnchor = anchor
        anchor.postDelayed(show, 80L)
    }

    /** 宽度受上下限约束的竖向容器：短文字不留空、长文字不超过 300dp。 */
    private class BoundedColumn(ctx: Context, private val minPx: Int, private val maxPx: Int) : LinearLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                MeasureSpec.makeMeasureSpec(maxPx, MeasureSpec.AT_MOST),
                heightMeasureSpec,
            )
            if (measuredWidth < minPx) {
                super.onMeasure(
                    MeasureSpec.makeMeasureSpec(minPx, MeasureSpec.EXACTLY),
                    heightMeasureSpec,
                )
            }
        }
    }

    private fun buildList(ctx: Context, title: String, items: List<Entry>, onBack: (() -> Unit)?, subtitle: String = ""): View {
        val col = BoundedColumn(ctx, NativeUi.px(ctx, 152), NativeUi.px(ctx, 300)).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(NativeUi.px(ctx, 6), NativeUi.px(ctx, 6), NativeUi.px(ctx, 6), NativeUi.px(ctx, 6))
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(NativeUi.px(ctx, 8), NativeUi.px(ctx, 8), NativeUi.px(ctx, 8), NativeUi.px(ctx, 6))
        }
        if (onBack != null) {
            head.addView(
                NativeUi.text(ctx, "‹", 18f, NativeUi.Tone.ACCENT, true).apply {
                    setPadding(NativeUi.px(ctx, 6), 0, NativeUi.px(ctx, 10), 0)
                    isClickable = true
                    setOnClickListener { dismiss(); onBack() }
                },
            )
        }
        head.addView(
            NativeUi.text(ctx, title, 11.5f, NativeUi.Tone.MUTED, true).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            },
        )
        col.addView(head)
        if (subtitle.isNotBlank()) {
            col.addView(
                NativeUi.text(ctx, subtitle, 10.5f, NativeUi.Tone.ACCENT).apply {
                    setPadding(NativeUi.px(ctx, 10), 0, NativeUi.px(ctx, 10), NativeUi.px(ctx, 6))
                },
            )
        }
        for (e in items) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(NativeUi.px(ctx, 8), NativeUi.px(ctx, 10), NativeUi.px(ctx, 8), NativeUi.px(ctx, 10))
                isClickable = true
                foreground = UiTheme.rowRipple(ctx)
                setOnClickListener { dismiss(); e.onClick() }
            }
            if (e.checked) {
                row.addView(
                    NativeUi.text(ctx, "✓", 12f, NativeUi.Tone.ACCENT, true).apply {
                        layoutParams = LinearLayout.LayoutParams(NativeUi.px(ctx, 16), ViewGroup.LayoutParams.WRAP_CONTENT)
                    },
                )
            }
            val texts = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            texts.addView(NativeUi.text(ctx, e.label, 13.5f, NativeUi.Tone.MAIN).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            if (e.value.isNotBlank()) {
                texts.addView(NativeUi.text(ctx, e.value, 10.5f, NativeUi.Tone.MUTED).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(0, NativeUi.px(ctx, 3), 0, 0)
                })
            }
            row.addView(texts)
            col.addView(row)
        }
        val maxHeight = (ctx.resources.displayMetrics.heightPixels * 0.68f).toInt().coerceAtLeast(NativeUi.px(ctx, 180))
        return MaxHeightScrollView(ctx, maxHeight).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            background = GradientDrawable().apply {
                cornerRadius = UiTheme.dp(ctx, UiTheme.groupRadius(ctx))
                setColor(UiTheme.container(ctx))
                if (!UiTheme.isMiuix(ctx)) setStroke(NativeUi.px(ctx, 1), UiTheme.withAlpha(UiTheme.textDim(ctx), 0x33))
            }
            addView(col, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** 高度上限按屏幕比例收口；内容少时仍按内容高度，不额外留白。 */
    private class MaxHeightScrollView(ctx: Context, private val maxHeight: Int) : ScrollView(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }
}
