package com.bilipnp.app.feature.roam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * **本地表情悬浮面板**（2026-11-11 用户：
 * 「本地表情入口改成长按官方的表情按钮弹出悬浮面板（输入框旁边和里边，就评论区和私信
 *   两个地方用得到），面板和官方面板类似下面一排为设置（进去显示加入表情列表的各个表情，
 *   可以选择移除和排序）、最近使用的表情、各个表情包缩略图，上面为点设置、最近使用的表情、
 *   各个表情的显示面板。」）。
 *
 * 结构完全照官方面板来：
 * ```
 * ┌──────────────────────────────┐
 * │  上面：当前 tab 的内容面板      │  ← 设置 / 最近使用 / 某个表情包
 * ├──────────────────────────────┤
 * │  下面：一排 tab                │  ← [设置][最近][包1][包2]…
 * └──────────────────────────────┘
 * ```
 *
 * - **设置**：列出「本地表情库」里的每条表情，可以**上移 / 下移 / 移除**；
 * - **最近使用**：点过的表情（最多 [LocalEmotes] 的 MAX_RECENT 条）；
 * - **表情包**：按 `pack`（装扮名）分组，每组一页缩略图。
 *
 * 点某个表情 = 存进相册 + 记入「最近使用」（宿主输入框发的是图片，不是表情包 id，
 * 所以这条路绕开了服务端「是否拥有该表情包」的校验）。
 */
internal object LocalEmotePanel {

    private const val TAG = "roam"

    /** 内容区高度（dp）。 */
    private const val CONTENT_DP = 232
    /** 底部 tab 条高度（dp）。 */
    private const val TABS_DP = 56
    /**
     * 网格列数与格子宽度（2026-11-12 用户：「一行可以放 7 个，按实际屏宽决定」，
     * 之后又提「显示的大小太小了点」）。
     *
     * 现在按 **62dp 最小格宽** 算列数：411dp 可用宽 → 391/62 = 6.3 → **6 列**，
     * 每格约 65dp（图本身 57dp）。之前用 48dp 算出 8 列，每格只剩 49dp、图 37dp，确实太小。
     */
    private fun gridMetrics(ctx: Context): Pair<Int, Int> {
        val dm = ctx.resources.displayMetrics
        val usable = (dm.widthPixels / dm.density) - 20f   // 面板 6×2 + 网格 4×2
        val columns = (usable / MIN_CELL_DP).toInt().coerceIn(4, 9)
        val cellDp = usable / columns
        return columns.toInt() to (cellDp * dm.density + 0.5f).toInt()
    }

    /** 单格最小宽度（dp）—— 太小图就看不清。 */
    private const val MIN_CELL_DP = 62f
    /** 格子边长（dp）。 */
    private const val CELL_DP = 56

    /** 面板根 View + 承载它的 WindowManager（系统悬浮窗，层级高于评论区 PopupWindow）。 */
    private var panelRoot: View? = null
    private var panelWm: android.view.WindowManager? = null

    /** 全屏透明遮罩：点面板以外的任何地方关闭。 */
    private var maskView: View? = null

    /** 弹出面板的宿主 Activity（由 [EmoteFloatButton] 直接传入，不靠 Context 链推断）。 */
    @Volatile
    private var hostActivity: android.app.Activity? = null

    /** 在 [anchor] 下方弹出面板。已在显示就先收起来（再长按 = 关闭）。 */
    fun toggle(
        anchor: View,
        ax: Int = -1,
        ay: Int = -1,
        aw: Int = -1,
        act: android.app.Activity? = null,
    ) {
        if (panelRoot != null) {
            dismiss()
            return
        }
        hostActivity = act
        show(anchor, ax, ay, aw)
    }

    fun dismiss() {
        val panel = panelRoot
        val mask = maskView
        val wm = panelWm
        panelRoot = null
        maskView = null
        panelWm = null
        if (panel != null && wm != null) {
            // 回收：缩回按钮位置（和展开对称，不淡出）
            panel.animate().scaleX(0.12f).scaleY(0.12f).setDuration(160)
                .withEndAction {
                    runCatching { wm.removeView(panel) }
                    runCatching { if (mask != null) wm.removeView(mask) }
                }
                .start()
        } else {
            runCatching { if (mask != null) wm?.removeView(mask) }
        }
    }

