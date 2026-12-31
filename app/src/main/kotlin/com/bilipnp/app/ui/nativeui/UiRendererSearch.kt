package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout

/**
 * UiRenderer · 搜索框 / 字幕预览（2026-12-31 按节点家族拆出，无状态纯函数）。
 *
 * searchBox / searchSlot / SearchGlyphView + subtitlePreview / typefaceForPath。
 * 入口仍是 [UiRenderer.item] 的 when 分派。
 */
internal object UiRendererSearch {

    fun subtitlePreview(ctx: Context, node: UiNode.SubtitlePreview): View {
        val spec = runCatching { node.read() }.getOrDefault(UiNode.PreviewSpec())
        val text = node.sample.ifEmpty { "字幕预览效果 Subtitle Preview" }

        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        wrap.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        if (node.summary.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }

        val stage = object : View(ctx) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                textAlign = android.graphics.Paint.Align.CENTER
            }
            private val bg = GradientDrawable().apply {
                cornerRadius = NativeUi.px(context, 12).toFloat()
                setColor(0xFF121212.toInt())
            }

            override fun onDraw(canvas: android.graphics.Canvas) {
                bg.setBounds(0, 0, width, height)
                bg.draw(canvas)
                val sp = if (spec.fontSizeSp > 0) spec.fontSizeSp else 20
                paint.textSize = sp * resources.displayMetrics.scaledDensity
                paint.isFakeBoldText = spec.bold
                paint.typeface = typefaceForPath(spec.fontPath)
                if (spec.shadow && spec.shadowRadius > 0f) {
                    paint.setShadowLayer(spec.shadowRadius, 0f, spec.shadowRadius * 0.5f, 0x99000000.toInt())
                } else {
                    paint.clearShadowLayer()
                }
                val cx = width / 2f
                val cy = height / 2f + spec.offsetDp * resources.displayMetrics.density
                val fill = spec.fillColorArgb ?: 0xFFFFFFFF.toInt()
                val stroke = spec.strokeColorArgb ?: 0xFF000000.toInt()
                if (spec.strokeWidth > 0f) {
                    paint.style = android.graphics.Paint.Style.STROKE
                    paint.strokeWidth = spec.strokeWidth * 2f
                    paint.color = stroke
                    canvas.drawText(text, cx, cy, paint)
                }
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = fill
                canvas.drawText(text, cx, cy, paint)
            }
        }
        wrap.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            NativeUi.px(ctx, 76)).apply { topMargin = NativeUi.px(ctx, 8) })
        return wrap
    }

    /** 预览用字体：路径无效就跟随系统默认。 */
    private fun typefaceForPath(path: String): android.graphics.Typeface? =
        if (path.isEmpty()) null
        else runCatching { android.graphics.Typeface.createFromFile(path) }.getOrNull()

    /**
     * 「开关 + 拖动条」行（2026-10-31 字幕样式：字号 / 描边宽度 / 偏移 / 阴影半径）。
     *
     * 上段：标题 + 小字 + 右侧开关；下段：`SeekBar` + 当前值文本。
     * 拖动过程中只更新文本，**松手才写**配置（避免每帧写 SP）。
     */

    fun searchBox(ctx: Context, node: UiNode.SearchBox, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // 卡内内边距：上面 12dp 让输入框不贴卡片上沿，下面 10dp 与按钮行分开。
            setPadding(0, NativeUi.px(ctx, 12), 0, NativeUi.px(ctx, 10))
        }

        if (node.title.isNotBlank()) {
            wrap.addView(
                NativeUi.text(ctx, node.title, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                    setPadding(NativeUi.px(ctx, 2), 0, 0, NativeUi.px(ctx, 6))
                },
            )
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = NativeUi.px(ctx, 46)
            background = searchSlot(ctx, focused = false)
            setPadding(NativeUi.px(ctx, 12), 0, NativeUi.px(ctx, 4), 0)
        }

        val glyph = SearchGlyphView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(NativeUi.px(ctx, 16), NativeUi.px(ctx, 16))
        }

        val input = FeatureOverview.themedInput(ctx).apply {
            setSingleLine(true)
            // 槽本身负责背景，输入框必须透明，否则会出现「框中框」
            background = null
            hint = node.hint.ifBlank { "搜索" }
            contentDescription = node.title.ifBlank { node.hint.ifBlank { "搜索" } }
            setText(node.read())
            setSelection(text?.length ?: 0)
            textSize = 14f * UiTheme.fontScale()
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setPadding(NativeUi.px(ctx, 8), 0, NativeUi.px(ctx, 8), 0)
            includeFontPadding = false
        }

        val clear = NativeUi.text(ctx, "✕", 13f, NativeUi.Tone.MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(NativeUi.px(ctx, 10), NativeUi.px(ctx, 8), NativeUi.px(ctx, 10), NativeUi.px(ctx, 8))
            contentDescription = "清空"
            isClickable = true; isFocusable = true
            foreground = UiTheme.rowRipple(ctx)
        }

        val go = NativeUi.text(ctx, "搜索", 13f, NativeUi.Tone.ACCENT, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(NativeUi.px(ctx, 12), NativeUi.px(ctx, 10), NativeUi.px(ctx, 12), NativeUi.px(ctx, 10))
            isClickable = true; isFocusable = true
            foreground = UiTheme.rowRipple(ctx)
        }

        fun syncClear() {
            clear.visibility = if (input.text.isNullOrEmpty()) View.INVISIBLE else View.VISIBLE
        }

        fun submit() {
            node.write(input.text.toString())
            node.onSearch()
            syncClear()
            onChanged()
        }

        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = syncClear()
        })
        input.setOnEditorActionListener { _, action, _ ->
            if (action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                submit(); true
            } else {
                false
            }
        }
        input.setOnFocusChangeListener { _, hasFocus ->
            bar.background = searchSlot(ctx, hasFocus)
            // 失焦时把当前输入落盘（不触发搜索）：切到别的页再回来，关键字还在。
            if (!hasFocus) node.write(input.text.toString())
        }
        clear.setOnClickListener {
            if (input.text.isNullOrEmpty()) return@setOnClickListener
            input.setText("")
            submit()
        }
        go.setOnClickListener { submit() }

        syncClear()
        bar.addView(glyph)
        bar.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(clear)
        bar.addView(go)
        wrap.addView(bar, LinearLayout.LayoutParams(-1, -2))
        return wrap
    }

    /**
     * 搜索槽的底：常态是卡片色 + 一圈很淡的描边，聚焦时换成强调色描边。
     *
     * 单独抽出来是因为 `EditText` 自己的 `editSurface` 走的是**输入框自身**的焦点态，
     * 而这里背景挂在**外层槽**上（输入框透明），焦点态得手动同步。
     */
    private fun searchSlot(ctx: Context, focused: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = UiTheme.dp(ctx, 12f)
        setColor(UiTheme.sheet(ctx))
        setStroke(
            NativeUi.px(ctx, if (focused) 2 else 1).coerceAtLeast(1),
            if (focused) UiTheme.primary(ctx)
            else UiTheme.blend(UiTheme.container(ctx), UiTheme.text(ctx), .34f),
        )
    }

    /**
     * 自绘放大镜（圆环 + 45° 手柄）。
     *
     * 不用 emoji：`🔍` 在不同 ROM 上是彩色 emoji，跟模块的灰阶线性图标风格冲突；
     * 也不额外加 drawable 资源，省得和宿主的资源合并打架。
     */
    private class SearchGlyphView(ctx: Context) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = UiTheme.dp(context, 1.6f)
            strokeCap = android.graphics.Paint.Cap.ROUND
            color = UiTheme.withAlpha(UiTheme.textDim(context), 190)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = minOf(w, h) * 0.30f
            val cx = w * 0.42f
            val cy = h * 0.42f
            canvas.drawCircle(cx, cy, r, paint)
            val start = r * 0.72f
            canvas.drawLine(
                cx + start, cy + start,
                w * 0.88f, h * 0.88f,
                paint,
            )
        }
    }

    /**
     * 「一行多个按钮」（2026-11-06 保存和删除要两个按钮，添加也要做成按钮）。
     *
     * 渲染成：上段标题（可选）+ 下段横向排开的胶囊按钮。按钮样式复用档位胶囊
     * （强调色底），`danger` 的用红色 —— 删除不可逆，颜色必须区分开。
     */
    /** [UiNode.Action] 右侧那颗按钮（样式与 [buttonsRow] 里的按钮一致）。 */
}
