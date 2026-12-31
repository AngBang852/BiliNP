package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * UiRenderer · 选择 / 列表类行（2026-12-31 按节点家族拆出，无状态纯函数）。
 *
 * radioGroup / checkList / pagerRow / buttonsRow / thumbRow / actionButton +
 * DotView / PagerArrowView / checkControl / 缩略图线程池与 loadThumbInto。
 * 入口仍是 [UiRenderer.item] 的 when 分派；chevron() 复用这里的 PagerArrowView。
 */
internal object UiRendererChoice {

    fun radioGroup(ctx: Context, node: UiNode.Radio, onChanged: () -> Unit): View {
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
            texts.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
            if (node.summary.isNotBlank()) {
                texts.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED)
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
            line.addView(NativeUi.text(ctx, label, UiTokens.FS_XS),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // 尾随按钮。
            // 只执行按钮动作、不改变选中态 —— 选中仍然只能靠点整行 / 点圆点。
            val tail = runCatching { node.optionAction?.invoke(value) }.getOrNull()
            if (tail != null) {
                val fg = if (tail.danger) UiTokens.danger(ctx) else UiTheme.primary(ctx)
                val btn = NativeUi.text(ctx, tail.label, UiTokens.FS_XS, NativeUi.Tone.ACCENT, true).apply {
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
     * 2026-10-28 ① 「不要开关勾选上就生效」；② 「点开才是勾选项」
     * 入口行由 `UiNode.CheckList` 之外的 Nav 负责（这里只渲染子页本体）。
     */
    fun checkList(ctx: Context, node: UiNode.CheckList, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        if (node.summary.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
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
            wrap.addView(NativeUi.text(ctx, node.emptyText, UiTokens.FS_XS, NativeUi.Tone.MUTED))
            return wrap
        }
        val picked = LinkedHashSet(items.filter { it.second }.map { it.first })
        // 2026-11-08：项数 ≤ 3 一律并排一行。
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
                    NativeUi.text(ctx, title, UiTokens.FS_XS),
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
            // ★ 2026-11-28 禁用项（如「设置」）只显示、不可勾 —— 灰字 + 关闭的勾选框。
            line.addView(
                NativeUi.text(ctx, title, UiTokens.FS_XS, if (locked) NativeUi.Tone.MUTED else NativeUi.Tone.MAIN),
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
                // checkbox 点击后整页 render()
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
     * 箭头 `›`（`font-size:18px; opacity:.6`）。
     *
     * 用自绘 View 而不是 `TextView("›")`：`›`（U+203A）在部分 ROM 字体里缺失会显示方框，
     * 上一版就是因为硬编码字符踩了这个坑（源码里还留着乱码）。
     */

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
    fun pagerRow(ctx: Context, node: UiNode.Pager): View {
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
    class PagerArrowView(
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

    fun actionButton(ctx: Context, label: String, danger: Boolean, onClick: () -> Unit): View {
        val fg = if (danger) UiTokens.danger(ctx) else UiTheme.primary(ctx)
        return NativeUi.text(ctx, label, UiTokens.FS_SM, NativeUi.Tone.ACCENT, true).apply {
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

    fun buttonsRow(ctx: Context, node: UiNode.Buttons, onChanged: () -> Unit): View {
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val py = UiTheme.dp(ctx, 11f * UiTheme.spacing()).toInt()
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        if (node.title.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        }
        if (node.summary.isNotBlank()) {
            wrap.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED).apply {
                setPadding(0, NativeUi.px(ctx, 4), 0, 0)
            })
        }
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, NativeUi.px(ctx, 8), 0, 0)
        }
        for (item in node.items) {
            val fg = if (item.danger) UiTokens.danger(ctx) else UiTheme.primary(ctx)
            val btn = NativeUi.text(ctx, item.label, UiTokens.FS_SM, NativeUi.Tone.ACCENT, true).apply {
                gravity = Gravity.CENTER
                setTextColor(fg)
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
            // 用 weight=1 + 固定高度，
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
    fun thumbRow(ctx: Context, node: UiNode.Thumb, onChanged: () -> Unit): View {
        val py = UiTheme.dp(ctx, 10f * UiTheme.spacing()).toInt()
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(NativeUi.px(ctx, 2), py, NativeUi.px(ctx, 2), py)
        }
        val top = NativeUi.row(ctx)
        // 横条素材用宽扁框，
        //   48×48 的方框会把 972×162 的横图压成一个点。
        // ★★ 05:56 用户反复「还是太小」—— 不再只信 node.wide，
        //   只要 key 里带评论/卡片，也按横条渲染。
        //   **根因是这里第 4 个条件 `url.startsWith("data:image")`**：
        //   头像挂件 / 皮肤 / 表情的缩略图都是 `ensureLocalThumb` 生成的 data URL，
        //   一律被当成横条压进 176×29 的框里（方图裁成一条，当然看不清）。
        //   data URL ≠ 横条，横条与否只该由 `wide` 或分类 key 决定 —— 删掉那条判据。
        //   评论背景 / 动态卡片的 key 里本来就带 `comment` / `:card`，不受影响。
        val wideNow = node.wide ||
            node.key.contains("comment") ||
            node.key.contains(":card")
        //   **根因**：宽条框只有 176×29（约 6:1），而 `ensureLocalThumb` 输出的缩略图
        //   是 160×90（16:9）或 96×96 方图，再叠加 CENTER_CROP ⇒ 上下被裁掉，
        //   只剩中间一条，图案当然显示不全。
        //   现在：宽条框按 16:9 给足高度（176×99），并改用 FIT_CENTER
        //   —— 任何比例的图都**完整装入**，绝不裁切。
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
        texts.addView(NativeUi.text(ctx, node.title, UiTokens.FS_SM))
        if (node.summary.isNotBlank()) {
            texts.addView(NativeUi.text(ctx, node.summary, UiTokens.FS_XS, NativeUi.Tone.MUTED))
        }
        top.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        //   + 「按钮小了点，而且要放一行，不要放两行」
        if (node.items.isNotEmpty()) {
            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(NativeUi.px(ctx, 8), 0, 0, 0)
            }
            for (item in node.items) {
                val fg = if (item.danger) UiTokens.danger(ctx) else UiTheme.primary(ctx)
                val btn = NativeUi.text(ctx, item.label, UiTokens.FS_SM, NativeUi.Tone.ACCENT, true).apply {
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
}