    /**
     * **对话气泡背景**（2026-12-09 用户：「菜单做成人物对话框的不规则样式，尖角指向按钮」）。
     *
     * 圆角矩形 + 一个三角形尖角；尖角水平位置由 [tailX] 指定（相对面板左边），
     * [tailUp] = true 时尖角在顶部（面板在按钮下方），否则在底部。
     */
    private class BubbleDrawable(
        private val fill: Int,
        private val radius: Float,
        private val tailX: Float,
        private val tailUp: Boolean,
        private val tailW: Float,
        private val tailH: Float,
    ) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = fill
            style = android.graphics.Paint.Style.FILL
        }
        private val path = android.graphics.Path()

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val bodyTop = if (tailUp) tailH else 0f
            val bodyBottom = if (tailUp) h else h - tailH
            val tx = tailX.coerceIn(radius + tailW / 2, w - radius - tailW / 2)
            val r = radius.coerceAtMost((bodyBottom - bodyTop) / 2f).coerceAtMost(w / 2f)
            // ★ 2026-12-09 用户：「尖角要和菜单画成一体，不要拼接」——
            //   整条轮廓**一次成形**：圆角用 arcTo、尖角在轮廓里直接凸出，
            //   不再「矩形 + 三角」两段拼接（那样怎么调都有接缝）。
            path.reset()
            path.moveTo(r, bodyTop)
            if (tailUp) {
                path.lineTo(tx - tailW / 2, bodyTop)
                path.lineTo(tx, bodyTop - tailH)
                path.lineTo(tx + tailW / 2, bodyTop)
            }
            path.lineTo(w - r, bodyTop)
            path.arcTo(
                android.graphics.RectF(w - 2 * r, bodyTop, w, bodyTop + 2 * r),
                -90f, 90f, false,
            )
            path.lineTo(w, bodyBottom - r)
            path.arcTo(
                android.graphics.RectF(w - 2 * r, bodyBottom - 2 * r, w, bodyBottom),
                0f, 90f, false,
            )
            if (!tailUp) {
                path.lineTo(tx + tailW / 2, bodyBottom)
                path.lineTo(tx, bodyBottom + tailH)
                path.lineTo(tx - tailW / 2, bodyBottom)
            }
            path.lineTo(r, bodyBottom)
            path.arcTo(
                android.graphics.RectF(0f, bodyBottom - 2 * r, 2 * r, bodyBottom),
                90f, 90f, false,
            )
            path.lineTo(0f, bodyTop + r)
            path.arcTo(
                android.graphics.RectF(0f, bodyTop, 2 * r, bodyTop + 2 * r),
                180f, 90f, false,
            )
            path.close()
            canvas.drawPath(path, paint)
        }

        override fun setAlpha(alpha: Int) {
            // ★ 2026-12-09：View 在动画/attach 过程中会调 `setAlpha(0)`，
            //   导致背景整块透明（真机现象：面板只有表情、没有底色）⇒ 固定不透明。
            paint.alpha = 255
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    private fun show(anchor: View, ax: Int, ay: Int, aw: Int) {
        val ctx = anchor.context ?: return
        // ★ 2026-12-08 用户：面板要**从按钮位置展开**、下方不够就向上弹、点外部关闭。
        val canOverlay = runCatching {
            android.provider.Settings.canDrawOverlays(ctx)
        }.getOrDefault(false)
        if (!canOverlay) {
            Logger.w(TAG, "emote panel: no overlay permission")
            return
        }
        val wm = runCatching {
            ctx.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        }.getOrNull() ?: return
        val dm = ctx.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val margin = dp(ctx, 12).toInt()

        // 先建面板并**填内容**再测量 —— 否则测到的是空壳高度（0），
        // 位置计算会退化成「贴屏幕顶部」。
        val panel = buildRoot(ctx)
        // ★ 2026-12-09 用户：240dp 太窄、表情显示不全 —— 放宽到 340dp（约 82% 屏宽）。
        val panelW = (screenW - margin * 2).coerceAtMost(dp(ctx, 340).toInt())
        render(ctx, panel)
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(panelW, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val panelH = panel.measuredHeight.coerceAtLeast(dp(ctx, 120).toInt())

        // ★ 2026-12-09 修复：悬浮窗里的 `getLocationOnScreen` 真机返回 (0,0)
        //   （没有父容器、mAttachInfo 的窗口坐标不可靠）⇒ 由调用方直接传按钮的
        //   窗口坐标与尺寸（`EmoteFloatButton` 的 `WindowManager.LayoutParams.x/y`）。
        val loc = IntArray(2)
        if (ax >= 0 && ay >= 0) {
            loc[0] = ax
            loc[1] = ay
        } else {
            anchor.getLocationOnScreen(loc)
        }
        val aW = if (aw > 0) aw else anchor.width.coerceAtLeast(1)
        val aH = if (aw > 0) aw else anchor.height.coerceAtLeast(1)
        val anchorCx = loc[0] + aW / 2
        val anchorCy = loc[1] + aH / 2
        val anchorBottom = loc[1] + aH
        Logger.i(
            TAG,
            "emote panel: anchor loc=" + loc[0] + "," + loc[1] + " size=" + aW + "x" + aH +
                " panel=" + panelW + "x" + panelH,
        )
        val spaceBelow = screenH - anchorBottom
        val below = spaceBelow >= panelH + margin
        // ★ 2026-12-09 用户：「菜单和按钮融为一体，按钮在哪菜单就从哪弹出」——
        //   面板**紧贴按钮边缘**（不再留间距），缩放原点直接落在按钮中心。
        // ★ 2026-12-09 用户：「尖角不要和按钮重合」——尖角顶点和按钮边缘留 6dp 间距
        val tailH = dp(ctx, 10).toInt()
        val gap = dp(ctx, 6).toInt()
        val y = if (below) {
            anchorBottom + gap
        } else {
            (loc[1] - panelH - gap).coerceAtLeast(margin)
        }
        val anchorRight = loc[0] + aW
        // 右边缘对齐按钮右边缘（按钮在屏幕右侧时，面板从按钮位置向左下展开）
        val x = (anchorRight - panelW).coerceIn(margin, screenW - panelW - margin)

        // 对话气泡背景：圆角矩形 + 指向按钮的尖角
        panel.background = BubbleDrawable(
            0xF21C1C1E.toInt(),
            dp(ctx, 16).toFloat(),
            (anchorCx - x).toFloat(),
            below,
            dp(ctx, 18).toFloat(),
            tailH.toFloat(),
        )

        val type = if (android.os.Build.VERSION.SDK_INT >= 26) {
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            android.view.WindowManager.LayoutParams.TYPE_PHONE
        }
        // ★ 2026-12-09：面板窗口需要 `FLAG_NOT_TOUCH_MODAL`，否则即使可见也收不到触摸
        //   （遮罩窗口和面板同层级，触摸会被遮罩吃掉）。
        val flags = android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        // 遮罩：点面板外任何地方 = 关闭
        val mask = View(ctx).apply {
            setBackgroundColor(0x33000000)
            setOnClickListener { dismiss() }
        }
        val maskParams = android.view.WindowManager.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            type,
            flags,
            android.graphics.PixelFormat.TRANSLUCENT,
        )
        runCatching { wm.addView(mask, maskParams) }
            .onFailure {
                Logger.w(TAG, "emote panel mask failed: ${it.javaClass.simpleName}")
                return
            }

        val panelParams = android.view.WindowManager.LayoutParams(
            panelW,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            type,
            flags,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
        runCatching { wm.addView(panel, panelParams) }
            .onFailure {
                Logger.w(TAG, "emote panel show failed: ${it.javaClass.simpleName}")
                runCatching { wm.removeView(mask) }
                return
            }
        panelRoot = panel
        panelWm = wm
        maskView = mask
        render(ctx, panel)

        // ★ 2026-12-09 修复：`addView` 之后 View 还没完成布局，直接 animate 不生效，
        //   面板会停在 scale=0.12（几乎看不见）⇒ post 到下一帧再启动动画。
        panel.pivotX = (anchorCx - x).toFloat()
        panel.pivotY = (anchorCy - y).toFloat()
        panel.scaleX = 0.12f
        panel.scaleY = 0.12f
        panel.post {
            panel.animate().scaleX(1f).scaleY(1f).setDuration(200).start()
        }
    }

    // ---- 骨架 ---------------------------------------------------------------

    private class Holder(
        val content: FrameLayout,
        val tabs: LinearLayout,
    )

    private fun buildRoot(ctx: Context): View {
        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        // ★ 2026-12-09：背景改由 `BubbleDrawable` 画在**面板根 View** 上
        //   （带指向按钮的尖角），这里不再设 `column.background`，否则会把气泡盖掉。
        column.setPadding(dp(ctx, 6), dp(ctx, 14), dp(ctx, 6), dp(ctx, 10))

        val content = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, CONTENT_DP),
            )
        }
        val tabScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, TABS_DP),
            )
        }
        val tabs = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabScroll.addView(tabs)
        column.addView(content)
        column.addView(tabScroll)
        column.tag = Holder(content, tabs)
        return column
    }

    /** 当前选中的 tab：`"settings"` / `"recent"` / `"pack:<名字>"`。 */
    private var selected: String = "recent"

    private fun render(ctx: Context, root: View) {
        val holder = root.tag as? Holder ?: return
        // ★ 2026-12-08 用户：「拖动顺序后实际下面的表情包顺序没有跟着变化」——
        //   根因：这里原本把「已应用」那套强制排到第一个，把用户拖出来的顺序覆盖了。
        //   现在**完全按存储顺序**（`LocalEmotes.reorderPacks` 写进去的顺序）。
        val packs = LocalEmotes.packs()
        // 选中的包已经不在了 → 回落到「最近使用」
        if (selected.startsWith("pack:") && packs.none { it.first == selected.removePrefix("pack:") }) {
            selected = "recent"
        }
        renderTabs(ctx, holder.tabs, packs)
        renderContent(ctx, holder.content, packs)
    }

    private fun renderTabs(
        ctx: Context,
        tabs: LinearLayout,
        packs: List<Pair<String, List<LocalEmotes.Item>>>,
    ) {
        tabs.removeAllViews()
        tabs.addView(textTab(ctx, "设置", selected == "settings") { selected = "settings"; rerender(ctx) })
        tabs.addView(textTab(ctx, "最近", selected == "recent") { selected = "recent"; rerender(ctx) })
        for ((pack, items) in packs) {
            val key = "pack:$pack"
            val cell = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 48), dp(ctx, 48))
                    .apply { marginEnd = dp(ctx, 8) }
                background = tabBackground(ctx, selected == key)
                setOnClickListener { selected = key; rerender(ctx) }
            }
            val iv = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                ).apply { setMargins(dp(ctx, 9), dp(ctx, 9), dp(ctx, 9), dp(ctx, 9)) }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            cell.addView(iv)
            items.firstOrNull()?.let { EmoteImages.load(iv, it.url) }
            tabs.addView(cell)
        }
    }

    private fun rerender(ctx: Context) {
        panelRoot?.let { render(ctx, it) }
    }

    private fun renderContent(
        ctx: Context,
        content: FrameLayout,
        packs: List<Pair<String, List<LocalEmotes.Item>>>,
    ) {
        content.removeAllViews()
        when {
            selected == "settings" -> content.addView(settingsPage(ctx))
            selected == "recent" -> {
                val recent = LocalEmotes.recentItems()
                // 2026-11-12 用户：「表情列表不要文字提示」⇒ 空就留白，不写引导文案
                if (recent.isNotEmpty()) content.addView(grid(ctx, recent))
            }
            selected.startsWith("pack:") -> {
                val name = selected.removePrefix("pack:")
                val items = packs.firstOrNull { it.first == name }?.second ?: emptyList()
                if (items.isNotEmpty()) content.addView(grid(ctx, items))
            }
        }
    }

    // ---- 设置页 -------------------------------------------------------------

    private fun settingsPage(ctx: Context): View {
        // ★ 2026-12-08 崩溃修复：`ItemTouchHelper.attachToRecyclerView` 会读
        //   `R.dimen.item_touch_helper_*`，而模块的 `res` 在宿主进程里 id 对不上
        //   （Resources$NotFoundException）。改回 LinearLayout + 自己实现拖动：
        //   条目 `translationY` 跟手、松手按位移交换并写回顺序。
        val scroll = ScrollView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(column)
        val packs = LocalEmotes.packs().toMutableList()
        if (packs.isEmpty()) return scroll
        for ((index, pair) in packs.withIndex()) {
            val pack = pair.first
            val items = pair.second
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 6), dp(ctx, 8), dp(ctx, 6), dp(ctx, 8))
            }
            val handle = TextView(ctx).apply {
                text = "≡"
                textSize = 18f
                setTextColor(0xFF8A8A8E.toInt())
                gravity = Gravity.CENTER
                setPadding(dp(ctx, 2), 0, dp(ctx, 10), 0)
            }
            val thumb = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 40), dp(ctx, 40))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            items.firstOrNull()?.let { EmoteImages.load(thumb, it.url) }
            val name = TextView(ctx).apply {
                text = pack + "（" + items.size + "）"
                setTextColor(0xFFEAEAEA.toInt())
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(ctx, 8) }
            }
            val remove = smallButton(ctx, "移除", danger = true) {
                LocalEmotes.removePack(pack)
                // ★ 2026-12-08 崩溃修复：点击时正在派发触摸事件，直接重建 View 树会让
                //   `FrameLayout.onMeasure` 读到 null 子 View（NPE）。延迟到下一帧。
                row.post { rerender(ctx) }
            }
            row.addView(handle)
            row.addView(thumb)
            row.addView(name)
            row.addView(remove)

            var downY = 0f
            var dragging = false
            handle.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downY = ev.rawY
                        dragging = false
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dy = ev.rawY - downY
                        if (!dragging && Math.abs(dy) > 16) dragging = true
                        if (dragging) {
                            row.translationY = dy
                            row.elevation = dp(ctx, 8).toFloat()
                            row.alpha = 0.9f
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL,
                    -> {
                        if (dragging) {
                            val rowH = row.height.coerceAtLeast(dp(ctx, 56))
                            val steps = Math.round((ev.rawY - downY) / rowH)
                            // ★ 2026-12-08 修复：用**当前**位置算目标，不能用循环时的旧 index
                            //   （拖动过一次后 packs 已经变了，旧 index 会错位）。
                            val curIndex = packs.indexOfFirst { it.first == pack }
                            if (curIndex >= 0) {
                                val target = (curIndex + steps).coerceIn(0, packs.size - 1)
                                if (target != curIndex) {
                                    val item = packs.removeAt(curIndex)
                                    packs.add(target, item)
                                    LocalEmotes.reorderPacks(packs.map { it.first })
                                    Logger.i(TAG, "emote panel: reorder -> " + packs.map { it.first })
                                }
                            }
                            // ★ 同上：触摸事件还在派发，延迟重建，否则 onMeasure 读 null 子 View。
                            row.post { rerender(ctx) }
                        }
                        dragging = false
                        true
                    }
                    else -> false
                }
            }
            column.addView(row)
        }
        return scroll
    }

    // ---- 网格 ---------------------------------------------------------------

    private fun grid(ctx: Context, items: List<LocalEmotes.Item>): View {
        val scroll = ScrollView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // 2026-11-12 用户：「表情数量多页面要能上下滑动」——显式开竖滑条 + 惯性滚动
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_ALWAYS
            isFillViewport = false
        }
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
        }
        var row: LinearLayout? = null
        val (columns, cellPx) = gridMetrics(ctx)
        for ((i, item) in items.withIndex()) {
            if (i % columns == 0) {
                row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                }
                column.addView(row)
            }
            val cell = FrameLayout(ctx).apply {
                // ★ 2026-11-12 用户：「从左往右挨着铺开，数量不够也不要空那么大」——
                //   之前每格 `weight=1` 平分整行，数量少时格子被拉得很宽。改成**固定边长**。
                // 宽度用 [cellPx]（可用宽度 ÷ 列数），保证 7 列正好铺满、右边不留空。
                layoutParams = LinearLayout.LayoutParams(cellPx, dp(ctx, CELL_DP))
                // ★ 2026-11-12 用户：「都有保存按钮我需要你做个这个保存？要么点击就什么都不做！」
                //   ⇒ 私信里点 = 直接发出去；不能发（评论/发送失败）就**什么都不做**。
                setOnClickListener {
                    LocalEmotes.markUsed(item.url)
                    val act = hostActivity ?: findActivity(ctx)
                    // ★ 2026-12-09：评论区 = 插进输入框图片列表（用户再点「发布」）；
                    //   私信 = 直接调宿主的发图方法发出去。
                    val inComment = act != null && EmoteCommentHelper.available()
                    Logger.i(
                        TAG,
                        "emote panel: click url=" + item.url.take(40) +
                            " act=" + (act?.javaClass?.simpleName ?: "null") +
                            " comment=" + inComment,
                    )
                    if (inComment) {
                        val ok = EmoteCommentHelper.insert(act, item)
                        toast(ctx, if (ok) "已插入输入框，点发布发送" else "插入失败")
                    } else if (act != null) {
                        Thread { EmoteSender.sendToDm(act, item) }.apply { isDaemon = true }.start()
                    } else {
                        // ★ 2026-12-09：9.21 评论区输入栏是 Compose，拿不到图片槽位
                        //   ⇒ 退化成「存相册」，用户用输入框旁的「+」自己选。
                        Thread {
                            val n = runCatching {
                                SkinAssets.saveImagesToGallery(
                                    ctx, "表情_" + item.name,
                                    listOf(item.name + ".png" to item.url),
                                )
                            }.getOrDefault(0)
                            toast(ctx, if (n > 0) "已存到相册，用输入框 + 选图发送" else "保存失败")
                        }.apply { isDaemon = true }.start()
                    }
                    rerender(ctx)
                }
            }
            val iv = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(cellPx, dp(ctx, CELL_DP))
                    .apply { gravity = Gravity.CENTER }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
            }
            EmoteImages.load(iv, item.url)
            cell.addView(iv)
            row?.addView(cell)
        }
        scroll.addView(column)
        return scroll
    }

    /** 从任意 Context 里找出承载面板的 Activity（发私信图片要用）。 */
    private fun findActivity(ctx: android.content.Context?): android.app.Activity? {
        var c = ctx
        var depth = 0
        while (c != null && depth < 8) {
            if (c is android.app.Activity) return c
            c = (c as? android.content.ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    private fun saveToGalleryUnused(ctx: Context, item: LocalEmotes.Item) {
        Thread {
            val n = runCatching {
                SkinAssets.saveImagesToGallery(
                    ctx, "表情_" + item.name,
                    listOf(item.name + ".png" to item.url),
                )
            }.getOrDefault(0)
            if (n > 0) toast(ctx, "已保存到相册：${item.name}")
            else toast(ctx, "保存失败（网络或权限）")
        }.apply { isDaemon = true }.start()
    }

    // ---- 小控件 -------------------------------------------------------------

    private fun textTab(
        ctx: Context,
        label: String,
        active: Boolean,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = 13f
        setTextColor(if (active) 0xFF00AEEC.toInt() else 0xFFB0B0B4.toInt())
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 40),
        ).apply { marginEnd = dp(ctx, 8) }.also { }
        setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0)
        background = tabBackground(ctx, active)
        setOnClickListener { onClick() }
    }

    private fun tabBackground(ctx: Context, active: Boolean): GradientDrawable =
        GradientDrawable().apply {
            setColor(if (active) 0x3300AEEC else 0x1AFFFFFF)
            cornerRadius = dp(ctx, 10).toFloat()
        }

    private fun smallButton(ctx: Context, label: String, danger: Boolean = false, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 12f
            setTextColor(if (danger) 0xFFFF6B6B.toInt() else 0xFFB0B0B4.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
            setOnClickListener { onClick() }
        }

    private fun emptyHint(ctx: Context, text: String): View =
        TextView(ctx).apply {
            this.text = text
            setTextColor(0xFF8A8A8E.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

    private fun toast(ctx: Context, msg: String) {
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    // ---- 图片加载 -----------------------------------------------------------

    /**
     * 极简网络图加载：内存 LruCache + 3 线程池。
     *
     * 面板里全是 56dp 的小格子，没必要引第三方库；失败就留空（不刷错误占位）。
     */
    private object EmoteImages {

        private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }

        private val pool = Executors.newFixedThreadPool(3) { r ->
            Thread(r, "bilinp-emote-img").apply { isDaemon = true }
        }

        private val main = android.os.Handler(android.os.Looper.getMainLooper())

        @SuppressLint("SetTextI18n")
        fun load(view: ImageView, url: String) {
            if (url.isBlank()) return
            cache.get(url)?.let {
                view.setImageBitmap(it)
                return
            }
            view.tag = url
            pool.execute {
                val bitmap = runCatching { fetch(url) }.getOrNull()
                if (bitmap != null) cache.put(url, bitmap)
                main.post {
                    if (view.tag == url && bitmap != null) view.setImageBitmap(bitmap)
                }
            }
        }

        private fun fetch(url: String): Bitmap? {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                setRequestProperty("Referer", "https://www.bilibili.com/")
            }
            return try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } finally {
                conn.disconnect()
            }
        }
    }
}