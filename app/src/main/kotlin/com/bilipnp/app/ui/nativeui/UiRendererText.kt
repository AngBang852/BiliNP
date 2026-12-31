package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout

/**
 * UiRenderer · 文本 / 数值类行（2026-12-31 按节点家族拆出，无状态纯函数）。
 *
 * textRow / textAreaRow / rangeRow / sliderRow / colorRow + 行高换算、slider 进度换算、
 * swatch / argbOf / numberEdit 小工具。入口仍是 [UiRenderer.item] 的 when 分派。
 */
internal object UiRendererText {

    fun textRow(ctx: Context, node: UiNode.Text, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        val top = NativeUi.row(ctx)
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        texts.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val enabledKey = node.enabledKey
        if (enabledKey != null) {
            top.addView(FeatureOverview.toggle(ctx, "${node.title}开关", node.readEnabled()) { v -> node.writeEnabled(v); onChanged() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 12) })
        }
        wrap.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        val input = FeatureOverview.themedInput(ctx).apply {
            setText(node.read())
            hint = node.hint
            isSingleLine = node.lines <= 1
            minLines = node.lines.coerceAtLeast(1)
            maxLines = node.lines.coerceAtLeast(1)
            if (node.lines > 1) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setHorizontallyScrolling(false)
                isVerticalScrollBarEnabled = true
                scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            }
            textSize = UiTokens.FS_XS * UiTheme.fontScale()
            typeface = UiTheme.bodyTypeface()
            setTextColor(UiTheme.text(ctx))
            setHintTextColor(UiTheme.textDim(ctx))
            setPadding(NativeUi.px(ctx, 10), NativeUi.px(ctx, 8),
                NativeUi.px(ctx, 10), NativeUi.px(ctx, 8))
            backgroundTintList = null
            background = FeatureOverview.editSurface(ctx)
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    val v = text?.toString().orEmpty()
                    if (v != node.read()) { node.write(v); onChanged() }
                }
            }
        }
        wrap.addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = NativeUi.px(ctx, 8) })
        return wrap
    }

    /**
     * **可拖动高度的多行输入框**（2026-12-05 「美化页的导入主题的输入框重写优化下，
     * 要可以拖动高度」）。
     *
     * 与 [textRow] 同构（标题 + 小字 + 可选开关，下方输入框），区别是输入框换成
     * [ResizableTextArea]：底部带拖拽手柄，上下拖动改变高度；高度按行数记忆在
     * [TextAreaHeights]，换页/重渲染后恢复。失焦仍然即写，不需要「保存」按钮。
     */
    fun textAreaRow(ctx: Context, node: UiNode.TextArea, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        val top = NativeUi.row(ctx)
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        texts.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val enabledKey = node.enabledKey
        if (enabledKey != null) {
            top.addView(FeatureOverview.toggle(ctx, "${node.title}开关", node.readEnabled()) { v -> node.writeEnabled(v); onChanged() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 12) })
        }
        wrap.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        val input = FeatureOverview.themedInput(ctx).apply {
            setText(node.read())
            hint = node.hint
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setHorizontallyScrolling(false)
            isVerticalScrollBarEnabled = true
            scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
            // 框高由 ResizableTextArea 控制；这里放开行数上限，让长内容在框内滚动。
            minLines = 1
            maxLines = 512
            textSize = UiTokens.FS_XS * UiTheme.fontScale()
            typeface = UiTheme.bodyTypeface()
            // 关掉字体上下留白：框高按「行数 × 行高 + 内边距」算，留白会让最后一行被裁。
            includeFontPadding = false
            // 文字/光标从框顶开始。
            gravity = Gravity.TOP or Gravity.START
            setTextColor(UiTheme.text(ctx))
            setHintTextColor(UiTheme.textDim(ctx))
            // 底部多留 24dp：右下角的拖拽角标是叠层，别让最后一行压在角标下面。
            setPadding(NativeUi.px(ctx, 10), NativeUi.px(ctx, 8),
                NativeUi.px(ctx, 10), NativeUi.px(ctx, 24))
            backgroundTintList = null
            background = null
        }
        val minLines = node.minLines.coerceAtLeast(1)
        val maxLines = node.maxLines.coerceAtLeast(minLines)
        val defaultLines = (if (node.initialLines > 0) node.initialLines else node.lines)
            .coerceIn(minLines, maxLines)
        val startLines = (TextAreaHeights.linesOf(node.key) ?: defaultLines).coerceIn(minLines, maxLines)

        val box = ResizableTextArea(
            ctx, input,
            linesToPx(input, minLines), linesToPx(input, maxLines), linesToPx(input, startLines),
        ) { px -> TextAreaHeights.remember(node.key, pxToLines(input, px)) }

        input.setOnFocusChangeListener { _, hasFocus ->
            // 聚焦描边挂在 box 上，需要手动把输入框的焦点态透传过去。
            box.notifyFocusChanged()
            if (!hasFocus) {
                val v = input.text?.toString().orEmpty()
                if (v != node.read()) { node.write(v); onChanged() }
            }
        }
        wrap.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = NativeUi.px(ctx, 8) })
        return wrap
    }

    /** 输入框单行高度（px）：画笔行高 × 行距倍率 + 额外行距。 */
    private fun textLineHeightPx(edit: EditText): Int {
        val fm = edit.paint.fontMetricsInt
        val base = (fm.descent - fm.ascent).toFloat()
        val lh = base * edit.lineSpacingMultiplier + edit.lineSpacingExtra
        return lh.coerceAtLeast(1f).toInt()
    }

    /** 行数 → 输入框高度（含上下内边距）。 */
    private fun linesToPx(edit: EditText, lines: Int): Int =
        lines.coerceAtLeast(1) * textLineHeightPx(edit) +
            edit.compoundPaddingTop + edit.compoundPaddingBottom

    /** 输入框高度 → 行数（用于记忆）。 */
    private fun pxToLines(edit: EditText, px: Int): Int {
        val content = (px - edit.compoundPaddingTop - edit.compoundPaddingBottom).coerceAtLeast(0)
        return (content / textLineHeightPx(edit)).coerceAtLeast(1)
    }

    /** 区间行：标题 + 开关 + 「下限 ～ 上限」两个输入框（与宿主版 RangeRowDecorator 同形）。 */
    fun rangeRow(ctx: Context, node: UiNode.Range, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        val top = NativeUi.row(ctx)
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        texts.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        val sub = if (node.summary.isNotBlank()) node.summary else node.hint
        if (sub.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, sub, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(FeatureOverview.toggle(ctx, "${node.title}开关", node.readEnabled()) { v -> node.writeEnabled(v); onChanged() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 12) })
        wrap.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        val inputs = NativeUi.row(ctx)
        val minEdit = numberEdit(ctx, "下限", node.readMin())
        val maxEdit = numberEdit(ctx, "上限", node.readMax())
        inputs.addView(minEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputs.addView(NativeUi.text(ctx, "～", UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(NativeUi.px(ctx, 8), 0, NativeUi.px(ctx, 8), 0)
        })
        inputs.addView(maxEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (node.unit.isNotBlank()) {
            inputs.addView(NativeUi.text(ctx, node.unit, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(NativeUi.px(ctx, 8), 0, 0, 0)
            })
        }
        wrap.addView(inputs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = NativeUi.px(ctx, 8) })

        val persist = {
            node.write(minEdit.text?.toString().orEmpty(), maxEdit.text?.toString().orEmpty())
            onChanged()
        }
        minEdit.setOnFocusChangeListener { _, has -> if (!has) persist() }
        maxEdit.setOnFocusChangeListener { _, has -> if (!has) persist() }
        return wrap
    }

    /**
     * 字幕预览行。
     *
     * 用当前样式参数画一行示例字幕：模拟真实字幕的「描边在下、填充在上」两层绘制，
     * 所以描边色/填充色/字号/粗体/阴影/偏移都能一眼看出来。
     *
     * 背景做成深色（视频画面通常是深色），否则白字在浅色卡片上看不出效果。
     */

    fun sliderRow(ctx: Context, node: UiNode.Slider, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        val top = NativeUi.row(ctx)
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        texts.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val valueText = NativeUi.text(ctx, node.display(node.read()), UiTokens.FS_XS,
            NativeUi.Tone.ACCENT, true)
        val enabledKey = node.enabledKey
        if (enabledKey != null) {
            top.addView(FeatureOverview.toggle(ctx, "${node.title}开关", node.readEnabled()) { v -> node.writeEnabled(v); onChanged() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 12) })
        }
        wrap.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        val bottom = NativeUi.row(ctx)
        val bar = android.widget.SeekBar(UiTheme.controlContext(ctx)).apply {
            FeatureOverview.tintSlider(this, ctx)
            max = sliderProgressMax(node)
            progress = sliderProgress(node, node.read())
            setPadding(0, 0, 0, 0)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                    valueText.text = node.display(sliderValue(node, p))
                }

                override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {
                    node.write(sliderValue(node, sb?.progress ?: 0))
                    onChanged()
                }
            })
        }
        bottom.addView(bar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(valueText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 10) })
        wrap.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = NativeUi.px(ctx, 6) })
        return wrap
    }

    /** `SeekBar` 最大进度（`step` 决定档数）。 */
    private fun sliderProgressMax(node: UiNode.Slider): Int {
        val step = node.step.coerceAtLeast(1)
        return ((node.max - node.min) / step).coerceAtLeast(0)
    }

    /** 值 → 进度。 */
    private fun sliderProgress(node: UiNode.Slider, value: Int): Int {
        val step = node.step.coerceAtLeast(1)
        return ((value - node.min) / step).coerceIn(0, sliderProgressMax(node))
    }

    /** 进度 → 值。 */
    private fun sliderValue(node: UiNode.Slider, progress: Int): Int {
        val step = node.step.coerceAtLeast(1)
        return (node.min + progress * step).coerceIn(node.min, node.max)
    }

    /**
     * 「开关 + 颜色」行（2026-10-31 字幕样式：填充色 / 描边色）。
     *
     * 预置色块一排（点一下即选），右侧是「色盘」按钮（打开 HSV 圆盘对话框）。
     */
    fun colorRow(ctx: Context, node: UiNode.Color, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        val top = NativeUi.row(ctx)
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        texts.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val enabledKey = node.enabledKey
        if (enabledKey != null) {
            top.addView(FeatureOverview.toggle(ctx, "${node.title}开关", node.readEnabled()) { v -> node.writeEnabled(v); onChanged() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 12) })
        }
        wrap.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT))

        val current = node.read().trim()
        val row2 = NativeUi.row(ctx)
        node.palette.forEach { hex ->
            val selected = current.equals(hex, ignoreCase = true)
            row2.addView(swatch(ctx, hex, selected) {
                node.write(hex); node.writeEnabled(true); onChanged()
            }, LinearLayout.LayoutParams(NativeUi.px(ctx, 26), NativeUi.px(ctx, 26)).apply {
                marginEnd = NativeUi.px(ctx, 8)
            })
        }
        // 色盘按钮：显示当前色（自定义色时高亮）
        val custom = current.isNotEmpty()
        row2.addView(swatch(ctx, current, custom) {
            ColorWheelDialog.show(UiTheme.controlContext(ctx), current) { picked ->
                node.write(picked); node.writeEnabled(true); onChanged()
            }
        }, LinearLayout.LayoutParams(NativeUi.px(ctx, 26), NativeUi.px(ctx, 26)))
        wrap.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = NativeUi.px(ctx, 8) })
        return wrap
    }

    /** 一个圆形色块（`selected` 时加外圈）。 */
    private fun swatch(ctx: Context, hex: String, selected: Boolean, onClick: () -> Unit): View =
        View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(argbOf(hex))
                if (selected) setStroke(NativeUi.px(ctx, 2), UiTheme.primary(ctx))
                else setStroke(NativeUi.px(ctx, 1), UiTheme.blend(UiTheme.container(ctx), UiTheme.text(ctx), .42f))
            }
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** `#AARRGGBB` / `#RRGGBB` → int；解析失败给透明黑。 */
    internal fun argbOf(hex: String?): Int {
        val v = hex?.trim().orEmpty()
        if (v.isEmpty()) return 0x00000000
        return com.bilipnp.app.feature.roam.SubtitleStylePolicy.parseColor(v)
            ?: 0x00000000
    }

    /** 区间行用的数字输入框（与 [textRow] 的输入框同一套视觉）。 */
    private fun numberEdit(ctx: Context, hintText: String, value: String): android.widget.EditText =
        FeatureOverview.themedInput(ctx).apply {
            setText(value)
            hint = hintText
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            gravity = Gravity.CENTER
            textSize = UiTokens.FS_XS * UiTheme.fontScale()
            typeface = UiTheme.bodyTypeface()
            setTextColor(UiTheme.text(ctx))
            setHintTextColor(UiTheme.textDim(ctx))
            setPadding(NativeUi.px(ctx, 10), NativeUi.px(ctx, 8),
                NativeUi.px(ctx, 10), NativeUi.px(ctx, 8))
            backgroundTintList = null
            background = FeatureOverview.editSurface(ctx)
        }

    /**
     * 单选列表（圆点）：点一下立刻写配置，没有「保存」。
     *
     * ★ 2026-10-31 补：`UiRenderer` 之前**没有 `UiNode.Radio` 分支**，
     *   于是 `when` 落到 `else -> continue` —— 原生界面上「我的页 → 页面样式」
     *   这一整行被静默丢弃（WebUI 有渲染，所以只在原生端看不出来）。
     *   现在补齐，并与 WebUI 的 `.row-radio + .radio-dot` 同一套视觉（右侧圆点）。
     */
}
