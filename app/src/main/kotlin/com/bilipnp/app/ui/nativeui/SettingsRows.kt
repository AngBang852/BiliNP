package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** Native row presentation only. No preferences are written and no host actions run here. */
internal class SettingsRows(private val ctx: Context) {
    private fun px(n: Int) = NativeUi.px(ctx, n)
    private val miuix get() = UiTheme.isMiuix(ctx)

    fun section(parent: LinearLayout, title: String, entries: List<View>) {
        if (entries.isEmpty()) return
        parent.addView(FeatureOverview.section(ctx, title))
        val radius = UiTheme.dp(ctx, UiTheme.groupRadius(ctx))
        val fill = UiTheme.container(ctx)
        if (miuix) {
            // A single rounded surface, straight shared interiors and inset separators — not floating row cards.
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply { setColor(fill); cornerRadius = radius }
                clipToOutline = true
            }
            entries.forEachIndexed { i, row ->
                if (i > 0) card.addView(View(ctx).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO; setBackgroundColor(UiTheme.sectionDivider(ctx))
                }, LinearLayout.LayoutParams(-1, 1).apply { marginStart = px(20); marginEnd = px(20) })
                card.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
            parent.addView(card, LinearLayout.LayoutParams(-1, -2))
        } else {
            val inner = UiTheme.dp(ctx, 5f)
            entries.forEachIndexed { i, row ->
                val t = if (i == 0) radius else inner
                val b = if (i == entries.lastIndex) radius else inner
                row.background = GradientDrawable().apply {
                    setColor(fill); cornerRadii = floatArrayOf(t, t, t, t, b, b, b, b)
                }
                parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = px(2) })
            }
        }
    }

    private fun line(symbol: String, title: String, summary: String, end: View? = null,
                     showSummary: Boolean = true, actionIcon: Boolean = false, forceIcon: Boolean = false): LinearLayout {
        val mi = miuix
        val vertical = UiTheme.dp(ctx, (if (mi) 13f else 11f) * UiTheme.spacing()).toInt()
        val inset = px(if (mi) 20 else 16)
        val line = NativeUi.row(ctx).apply {
            minimumHeight = px(if (mi && !showSummary) 56 else 64)
            setPaddingRelative(inset, vertical, inset, vertical)
        }
        // MIUIX 风格默认不带左侧图标，
        //   关于卡的链接行传 forceIcon=true 强制显示（非 MIUIX 风格本来就有）。
        if (!mi || actionIcon || forceIcon) {
            val side = px(if (mi) 20 else 24)
            line.addView(Symbol(ctx, symbol), LinearLayout.LayoutParams(side, side).apply { marginEnd = px(if (mi) 12 else 16) })
        }
        val labels = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(NativeUi.text(ctx, title, if (mi) 17f else 16f, bold = !mi))
        if (showSummary && summary.isNotEmpty()) labels.addView(NativeUi.text(ctx, summary, if (mi) 13f else 14f, NativeUi.Tone.MUTED).apply {
            setPadding(0, px(3), 0, 0)
        })
        line.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
        if (end != null) {
            // A raw View with WRAP_CONTENT can consume all of the row; keep chevrons in an icon-sized box.
            val iconOnly = end !is android.view.ViewGroup && end !is TextView
            val side = if (iconOnly) px(if (mi) 18 else 24) else -2
            line.addView(end, LinearLayout.LayoutParams(side, side).apply { marginStart = px(12) })
        }
        return line
    }

    private fun action(line: View, role: String, description: String, execute: () -> Unit) {
        line.isFocusable = true; line.foreground = UiTheme.rowRipple(ctx); line.contentDescription = description
        line.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info); info.className = role
            }
        }
        line.setOnClickListener { execute() }
    }

    /** The whole row opens the picker. Its trailing value is text, not another button or outlined chip. */
    fun choice(key: String, symbol: String, title: String, selected: String, detail: String, open: (View) -> Unit): View {
        val mi = miuix
        val tail = NativeUi.row(ctx).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        tail.addView(NativeUi.text(ctx, selected, if (mi) 15f else 14f, NativeUi.Tone.MUTED).apply {
            maxWidth = px(110); gravity = Gravity.END; setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-2, -2))
        tail.addView(if (mi) FeatureOverview.glyph(ctx, "next") else Symbol(ctx, "down"),
            LinearLayout.LayoutParams(px(16), px(16)).apply { marginStart = px(4) })
        return line(symbol, title, detail, tail, showSummary = !mi).apply {
            tag = key
            action(this, "android.widget.Spinner", "$title，$selected，$detail") { open(tail) }
        }
    }

    fun command(key: String, symbol: String, title: String, summary: String, run: () -> Unit): View =
        line(symbol, title, summary, FeatureOverview.glyph(ctx, "next"), actionIcon = true).apply {
            tag = key; action(this, "android.widget.Button", "$title，$summary", run)
        }

    fun info(symbol: String, title: String, summary: String): View = line(symbol, title, summary)

    /** 版本/链接行：整行可点，尾部显示操作提示（如「下载」「打开」）。 */
    fun link(key: String, symbol: String, title: String, summary: String, tail: String, open: () -> Unit): View {
        val end = NativeUi.text(ctx, tail, if (miuix) 15f else 14f, NativeUi.Tone.ACCENT, true)
        return line(symbol, title, summary, end, showSummary = summary.isNotEmpty(), forceIcon = true).apply {
            tag = key
            action(this, "android.widget.Button", "$title，$summary，$tail", open)
        }
    }

    /**
     * 版本行（2026-12-21）：整行与尾部文字**分开响应**。
     *
     * - 点尾部「检查更新」→ 只做手动检查；
     * - 点行其它区域 → 打开更新弹窗（看更新内容 / 跳转下载）。
     *
     * 旧实现整行都触发检查，用户点「版本」想看更新说明时只能干等一个 Toast。
     */
    fun linkSplit(key: String, symbol: String, title: String, summary: String, tail: String,
                 onTail: () -> Unit, onRow: () -> Unit): View {
        val mi = miuix
        val end = NativeUi.text(ctx, tail, if (mi) 15f else 14f, NativeUi.Tone.ACCENT, true).apply {
            isClickable = true
            isFocusable = true
            foreground = UiTheme.rowRipple(ctx)
            setPadding(px(6), px(4), px(6), px(4))
            setOnClickListener { onTail() }
        }
        return line(symbol, title, summary, end, showSummary = summary.isNotEmpty(), forceIcon = true).apply {
            tag = key
            action(this, "android.widget.Button", "$title，$summary，$tail", onRow)
        }
    }
    /** 带图标的信息行（forceIcon=true 时 MIUIX 风格也显示左侧图标；summary 非空照常显示小字）。 */
    fun infoWithIcon(symbol: String, title: String, summary: String = ""): View =
        line(symbol, title, summary, showSummary = summary.isNotEmpty(), forceIcon = true)

    fun toggle(key: String, symbol: String, title: String, summary: String, checked: Boolean, change: (Boolean) -> Unit): View {
        val control = FeatureOverview.toggle(ctx, title, checked, change).apply {
            isFocusable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        return line(symbol, title, summary, control).apply {
            tag = key; contentDescription = "$title，$summary"; isFocusable = true; foreground = UiTheme.rowRipple(ctx)
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Switch"; info.isCheckable = true; info.isChecked = control.isChecked
                }
            }
            setOnClickListener { control.performClick() }
        }
    }

    /** Touch drags commit once on release; DPAD/TalkBack progress changes commit immediately. */
    fun slider(key: String, symbol: String, title: String, detail: String, limits: IntRange, unit: String, current: Int,
               change: (Int, Boolean) -> Unit, released: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val value = NativeUi.text(ctx, "$current$unit", 14f, NativeUi.Tone.MUTED).apply {
            gravity = Gravity.END; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val header = line(symbol, title, detail, value, showSummary = !miuix).apply {
            setPaddingRelative(paddingStart, paddingTop, paddingEnd, px(1))
        }
        wrap.addView(header, LinearLayout.LayoutParams(-1, -2))
        var tracking = false
        val seek = SeekBar(UiTheme.controlContext(ctx)).apply {
            tag = key; min = limits.first; max = limits.last; progress = current; minimumHeight = px(48)
            setPaddingRelative(px(16), 0, px(16), 0); FeatureOverview.tintSlider(this, ctx)
            fun describe(n: Int) {
                contentDescription = if (Build.VERSION.SDK_INT >= 30) "$title，$detail" else "$title，$n$unit，$detail"
                if (Build.VERSION.SDK_INT >= 30) stateDescription = "$n$unit"
            }
            describe(current)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, n: Int, fromUser: Boolean) {
                    if (fromUser) { value.text = "$n$unit"; describe(n); change(n, !tracking) }
                }
                override fun onStartTrackingTouch(bar: SeekBar) { tracking = true; bar.parent?.requestDisallowInterceptTouchEvent(true) }
                override fun onStopTrackingTouch(bar: SeekBar) { tracking = false; bar.parent?.requestDisallowInterceptTouchEvent(false); released() }
            })
        }
        wrap.addView(seek, LinearLayout.LayoutParams(-1, px(48)).apply { marginStart = px(if (miuix) 4 else 40); marginEnd = px(8); bottomMargin = px(2) })
        return wrap
    }

    /**
     * 可展开的滑杆行（2026-12-24，设置页「字体大小」用）。
     *
     * 平时收起：只显示标题 + 尾部当前值（带展开箭头），不占拖动条的高度；
     * 点整行（含尾部数值）展开出 SeekBar，再点收起。展开状态由调用方保存并回传（[onToggle]），
     * 整页 repaint 重建后仍保持。拖动/松手的提交时机与 [slider] 完全一致。
     */
    fun expandableSlider(key: String, symbol: String, title: String, detail: String, limits: IntRange, unit: String,
                         current: Int, expanded: Boolean, onToggle: (Boolean) -> Unit,
                         change: (Int, Boolean) -> Unit, released: () -> Unit): View {
        val mi = miuix
        val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val value = NativeUi.text(ctx, "$current$unit", if (mi) 15f else 14f, NativeUi.Tone.MUTED).apply {
            gravity = Gravity.END; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val chevron = (if (mi) FeatureOverview.glyph(ctx, "next") else Symbol(ctx, "down")).apply {
            rotation = if (expanded) 180f else 0f
        }
        val tail = NativeUi.row(ctx).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        tail.addView(value, LinearLayout.LayoutParams(-2, -2))
        tail.addView(chevron, LinearLayout.LayoutParams(px(16), px(16)).apply { marginStart = px(4) })
        val header = line(symbol, title, detail, tail, showSummary = !mi)
        val normalBottom = header.paddingBottom
        var tracking = false
        val seek = SeekBar(UiTheme.controlContext(ctx)).apply {
            tag = key; min = limits.first; max = limits.last; progress = current; minimumHeight = px(48)
            setPaddingRelative(px(16), 0, px(16), 0); FeatureOverview.tintSlider(this, ctx)
            fun describe(n: Int) {
                contentDescription = if (Build.VERSION.SDK_INT >= 30) "$title，$detail" else "$title，$n$unit，$detail"
                if (Build.VERSION.SDK_INT >= 30) stateDescription = "$n$unit"
            }
            describe(current)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, n: Int, fromUser: Boolean) {
                    if (fromUser) { value.text = "$n$unit"; describe(n); change(n, !tracking) }
                }
                override fun onStartTrackingTouch(bar: SeekBar) { tracking = true; bar.parent?.requestDisallowInterceptTouchEvent(true) }
                override fun onStopTrackingTouch(bar: SeekBar) { tracking = false; bar.parent?.requestDisallowInterceptTouchEvent(false); released() }
            })
        }
        var open = expanded
        fun apply(animate: Boolean) {
            seek.visibility = if (open) View.VISIBLE else View.GONE
            val target = if (open) 180f else 0f
            if (animate && UiPrefs.motionOn()) chevron.animate().rotation(target).setDuration(180L).start()
            else { chevron.animate().cancel(); chevron.rotation = target }
            // 收起时恢复行自身的下内距；展开时和普通 slider 一样只留 1px，让拖动条贴近标题行。
            header.setPaddingRelative(header.paddingStart, header.paddingTop, header.paddingEnd, if (open) px(1) else normalBottom)
            header.contentDescription = "$title，${value.text}，${if (open) "已展开，点按收起" else "点按展开调整"}"
        }
        header.apply {
            isClickable = true; isFocusable = true
            foreground = UiTheme.rowRipple(ctx)
            setOnClickListener {
                open = !open
                apply(true)
                onToggle(open)
            }
        }
        wrap.addView(header, LinearLayout.LayoutParams(-1, -2))
        wrap.addView(seek, LinearLayout.LayoutParams(-1, px(48)).apply { marginStart = px(if (mi) 4 else 40); marginEnd = px(8); bottomMargin = px(2) })
        apply(false)
        return wrap
    }

    private class Symbol(ctx: Context, private val key: String) : View(ctx) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = UiTheme.textDim(ctx); style = Paint.Style.STROKE; strokeWidth = 1.7f
            strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
        }
        private val path = Path()
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        override fun onDraw(c: Canvas) {
            val d = minOf(width, height) / 24f; if (d <= 0) return
            val save = c.save(); c.translate((width - 24 * d) / 2f, (height - 24 * d) / 2f); c.scale(d, d)
            fun line(x: Int, y: Int, a: Int, b: Int) = c.drawLine(x.toFloat(), y.toFloat(), a.toFloat(), b.toFloat(), ink)
            fun poly(vararg p: Int) { path.reset(); path.moveTo(p[0].toFloat(), p[1].toFloat()); for (i in 2 until p.size step 2) path.lineTo(p[i].toFloat(), p[i + 1].toFloat()); c.drawPath(path, ink) }
            when (key) {
                "style" -> { c.drawRoundRect(3.5f,4.5f,20.5f,19.5f,2f,2f,ink); line(4,9,20,9); line(10,10,10,19) }
                "mode" -> { c.drawCircle(12f,12f,8.5f,ink); ink.style = Paint.Style.FILL; c.drawArc(3.5f,3.5f,20.5f,20.5f,-90f,180f,true,ink); ink.style = Paint.Style.STROKE }
                "color" -> { poly(12,3,18,11,19,14,18,17,15,20,10,20,7,18,5,15,6,11,12,3); line(9,15,11,17) }
                "type" -> { line(3,6,17,6); line(10,6,10,20); line(14,11,22,11); line(18,11,18,20) }
                "motion" -> { line(2,8,8,8); line(2,12,6,12); line(3,16,8,16); c.drawCircle(15f,12f,6f,ink) }
                "transition" -> { poly(4,7,13,7,13,4,19,10,13,16,13,13,7,13); line(4,17,9,17) }
                "dock" -> { c.drawRoundRect(3f,6f,21f,18f,5f,5f,ink); for (x in intArrayOf(7,12,17)) c.drawCircle(x.toFloat(),12f,1f,ink) }
                "lens" -> { c.drawOval(3f,6f,21f,18f,ink); poly(9,17,12,7,15,17) }
                "export" -> { poly(4,14,4,20,20,20,20,14); line(12,4,12,15); poly(7,9,12,4,17,9) }
                "import" -> { poly(4,15,4,20,20,20,20,15); line(12,3,12,15); poly(7,10,12,15,17,10) }
                "clear" -> { line(4,6,20,6); line(9,3,15,3); poly(6,7,7,20,17,20,18,7); line(10,9,10,17); line(14,9,14,17) }
                "host" -> { c.drawRoundRect(6f,2.5f,18f,21.5f,2f,2f,ink); line(10,18,14,18) }
                "build" -> { poly(5,8,9,4,15,4,19,8,19,16,15,20,9,20,5,16,5,8); c.drawCircle(12f,12f,3f,ink) }
                "clock" -> { c.drawCircle(12f,12f,9f,ink); poly(12,6,12,12,16,15) }
                // ★ 2026-12-14 关于卡链接行图标（手绘 stroke 风，与其它 symbol 同一套线条）。
                "module" -> { // 模块：圆角方块 + 中央圆点
                    c.drawRoundRect(4f,4f,20f,20f,4f,4f,ink); c.drawCircle(12f,12f,3f,ink)
                }
                "telegram" -> { // 纸飞机：三角折纸轮廓
                    poly(21,4,3,11,9,13); poly(9,13,10,18,12,14); poly(9,13,21,4,14,17,12,14)
                }
                "git" -> { // Git 分支：两个节点 + 弯曲主线
                    c.drawCircle(6f,6f,2.4f,ink); c.drawCircle(6f,18f,2.4f,ink); c.drawCircle(17f,8f,2.4f,ink)
                    c.drawLine(6f,8.4f,6f,15.6f,ink); c.drawArc(6f,4f,17f,15f,-90f,90f,false,ink)
                }
                "down" -> poly(6,9,12,15,18,9)
                "download" -> { // 下载：向下箭头 + 托盘
                    poly(12,3,12,15); poly(7,10,12,15,17,10); line(4,18,4,21); line(4,21,20,21); line(20,18,20,21)
                }
                "link" -> { // 链接：两段相扣的链环
                    c.drawRoundRect(2.5f,8f,12f,16f,4f,4f,ink); c.drawRoundRect(12f,8f,21.5f,16f,4f,4f,ink)
                }
                "log" -> { // 日志：文档 + 三行文字
                    c.drawRoundRect(5f,3f,19f,21f,2f,2f,ink); line(8,8,16,8); line(8,12,16,12); line(8,16,13,16)
                }
                else -> { c.drawRoundRect(4f,4f,20f,20f,3f,3f,ink); line(8,9,16,9); line(8,14,14,14) }
            }
            c.restoreToCount(save)
        }
    }
}

