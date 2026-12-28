package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** The four actual tabs own clicks/focus/accessibility; one non-interactive optical View floats above them. */
internal class DockBar(private val ctx: Context, private val tabs: List<Tabs.Tab>, private val onPick: (Tabs.Tab) -> Unit) {
    private lateinit var host: TouchDock
    private lateinit var row: LinearLayout
    private lateinit var indicator: NativeDockOptics
    private var pageSource: java.lang.ref.WeakReference<View>? = null
    private var sampling: DockPageStrip? = null
    private var materialMode = "glass"
    /** Expressive 模式用自绘悬浮底栏（见 [ExpressiveDockView]）。 */
    private var expressiveDock: ExpressiveDockView? = null
    private fun expressiveMode() = StyleOptions.dockMode(ctx) == StyleOptions.EXPRESSIVE
    private var selected = tabs.first()
    private var appearanceKey = ""
    private var closed = false
    private var atlasPending = false
    private val atlasUpdate = Runnable { atlasPending = false; if (!closed) rebuildAtlas() }
    private fun px(v: Int) = NativeUi.px(ctx, v)
    private fun label(tab: Tabs.Tab) = if (tab == Tabs.Tab.HOME) "首页" else tab.label

    /**
     * 贴内容宽度：格数 × 76.8dp + 两端 16dp，与宿主面 [com.bilipnp.app.feature.roam.HostLiquidDockLayout]
     * railContentWidth 同口径；调用方用它和屏宽 84% 取 min，tab 少时壳就跟着变窄。
     */
    fun contentWidthPx(): Int = px((tabs.size * 76.8f + 16f).roundToInt())

