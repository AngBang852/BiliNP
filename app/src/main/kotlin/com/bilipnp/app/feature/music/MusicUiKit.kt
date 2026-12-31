package com.bilipnp.app.feature.music

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.bilipnp.app.ui.nativeui.UiTheme

/**
 * 音乐覆盖层的**共享 UI 工具箱**（2026-12-31，MusicOverlay 状态归属重构第 1 步）。
 *
 * [MusicOverlay] 现在 2200+ 行，五个页（播放/队列/歌单/搜索/设置）各自都依赖同一批小工具：
 * `dp / tv / pill / hint / rounded / iconButton / fmt` 与七个主题色。这些是**无状态**的，
 * 先抽到这里，页面才能搬出去而不是复制一份。
 *
 * 与宿主状态的唯一耦合是「覆盖层是否已关闭」——通过 [isClosed] 回调注入，不反向读宿主字段。
 */
internal class MusicUiKit(
    private val activity: Activity,
    /** 覆盖层是否已关闭：已关闭时点击不再派发（与旧实现的 `if (!closed)` 一致）。 */
    private val isClosed: () -> Boolean = { false },
) {

    val colorBg: Int = UiTheme.sheet(activity)
    val colorCard: Int = UiTheme.container(activity)
    val colorText: Int = UiTheme.text(activity)
    val colorDim: Int = UiTheme.textDim(activity)
    val colorFaint: Int = UiTheme.textFaint(activity)
    val colorAccent: Int = UiTheme.primary(activity)
    val colorOnAccent: Int = UiTheme.onPrimary(activity)

    /** 页面协作者构造 View 时需要 Activity（不暴露给调用方，只给同包页面用）。 */
    val activityRef: Activity get() = activity

    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    fun tv(text: String, size: Float, bold: Boolean = false, color: Int = colorText): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        }

    fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = UiTheme.dp(activity, radiusDp.toFloat())
        }

    fun pill(text: String, color: Int, bg: Int, onClick: () -> Unit): TextView =
        tv(text, 12f, false, color).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(bg, 16)
            isClickable = true
            setOnClickListener { if (!isClosed()) onClick() }
        }

    fun iconButton(kind: MusicIcon, sizeDp: Int, tint: Int, touchDp: Int, onClick: () -> Unit): FrameLayout {
        val box = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(dp(touchDp), dp(touchDp))
            isClickable = true
            setOnClickListener { if (!isClosed()) onClick() }
        }
        box.addView(
            MusicIconView(activity, kind, sizeDp, tint).apply {
                layoutParams = FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.CENTER)
            },
        )
        return box
    }

    fun hint(text: String): TextView =
        tv(text, 13f, false, colorDim).apply { setPadding(dp(8), dp(12), 0, 0) }

    fun fmt(ms: Long): String {
        if (ms <= 0L) return "00:00"
        val s = ms / 1000L
        return String.format(java.util.Locale.US, "%02d:%02d", s / 60L, s % 60L)
    }

    // ---- 行级控件（2026-12-31 从 MusicOverlay 搬来：设置页/歌单页/搜索页共用）----------------

    /** 小节标题。 */
    fun sectionTitle(text: String): TextView =
        tv(text, 11f, true, colorFaint).apply { setPadding(dp(4), dp(14), 0, dp(4)) }

    /** 「标题 + 右侧值 + ›」设置行。 */
    fun settingRow(title: String, value: String, onPick: (android.view.View) -> Unit): android.view.View {
        val row = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(13), dp(4), dp(13))
            isClickable = true
        }
        row.addView(tv(title, 14f, false, colorText), android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(tv(value, 12.5f, false, colorDim))
        row.addView(MusicIconView(activity, MusicIcon.CHEVRON_RIGHT, 16, colorFaint).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(16), dp(16)).apply { leftMargin = dp(6) }
        })
        row.setOnClickListener { if (!isClosed()) onPick(row) }
        return row
    }

    /** 纯动作行（右侧 ›，无值）。 */
    fun actionRow(title: String, onClick: () -> Unit): android.view.View {
        val row = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(13), dp(4), dp(13))
            isClickable = true
            setOnClickListener { if (!isClosed()) onClick() }
        }
        row.addView(tv(title, 14f, false, colorText), android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(MusicIconView(activity, MusicIcon.CHEVRON_RIGHT, 16, colorFaint).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(dp(16), dp(16))
        })
        return row
    }

    /** 开关行（整行可点=翻转）。 */
    fun switchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit): android.view.View {
        val row = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(11), dp(4), dp(11))
        }
        row.addView(tv(title, 14f, false, colorText), android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = android.widget.Switch(activity).apply {
            isChecked = checked
            trackTintList = android.content.res.ColorStateList.valueOf(
                if (checked) UiTheme.withAlpha(colorAccent, 0x88) else UiTheme.withAlpha(colorDim, 0x44),
            )
            thumbTintList = android.content.res.ColorStateList.valueOf(if (checked) colorAccent else colorDim)
            setOnCheckedChangeListener { _, v ->
                if (!isClosed()) {
                    thumbTintList = android.content.res.ColorStateList.valueOf(if (v) colorAccent else colorDim)
                    trackTintList = android.content.res.ColorStateList.valueOf(
                        if (v) UiTheme.withAlpha(colorAccent, 0x88) else UiTheme.withAlpha(colorDim, 0x44),
                    )
                    onChange(v)
                }
            }
        }
        row.addView(sw)
        row.isClickable = true
        row.setOnClickListener { if (!isClosed()) sw.isChecked = !sw.isChecked }
        return row
    }

    /**
     * 单选行：点行弹出 [MusicMenu] 选项列表。
     *
     * @param onAfterSelect 选中后的收尾（宿主用它重建设置页，让右侧文案跟着变）
     */
    fun optionRow(
        title: String,
        labels: List<String>,
        current: Int,
        onAfterSelect: () -> Unit = {},
        onSelected: (Int) -> Unit,
    ): android.view.View {
        val row = settingRow(title, labels.getOrElse(current) { labels.firstOrNull().orEmpty() }) { anchor ->
            val items = labels.mapIndexed { i, label ->
                MusicMenu.Entry(label, checked = i == current, onClick = {
                    onSelected(i)
                    onAfterSelect()
                })
            }
            MusicMenu.show(activity, anchor, items, title)
        }
        return row
    }
}
