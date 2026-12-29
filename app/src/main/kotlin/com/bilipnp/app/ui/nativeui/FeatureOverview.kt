package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/** Presentation only. The caller owns page IDs, search indexing, navigation and every preference. */
internal object FeatureOverview {
    const val TITLE_SP = 16f
    const val DETAIL_SP = 14f
    const val SEARCH_TAG = "feature:search-field"
    private fun dp(ctx: Context, n: Int) = NativeUi.px(ctx, n)

    /** The same centered pane as NativeUi.page; keep the host's two overlaid actions out of the title. */
    fun header(
        ctx: Context,
        title: String,
        subtitle: String,
        back: UiNode.Action?,
        sharedActions: Boolean,
        topInset: Int = 0,
        frosted: Boolean = true,
    ): FrostedBar {
        val bar = object : LinearLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = MeasureSpec.getSize(widthMeasureSpec)
                super.onMeasure(MeasureSpec.makeMeasureSpec(NativeUi.paneWidth(ctx, available), MeasureSpec.EXACTLY), heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(ctx, if(UiTheme.isMiuix(ctx) && back==null) 78 else 60)
            setPaddingRelative(0, dp(ctx, 4), if (sharedActions) dp(ctx, 96) else 0, dp(ctx, 4))
        }
        if (back != null) {
            val button = iconButton(ctx, "back", back.title, back.run).apply { tag = back.key }
            bar.addView(button, LinearLayout.LayoutParams(dp(ctx, 48), dp(ctx, 48)).apply { marginEnd = dp(ctx, 6) })
        }
        val labels = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(NativeUi.text(ctx, title, if (back == null) (if(UiTheme.isMiuix(ctx)) 34f else 30f) else 24f,bold=UiTheme.isMiuix(ctx)).apply { heading(this) })
        if (subtitle.isNotBlank()) labels.addView(NativeUi.text(ctx, subtitle, DETAIL_SP, NativeUi.Tone.MUTED))
        bar.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        return FrostedBar(ctx, bar, scrollEffect = frosted).apply { setStatusInset(topInset) }
    }

    fun section(ctx: Context, title: String): TextView = NativeUi.text(ctx, title, if(UiTheme.isMiuix(ctx)) 13f else 14f, if(UiTheme.isMiuix(ctx)) NativeUi.Tone.MUTED else NativeUi.Tone.ACCENT, true).apply {
        heading(this)
        setPaddingRelative(dp(ctx, 16), dp(ctx, 14), dp(ctx, 12), dp(ctx, 8))
    }

    private fun heading(view: View) {
        if (Build.VERSION.SDK_INT >= 28) view.isAccessibilityHeading = true
    }

    /**
     * The section text stays outside the surface. Only the ends of each run get the large corners.
     *
     * @param toupperTop true = 这段的最上沿**不收圆角**（与上方内容连成一张卡）。
     * @param toupperBottom true = 这段的最下沿**不收圆角**（与下方内容连成一张卡）。
     *
     * —— 固定头（搜索框/翻页条）与滚动列表本来就是同一张卡的两段，只是滚动行为不同；
     * 让接缝两侧都不收圆角、也不留间距，看上去就是完整的一张卡。
     */
    fun segments(
        parent: LinearLayout,
        nodes: List<UiNode>,
        toupperTop: Boolean = false,
        toupperBottom: Boolean = false,
        flatInner: Boolean = false,
        /** true = 这些行属于**同一张卡**：中间行不收圆角、不留缝，只保留分隔线。 */
        joined: Boolean = false,
        render: (UiNode) -> View,
    ) {
        val ctx = parent.context
        val mi=UiTheme.isMiuix(ctx)
        val outer = UiTheme.dp(ctx, UiTheme.groupRadius(ctx).coerceIn(5f, 36f))
        val seam = if(mi) 0f else minOf(outer, UiTheme.dp(ctx, 5f))
        nodes.forEachIndexed { index, node ->
            val joinPrevious = (node as? UiNode.Buttons)?.noDividerTop == true
            val joinNext = (nodes.getOrNull(index + 1) as? UiNode.Buttons)?.noDividerTop == true
            val top = when {
                index == 0 -> if (toupperTop) 0f else outer
                joinPrevious -> 0f
                flatInner || joined -> 0f
                else -> seam
            }
            val bottom = when {
                index == nodes.lastIndex -> if (toupperBottom) 0f else outer
                joinNext -> 0f
                flatInner || joined -> 0f
                else -> seam
            }
            val item = render(node)
            item.tag = node.key // ShellView uses the original key to scroll to a search hit.
            item.background = GradientDrawable().apply {
                setColor(UiTheme.container(ctx))
                cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
            }
            item.setPaddingRelative(item.paddingStart + dp(ctx, 16), item.paddingTop, item.paddingEnd + dp(ctx, 16), item.paddingBottom)
            // 合并成一张卡后，行与行之间必须有分隔线，否则看着像一大片空白
            if((mi || joined) && index>0 && !joinPrevious && !flatInner) {
                val divider=FrameLayout(ctx).apply { setBackgroundColor(UiTheme.container(ctx));
                    addView(View(ctx).apply { setBackgroundColor(UiTheme.sectionDivider(ctx)) },FrameLayout.LayoutParams(-1,1).apply { marginStart=dp(ctx,16);marginEnd=dp(ctx,16) }) }
                parent.addView(divider,LinearLayout.LayoutParams(-1,1))
            }
            parent.addView(item, LinearLayout.LayoutParams(-1, -2).apply {
                if (!mi && index > 0 && !joinPrevious && !flatInner && !joined) topMargin = dp(ctx, 2)
            })
        }
    }