    fun build(): View {
        host = TouchDock(ctx).apply {
            // Shape/elevation are confined to this navigation strip. Only the shader draws its visible body.
            background = null; elevation = UiTheme.dp(ctx, 3f)
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) {
                    val inset=px(3); if(v.width>inset*2 && v.height>inset*2)
                        o.setRoundRect(inset,inset,v.width-inset,v.height-inset,(v.height-inset*2)/2f)
                }
            }
            clipChildren = false; clipToPadding = false
        }
        row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            // Same inset on all four sides: at the end tabs the capsule used to sit 10dp from the
            // left/right edge but only 7dp from the top/bottom, which read as an off-centre pill.
            val inset=px(7);setPadding(inset,inset,inset,inset)
        }
        indicator = NativeDockOptics(ctx)
        sampling = DockPageStrip(host, indicator::backdrop)
        host.addView(row, FrameLayout.LayoutParams(-1, -1))
        host.addView(indicator, FrameLayout.LayoutParams(-1, -1))
        pageSource?.get()?.let { sampling?.source(it) }
        tabs.forEachIndexed { i, tab ->
            row.addView(buildTab(tab), LinearLayout.LayoutParams(0, -1, 1f).apply { if (i > 0) marginStart = px(6) })
        }
        row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (!closed) { position(false); queueAtlas() } }
        refreshAppearance()
        return host
    }

    /** Explicit scope: only the current page created by our native menu, never the window/decor. */
    fun setBackdropSource(view: View?) {
        if (closed) return
        pageSource = view?.let { java.lang.ref.WeakReference(it) }
        sampling?.source(if (materialMode == StyleOptions.GLASS) view else null)
    }
    fun select(tab: Tabs.Tab) {
        if (!closed && tab in tabs && selected != tab) {
            selected = tab
            for (i in 0 until row.childCount) row.getChildAt(i).isSelected = row.getChildAt(i).tag == tab
            if (expressiveMode()) {
                expressiveDock?.setSelected(tabs.indexOf(tab))
            } else {
                styles()
                position(true) // persistent lens follows selection; native buttons keep one ink colour and no ripple
            }
        }
    }
    private fun position(animate: Boolean) {
        if (!::row.isInitialized || !::indicator.isInitialized) return
        val box = row.getChildAt(tabs.indexOf(selected)) ?: return
        if (box.width <= 0 || box.height <= 0) return
        indicator.place(row.left + box.left + box.width / 2f, row.top + box.top + box.height / 2f,
            box.width.toFloat(), box.height.toFloat(), animate)
    }
    private fun indexAt(x: Float): Int = (0 until row.childCount).minByOrNull { i ->
        val c = row.getChildAt(i); abs(x - (row.left + c.left + c.width / 2f))
    } ?: 0
    private fun preview(x: Float, animate: Boolean) {
        if (row.childCount == 0) return
        val first = row.getChildAt(0); val last = row.getChildAt(row.childCount - 1)
        val a = row.left + first.left + first.width / 2f; val b = row.left + last.left + last.width / 2f
        val c = row.getChildAt(indexAt(x))
        indicator.place(x.coerceIn(minOf(a,b),maxOf(a,b)), row.top + c.top + c.height / 2f,
            c.width.toFloat(), c.height.toFloat(), animate, tracking = true)
    }
    fun refreshAppearance() {
        if (closed) return
        val mode = StyleOptions.dockMode(ctx)
        val expressive = mode == StyleOptions.EXPRESSIVE
        host.visibility = if (mode == StyleOptions.HIDDEN) View.GONE else View.VISIBLE
        // Docked is an ordinary navigation bar: solid flush surface, no optical capsule.
        // Expressive 由 Compose 的 HorizontalFloatingToolbar 自己画容器，这里不能再叠背景。
        host.background = if (mode == StyleOptions.DOCKED) GradientDrawable().apply {
            setColor(UiTheme.sheet(ctx))
        } else null
        host.elevation = if (mode == StyleOptions.DOCKED) 0f else UiTheme.dp(ctx, 3f)
        indicator.visibility = if (mode == StyleOptions.GLASS) View.VISIBLE else View.GONE
        row.visibility = if (expressive) View.GONE else View.VISIBLE
        if (expressive) {
            attachExpressiveDock()
            expressiveDock?.refresh()
        } else {
            expressiveDock?.visibility = View.GONE
        }
        if (mode != materialMode) {
            materialMode = mode; indicator.mode(mode)
            sampling?.source(if (mode == StyleOptions.GLASS) pageSource?.get() else null)
            styles()
            // 2026-12-28：从 Expressive（原生 row 是 GONE）切回液态玻璃时，row 刚恢复 VISIBLE 还没测量，
            // 直接 position() 会因 box.width<=0 返回，indicator 就停在旧位置（如首页/最左）。等一次布局后再按当前选中项定位。
            if (mode == StyleOptions.GLASS) {
                position(false)
                host.post { if (!closed && StyleOptions.dockMode(ctx) == StyleOptions.GLASS) position(false) }
            }
        } else if (mode == StyleOptions.GLASS) sampling?.request()
        val key = "${UiTheme.isDark(ctx)}:${UiPrefs.values.fontPercent}:${UiTheme.accent()}"
        if (appearanceKey != key) { appearanceKey = key; styles(); row.requestLayout() }
        host.invalidate(); indicator.invalidate()
    }
    /** Expressive：懒创建自绘底栏并挂到 host（其它模式隐藏，原生行照常工作）。 */
    private fun attachExpressiveDock() {
        if (closed) return
        val dock = expressiveDock ?: ExpressiveDockView(
            ctx, tabs, { selected }, { tab -> select(tab); onPick(tab) },
        ).also {
            expressiveDock = it
            host.addView(it, FrameLayout.LayoutParams(-2, px(UiTheme.DOCK_HEIGHT), Gravity.CENTER))
        }
        dock.visibility = View.VISIBLE
        dock.setSelected(tabs.indexOf(selected))
    }

    private fun buildTab(tab: Tabs.Tab): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        isClickable = true; isFocusable = true; contentDescription = label(tab); tag = tab
        foreground = null; background = null; stateListAnimator = null
        setDefaultFocusHighlightEnabled(false) // dedicated keyboard-only ring in optical View
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(v: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(v, info); info.className = "android.widget.Button"; info.isSelected = v.isSelected
            }
        }
        setOnFocusChangeListener { v, focused ->
            indicator.keyboardFocus(if (focused && !v.isInTouchMode) row.left + v.left + v.width / 2f else null)
        }
        setOnKeyListener { v, code, event ->
            if (code == KeyEvent.KEYCODE_SPACE) {
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) v.performClick()
                true
            } else false // native Enter, DPAD and focus traversal
        }
        setOnClickListener { if (!closed && selected != tab) { select(tab); onPick(tab) } }
        addView(TabIconView(ctx, tab).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
            LinearLayout.LayoutParams(px(22), px(22)))
        addView(NativeUi.text(ctx, label(tab), 10f).apply {
            gravity = Gravity.CENTER; isSingleLine = true; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(3) })
    }
    private fun styles() {
        val idle = UiTheme.withAlpha(UiTheme.textDim(ctx), if (UiTheme.isDark(ctx)) 145 else 155)
        for (i in 0 until row.childCount) {
            val box = row.getChildAt(i) as LinearLayout
            val on = box.tag == selected
            box.isSelected = on
            // Current tab bright, others clearly muted, in both the liquid and docked families.
            val color = if (on) UiTheme.text(ctx) else idle
            (box.getChildAt(0) as TabIconView).setTint(color)
            (box.getChildAt(1) as TextView).apply { textSize = 10f * UiTheme.fontScale(); setTextColor(color) }
        }
        queueAtlas()
    }
    private fun queueAtlas() {
        if (!closed && !atlasPending) { atlasPending = true; host.postOnAnimation(atlasUpdate) }
    }
    /** Paint only four known symbols + labels into a small transparent texture, never any View subtree. */
    private fun rebuildAtlas() {
        val w = host.width; val h = host.height
        if (w <= 0 || h <= 0 || row.childCount == 0) return
        val scale = minOf(1f, 896f / w, 176f / h)
        val tw = (w * scale).roundToInt().coerceAtLeast(1); val th = (h * scale).roundToInt().coerceAtLeast(1)
        try {
            val ink = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            val c = Canvas(ink); c.scale(tw.toFloat()/w, th.toFloat()/h)
            val glyph = DockSymbol(); val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
            for (i in 0 until row.childCount) {
                val cell = row.getChildAt(i) as LinearLayout
                val icon = cell.getChildAt(0) as TabIconView; val label = cell.getChildAt(1) as TextView
                val left = (row.left + cell.left).toFloat(); val top = (row.top + cell.top).toFloat()
                val save = c.save(); c.translate(left + icon.left, top + icon.top)
                glyph.paint(c, tabs[i], icon.width.toFloat(), icon.height.toFloat(), label.currentTextColor)
                c.restoreToCount(save)
                text.set(label.paint); text.textAlign = Paint.Align.CENTER; text.color = label.currentTextColor
                c.drawText(label.text.toString(), left + label.left + label.width/2f, top + label.top + label.baseline, text)
            }
            indicator.atlas(ink)
        } catch (_: OutOfMemoryError) { indicator.atlas(null) }
    }
    fun close() {
        if (closed) return
        closed = true
        if (::host.isInitialized) host.removeCallbacks(atlasUpdate)
        expressiveDock?.close(); expressiveDock = null
        sampling?.close(); sampling=null; pageSource=null
        if (::indicator.isInitialized) indicator.release()
        if (::row.isInitialized) for (i in 0 until row.childCount) row.getChildAt(i).apply {
            setOnClickListener(null); setOnKeyListener(null); setOnFocusChangeListener(null)
        }
    }

    /** Do not capture until horizontal intent wins. Cancelled, vertical and multi-touch gestures never commit. */
    private inner class TouchDock(ctx: Context) : FrameLayout(ctx) {
        val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        var activePointerId = -1; var startX = 0f; var startY = 0f; var dragging = false; var aborted = false
        var lastX=0f; var lastTime=0L; var speed=0f
        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            if (closed) return false
            val a = e.actionMasked
            if (a == MotionEvent.ACTION_DOWN) {
                startX=e.x; startY=e.y; lastX=e.x; lastTime=e.eventTime; speed=0f
                activePointerId=e.getPointerId(0); dragging=false; aborted=false
                val first = row.getChildAt(0)
                if (first == null || e.y < row.top + first.top || e.y > row.top + first.bottom ||
                    e.x < row.left + row.paddingLeft || e.x > row.right - row.paddingRight) activePointerId=-1
                if (activePointerId >= 0) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    sampling?.finger(true);indicator.keyboardFocus(null);indicator.contact(e.x,e.y,0f,0f)
                    preview(e.x, true); indicator.press(true)
                }
            } else if (activePointerId >= 0) {
                val n = e.findPointerIndex(activePointerId)
                val x = if(n>=0) e.getX(n) else startX; val y=if(n>=0)e.getY(n) else startY
                val dx=abs(x-startX);val dy=abs(y-startY)
                if (!aborted && (a == MotionEvent.ACTION_POINTER_DOWN || n < 0 ||
                    (a == MotionEvent.ACTION_MOVE && !dragging && dy > slop && dy >= dx))) {
                    aborted=true; sampling?.finger(false)
                    if (!dragging) cancelChild(e)
                    indicator.press(false); position(true); parent?.requestDisallowInterceptTouchEvent(false)
                }
                if (a == MotionEvent.ACTION_MOVE && !aborted) {
                    if (!dragging && dx > slop && dx > dy * 1.2f) {
                        cancelChild(e); dragging=true; parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    val dt=(e.eventTime-lastTime).coerceAtLeast(1L)
                    val instant=((x-lastX)*1000f/dt.toFloat()/(width.coerceAtLeast(1)*2.4f)).coerceIn(-1f,1f)
                    speed=.55f*speed+.45f*instant; lastX=x; lastTime=e.eventTime
                    indicator.contact(x,y,(x-startX)/(width.coerceAtLeast(1)*.45f),speed)
                    if (dragging) { preview(x,false); return true }
                }
                if (a == MotionEvent.ACTION_CANCEL || a == MotionEvent.ACTION_UP) {
                    val owned = dragging || aborted
                    val allowed = a == MotionEvent.ACTION_UP && !aborted && x in 0f..width.toFloat() && y in -slop.toFloat()..(height+slop).toFloat()
                    if (!owned) {
                        if (allowed || a == MotionEvent.ACTION_CANCEL) super.dispatchTouchEvent(e) else cancelChild(e)
                    }
                    if (dragging && allowed) row.getChildAt(indexAt(x))?.performClick()
                    activePointerId=-1;dragging=false;aborted=false;sampling?.finger(false);indicator.press(false);position(true)
                    parent?.requestDisallowInterceptTouchEvent(false);return true
                }
                if (dragging || aborted) return true
            }
            val handled=super.dispatchTouchEvent(e)
            return handled || activePointerId >= 0
        }
        private fun cancelChild(origin: MotionEvent) {
            val c=MotionEvent.obtain(origin); c.action=MotionEvent.ACTION_CANCEL
            try { super.dispatchTouchEvent(c) } finally { c.recycle() }
        }
    }
}

