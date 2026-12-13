package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Native feature settings: group the existing nodes without renaming routes, keys or preferences. */
internal object UiRenderer {
    fun render(
        ctx: Context, nodes: List<UiNode>, header: String, subtitle: String = "",
        onNav: (String) -> Unit, onChanged: () -> Unit = {},
        ownBackground: Boolean = true, bottomPadding: Int = 24,
        rootFeature: Boolean = false, initialQuery: String = "",
        search: ((String, (List<UiNode>, Boolean) -> Unit) -> Unit)? = null,
        statusInset: Int = 0,
    ): View {
        // 下拉刷新（2026-12-04）：节点里出现 PullRefresh 就把 ScrollView 换成支持下拉的实现，
        // 该节点本身不渲染成任何行。
        val pullRefresh = nodes.filterIsInstance<UiNode.PullRefresh>().firstOrNull()
        val (scroll, column) = NativeUi.page(ctx, bottomPadding, pullRefresh?.onRefresh)
        // 固定头（2026-12-04）：节点里出现 Pinned 时，把它之前的节点放到 ScrollView **外面**，
        // 于是搜索框/翻页条等固定在顶部，只有列表跟随手指滚动。
        val hasPinned = nodes.any { it is UiNode.Pinned }
        column.setPadding(column.paddingLeft, 0, column.paddingRight, column.paddingBottom)
        val back = (nodes.firstOrNull() as? UiNode.Action)?.takeIf { !rootFeature && it.key == "feature:back" }
        val fixedBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // 卡片距标题栏的**外部**留白，与其它页面第一张卡一致（12dp）。
            // 卡内搜索框自己的内边距在 searchBox() 里给 —— 之前只加了外部留白，
            // 输入框仍然贴着卡片上沿，用户看到的就是「一直挨着边」。
            setPadding(column.paddingLeft, NativeUi.px(ctx, 12), column.paddingRight, 0)
        }
        val contentCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (hasPinned) {
            contentCol.addView(fixedBar, LinearLayout.LayoutParams(-1, -2))
            contentCol.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            // 固定区必须和滚动列**同宽居中**：`NativeUi.page` 的列会按 paneWidth 收窄
            // （真机 1440 屏实测列宽 1412，而 fixedBar 直接 MATCH_PARENT 是 1440），
            // 不校正就会出现「上面宽、下面窄」的错位（2026-12-04 用户实测反馈）。
            column.post {
                val w = column.width
                if (w > 0) {
                    val lp = fixedBar.layoutParams as? LinearLayout.LayoutParams
                    if (lp != null && lp.width != w) {
                        lp.width = w
                        lp.gravity = Gravity.CENTER_HORIZONTAL
                        fixedBar.layoutParams = lp
                    }
                }
            }
        }
        val root = FadeHeaderScaffold(ctx, if (hasPinned) contentCol else scroll, scroll,
            FeatureOverview.header(ctx, header, subtitle, back, sharedActions = !ownBackground, frosted = !hasPinned), statusInset)
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (rootFeature && search != null) {
            FeatureOverview.searchHeader(column, list, initialQuery, search) { hit, q, dismiss ->
                // ShellView publishes navigation actions, not writable snapshots of distant preferences.
                if (hit is UiNode.Action) row(ctx, hit.title, hit.summary, chevron(ctx), highlight = q) {
                    dismiss(); hit.run()
                } else item(ctx, hit, false, onNav, onChanged)
            }
        } else column.addView(list)