    /** Search remains in this screen: the shell publishes progress, matching actions and their real routes. */
    fun searchHeader(
        column: LinearLayout, categories: LinearLayout, initialQuery: String,
        search: (String, (List<UiNode>, Boolean) -> Unit) -> Unit,
        onClose: () -> Unit,
        onBar: (View) -> Unit,
        renderHit: (UiNode, String, () -> Unit) -> View,
    ) {
        val ctx = column.context
        val results = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; tag = "feature:search-results"; visibility = View.GONE }
        val input = themedInput(ctx).apply {
            tag = SEARCH_TAG
            hint = "搜索功能名称或说明"
            contentDescription = "搜索设置项"
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = null
            textSize = DETAIL_SP * UiTheme.fontScale()
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(UiTheme.text(ctx)); setHintTextColor(UiTheme.textDim(ctx))
            setPaddingRelative(dp(ctx, 4), 0, dp(ctx, 4), 0)
            minimumHeight = dp(ctx, 44)
        }
        val bar = NativeUi.row(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        val field = NativeUi.row(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(ctx, 12), 0, dp(ctx, 4), 0)
        }
        fun outline(focused: Boolean) = GradientDrawable().apply {
            cornerRadius = UiTheme.dp(ctx, 23f)
            setColor(UiTheme.container(ctx))
            setStroke(dp(ctx, if (focused) 2 else 1).coerceAtLeast(1),
                if (focused) UiTheme.primary(ctx) else UiTheme.withAlpha(UiTheme.sectionDivider(ctx), 150))
        }
        field.background = outline(false)
        input.setOnFocusChangeListener { _, focused -> field.background = outline(focused) }
        fun dismissKeyboard() {
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(input.windowToken, 0)
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) { dismissKeyboard(); true } else false
        }
        field.addView(glyph(ctx, "search"), LinearLayout.LayoutParams(dp(ctx, 24), dp(ctx, 24)))
        field.addView(input, LinearLayout.LayoutParams(0, -1, 1f))
        val clear = iconButton(ctx, "clear", "清除搜索") { input.text.clear() }.apply { visibility = View.GONE }
        field.addView(clear, LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40)))
        bar.addView(field, LinearLayout.LayoutParams(0, dp(ctx, 46), 1f))
        val close = closeIconButton(ctx) {
            input.text.clear()
            dismissKeyboard()
            onClose()
        }
        bar.addView(close, LinearLayout.LayoutParams(dp(ctx, 46), dp(ctx, 46)).apply { marginStart = dp(ctx, 8) })
        onBar(bar)
        column.addView(results); column.addView(categories)

        var generation = 0
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val raw = s?.toString().orEmpty()
                val q = raw.trim()
                val ticket = ++generation
                clear.visibility = if (raw.isEmpty()) View.GONE else View.VISIBLE
                categories.visibility = if (q.isEmpty()) View.VISIBLE else View.GONE
                results.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                results.removeAllViews()
                // An empty query must still reach ShellView so its pending index traversal is cancelled.
                search(q) { matches, pending ->
                    if (q.isNotEmpty() && ticket == generation) {
                        results.removeAllViews()
                        if (pending || matches.isEmpty()) {
                            val label = if (pending) "正在建立索引…" else "没有匹配项"
                            results.addView(NativeUi.text(ctx, label, DETAIL_SP, NativeUi.Tone.MUTED).apply {
                                gravity = Gravity.CENTER
                                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                                setPadding(0, dp(ctx, 48), 0, dp(ctx, 16))
                            })
                        } else {
                            results.addView(section(ctx, "搜索结果 ${matches.size} 项"))
                            segments(results, matches) { node -> renderHit(node, q, ::dismissKeyboard) }
                        }
                    }
                }
            }
        })
        if (initialQuery.isNotEmpty()) { input.setText(initialQuery); input.setSelection(input.length()) }
    }

    fun markMatch(text: TextView, query: String) {
        if (query.isEmpty()) return
        val raw = text.text.toString()
        var start = raw.indexOf(query, ignoreCase = true)
        if (start < 0) return
        val marked = SpannableString(raw)
        while (start >= 0) {
            val end = start + query.length
            marked.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            marked.setSpan(ForegroundColorSpan(UiTheme.primary(text.context)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            start = raw.indexOf(query, startIndex = end, ignoreCase = true)
        }
        text.text = marked
    }

    /** Resolve framework-internal pieces (IME toolbar, handles, drawable states) in the module palette. */
    fun themedInput(ctx: Context): EditText = EditText(UiTheme.controlContext(ctx)).apply {
        val primary = UiTheme.primary(ctx)
        setTextColor(UiTheme.text(ctx)); setHintTextColor(UiTheme.textDim(ctx))
        highlightColor = UiTheme.withAlpha(primary, if (UiTheme.isDark(ctx)) 78 else 60)
        if (Build.VERSION.SDK_INT >= 29) {
            fun coloured(d: Drawable?) = d?.mutate()?.apply { setTint(primary) }
            coloured(textCursorDrawable)?.let { setTextCursorDrawable(it) }
            coloured(textSelectHandle)?.let { setTextSelectHandle(it) }
            coloured(textSelectHandleLeft)?.let { setTextSelectHandleLeft(it) }
            coloured(textSelectHandleRight)?.let { setTextSelectHandleRight(it) }
        }
    }

    /** Dedicated fill and focus outline for editable rows; no state from the host's EditText tint. */
    fun editSurface(ctx: Context): Drawable {
        fun shape(focused: Boolean) = GradientDrawable().apply {
            cornerRadius = UiTheme.dp(ctx,10f); setColor(UiTheme.sheet(ctx))
            setStroke(dp(ctx, if (focused) 2 else 1).coerceAtLeast(1),
                if (focused) UiTheme.primary(ctx) else UiTheme.blend(UiTheme.container(ctx), UiTheme.text(ctx), .40f))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused),shape(true)); addState(intArrayOf(),shape(false))
        }
    }

    fun tintSlider(bar: android.widget.SeekBar, ctx: Context) {
        val base = UiTheme.container(ctx)
        fun tint(ink: Int) = ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(UiTheme.blend(base, UiTheme.text(ctx), .24f), ink))
        val primary = tint(UiTheme.primary(ctx))
        bar.progressTintList=primary; bar.thumbTintList=primary
        bar.secondaryProgressTintList=tint(UiTheme.blend(base, UiTheme.primary(ctx), .48f))
        bar.progressBackgroundTintList=tint(UiTheme.blend(base, UiTheme.text(ctx), .34f))
        bar.tickMarkTintList=tint(UiTheme.textDim(ctx))
    }

    fun themedMenuLabel(ctx: Context, value: CharSequence): CharSequence = SpannableString(value).apply {
        setSpan(ForegroundColorSpan(UiTheme.text(ctx)),0,length,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Framework Switch supplies drag, keyboard and checked-state semantics even inside another app's theme. */
    fun toggle(ctx: Context, label: String, checked: Boolean, changed: (Boolean) -> Unit): Switch {
        val off = UiTheme.blend(UiTheme.container(ctx), UiTheme.text(ctx), .52f)
        val on = UiTheme.primary(ctx)
        val checkedState = intArrayOf(android.R.attr.state_checked)
        fun track(active: Boolean) = GradientDrawable().apply {
            setSize(dp(ctx, 52), dp(ctx, 32)); cornerRadius = UiTheme.dp(ctx, 16f)
            setColor(if (active) on else UiTheme.blend(UiTheme.container(ctx), UiTheme.text(ctx), .09f))
            if (!active) setStroke(dp(ctx, 2).coerceAtLeast(1), off)
        }
        return Switch(UiTheme.controlContext(ctx)).apply {
            showText = false; text = ""; splitTrack = false
            setPadding(0, 0, 0, 0)
            minHeight = dp(ctx, 48); minimumHeight = dp(ctx, 48); switchMinWidth = dp(ctx, 52)
            thumbTintList = null; trackTintList = null
            trackDrawable = StateListDrawable().apply { addState(checkedState, track(true)); addState(intArrayOf(), track(false)) }
            thumbDrawable = StateListDrawable().apply {
                addState(checkedState, ToggleThumb(ctx, true, UiTheme.onPrimary(ctx), on))
                addState(intArrayOf(), ToggleThumb(ctx, false, off, UiTheme.container(ctx)))
            }
            background = UiTheme.rowRipple(ctx)
            contentDescription = label
            isChecked = checked
            setOnCheckedChangeListener { _, value -> changed(value) }
        }
    }

    private class ToggleThumb(ctx: Context, private val active: Boolean, private val fill: Int, private val ink: Int) : Drawable() {
        private val density = ctx.resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val check = Path().apply { moveTo(-5f, 0f); lineTo(-1.5f, 3.5f); lineTo(5f, -4f) }
        override fun getIntrinsicWidth() = (26f * density + .5f).toInt()
        override fun getIntrinsicHeight() = (32f * density + .5f).toInt()
        override fun draw(c: Canvas) {
            val save = c.save(); c.translate(bounds.exactCenterX(), bounds.exactCenterY()); c.scale(density, density)
            paint.style = Paint.Style.FILL; paint.color = fill; c.drawCircle(0f, 0f, if (active) 12f else 9f, paint)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.8f; paint.color = ink
            if (active) c.drawPath(check, paint) else { c.drawLine(-3f, -3f, 3f, 3f, paint); c.drawLine(3f, -3f, -3f, 3f, paint) }
            c.restoreToCount(save)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    fun checkedColors(ctx: Context) = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(UiTheme.primary(ctx), UiTheme.blend(UiTheme.container(ctx), UiTheme.text(ctx), .58f)))

    fun glyph(ctx: Context, name: String): View = Symbol(ctx, name).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 24), dp(ctx, 24))
    }

    private fun iconButton(ctx: Context, name: String, label: String, action: () -> Unit): FrameLayout = FrameLayout(ctx).apply {
        contentDescription = label; isFocusable = true
        foreground = UiTheme.rowRipple(ctx)
        if (name == "back") addView(View(ctx).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(UiTheme.container(ctx)) }
        }, FrameLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40), Gravity.CENTER))
        addView(glyph(ctx, name), FrameLayout.LayoutParams(dp(ctx, 24), dp(ctx, 24), Gravity.CENTER))
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info); info.className = "android.widget.Button"
            }
        }
        setOnClickListener { action() }
    }

    private fun closeIconButton(ctx: Context, action: () -> Unit): FrameLayout = FrameLayout(ctx).apply {
        contentDescription = "关闭搜索"; isClickable = true; isFocusable = true
        foreground = UiTheme.rowRipple(ctx)
        val glyph = object : View(ctx) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = UiTheme.primary(ctx); style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
            }
            override fun onDraw(c: Canvas) {
                val u = minOf(width, height) / 36f
                if (u <= 0f) return
                val save = c.save(); c.scale(u, u); p.strokeWidth = 1.8f
                c.drawLine(11f, 11f, 25f, 25f, p); c.drawLine(25f, 11f, 11f, 25f, p)
                c.restoreToCount(save)
            }
        }.apply {
            background = UiTheme.pill(ctx, UiTheme.container(ctx), 0)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(glyph, FrameLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36), Gravity.CENTER))
        setOnClickListener { action() }
    }

    /** Small original line symbols, drawn in one optical box; unknown future categories keep a generic grid. */
    private class Symbol(ctx: Context, private val name: String) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiTheme.textDim(ctx); style = Paint.Style.STROKE; strokeWidth = 1.75f
            strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        override fun onDraw(c: Canvas) {
            val side = minOf(width, height).toFloat(); if (side <= 0f) return
            val save = c.save(); c.translate((width - side) / 2, (height - side) / 2); c.scale(side / 24f, side / 24f)
            if ((name == "next" || name == "back") && layoutDirection == View.LAYOUT_DIRECTION_RTL) c.scale(-1f, 1f, 12f, 12f)
            fun line(x: Int, y: Int, a: Int, b: Int) = c.drawLine(x.toFloat(), y.toFloat(), a.toFloat(), b.toFloat(), paint)
            fun circle(x: Int, y: Int, r: Int) = c.drawCircle(x.toFloat(), y.toFloat(), r.toFloat(), paint)
            fun box(l: Int, t: Int, r: Int, b: Int, rad: Int) = c.drawRoundRect(l.toFloat(), t.toFloat(), r.toFloat(), b.toFloat(), rad.toFloat(), rad.toFloat(), paint)
            fun chain(vararg xy: Int) {
                path.reset(); path.moveTo(xy[0].toFloat(), xy[1].toFloat())
                for (i in 2 until xy.size step 2) path.lineTo(xy[i].toFloat(), xy[i + 1].toFloat())
                c.drawPath(path, paint)
            }
            when (name.removePrefix("bilipnp_nav_")) {
                "search" -> { circle(10, 10, 6); line(15, 15, 21, 21) }
                "clear" -> { line(6, 6, 18, 18); line(18, 6, 6, 18) }
                "back" -> { chain(11, 5, 4, 12, 11, 19); line(5, 12, 20, 12) }
                "next" -> chain(9, 6, 15, 12, 9, 18)
                "unlock" -> { box(3, 5, 21, 19, 2); line(3, 9, 21, 9); line(8, 5, 6, 9); line(14, 5, 12, 9); chain(10, 12, 14, 14, 10, 16, 10, 12) }
                "sponsor" -> { circle(11, 13, 8); line(9, 3, 13, 3); line(11, 3, 11, 5); chain(11, 9, 11, 13, 15, 11) }
                "beauty" -> { chain(13, 4, 15, 10, 21, 12, 15, 14, 13, 20, 11, 14, 5, 12, 11, 10, 13, 4); line(5, 3, 5, 7); line(3, 5, 7, 5) }
                "player" -> { box(3, 4, 21, 18, 2); chain(10, 8, 15, 11, 10, 14, 10, 8); line(8, 21, 16, 21) }
                "home" -> { chain(3, 11, 12, 4, 21, 11); chain(5, 11, 5, 20, 10, 20, 10, 14, 14, 14, 14, 20, 19, 20, 19, 11) }
                "dynamic" -> { box(3, 5, 20, 16, 2); chain(7, 16, 7, 20, 12, 16); line(7, 9, 16, 9); line(7, 12, 12, 12) }
                "mine" -> { circle(12, 8, 4); c.drawArc(4f, 14f, 20f, 26f, 190f, 160f, false, paint) }
                "live" -> { circle(12, 12, 2); for (r in intArrayOf(6, 10)) for (angle in intArrayOf(-42, 138)) c.drawArc(12f-r, 12f-r, 12f+r, 12f+r, angle.toFloat(), 84f, false, paint) }
                "video" -> { box(3, 5, 21, 19, 2); chain(10, 9, 15, 12, 10, 15, 10, 9) }
                "space" -> { circle(12, 12, 7); val s = c.save(); c.rotate(-26f, 12f, 12f); c.drawArc(1.5f, 8f, 22.5f, 16f, -28f, 218f, false, paint); c.restoreToCount(s) }
                "misc" -> { line(4, 7, 10, 7); line(14, 7, 20, 7); circle(12, 7, 2); line(4, 17, 6, 17); line(10, 17, 20, 17); circle(8, 17, 2) }
                "tool" -> { chain(19, 3, 15, 7, 17, 9, 21, 5, 21, 10, 18, 13, 14, 13, 7, 20, 4, 17, 11, 10, 11, 6, 14, 3, 19, 3) }
                // 日志页「更多」菜单与其它菜单项用的通用操作符号（24 单位线性图标，颜色跟 UiTheme.textDim）。
                "refresh" -> { c.drawArc(5f, 5f, 19f, 19f, -30f, 290f, false, paint); chain(7, 2, 11, 5, 7, 8) }
                "save" -> { line(12, 4, 12, 15); chain(8, 11, 12, 15, 16, 11); chain(5, 15, 5, 20, 19, 20, 19, 15) }
                "share" -> { circle(6, 12, 2); circle(18, 6, 2); circle(18, 18, 2); line(8, 11, 16, 7); line(8, 13, 16, 17) }
                "delete" -> { line(5, 7, 19, 7); chain(9, 7, 9, 4, 15, 4, 15, 7); box(7, 7, 17, 20, 1); line(10, 10, 10, 17); line(14, 10, 14, 17) }
                else -> { box(4, 4, 10, 10, 1); box(14, 4, 20, 10, 1); box(4, 14, 10, 20, 1); box(14, 14, 20, 20, 1) }
            }
            c.restoreToCount(save)
        }
    }
}