internal class TabIconView(ctx: Context, private val tab: Tabs.Tab) : View(ctx) {
    private val symbol = DockSymbol(); private var tint = UiTheme.textDim(ctx)
    fun setTint(color: Int) { if (color != tint) { tint = color; invalidate() } }
    override fun onDraw(canvas: Canvas) = symbol.paint(canvas, tab, width.toFloat(), height.toFloat(), tint)
}

/** Our existing four 24-unit vector symbols, reused by the real controls and the local ink atlas. */
internal class DockSymbol {
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style=Paint.Style.STROKE;strokeWidth=2f;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND
    }
    private val path=Path()
    fun paint(c: Canvas, tab: Tabs.Tab, w: Float, h: Float, color: Int) {
        val u=min(w,h)/24f;if(u<=0f)return
        val save=c.save();c.translate((w-24*u)/2,(h-24*u)/2);c.scale(u,u);stroke.color=color
        when(tab){
            Tabs.Tab.HOME->{path.reset();path.moveTo(3f,10f);path.lineTo(12f,2.5f);path.lineTo(21f,10f);path.moveTo(5.5f,9f);path.lineTo(5.5f,21f);path.lineTo(18.5f,21f);path.lineTo(18.5f,9f);c.drawPath(path,stroke)}
            Tabs.Tab.FEATURE->for(x in 0..1)for(y in 0..1){val l=3f+10*x;val t=3f+10*y;c.drawRoundRect(l,t,l+8f,t+8f,2.3f,2.3f,stroke)}
            Tabs.Tab.LOG->{c.drawRect(5f,3f,19f,21f,stroke);for(i in 0..2)c.drawLine(8f,8f+i*3.8f,if(i==2)14f else 16f,8f+i*3.8f,stroke)}
            Tabs.Tab.SETTING->{
                // A real gear: eight alternating root/outer points around a hollow hub. The old
                // eight radial spokes read as a sun at 22dp.
                path.reset();var first=true
                fun gearPoint(deg:Float,r:Float):android.graphics.PointF{
                    val a=Math.toRadians(deg.toDouble())
                    return android.graphics.PointF(12f+r*cos(a).toFloat(),12f+r*sin(a).toFloat())
                }
                for(i in 0..7){
                    val base=i*45f
                    for((deg,r) in listOf(base-14f to 7.2f,base-9f to 10.2f,base+9f to 10.2f,base+14f to 7.2f,base+22.5f to 7.2f)){
                        val q=gearPoint(deg,r)
                        if(first){path.moveTo(q.x,q.y);first=false}else path.lineTo(q.x,q.y)
                    }
                }
                path.close();c.drawPath(path,stroke);c.drawCircle(12f,12f,3.2f,stroke)
            }
        }
        c.restoreToCount(save)
    }
}
