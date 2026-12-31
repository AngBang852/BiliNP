package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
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
        searchOpen: Boolean = false,
        onSearchClose: () -> Unit = {},
        onSearchBar: ((View) -> Unit)? = null,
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
            // 不校正就会出现「上面宽、下面窄」的错位。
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
        if (rootFeature && search != null && searchOpen) {
            FeatureOverview.searchHeader(column, list, initialQuery, search, onSearchClose, onSearchBar ?: {}) { hit, q, dismiss ->
                // ShellView publishes navigation actions, not writable snapshots of distant preferences.
                if (hit is UiNode.Action) row(ctx, hit.title, hit.summary, chevron(ctx), highlight = q) {
                    dismiss(); hit.run()
                } else item(ctx, hit, false, onNav, onChanged)
            }
        } else column.addView(list)

        val batch = ArrayList<UiNode>()
        var section: UiNode.Section? = null
        /** 当前这一批来自「空标题分组」。是否真的并成一张卡见 flush() 里的 joined。 */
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
            // 空标题 = 这一页不要分组小标题。
            // ★ 2026-12-24：只有 MIUIX 风格把空标题分组的行并成一张卡（行间分隔线）；
            //   Material 风格恢复原来的「每行一张独立圆角卡片 + 2dp 间距」——
            //   19eedcd（2026-12-12）把 joined 无条件打开后，Material 功能页整页变成一整块，
            //   用户反馈「原来都是分开的」。FeatureOverview.segments 在 mi=false 且 joined=false
            //   时本来就会给每行收角、加 topMargin，这里只负责按风格门控。
            FeatureOverview.segments(
                sink, batch,
                toupperTop = hasPinned && sink === list,
                toupperBottom = hasPinned && sink === fixedBar,
                // 固定区内部不许有接缝/分隔线：搜索框、按钮行、统计、翻页条是**一整块**工具区
                flatInner = hasPinned && sink === fixedBar,
                // 空标题分组：MIUIX 并成一张卡；Material 保持独立行卡片
                joined = flatGroup && UiTheme.isMiuix(ctx),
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
                    // 留在卡里：切卡会让「搜索框 / 列表」裂成两张，合成一张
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
                is UiNode.Text -> UiRendererText.textRow(ctx, node, onChanged)
                is UiNode.TextArea -> UiRendererText.textAreaRow(ctx, node, onChanged)
                is UiNode.Range -> UiRendererText.rangeRow(ctx, node, onChanged)
                is UiNode.Slider -> UiRendererText.sliderRow(ctx, node, onChanged)
                is UiNode.Color -> UiRendererText.colorRow(ctx, node, onChanged)
                is UiNode.SubtitlePreview -> UiRendererSearch.subtitlePreview(ctx, node)
                is UiNode.CheckList -> UiRendererChoice.checkList(ctx, node, onChanged)
                is UiNode.Radio -> UiRendererChoice.radioGroup(ctx, node, onChanged)
                is UiNode.SearchBox -> UiRendererSearch.searchBox(ctx, node, onChanged)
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
                            menu.showOptions(b, "settings", items, expandFromAnchor = true)
                        }
                        NativeUi.addEqual(this,b)
                    }
                }
                is UiNode.Buttons -> UiRendererChoice.buttonsRow(ctx, node, onChanged)
                is UiNode.Thumb -> UiRendererChoice.thumbRow(ctx, node, onChanged)
                is UiNode.Info -> row(ctx, node.title, node.summary, null,
                    clickable = false, onClick = {})
                    // 标题/正文在左、按钮在右
                is UiNode.ActionRow -> row(
                    ctx, node.title, node.summary,
                    UiRendererChoice.actionButton(ctx, node.actionLabel, node.danger) { node.run(); onChanged() },
                ) { node.run(); onChanged() }
                is UiNode.Note -> NativeUi.note(ctx, node.title)
                // 标题为空 = 这一页不要分组小标题（2026-12-12 和大标题重复，没必要）
                is UiNode.Section -> if (node.title.isBlank()) View(ctx) else FeatureOverview.section(ctx, node.title)
                // 下拉刷新不是一行（`render` 已用它改造 ScrollView），落到这里说明有人单独渲染它
                is UiNode.PullRefresh -> View(ctx)
                is UiNode.Pinned -> View(ctx)
                is UiNode.Pager -> UiRendererChoice.pagerRow(ctx, node)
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
            if (danger) setTextColor(UiTokens.danger(ctx))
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

    private fun chevron(ctx: Context): View = ChevronView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(NativeUi.px(ctx, 10), NativeUi.px(ctx, 16))
    }


    private fun chip(ctx: Context, value: String): TextView =
        NativeUi.text(ctx, value, UiTokens.FS_XS, NativeUi.Tone.ACCENT, true).apply {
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