        val batch = ArrayList<UiNode>()
        var section: UiNode.Section? = null
        /** 当前这一批来自「空标题分组」→ 行之间连成一张卡（2026-12-12 用户要求）。 */
        var flatGroup = false
        // flush 的落点：有 Pinned 时**先**落固定区，遇到 Pinned 后切回滚动区。
        // （上一版写反了：Pinned 之后仍落 fixedBar，结果整页都挤进固定区、ScrollView 高度 0。）
        var sink: LinearLayout = if (hasPinned) fixedBar else list
        fun flush() {
            if (batch.isEmpty()) return
            val label = section
            if (label != null && label.title.isNotBlank()) {
                sink.addView(FeatureOverview.section(ctx, label.title).apply { tag = label.key })
            }
            // 空标题 = 这一页不要分组小标题；同时**不补 8dp 间隔**，让这些行连成一张卡
            // （2026-12-12 用户：「小标题删掉，合并成一张卡片」）。
            FeatureOverview.segments(
                sink, batch,
                toupperTop = hasPinned && sink === list,
                toupperBottom = hasPinned && sink === fixedBar,
                // 固定区内部不许有接缝/分隔线：搜索框、按钮行、统计、翻页条是**一整块**工具区
                // （2026-12-04 用户：「上面的按钮和文字之间不要有分隔横线」）。
                flatInner = hasPinned && sink === fixedBar,
                // 空标题分组的行连成一张卡：中间行不收圆角、不留缝
                joined = flatGroup,
            ) { node -> item(ctx, node, rootFeature, onNav, onChanged) }
            batch.clear(); section = null
        }
        for (node in nodes) {
            if (node === back) continue // The original back action now lives in the fixed toolbar.
            when (node) {
                // 空标题的分组直接忽略：不切卡、不补间隔，后续行继续累进同一批
                is UiNode.Section -> if (node.title.isNotBlank()) {
                    flush(); section = node; flatGroup = false
                } else {
                    flatGroup = true
                }
                is UiNode.PullRefresh -> Unit // 已由 NativeUi.page 消费，不出行
                is UiNode.Pinned -> {
                    // 固定区到此结束：把已攒的节点落到 fixedBar，之后一律回滚动区。
                    flush()
                    sink = list
                }
                is UiNode.Note -> {
                    if (node.inCard) {
                        // 留在卡里：切卡会让「搜索框 / 列表」裂成两张，用户明确要求合成一张
                        batch.add(node)
                    } else {
                        flush()
                        if (node.title.isNotBlank()) sink.addView(NativeUi.text(ctx, node.title, FeatureOverview.DETAIL_SP, NativeUi.Tone.MUTED).apply {
                            tag = node.key; setPaddingRelative(NativeUi.px(ctx, 16), NativeUi.px(ctx, 12), NativeUi.px(ctx, 16), 0)
                        })
                    }
                }
                else -> batch.add(node)
            }
        }
        flush()
        if (list.childCount == 0) list.addView(NativeUi.note(ctx, "此分类暂无设置项"))
        root.requestFocus()
        return root
    }

    private fun item(ctx: Context, node: UiNode, category: Boolean, onNav: (String) -> Unit, onChanged: () -> Unit): View =
            when (node) {
                is UiNode.Switch -> {
                    val control = FeatureOverview.toggle(ctx, node.title, node.read()) { value -> node.write(value); onChanged() }
                    // A single accessible switch and hit target, both for the row and the painted control.
                    control.isFocusable = false; control.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    row(ctx, node.title, node.summary, control) { control.performClick() }.apply {
                        contentDescription = listOf(node.title, node.summary).filter { it.isNotBlank() }.joinToString("，")
                        accessibilityDelegate = object : View.AccessibilityDelegate() {
                            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                                super.onInitializeAccessibilityNodeInfo(host, info)
                                info.className = "android.widget.Switch"; info.isCheckable = true; info.isChecked = control.isChecked
                            }
                        }
                    }
                }
                is UiNode.Link -> {
                    val controls = NativeUi.row(ctx).apply {
                        addView(View(ctx).apply {
                            setBackgroundColor(UiTheme.blend(UiTheme.container(ctx), UiTheme.textDim(ctx), .25f))
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                        }, LinearLayout.LayoutParams(NativeUi.px(ctx, 1).coerceAtLeast(1), NativeUi.px(ctx, 28)).apply { marginEnd = NativeUi.px(ctx, 8) })
                        addView(FeatureOverview.toggle(ctx, "${node.title}开关", node.readEnabled()) { v -> node.writeEnabled(v); onChanged() })
                    }
                    // Chevron belongs to the navigable text area; the switch has its own touch and TalkBack action.
                    val line = NativeUi.row(ctx)
                    line.addView(row(ctx, node.title, node.summary, chevron(ctx)) { onNav(node.pageId) }, LinearLayout.LayoutParams(0, -2, 1f))
                    line.addView(controls, LinearLayout.LayoutParams(-2, -2).apply { marginStart = NativeUi.px(ctx, 8) })
                    line
                }
                is UiNode.Nav -> row(ctx, node.title, node.summary, chevron(ctx),
                    leading = if (category) FeatureOverview.glyph(ctx, node.key) else null, onClick = { onNav(node.pageId) })
                is UiNode.Action -> row(ctx, node.title, node.summary, chevron(ctx),
                    danger = node.danger, onClick = { node.run(); onChanged() })
                is UiNode.Cycle -> row(ctx, node.title, node.summary, chip(ctx, node.currentLabel()),
                    onClick = { node.write(node.nextValue()); onChanged() })
                is UiNode.Text -> textRow(ctx, node, onChanged)
                is UiNode.TextArea -> textAreaRow(ctx, node, onChanged)
                is UiNode.Range -> rangeRow(ctx, node, onChanged)
                is UiNode.Slider -> sliderRow(ctx, node, onChanged)
                is UiNode.Color -> colorRow(ctx, node, onChanged)
                is UiNode.SubtitlePreview -> subtitlePreview(ctx, node)
                is UiNode.CheckList -> checkList(ctx, node, onChanged)
                is UiNode.Radio -> radioGroup(ctx, node, onChanged)
                is UiNode.SearchBox -> searchBox(ctx, node, onChanged)
                is UiNode.MenuButtons -> NativeUi.row(ctx).apply {
                    node.items.forEach { item ->
                        val active = item.options.firstOrNull { it.first == item.current }?.second.orEmpty()
                        val text = if (item.onlyValue) {
                            active.ifBlank { item.label }
                        } else {
                            listOf(item.label, active).filter { it.isNotBlank() }.joinToString(" · ")
                        }
                        val b = NativeUi.button(ctx, text, action = {})
                        b.setOnClickListener {
                            // ★ 2026-12-05 修：`options` 为空 = 这是纯动作按钮（如「拉取数据」）。
                            //   旧实现无条件弹 PopupMenu，空选项就弹出一个空菜单 ——
                            //   表现是「点了完全没反应」，而实际是弹了个没有项的菜单。
                            if (item.options.isEmpty()) {
                                item.onPick("")
                                return@setOnClickListener
                            }
                            // ★ 2026-12-11：下拉面板改成设置页同款 `AnchoredLogMenu`
                            //   （主题色、圆角、宽度跟随内容），按钮布局不动。
                            val menu = AnchoredLogMenu(ctx)
                            val items = item.options.map { (value, label) ->
                                AnchoredLogMenu.Item(
                                    title = label,
                                    // 排序/筛选只显示中文名；value 传空，避免把序号 0/1/2 当副标题露出来。
                                    value = "",
                                    selected = value == item.current,
                                    click = {
                                        menu.dismiss()
                                        item.onPick(value)
                                        onChanged()
                                    },
                                )
                            }
                            menu.showOptions(b, "settings", items)
                        }
                        NativeUi.addEqual(this,b)
                    }
                }
                is UiNode.Buttons -> buttonsRow(ctx, node, onChanged)
                is UiNode.Thumb -> thumbRow(ctx, node, onChanged)
                is UiNode.Info -> row(ctx, node.title, node.summary, null,
                    clickable = false, onClick = {})
                // 标题/正文在左、按钮在右（2026-12-13 用户：「按钮…放一起」）
                is UiNode.ActionRow -> row(
                    ctx, node.title, node.summary,
                    actionButton(ctx, node.actionLabel, node.danger) { node.run(); onChanged() },
                ) { node.run(); onChanged() }
                is UiNode.Note -> NativeUi.note(ctx, node.title)
                // 标题为空 = 这一页不要分组小标题（2026-12-12 用户：和大标题重复，没必要）
                is UiNode.Section -> if (node.title.isBlank()) View(ctx) else FeatureOverview.section(ctx, node.title)
                // 下拉刷新不是一行（`render` 已用它改造 ScrollView），落到这里说明有人单独渲染它
                is UiNode.PullRefresh -> View(ctx)
                is UiNode.Pinned -> View(ctx)
                is UiNode.Pager -> pagerRow(ctx, node)
                is UiNode.Custom -> node.build(ctx)
            }

    private fun row(
        ctx: Context, title: String, summary: String, trailing: View?,
        clickable: Boolean = true, danger: Boolean = false, leading: View? = null,
        highlight: String = "", onClick: () -> Unit,
    ): View {
        val row = NativeUi.row(ctx).apply {
            minimumHeight = NativeUi.px(ctx, if (summary.isBlank()) 56 else 72)
            val py = UiTheme.dp(ctx, (8f * UiTheme.spacing()).coerceIn(4f, 16f)).toInt()
            setPadding(0, py, 0, py)
            isClickable = clickable; isFocusable = clickable
            if (clickable) { foreground = UiTheme.rowRipple(ctx); setOnClickListener { onClick() } }
        }
        leading?.let { row.addView(it, LinearLayout.LayoutParams(NativeUi.px(ctx, 24), NativeUi.px(ctx, 24)).apply { marginEnd = NativeUi.px(ctx, 16) }) }
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
        texts.addView(NativeUi.text(ctx, title, FeatureOverview.TITLE_SP, bold = true).apply {
            if (danger) setTextColor(XmarkTheme.danger(ctx))
            FeatureOverview.markMatch(this, highlight)
        })
        if (summary.isNotBlank()) texts.addView(NativeUi.text(ctx, summary, FeatureOverview.DETAIL_SP, NativeUi.Tone.MUTED).apply {
            setPadding(0, NativeUi.px(ctx, 4), 0, 0); FeatureOverview.markMatch(this, highlight)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        trailing?.let {
            val lp = (it.layoutParams as? LinearLayout.LayoutParams) ?: LinearLayout.LayoutParams(-2, -2)
            lp.marginStart = NativeUi.px(ctx, 12); row.addView(it, lp)
        }
        return row
    }

    /**
     * 「开关 + 输入框」行（按关键词过滤）。
     *
     * 纵向两段：上段是标题 + 小字 + 右侧开关，下段是输入框（`EditText` 单行）。
     * 失焦即写，不需要「保存」按钮 —— 与 WebUI 的行为一致。
     */
    private fun textRow(ctx: Context, node: UiNode.Text, onChanged: () -> Unit): View {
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
        texts.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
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
            textSize = XmarkTheme.FS_XS * UiTheme.fontScale()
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
     * **可拖动高度的多行输入框**（2026-12-05 用户：「美化页的导入主题的输入框重写优化下，
     * 要可以拖动高度」）。
     *
     * 与 [textRow] 同构（标题 + 小字 + 可选开关，下方输入框），区别是输入框换成
     * [ResizableTextArea]：底部带拖拽手柄，上下拖动改变高度；高度按行数记忆在
     * [TextAreaHeights]，换页/重渲染后恢复。失焦仍然即写，不需要「保存」按钮。
     */
    private fun textAreaRow(ctx: Context, node: UiNode.TextArea, onChanged: () -> Unit): View {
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
        texts.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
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
            textSize = XmarkTheme.FS_XS * UiTheme.fontScale()
            typeface = UiTheme.bodyTypeface()
            // 关掉字体上下留白：框高按「行数 × 行高 + 内边距」算，留白会让最后一行被裁。
            includeFontPadding = false
            // 文字/光标从框顶开始（2026-12-05 用户：「光标位置怎么上方有这么多空」）。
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
    private fun rangeRow(ctx: Context, node: UiNode.Range, onChanged: () -> Unit): View {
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
        texts.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        val sub = if (node.summary.isNotBlank()) node.summary else node.hint
        if (sub.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, sub, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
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
        inputs.addView(NativeUi.text(ctx, "～", XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(NativeUi.px(ctx, 8), 0, NativeUi.px(ctx, 8), 0)
        })
        inputs.addView(maxEdit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (node.unit.isNotBlank()) {
            inputs.addView(NativeUi.text(ctx, node.unit, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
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
     * 字幕预览行（2026-10-31 用户：「字幕样式里加上字幕预览」）。
     *
     * 用当前样式参数画一行示例字幕：模拟真实字幕的「描边在下、填充在上」两层绘制，
     * 所以描边色/填充色/字号/粗体/阴影/偏移都能一眼看出来。
     *
     * 背景做成深色（视频画面通常是深色），否则白字在浅色卡片上看不出效果。
     */
    private fun subtitlePreview(ctx: Context, node: UiNode.SubtitlePreview): View {
        val spec = runCatching { node.read() }.getOrDefault(UiNode.PreviewSpec())
        val text = node.sample.ifEmpty { "字幕预览效果 Subtitle Preview" }

        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        wrap.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        if (node.summary.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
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
    private fun sliderRow(ctx: Context, node: UiNode.Slider, onChanged: () -> Unit): View {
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
        texts.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val valueText = NativeUi.text(ctx, node.display(node.read()), XmarkTheme.FS_XS,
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
    private fun colorRow(ctx: Context, node: UiNode.Color, onChanged: () -> Unit): View {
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
        texts.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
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
            textSize = XmarkTheme.FS_XS * UiTheme.fontScale()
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
    private fun radioGroup(ctx: Context, node: UiNode.Radio, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        // ★ 2026-10-31：分组标题必须显示。清晰度那种 14 档铺开时，
        //   若只列「默认 / 8K / 杜比…」用户根本不知道这组是什么。
        if (node.title.isNotBlank()) {
            val head = NativeUi.row(ctx).apply {
                minimumHeight = NativeUi.px(ctx, 40)
                setPadding(0, NativeUi.px(ctx, 4), 0, NativeUi.px(ctx, 4))
            }
            val texts = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            texts.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
            if (node.summary.isNotBlank()) {
                texts.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED)
                    .apply { setPadding(0, NativeUi.px(ctx, 4), 0, 0) })
            }
            head.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            wrap.addView(head)
            wrap.addView(NativeUi.divider(ctx))
        }
        var current = runCatching { node.read() }.getOrDefault("")
        val dots = ArrayList<View>()
        node.options.forEachIndexed { idx, (value, label) ->
            if (idx > 0) wrap.addView(NativeUi.divider(ctx))
            val line = NativeUi.row(ctx).apply {
                minimumHeight = NativeUi.px(ctx, 44)
                setPadding(0, NativeUi.px(ctx, 6), 0, NativeUi.px(ctx, 6))
                isClickable = true
                foreground = UiTheme.rowRipple(ctx)
            }
            line.addView(NativeUi.text(ctx, label, XmarkTheme.FS_XS),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // 尾随按钮（2026-11-10 用户：「删除按钮放在和皮肤名一行在名字后面」）。
            // 只执行按钮动作、不改变选中态 —— 选中仍然只能靠点整行 / 点圆点。
            val tail = runCatching { node.optionAction?.invoke(value) }.getOrNull()
            if (tail != null) {
                val fg = if (tail.danger) XmarkTheme.danger(ctx) else UiTheme.primary(ctx)
                val btn = NativeUi.text(ctx, tail.label, XmarkTheme.FS_XS, NativeUi.Tone.ACCENT, true).apply {
                    gravity = Gravity.CENTER
                    setTextColor(fg)
                    isClickable = true
                    isFocusable = true
                    setPadding(NativeUi.px(ctx, 9), NativeUi.px(ctx, 4),
                        NativeUi.px(ctx, 9), NativeUi.px(ctx, 4))
                    background = GradientDrawable().apply {
                        cornerRadius = NativeUi.px(ctx, 9).toFloat()
                        setColor(UiTheme.withAlpha(fg, if (UiTheme.isDark(ctx)) 26 else 18))
                    }
                    setOnClickListener { runCatching { tail.run() } }
                }
                line.addView(btn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = NativeUi.px(ctx, 8) })
            }
            val dot = DotView(ctx, value == current)
            dots.add(dot)
            line.addView(dot, LinearLayout.LayoutParams(NativeUi.px(ctx, 20), NativeUi.px(ctx, 20))
                .apply { marginStart = NativeUi.px(ctx, 12) })
            line.setOnClickListener {
                if (value == current) return@setOnClickListener
                current = value
                node.options.forEachIndexed { i, (v, _) -> (dots[i] as DotView).setOn(v == current) }
                node.write(value)
                onChanged()
            }
            wrap.addView(line)
        }
        return wrap
    }

    /** 圆点（选中填强调色 + 内白点；未选中只有描边）。 */
    private class DotView(ctx: Context, on: Boolean) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private var checked = on

        fun setOn(v: Boolean) {
            checked = v
            invalidate()
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(cx, cy) - UiTheme.dp(context, 1f)
            if (checked) {
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = UiTheme.primary(context)
                canvas.drawCircle(cx, cy, r, paint)
                paint.color = UiTheme.onPrimary(context)
                canvas.drawCircle(cx, cy, r * 0.36f, paint)
            } else {
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = UiTheme.dp(context, 1.4f)
                paint.color = UiTheme.blend(UiTheme.container(context), UiTheme.text(context), .54f)
                canvas.drawCircle(cx, cy, r, paint)
            }
        }
    }

    /**
     * 勾选列表子页本体：每行「标题 + 勾选框」，勾一下立刻写配置（没有「保存」）。
     *
     * 2026-10-28 用户：① 「不要开关勾选上就生效」；② 「点开才是勾选项」——
     * 入口行由 `UiNode.CheckList` 之外的 Nav 负责（这里只渲染子页本体）。
     */
    private fun checkList(ctx: Context, node: UiNode.CheckList, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (node.summary.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, 0, 0, NativeUi.px(ctx, 6))
            })
        }
        val items = runCatching { node.read() }.getOrDefault(emptyList())
        runCatching {
            com.bilipnp.app.core.util.Logger.i(
                "entry",
                "checkList render: key=" + node.key + " items=" + items.size +
                    " compact=" + node.compact +
                    " taken=" + (items.size in 1..3),
            )
        }
        if (items.isEmpty()) {
            wrap.addView(NativeUi.text(ctx, node.emptyText, XmarkTheme.FS_XS, NativeUi.Tone.MUTED))
            return wrap
        }
        val picked = LinkedHashSet(items.filter { it.second }.map { it.first })
        // 2026-11-08：项数 ≤ 3 一律并排一行（用户：「三个勾选不能并成一排么」）。
        // 不再依赖节点上的 compact 标记，避免调用方漏设导致又变回三行。
        if (items.size <= 3 && (node.compact || items.size <= 3)) {
            val row = NativeUi.row(ctx).apply {
                setPadding(0, NativeUi.px(ctx, 2), 0, NativeUi.px(ctx, 2))
            }
            items.forEachIndexed { idx, (title, checked) ->
                val cell = NativeUi.row(ctx).apply {
                    minimumHeight = NativeUi.px(ctx, 40)
                    isClickable = true
                    foreground = UiTheme.rowRipple(ctx)
                }
                cell.addView(
                    NativeUi.text(ctx, title, XmarkTheme.FS_XS),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                val box = checkControl(ctx, title, checked) { v ->
                    if (v) picked.add(title) else picked.remove(title)
                    node.write(picked.toList())
                    onChanged()
                }
                cell.addView(
                    box,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginStart = NativeUi.px(ctx, 6) },
                )
                cell.setOnClickListener { box.performClick() }
                row.addView(
                    cell,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = NativeUi.px(ctx, 10)
                    },
                )
            }
            // ★ 必须给 MATCH_PARENT：父容器是竖向 LinearLayout，默认 addView 会给
            // WRAP_CONTENT，而子项用 weight=1 + width=0 ⇒ 剩余空间为 0，每个格子宽度被压成 0，
            // 整行「看不见」（2026-11-08 真机：日志证明节点在，但屏幕上没有这一行）。
            wrap.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            return wrap
        }
        items.forEachIndexed { idx, (title, checked) ->
            if (idx > 0) wrap.addView(NativeUi.divider(ctx))
            val locked = title in node.disabled
            val line = NativeUi.row(ctx).apply {
                minimumHeight = NativeUi.px(ctx, 44)
                setPadding(0, NativeUi.px(ctx, 6), 0, NativeUi.px(ctx, 6))
                isClickable = !locked
                if (!locked) foreground = UiTheme.rowRipple(ctx)
            }
            // ★ 2026-11-28 用户定案：禁用项（如「设置」）只显示、不可勾 —— 灰字 + 关闭的勾选框。
            line.addView(
                NativeUi.text(ctx, title, XmarkTheme.FS_XS, if (locked) NativeUi.Tone.MUTED else NativeUi.Tone.MAIN),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (locked) {
                val dead = checkControl(ctx, title, false) { }
                dead.isEnabled = false
                dead.isChecked = false
                dead.alpha = 0.35f
                line.alpha = 0.55f
                line.addView(dead, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 12) })
            } else {
                // ★ 2026-11-28 用户反馈「点一个项目界面闪一下」：checkbox 点击后整页 render()
                //   重建（80ms 延迟的 refreshFrame），所有行重画导致闪烁。勾选状态由 CheckBox
                //   自身维护 + picked 闭包同步即可，无需整页刷新 —— onChanged 不触发。
                //   （需要 onChanged 的汇总类页面应改用 switchRow，不走大清单。）
                val box = checkControl(ctx, title, checked) { v ->
                    if (v) picked.add(title) else picked.remove(title)
                    node.write(picked.toList())
                }
                line.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = NativeUi.px(ctx, 12) })
                line.setOnClickListener { box.performClick() }
            }
            wrap.addView(line)
        }
        return wrap
    }

    /** A selected mark must remain legible when the module and the host use opposite themes.
     * The surrounding row still owns its previous hit area; updates run only after initial binding. */
    private fun checkControl(ctx: Context, label: String, checked: Boolean, changed: (Boolean) -> Unit) =
        android.widget.CheckBox(UiTheme.controlContext(ctx)).apply {
            text = ""; contentDescription = label
            minimumWidth = NativeUi.px(ctx, 42); minimumHeight = NativeUi.px(ctx, 24)
            buttonTintList = FeatureOverview.checkedColors(ctx)
            isChecked = checked
            setOnCheckedChangeListener { _, value -> changed(value) }
        }

    /**
     * Xmark 的箭头 `›`（`font-size:18px; opacity:.6`）。
     *
     * 用自绘 View 而不是 `TextView("›")`：`›`（U+203A）在部分 ROM 字体里缺失会显示方框，
     * 上一版就是因为硬编码字符踩了这个坑（源码里还留着乱码）。
     */
    private fun chevron(ctx: Context): View = ChevronView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(NativeUi.px(ctx, 10), NativeUi.px(ctx, 16))
    }

    /**
     * 翻页条（2026-12-04 重做，见 [UiNode.Pager] 的 KDoc）。
     *
     * ```
     * ⏮ ◀            12 / 205            ▶ ⏭
     * ```
     * - 四个箭头**自绘**（`PagerArrowView`），不用 `⏮⏪⏩⏭` 这些 emoji 区字符；
     * - 边界禁用：首/末页对应的箭头变淡到 26% 且 `isEnabled=false`（不接点击、
     *   无障碍也读作 disabled），用户一眼看出"到头了"；
     * - 中间页码是**可点的胶囊**（强调色文字），点它由调用方弹输入框直接跳页；
     * - 整行高度 48dp，和列表行同一节奏，不再是一排厚胶囊。
     */
    private fun pagerRow(ctx: Context, node: UiNode.Pager): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = NativeUi.px(ctx, 48)
        }
        val canPrev = node.page > 0
        val canNext = node.page < node.pages - 1

        fun arrow(style: PagerArrowView.Style, enabled: Boolean, target: Int) =
            PagerArrowView(ctx, style, enabled).apply {
                layoutParams = LinearLayout.LayoutParams(NativeUi.px(ctx, 40), NativeUi.px(ctx, 40))
                isClickable = enabled
                isFocusable = enabled
                if (enabled) {
                    foreground = UiTheme.rowRipple(ctx)
                    setOnClickListener { node.onJump(target) }
                }
                contentDescription = when (style) {
                    PagerArrowView.Style.FIRST -> "第一页"
                    PagerArrowView.Style.PREV -> "上一页"
                    PagerArrowView.Style.NEXT -> "下一页"
                    PagerArrowView.Style.LAST -> "最后一页"
                }
            }

        row.addView(arrow(PagerArrowView.Style.FIRST, canPrev, 0))
        row.addView(arrow(PagerArrowView.Style.PREV, canPrev, (node.page - 1).coerceAtLeast(0)))

        val label = NativeUi.text(
            ctx,
            "${node.page + 1} / ${node.pages}",
            13f,
            NativeUi.Tone.ACCENT,
            bold = true,
        ).apply {
            gravity = Gravity.CENTER
            setPadding(NativeUi.px(ctx, 14), NativeUi.px(ctx, 8), NativeUi.px(ctx, 14), NativeUi.px(ctx, 8))
            isClickable = true; isFocusable = true
            foreground = UiTheme.rowRipple(ctx)
            background = GradientDrawable().apply {
                cornerRadius = NativeUi.px(ctx, 10).toFloat()
                setColor(UiTheme.withAlpha(UiTheme.accent(), 26))
            }
            contentDescription = "第 ${node.page + 1} 页，共 ${node.pages} 页，点击跳页"
            setOnClickListener { node.onPick() }
        }
        // 页码居中：左右各夹一个弹性空 View，箭头固定 40dp 宽
        row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        row.addView(label, LinearLayout.LayoutParams(-2, -2))
        row.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))

        row.addView(arrow(PagerArrowView.Style.NEXT, canNext, (node.page + 1).coerceAtMost(node.pages - 1)))
        row.addView(arrow(PagerArrowView.Style.LAST, canNext, node.pages - 1))
        return row
    }

    /**
     * 翻页箭头（自绘）。
     *
     * `FIRST` / `LAST` 在单箭头前加一条竖线（`|◀` / `▶|`），和「上一页 / 下一页」
     * 区分开；线宽与箭头同粗细、同圆头，和模块里其它线性图标一致。
     * 禁用时整支画笔降到 26% 透明度 —— 不用另做一套灰色资源。
     */
    private class PagerArrowView(
        ctx: Context,
        private val style: Style,
        private val enabled: Boolean,
    ) : View(ctx) {
        enum class Style { FIRST, PREV, NEXT, LAST }

        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = UiTheme.dp(context, 1.8f)
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            color = UiTheme.withAlpha(
                if (enabled) UiTheme.text(context) else UiTheme.textDim(context),
                if (enabled) 210 else 66,
            )
        }
        private val path = android.graphics.Path()

        init {
            alpha = if (enabled) 1f else 0.55f
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.50f
            val cy = h * 0.50f
            val arm = minOf(w, h) * 0.15f
            val left = style == Style.FIRST || style == Style.PREV

            path.reset()
            // 箭头本体：一个 V（左右方向）
            val tipX = if (left) cx - arm * 0.55f else cx + arm * 0.55f
            val tailX = if (left) cx + arm * 0.55f else cx - arm * 0.55f
            path.moveTo(tailX, cy - arm)
            path.lineTo(tipX, cy)
            path.lineTo(tailX, cy + arm)
            canvas.drawPath(path, paint)

            // 「第一页 / 最后一页」再画一条竖线
            val bar = style == Style.FIRST || style == Style.LAST
            if (bar) {
                val barX = if (left) cx - arm * 1.25f else cx + arm * 1.25f
                canvas.drawLine(barX, cy - arm, barX, cy + arm, paint)
            }
        }
    }

    /**
     * 搜索栏（2026-12-04 重写，用于「历史主题仓库 / 本地装扮库 / 收藏集卡面」三个页面）。
     *
     * ## 旧实现的问题
     * 原来是一行 `LinearLayout` 里塞一个 `themedInput` + 一个 `NativeUi.button("搜索")`：
     * - 输入框和按钮**各自带背景**，高度/圆角对不上，看起来是两个控件并排，不是一条搜索栏；
     * - 没有放大镜、没有清除按钮，清空只能长按删字；
     * - `title = ""` 时 `contentDescription` 为空，无障碍读屏读不出这是什么；
     * - 点「搜索」才有反馈，输入过程中看不出当前有没有过滤条件。
     *
     * ## 现在的结构（一条 46dp 的圆角槽）
     * ```
     * ┌────────────────────────────────────────────┐
     * │ (⌕)  [输入框 透明背景 …………………]  (✕)  │ 搜索 │
     * └────────────────────────────────────────────┘
     * ```
     * - 放大镜是**自绘**的（`SearchGlyphView`，圆环 + 手柄），不依赖 emoji 字体；
     * - 清除按钮只在有内容时出现，点一下清空并**立即重新搜索**；
     * - 右侧「搜索」是强调色文字按钮，与输入框同一条槽，不再单独一个胶囊；
     * - 聚焦时整条槽的描边换成强调色（`focusRing`），视觉上是一个整体；
     * - 回车（IME_ACTION_SEARCH）与点「搜索」等价；
     * - `contentDescription` 回退顺序：`title` → `hint` → 「搜索」。
     */
    private fun searchBox(ctx: Context, node: UiNode.SearchBox, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            // 卡内内边距：上面 12dp 让输入框不贴卡片上沿，下面 10dp 与按钮行分开。
            setPadding(0, NativeUi.px(ctx, 12), 0, NativeUi.px(ctx, 10))
        }

        if (node.title.isNotBlank()) {
            wrap.addView(
                NativeUi.text(ctx, node.title, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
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
     * 「一行多个按钮」（2026-11-06 用户：保存和删除要两个按钮，添加也要做成按钮）。
     *
     * 渲染成：上段标题（可选）+ 下段横向排开的胶囊按钮。按钮样式复用档位胶囊
     * （强调色底），`danger` 的用红色 —— 删除不可逆，颜色必须区分开。
     */
    /** [UiNode.Action] 右侧那颗按钮（样式与 [buttonsRow] 里的按钮一致）。 */
    private fun actionButton(ctx: Context, label: String, danger: Boolean, onClick: () -> Unit): View {
        val fg = if (danger) XmarkTheme.danger(ctx) else UiTheme.primary(ctx)
        return NativeUi.text(ctx, label, XmarkTheme.FS_SM, NativeUi.Tone.ACCENT, true).apply {
            gravity = Gravity.CENTER
            setTextColor(fg)
            background = GradientDrawable().apply {
                cornerRadius = NativeUi.px(ctx, 10).toFloat()
                setColor(UiTheme.sheet(ctx))
                setStroke(NativeUi.px(ctx, 1).coerceAtLeast(1), UiTheme.withAlpha(fg, 200))
            }
            isClickable = true
            isFocusable = true
            setPadding(
                NativeUi.px(ctx, 14), NativeUi.px(ctx, 7),
                NativeUi.px(ctx, 14), NativeUi.px(ctx, 7),
            )
            setOnClickListener { runCatching { onClick() } }
        }
    }

    private fun buttonsRow(ctx: Context, node: UiNode.Buttons, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        if (node.title.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        }
        if (node.summary.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, NativeUi.px(ctx, 8), 0, 0)
        }
        for (item in node.items) {
            val fg = if (item.danger) XmarkTheme.danger(ctx) else UiTheme.primary(ctx)
            val btn = NativeUi.text(ctx, item.label, XmarkTheme.FS_SM, NativeUi.Tone.ACCENT, true).apply {
                gravity = Gravity.CENTER
                setTextColor(fg)
                // 2026-11-06 用户：「没有按钮边框只有文字」。
                // 之前 stroke 用的是 46/255 透明度的强调色，几乎看不见；改成实色 1.5dp 描边
                // + 卡片同色底，按钮边界才清晰。
                background = GradientDrawable().apply {
                    cornerRadius = NativeUi.px(ctx, 10).toFloat()
                    setColor(UiTheme.sheet(ctx))
                    setStroke(NativeUi.px(ctx, 1).coerceAtLeast(1), UiTheme.withAlpha(fg, 200))
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    runCatching { item.run() }
                    onChanged()
                }
            }
            // 2026-11-06 用户：「做成单独的方块按钮」。用 weight=1 + 固定高度，
            // 两个按钮各占一半、四角圆角、之间有间距 —— 视觉上就是并排的两块按钮，
            // 而不是可点的一整行条目。
            bar.addView(btn, LinearLayout.LayoutParams(0, NativeUi.px(ctx, 40), 1f).apply {
                marginEnd = NativeUi.px(ctx, 10)
            })
        }
        // 去掉最后一个按钮的右边距，避免整体偏左
        if (bar.childCount > 0) {
            (bar.getChildAt(bar.childCount - 1).layoutParams as? LinearLayout.LayoutParams)
                ?.let { it.marginEnd = 0; bar.getChildAt(bar.childCount - 1).layoutParams = it }
        }
        wrap.addView(bar)
        return wrap
    }

    /**
     * 缩略图行（2026-11-10）：左边一张 48dp 的图，右边标题/说明 + 按钮。
     *
     * 图片异步解码（http / data:），解码完成前先占位一块圆角灰底 ——
     * 否则列表会随着图片陆续到位不停跳动。
     */
    private fun thumbRow(ctx: Context, node: UiNode.Thumb, onChanged: () -> Unit): View {
        val py = UiTheme.dp(ctx, 10f * UiTheme.spacing()).toInt()
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        val top = NativeUi.row(ctx)
        // ★ 2026-11-14 用户：「评论背景缩略图和预览图小」——横条素材用宽扁框，
        //   48×48 的方框会把 972×162 的横图压成一个点。
        // ★★ 05:56 用户反复「还是太小」—— 不再只信 node.wide，
        //   只要 key 里带评论/卡片，也按横条渲染。
        // ★★★ 2026-12-06 用户：「头像挂件页显示的缩略图现在是一长条根本显示不全」——
        //   **根因是这里第 4 个条件 `url.startsWith("data:image")`**：
        //   头像挂件 / 皮肤 / 表情的缩略图都是 `ensureLocalThumb` 生成的 data URL，
        //   一律被当成横条压进 176×29 的框里（方图裁成一条，当然看不清）。
        //   data URL ≠ 横条，横条与否只该由 `wide` 或分类 key 决定 —— 删掉那条判据。
        //   评论背景 / 动态卡片的 key 里本来就带 `comment` / `:card`，不受影响。
        val wideNow = node.wide ||
            node.key.contains("comment") ||
            node.key.contains(":card")
        // ★★★ 2026-12-07 用户：「缩略图变成长条了缩略图都显示不全」——
        //   **根因**：宽条框只有 176×29（约 6:1），而 `ensureLocalThumb` 输出的缩略图
        //   是 160×90（16:9）或 96×96 方图，再叠加 CENTER_CROP ⇒ 上下被裁掉，
        //   只剩中间一条，图案当然显示不全。
        //   现在：宽条框按 16:9 给足高度（176×99），并改用 FIT_CENTER
        //   —— 任何比例的图都**完整装入**，绝不裁切。
        // ★★★ 2026-12-08 用户：「评论背景缩略图还是太宽了」——
        //   直接**对齐头像挂件那一行**：方框 48×48，`FIT_CENTER` 完整装入。
        //   评论背景是 6:1 横条，装进方框后是居中一条（完整、不裁），
        //   行高与挂件页完全一致，不再顶宽列表。
        val size = NativeUi.px(ctx, 48)
        val sizeH = NativeUi.px(ctx, 48)
        val thumb = android.widget.ImageView(ctx).apply {
            scaleType = if (wideNow) {
                android.widget.ImageView.ScaleType.FIT_CENTER
            } else {
                android.widget.ImageView.ScaleType.CENTER_CROP
            }
            background = GradientDrawable().apply {
                cornerRadius = NativeUi.px(ctx, 8).toFloat()
                setColor(UiTheme.blend(UiTheme.container(ctx), UiTheme.text(ctx), .10f))
            }
            clipToOutline = true
            contentDescription = node.title
        }
        top.addView(thumb, LinearLayout.LayoutParams(size, sizeH))
        // 2026-12-05 用户：「缩略图可点开显示全图」
        if (node.preview != null) {
            thumb.isClickable = true
            thumb.isFocusable = true
            thumb.setOnClickListener { runCatching { node.preview.invoke() } }
        }
        val texts = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(NativeUi.px(ctx, 12), 0, 0, 0)
        }
        texts.addView(NativeUi.text(ctx, node.title, XmarkTheme.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, XmarkTheme.FS_XS, NativeUi.Tone.MUTED))
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // ★ 2026-12-05 用户：「应用和保存按钮移到右边，不要放在缩略图下面」
        //   + 「按钮小了点，而且要放一行，不要放两行」
        if (node.items.isNotEmpty()) {
            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(NativeUi.px(ctx, 8), 0, 0, 0)
            }
            for (item in node.items) {
                val fg = if (item.danger) XmarkTheme.danger(ctx) else UiTheme.primary(ctx)
                val btn = NativeUi.text(ctx, item.label, XmarkTheme.FS_SM, NativeUi.Tone.ACCENT, true).apply {
                    gravity = Gravity.CENTER
                    setTextColor(fg)
                    isClickable = true
                    isFocusable = true
                    setPadding(NativeUi.px(ctx, 12), NativeUi.px(ctx, 7),
                        NativeUi.px(ctx, 12), NativeUi.px(ctx, 7))
                    background = GradientDrawable().apply {
                        cornerRadius = NativeUi.px(ctx, 10).toFloat()
                        setColor(UiTheme.withAlpha(fg, if (UiTheme.isDark(ctx)) 26 else 18))
                    }
                    setOnClickListener {
                        runCatching { item.run() }
                        onChanged()
                    }
                }
                actions.addView(btn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { if (actions.childCount > 0) marginStart = NativeUi.px(ctx, 6) })
            }
            top.addView(actions, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }
        wrap.addView(top)
        loadThumbInto(thumb, node.url)
        return wrap
    }

    /** 异步把 [url] 解成缩略图填进 [view]（http(s) / data:；失败就留占位底色）。 */
    /**
     * 取缩略图字节（2026-11-12）。
     *
     * 带 UA + Referer，和「保存到相册」那条链路一致 —— 裸 `openStream()` 会被
     * `i0.hdslb.com` 的部分路径拒掉（表现为「有的缩略图不显示」）。
     */
    private fun fetchThumbBytes(url: String): ByteArray {
        fun once(u: String): ByteArray? = runCatching {
            val conn = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                setRequestProperty("Referer", "https://www.bilibili.com/")
            }
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

        once(url)?.let { return it }
        if (url.startsWith("http://")) once("https://" + url.removePrefix("http://"))?.let { return it }
        return ByteArray(0)
    }

    /**
     * 缩略图加载线程池。
     *
     * ★ 2026-12-04：原来每张图 `Thread{}.start()` —— 列表 30 张图就是 30 个线程，
     * 每个还带 8 秒网络超时；快速翻页时会堆出上百个线程。
     * 改成 4 线程的有界池：超出的排队，不无限开线程。
     */
    private val thumbPool = java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
        Thread(r, "bilipnp-thumb").apply { isDaemon = true }
    }

    /**
     * `ImageView` → 最近一次请求的 url。
     *
     * 用 `WeakHashMap` 而不是 `View.setTag(int, …)`：后者要求 key 是**资源 id**
     * （任意 int 会抛 `IllegalArgumentException`），而普通 `setTag(Object)` 会与
     * 其它渲染逻辑抢同一个槽位。
     */
    private val thumbWanted = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<android.widget.ImageView, String>(),
    )

    private fun loadThumbInto(view: android.widget.ImageView, url: String) {
        if (url.isBlank()) return
        thumbWanted[view] = url
        thumbPool.execute {
            val bmp = runCatching {
                val bytes: ByteArray = if (url.startsWith("data:")) {
                    val b64 = url.substringAfter(',', "")
                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                } else if (url.startsWith("file://")) {
                    // 2026-11-12：「当前启动图」用的是 file://…/splash/image.img ——
                    //   之前只认 data:/http，file:// 直接解不出来，预览就空着。
                    runCatching { java.io.File(url.removePrefix("file://")).readBytes() }
                        .getOrDefault(ByteArray(0))
                } else {
                    // ★ 2026-11-12 用户：「收藏集卡片有些缩略图没显示，但保存下来是正常的」——
                    //   这里是裸 `URL.openStream()`，没有 UA / Referer，`i0.hdslb.com` 对部分
                    //   路径（如 `/bfs/garb/open/…`）会直接拒；保存那条链路带了头，所以正常。
                    //   现在按保存同样的头去取，http 失败再试一次 https。
                    fetchThumbBytes(url)
                }
                // 缩略图不需要原图分辨率：先按 bounds 取样再解，省内存也省时间
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                val target = 144
                while (bounds.outWidth / sample > target * 2 || bounds.outHeight / sample > target * 2) {
                    sample *= 2
                }
                val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }.getOrNull()
            if (bmp != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    // ★ 只回写**仍然属于这次请求**的 ImageView：列表复用后，
                    //   慢请求不能覆盖已经换成新 url 的格子。
                    if (thumbWanted[view] == url) {
                        runCatching { view.setImageBitmap(bmp) }
                    }
                }
            }
        }
    }

    /** 档位胶囊：`.touch-btn.active` 的效果（强调色 12% 底 + 强调色文字）。 */
    private fun chip(ctx: Context, value: String): TextView =
        NativeUi.text(ctx, value, XmarkTheme.FS_XS, NativeUi.Tone.ACCENT, true).apply {
            maxWidth = NativeUi.px(ctx, 140)
            gravity = Gravity.CENTER
            setPadding(NativeUi.px(ctx, 10), NativeUi.px(ctx, 5), NativeUi.px(ctx, 10), NativeUi.px(ctx, 5))
            background = UiTheme.pill(ctx,
                UiTheme.secondaryContainer(ctx), UiTheme.withAlpha(UiTheme.primary(ctx), 52))
        }

    /** 手绘右箭头，颜色跟随文字弱色。 */
    private class ChevronView(ctx: Context) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = UiTheme.dp(context, 1.8f)
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            color = UiTheme.withAlpha(UiTheme.textDim(context), 150)
        }
        private val path = android.graphics.Path()

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            path.reset()
            path.moveTo(w * 0.30f, h * 0.22f)
            path.lineTo(w * 0.72f, h * 0.50f)
            path.lineTo(w * 0.30f, h * 0.78f)
            canvas.drawPath(path, paint)
        }
    }
}
