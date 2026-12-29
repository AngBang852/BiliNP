package com.bilipnp.app.ui.nativeui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.util.LogCategory
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.NativeMenuActions
import java.io.File
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Framework-only log reader. Data sources are the module's own files; there is no logcat collector. */
internal class NativeLogPage(private val host: Context, initialStatusInset: Int = 0) {
    private data class PaletteKey(val dark: Boolean, val primary: Int, val text: Int, val surface: Int,
                                  val scale: Float, val systemScale: Float, val density: Int, val miuix: Boolean)
    private fun paletteKey() = PaletteKey(UiTheme.isDark(host), UiTheme.primary(host), UiTheme.text(host),
        UiTheme.container(host), UiTheme.fontScale(), host.resources.configuration.fontScale, host.resources.displayMetrics.densityDpi, UiTheme.isMiuix(host))
    private var painted: PaletteKey? = null
    private var ctx: Context = host
    private class Tab {
        var date = ""; var category = ""; var level = ""; var query = ""
        var span = LogSpan.ALL
        var top = 0; var offset = 0; var page: LogSlice? = null; var cacheKey: LogQuery? = null
        val expanded = LinkedHashSet<Long>()
    }
    private val tabs = arrayOf(Tab(), Tab())
    private var kind = 0
    private val tab: Tab get() = tabs[kind]
    private val actions = NativeMenuActions(host)
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r,"bilinp-log-window").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private var task: Future<*>? = null
    @Volatile private var revision = 0
    private var closed = false; private var pending = false; private var syncing = false
    private var refreshing = false
    private var pendingTabAnim = 0
    private var tabBar: LinearLayout? = null
    private var tabUnderline: View? = null
    private var dates = mutableMapOf<Boolean,List<String>>()
    private var dialog: AlertDialog? = null // Only destructive clear needs a confirmation dialog.
    private val dropdown = AnchoredLogMenu(ctx)
    private var datesTask: Future<*>? = null
    private lateinit var root: FrameLayout
    private lateinit var titleBar: FrostedBar
    private var scaffold: LogFadeScaffold? = null
    private var statusInset = initialStatusInset
    private lateinit var list: ListView
    private lateinit var runTab: TextView; private lateinit var crashTab: TextView
    private var filterButton: View? = null
    private var moreButton: View? = null
    private var searchPanel: View? = null
    private var searchOpen = false
    val isSearchOpen: Boolean get() = searchOpen
    var onSearchVisibilityChanged: ((Boolean) -> Unit)? = null
    private var statusRow: View? = null
    private lateinit var jumpTop: TextView; private lateinit var jumpBottom: TextView
    private lateinit var jumpRail: LinearLayout
    private var railUsableHeight = 0
    private var railState = -1
    private var loggedReserve = -1
    private val windowRect = android.graphics.Rect()
    private val pageLocation = IntArray(2)
    private val syncGeometry = Runnable { placeJumpRail() }
    private val windowLayout = android.view.ViewTreeObserver.OnGlobalLayoutListener { requestJumpGeometry() }
    private lateinit var note: TextView; private lateinit var query: EditText
    private val adapter = EntryAdapter()
    private val searchLater = Runnable { if (!closed) { tab.top = 0; tab.offset = 0; load() } }
    private fun px(n: Int) = NativeUi.px(ctx,n)
    private fun fg() = UiTheme.text(ctx)
    private fun secondary() = UiTheme.textDim(ctx)
    private fun fill() = UiTheme.container(ctx)
    private fun skin(col: Int, r: Int) = GradientDrawable().apply { cornerRadius = px(r).toFloat(); setColor(col) }
    private fun label(text: String, size: Float, bold: Boolean = false) = TextView(ctx).apply {
        this.text = text; textSize = size * UiTheme.fontScale(); includeFontPadding = false; setTextColor(fg())
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }
    private fun chip(text: String, description: String = text, click: () -> Unit): TextView = label(text, 13f, true).apply {
        gravity = Gravity.CENTER; isSingleLine = true; ellipsize = TextUtils.TruncateAt.END
        contentDescription = description; minimumHeight = px(48); isFocusable = true; background = skin(fill(),10)
        foreground = UiTheme.rowRipple(ctx); setPadding(px(5),0,px(5),0); setOnClickListener { click() }
    }
    private fun equal(row: LinearLayout, v: View, weight: Float = 1f) { row.addView(v,LinearLayout.LayoutParams(0,px(48),weight).apply { if(row.childCount>0) marginStart=px(4) }) }

    fun build(): View {
        if (!::root.isInitialized) root = FrameLayout(host).apply {
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v:View) { v.viewTreeObserver.addOnGlobalLayoutListener(windowLayout); v.requestApplyInsets(); requestJumpGeometry() }
                override fun onViewDetachedFromWindow(v:View) { if(v.viewTreeObserver.isAlive)v.viewTreeObserver.removeOnGlobalLayoutListener(windowLayout);v.removeCallbacks(syncGeometry) }
            })
            setOnApplyWindowInsetsListener { _,insets -> requestJumpGeometry(); insets }
        }
        applyThemeIfNeeded()
        // Cached pages can be reattached without a fresh layout pass. Re-run both the rail geometry
        // and the two visibility checks after the attachment/layout settles.
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                root.postDelayed({ if (!closed) { requestJumpGeometry(); if (::list.isInitialized) list.postDelayed({ if (!closed) updateJumpVisibility() }, 220L) } }, 180L)
            }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        root.postDelayed({ if (!closed) {
            requestJumpGeometry()
            if (::list.isInitialized) list.postDelayed({ if (!closed) updateJumpVisibility() }, 220L)
        } }, 180L)
        return root
    }

    fun setStatusInset(inset: Int) {
        statusInset = inset
        scaffold?.setStatusInset(inset) ?: run { if (::titleBar.isInitialized) titleBar.setStatusInset(inset) }
        searchPanel?.setPadding(px(16), inset, px(16), 0)
    }

    /** Also useful for an owner handling live appearance changes while this tab is on screen. */
    fun themeChanged() { if (!closed && ::root.isInitialized) applyThemeIfNeeded() }

    /** ShellView owns the top action buttons; log controls anchor their menus to those buttons. */
    fun bindTopActions(filter: View, more: View) {
        filterButton = filter
        moreButton = more
        if (!closed && ::root.isInitialized) markTab()
    }
    fun showFiltersFromTop() { if (!closed) showFilters(toggle = true) }
    fun showMoreFromTop() { if (!closed) menu(moreAnchor()) }
    fun toggleSearchFromTop() {
        if (closed) return
        if (searchOpen) closeSearch() else openSearch()
    }
    /** @return true when an open search panel consumed the back press. */
    fun closeSearch(): Boolean {
        if (!searchOpen) return false
        searchOpen = false
        hideKeyboard()
        if (::query.isInitialized) {
            query.clearFocus()
            if (query.text.isNotEmpty()) query.setText("")
        }
        fun restore() {
            if (!searchOpen && !closed) {
                slideHeaderIn()
                onSearchVisibilityChanged?.invoke(false)
            }
        }
        val panel = searchPanel
        if (panel == null) {
            restore()
            return true
        }
        panel.animate().cancel()
        val target = -(panel.height.takeIf { it > 0 } ?: (statusInset + px(80))).toFloat()
        panel.animate().translationY(target).setDuration(170L)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
            .withEndAction {
                if (!searchOpen && !closed) {
                    panel.visibility = View.GONE
                    restore()
                }
            }.start()
        return true
    }
    private fun openSearch() {
        searchOpen = true
        onSearchVisibilityChanged?.invoke(true)
        slideHeaderOut()
        val panel = searchPanel ?: return
        panel.animate().cancel()
        val start = -(panel.height.takeIf { it > 0 } ?: (statusInset + px(80))).toFloat()
        panel.translationY = start
        panel.visibility = View.VISIBLE
        panel.animate().translationY(0f).setStartDelay(185L).setDuration(300L)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.8f))
            .withEndAction {
                if (!closed && searchOpen) {
                    query.requestFocus()
                    (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.showSoftInput(query, InputMethodManager.SHOW_IMPLICIT)
                }
            }.start()
    }
    private fun slideHeaderOut() {
        if (!::titleBar.isInitialized) return
        titleBar.animate().cancel()
        val h = (titleBar.height.takeIf { it > 0 } ?: px(100)).toFloat() + px(8)
        titleBar.animate().translationY(-h).setDuration(180L)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f)).start()
    }
    private fun slideHeaderIn() {
        if (!::titleBar.isInitialized) return
        titleBar.animate().cancel()
        val h = (titleBar.height.takeIf { it > 0 } ?: px(100)).toFloat() + px(8)
        titleBar.translationY = -h
        titleBar.animate().translationY(0f).setDuration(300L)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.15f)).start()
    }
    private fun hideKeyboard() {
        if (::query.isInitialized) {
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(query.windowToken, 0)
        }
    }
    private fun filterAnchor(): View = filterButton ?: root
    private fun moreAnchor(): View = moreButton ?: root
    private fun setNote(text: CharSequence) {
        note.text = text
        statusRow?.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun applyThemeIfNeeded() {
        val key = paletteKey()
        if (closed || painted == key) return
        val repaint = painted != null
        val wasFocused = repaint && query.hasFocus()
        val selStart = if (repaint) query.selectionStart else 0
        val selEnd = if (repaint) query.selectionEnd else 0
        val previousStatus = if (repaint) note.text.toString() else ""
        if (repaint) {
            finishRefresh()
            position(); dropdown.dismiss(); dialog?.dismiss(); dialog=null
            list.setOnScrollListener(null); root.removeCallbacks(syncGeometry); railUsableHeight=0;railState=-1;loggedReserve=-1
            list.adapter=null // unregister the old observer; do NOT drop adapter.rows / active read
            root.removeAllViews()
            scaffold=null
        }
        ctx=UiTheme.controlContext(host); painted=key
        root.setBackgroundColor(UiTheme.sheet(ctx))
        // The title floats over the list and blurs the strip sliding beneath it. Tabs, search
        // and status stay fixed on an opaque strip immediately below the frosted title.
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; isFocusableInTouchMode = true
            setPadding(px(16), px(4), px(16), 0)
        }
        val bar = NativeUi.row(ctx).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                cornerRadius = px(22).toFloat()
                setColor(UiTheme.withAlpha(UiTheme.container(ctx), if (key.dark) 196 else 224))
                setStroke(1, UiTheme.withAlpha(UiTheme.sectionDivider(ctx), 150))
            }
            setPadding(px(2), px(2), px(2), px(2))
        }
        tabBar = bar
        fun sectionTab(text:String, click:()->Unit):TextView = label(text,13f,true).apply {
            gravity=Gravity.CENTER; minimumHeight=px(38); isFocusable=true
            foreground=UiTheme.rowRipple(ctx); setOnClickListener { click() }
        }
        runTab = sectionTab("运行日志") { select(0) }; crashTab = sectionTab("崩溃日志") { select(1) }
        bar.addView(runTab,LinearLayout.LayoutParams(px(96),px(38)))
        bar.addView(crashTab,LinearLayout.LayoutParams(px(96),px(38)))
        val tabHost = FrameLayout(ctx).apply {
            addView(bar, FrameLayout.LayoutParams(-2, px(42), Gravity.CENTER_HORIZONTAL or Gravity.TOP))
            tabUnderline = View(ctx).apply {
                background = skin(UiTheme.primary(ctx), 2)
                visibility = View.INVISIBLE
            }
            addView(tabUnderline, FrameLayout.LayoutParams(px(48), px(3), Gravity.BOTTOM).apply { bottomMargin = px(5) })
        }
        col.addView(tabHost, LinearLayout.LayoutParams(-1, px(44)))
        val lower = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiTheme.sheet(ctx))
        }
        val panel = FrameLayout(ctx).apply {
            // Transparent container: only the rounded search field and its close button are drawn.
            setPadding(px(16), statusInset, px(16), 0)
            visibility = if (searchOpen) View.VISIBLE else View.GONE
            translationY = if (searchOpen) 0f else -(statusInset + px(80)).toFloat()
        }
        searchPanel = panel
        query = EditText(ctx).apply {
            setSingleLine(true); hint = "搜索标签或日志正文"; contentDescription = "搜索标签或日志正文"
            imeOptions=EditorInfo.IME_ACTION_SEARCH; textSize=14f*UiTheme.fontScale(); AnchoredLogMenu.applyEditorPalette(this,host);
            filters=arrayOf<InputFilter>(InputFilter.LengthFilter(128))
            background=GradientDrawable().apply {
                cornerRadius=px(24).toFloat(); setColor(fill())
                setStroke(px(1).coerceAtLeast(1), UiTheme.withAlpha(UiTheme.primary(ctx), 150))
            }
            setPadding(px(16),0,px(12),0)
        }
        val searchRow = NativeUi.row(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        searchRow.addView(query,LinearLayout.LayoutParams(0,px(46),1f))
        val closeButton = FrameLayout(ctx).apply {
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
                // Same circular plate language as the top action buttons.
                background = UiTheme.pill(ctx, UiTheme.container(ctx), 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(glyph, FrameLayout.LayoutParams(px(36), px(36), Gravity.CENTER))
            setOnClickListener { closeSearch() }
        }
        searchRow.addView(closeButton,LinearLayout.LayoutParams(px(46),px(46)).apply { marginStart=px(8) })
        panel.addView(searchRow,FrameLayout.LayoutParams(-1,px(46)))
        val status = NativeUi.row(ctx).apply{setPadding(0,px(3),0,px(3))}
        statusRow=status
        note = label("正在读取…",12f).apply { setTextColor(secondary()); maxLines=2; ellipsize=TextUtils.TruncateAt.END }
        status.addView(note,LinearLayout.LayoutParams(0,-2,1f)); lower.addView(status)
        col.addView(lower)
        // 越界回弹（2026-12-26）：RubberListView 自己接管越界位移（overScrollMode 由它按动效开关设）。
        list=RubberListView(ctx).apply {
            divider=null; dividerHeight=0; isFastScrollEnabled=true; clipToPadding=false
            setPadding(px(16),0,px(16),px(UiTheme.DOCK_HEIGHT+28)); cacheColorHint=Color.TRANSPARENT; selector=android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            this.adapter=this@NativeLogPage.adapter
        }
        titleBar = FeatureOverview.header(ctx, "日志", "", null, true, topInset = statusInset, frosted = true)
        val sc = LogFadeScaffold(ctx, list, col, titleBar, statusInset)
        scaffold = sc
        // 下拉刷新（2026-12-28）：顶部越界拖动时图标跟着内容下移并转动，达到阈值松手才重新读日志。
        (list as? RubberListView)?.let { rl ->
            rl.onPullChanged = { raw, offset -> scaffold?.onPull(raw, offset) }
            rl.onPullReleased = { pulled, offset -> if (pulled) startPullRefresh(offset) else scaffold?.cancelPull() }
            sc.onRefreshEnded = { rl.collapsePull(PullRefresh.COLLAPSE_DURATION_MS) }
        }
        root.addView(sc, FrameLayout.LayoutParams(-1, -1))
        root.requestFocus()
        list.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> requestJumpGeometry() }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { root.post { requestJumpGeometry(); updateJumpVisibility() } }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        fun jump(caption:String,name:String,direction:Int):TextView=chip(caption,name) {
            if(adapter.count>0 && list.canScrollVertically(direction)) {
                list.setSelection(if(direction<0) 0 else adapter.count-1)
                android.util.Log.i("BiliNP-NativeUI","log jump to=${if(direction<0) "top" else "bottom"} kind=${if(kind==1) "crash" else "run"} count=${adapter.count}")
            }
        }.apply {
            val shape=skin(if(key.miuix) fill() else UiTheme.secondaryContainer(ctx),if(key.miuix)16 else 12)
            shape.setStroke(1,UiTheme.sectionDivider(ctx));background=android.graphics.drawable.InsetDrawable(shape,px(4));
            setTextColor(UiTheme.primary(ctx));textSize=19f*UiTheme.fontScale();visibility=View.GONE
        }
        jumpTop=jump("↑","跳到当前结果顶部",-1);jumpBottom=jump("↓","跳到当前结果底部",1)
        jumpRail=LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL;clipChildren=false;clipToPadding=false
            addView(jumpTop,LinearLayout.LayoutParams(px(48),px(48)));addView(jumpBottom,LinearLayout.LayoutParams(px(48),px(48))) }
        root.addView(jumpRail,FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.END).apply{marginEnd=px(12);bottomMargin=px(UiTheme.DOCK_HEIGHT+20)})
        root.addView(panel,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
        if (searchOpen) titleBar.post {
            if (searchOpen && !closed) {
                titleBar.translationY = -((titleBar.height.takeIf { it > 0 } ?: px(100)).toFloat() + px(8))
            }
        }
        list.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view:AbsListView?,state:Int){if(state==AbsListView.OnScrollListener.SCROLL_STATE_IDLE){updateJumpVisibility();scaffold?.sync(false)}}
            override fun onScroll(view:AbsListView?,first:Int,count:Int,total:Int){updateJumpVisibility();scaffold?.sync(true)}
        });requestJumpGeometry()
        // Jump visibility is not a one-shot during inflate; it must refresh when this cached page
        // is reattached after switching tabs.
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { root.post { requestJumpGeometry(); updateJumpVisibility() } }
            override fun onViewDetachedFromWindow(v: View) = Unit
        })
        query.addTextChangedListener(object:TextWatcher {
            override fun beforeTextChanged(s:CharSequence?,st:Int,count:Int,after:Int)=Unit
            override fun onTextChanged(s:CharSequence?,st:Int,before:Int,count:Int)=Unit
            override fun afterTextChanged(s:Editable?) { if(!syncing && !closed) {
                tab.query=s?.toString().orEmpty(); ++revision; task?.cancel(true); pending=true
                setNote("正在筛选…"); updateJumpVisibility(); main.removeCallbacks(searchLater); main.postDelayed(searchLater,240)
            } }
        })
        syncing=true
        try {
            query.setText(tab.query)
            val len=query.length()
            query.setSelection(selStart.coerceIn(0,len),selEnd.coerceIn(0,len))
        } finally { syncing=false }
        if(wasFocused && root.isAttachedToWindow) query.requestFocus()
        markTab()
        if(repaint) {
            // Filters, windows, revision/pending, expanded IDs and the date cache are not touched.
            setNote(previousStatus)
            requestJumpGeometry()
            if(adapter.count>0) list.setSelectionFromTop(tab.top.coerceIn(0,adapter.count-1),tab.offset)
        } else load()
        val controlDark=ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        android.util.Log.i("BiliNP-NativeUI", "log theme mode=${if(key.dark) "dark" else "light"} control=${if(controlDark) "dark" else "light"} style=${if(key.miuix) "miuix" else "material"} rebuild=$repaint reuseRead=$repaint kind=${if(kind==1) "crash" else "run"} first=${tab.top} offset=${tab.offset} expanded=${tab.expanded.size} pending=$pending")
    }
    private fun requestJumpGeometry(){if(!closed && ::root.isInitialized && root.isAttachedToWindow){root.removeCallbacks(syncGeometry);root.post(syncGeometry)}}
    private fun placeJumpRail() {
        if(closed || !::jumpRail.isInitialized || !root.isAttachedToWindow || root.height<=0)return
        root.getWindowVisibleDisplayFrame(windowRect);root.getLocationOnScreen(pageLocation)
        val exposedBottom=if(windowRect.height()>0)windowRect.bottom else pageLocation[1]+root.height
        var occluded=(pageLocation[1]+root.height-exposedBottom).coerceIn(0,root.height)
        // ADJUST_RESIZE may have consumed part or all of the IME/Nav inset. Charge only actual
        // overlap in window coordinates; summing the insets would hide buttons unnecessarily.
        if(android.os.Build.VERSION.SDK_INT>=30){
            val decor=root.rootView;val insets=decor.rootWindowInsets
            if(insets!=null){val types=android.view.WindowInsets.Type.ime() or android.view.WindowInsets.Type.navigationBars() or android.view.WindowInsets.Type.displayCutout()
                root.getLocationInWindow(pageLocation)
                occluded=maxOf(occluded,(pageLocation[1]+root.height-(decor.height-insets.getInsets(types).bottom)).coerceIn(0,root.height))}
        }
        // ShellView owns a DOCK_HEIGHT bar, 12dp above its content bottom. If the keyboard
        // covers that bar, use the keyboard top instead. Never count two overlapping obstacles twice.
        val reserve=minOf(root.height,maxOf(px(UiTheme.DOCK_HEIGHT+12),occluded)+px(8))
        val lp=jumpRail.layoutParams as FrameLayout.LayoutParams
        if(lp.bottomMargin!=reserve){lp.bottomMargin=reserve;jumpRail.layoutParams=lp}
        if(list.paddingBottom!=reserve+px(6))list.setPadding(list.paddingLeft,list.paddingTop,list.paddingRight,reserve+px(6))
        railUsableHeight=(list.height-reserve-list.paddingTop).coerceAtLeast(0);updateJumpVisibility()
    }
    private fun updateJumpVisibility(){
        if(closed || !::jumpRail.isInitialized || !::list.isInitialized)return
        val usable=!pending && adapter.count>0
        val up=usable && list.canScrollVertically(-1);val down=usable && list.canScrollVertically(1)
        // A tiny landscape/IME viewport must not place the rail over the search or header.
        val count=(if(up)1 else 0)+(if(down)1 else 0)
        val fits=railUsableHeight<=0 || count<=railUsableHeight/px(48).coerceAtLeast(1)
        fun show(v:View,visible:Boolean){v.isEnabled=visible;val next=if(visible)View.VISIBLE else View.GONE;if(v.visibility!=next)v.visibility=next}
        show(jumpTop,up && fits);show(jumpBottom,down && fits)
        val state=(if(up && fits) 1 else 0)+(if(down && fits) 2 else 0)
        val reserve=(jumpRail.layoutParams as? FrameLayout.LayoutParams)?.bottomMargin ?: 0
        if(list.isAttachedToWindow && railUsableHeight>0 && (railState!=state || loggedReserve!=reserve)){
            railState=state;loggedReserve=reserve
            android.util.Log.i("BiliNP-NativeUI","log rail layout=end-bottom vertical=true up=${state and 1!=0} down=${state and 2!=0} bottomPx=$reserve dockPx=${px(UiTheme.DOCK_HEIGHT+12)} listPx=${list.height}")
        }
    }
    private fun position() { if (::list.isInitialized && list.childCount>0 && adapter.count>0) { tab.top=list.firstVisiblePosition; tab.offset=list.getChildAt(0)?.top ?: 0 } }
    private fun markTab() {
        listOf(runTab,crashTab).forEachIndexed { index,v ->
            val on=index==kind
            v.isSelected=on
            v.background=null; v.elevation=0f
            v.setTextColor(if(on) UiTheme.primary(ctx) else secondary())
            v.setTypeface(android.graphics.Typeface.create("sans-serif", if(on) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL))
        }
        positionTabUnderline(true)
        val n=listOf(tab.date,tab.category,tab.level).count { it.isNotEmpty() } + if(tab.span != LogSpan.ALL) 1 else 0
        filterButton?.let { button ->
            button.isSelected = n > 0
            button.contentDescription = if (n == 0) "筛选日志" else "筛选日志，已启用 $n 项"
            button.invalidate()
        }
    }
    private fun select(k:Int) {
        if(k==kind)return
        finishRefresh()
        val direction=if(k>kind)1 else -1
        position(); main.removeCallbacks(searchLater); ++revision; task?.cancel(true); kind=k
        pendingTabAnim=direction
        syncing=true; query.setText(tab.query); query.setSelection(query.length()); syncing=false; markTab()
        animateListFromTab(direction)
        val saved=tab.page.takeIf { tab.cacheKey == choice() }; adapter.rows=saved?.rows.orEmpty(); adapter.notifyDataSetChanged()
        if(saved!=null) { pending=false; publish(saved,false) } else { load() }
    }
    private fun positionTabUnderline(animate:Boolean) {
        val bar=tabBar ?: return
        val line=tabUnderline ?: return
        if(bar.width<=0 || bar.childCount==0){
            bar.post { positionTabUnderline(animate) }
            return
        }
        val child=bar.getChildAt(kind.coerceIn(0,bar.childCount-1))
        val width=(child.width*.52f).toInt().coerceAtLeast(px(24))
        val lp=line.layoutParams as FrameLayout.LayoutParams
        if(lp.width!=width){lp.width=width;line.layoutParams=lp}
        val target=bar.left+child.left+(child.width-width)/2f
        line.visibility=View.VISIBLE
        line.animate().cancel()
        if(animate && UiPrefs.motionOn()) line.animate().translationX(target).setDuration(210L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.3f)).start()
        else line.translationX=target
    }
    /**
     * tab 切换时的列表动画句柄。
     *
     * ★★ 2026-12-04 修（审核 P1-56）：原来这个 `ValueAnimator` 创建后就丢了引用，
     * 上面的 `list.animate().cancel()` 取消的是 **ViewPropertyAnimator**（另一套），
     * 对这个 ValueAnimator 无效 ⇒ 快速连点两个 tab 会同时跑多个动画改 alpha/translationX，
     * 末态取决于竞速。现在保存引用并在下一次/关闭时 cancel。
     */
    private var tabAnimator: android.animation.ValueAnimator? = null

    private fun animateListFromTab(direction:Int) {
        if(!::list.isInitialized || !list.isAttachedToWindow) return
        val travel=px(36).toFloat()*direction
        list.animate().cancel()
        tabAnimator?.cancel()
        tabAnimator = android.animation.ValueAnimator.ofFloat(0f,1f).apply {
            duration=240L
            interpolator=android.view.animation.DecelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val t=a.animatedValue as Float
                list.alpha=t
                list.translationX=travel*(1f-t)
            }
            start()
        }
    }
    private fun filterChanged() {
        finishRefresh()
        ++revision; main.removeCallbacks(searchLater); tab.top=0;tab.offset=0;tab.expanded.clear(); markTab(); load()
    }
    /**
     * 带刷新动画的刷新（2026-12-28）：重读当前 tab / 筛选条件下的日志。
     * @param offsetPx 下拉刷新传松手时的越界位移：列表冻结在松手位置（[offsetPx]），图标留在原地播放加载动画；
     *   更多菜单的「刷新」传 null：列表用出场动画整体下滑、图标跟着滑出来，然后刷新。
     * 直到这次读取结束并播完最短动画（[finishRefresh]），之后列表和图标一起回位。
     */
    private fun startRefresh(offsetPx: Float?) {
        if (closed || refreshing) return
        refreshing = true
        position()
        if (offsetPx != null) {
            (list as? RubberListView)?.setPullFrozen(true)
            scaffold?.startRefresh(offsetPx)
        } else {
            scaffold?.beginMenuRefresh()
            (list as? RubberListView)?.animateReveal(
                UiTheme.dp(host, PullRefresh.MENU_REVEAL_DP), PullRefresh.REVEAL_DURATION_MS,
            )
        }
        dates.remove(kind==1)
        load()
    }
    private fun startPullRefresh(offsetPx: Float) = startRefresh(offsetPx)
    /** 本次读取结束（成功 / 失败 / 被切 tab、筛选、换肤取代 / 页面关闭）：收起下拉刷新图标。 */
    private fun finishRefresh() {
        if (!refreshing) return
        refreshing = false
        scaffold?.stopRefresh()
    }
    private fun choice() = LogQuery(kind == 1, tab.date, tab.category, tab.level, tab.query.trim(), tab.span)
    private fun load(more: Boolean = false) {
        if (closed || more && pending) return
        val last=tab.page
        if(more && (last==null || last.next==null))return
        val ticket=++revision; task?.cancel(true); pending=true
        val crash=kind==1; val chosen=last?.selectedDate.orEmpty()
        val req=choice().copy(date=if(more) chosen else tab.date)
        val start=if(more) last?.next else null
        if(!more) setNote("正在读取…")
        updateJumpVisibility()
        task=io.submit {
            try {
                val slice=LogWindow.read(req,start) { closed || ticket != revision || Thread.currentThread().isInterrupted }
                main.post { if(!closed && revision==ticket) {
                    pending=false; val result=if(more && last!=null) {
                        // Keep the window bounded even across deliberate "more" presses.
                        val tail=(last.rows+slice.rows).takeLast(600)
                        slice.copy(rows=tail)
                    } else slice
                    tab.page=result; tab.cacheKey=choice(); publish(result,more)
                    finishRefresh()
                } }
            } catch(_:InterruptedIOException) { /* New tab/filter superseded the old request. */ }
            catch(e: Exception) { main.post { if(!closed && revision==ticket) {
                pending=false; tab.page=null;adapter.rows=emptyList();adapter.notifyDataSetChanged()
                setNote("读取失败（${e.javaClass.simpleName}）；可从更多菜单刷新。");updateJumpVisibility()
                finishRefresh()
            } } }
        }
    }
    private fun publish(data:LogSlice, appended:Boolean) {
        if(appended) position()
        adapter.rows=data.rows;adapter.notifyDataSetChanged(); markTab()
        // Test telemetry is deliberately out-of-band: no log text, tags, search terms or identifying values.
        android.util.Log.i("BiliNP-NativeUI", "log list kind=${if(kind==1) "crash" else "run"} day=${data.selectedDate.ifEmpty { "none" }} startMin=${tab.span.start} endMin=${tab.span.end} level=${tab.level.ifEmpty { "all" }} category=${tab.category.ifEmpty { "all" }} count=${data.rows.size}")
        setNote(when {
            data.rows.isNotEmpty() -> ""
            data.next!=null -> "本段无匹配 · 可继续查找"
            tab.query.isNotBlank()||tab.category.isNotBlank()||tab.level.isNotBlank() -> "没有符合条件的记录"
            else -> "暂无记录"
        })
        if(adapter.count>0) list.setSelectionFromTop(tab.top.coerceIn(0,adapter.count-1),tab.offset)
        pendingTabAnim=0
        requestJumpGeometry()
        // Data can arrive after the first layout; re-evaluate the floating rail once the list has rows.
        list.post { requestJumpGeometry(); updateJumpVisibility(); scaffold?.sync(false) }
    }
    private fun menu(anchor:View) {
        // 无标题（不再显示「更多操作」）；每个操作项带行首线性图标（FeatureOverview.Symbol 的 refresh/save/share/delete）。
        fun action(name: String, icon: String, run: () -> Unit) = AnchoredLogMenu.Item(name, icon = icon) { run() }
        dropdown.show(anchor, "more", "", listOf(
            action("刷新", "refresh") { startRefresh(null) },
            action("保存当前日志", "save") { val k=if(kind==1) "crash" else "run"; io.execute {
                val msg=runCatching { actions.saveLog(k) }.getOrDefault("保存失败");main.post{ if(!closed) toast(msg) }
            } },
            action("分享可见记录", "share", ::shareVisible), action("清空当前日志", "delete", ::confirmClear)
        ), toggle=true, expandFromAnchor=true)
    }
    private fun shareVisible() {
        if(adapter.rows.isEmpty()) { toast("没有可分享的记录");return }
        val body=StringBuilder(); for(e in adapter.rows){
            if(body.length+e.body.length>32000) { body.append("\n（仅分享当前结果的前 32,000 字符以内）");break }
            body.append(e.date).append(' ').append(e.time).append(' ').append(e.level).append('/').append(e.tag).append(": ").append(e.body).append('\n')
        }
        val send=Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,body.toString())
        runCatching { ctx.startActivity(Intent.createChooser(send,"分享可见日志")) }.onFailure { toast("未找到可用的分享应用") }
    }
    private fun confirmClear() {
        val c=kind==1
        val themed=UiTheme.controlContext(host)
        val dark=UiTheme.isDark(host)
        val style=if(dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert
        val confirm=AlertDialog.Builder(themed,style).setTitle(if(c) "清空崩溃日志？" else "清空运行日志？").setMessage("只清空模块的这一类日志，不改变任何设置。")
            .setNegativeButton("取消",null).setPositiveButton("清空"){_,_-> io.execute {
                val ok=runCatching {if(c) actions.clearCrashLog() else actions.clearLog()}.isSuccess
                main.post { if(!closed){ dates.remove(c);tabs[if(c)1 else 0].page=null
                    if((kind==1)==c){ tab.date="";filterChanged() };if(!ok) toast("清空失败") } }
            }}.create()
        dialog=confirm
        confirm.setOnDismissListener { if(dialog===confirm) dialog=null }
        confirm.show()
        confirm.findViewById<TextView>(android.R.id.message)?.setTextColor(UiTheme.text(host))
        confirm.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(UiTheme.primary(host))
        confirm.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(if(dark)0xffffb4ab.toInt() else 0xffa82935.toInt())
        android.util.Log.i("BiliNP-NativeUI","log confirm action=clear theme=${if(dark) "dark" else "light"}")
    }
    private fun toast(s:String) { Toast.makeText(ctx,s,Toast.LENGTH_SHORT).show() }
    private val levels = listOf("" to "全部级别", "EFA" to "错误 / 致命", "W" to "警告", "I" to "信息", "D" to "调试", "V" to "详细", "L" to "旧记录")
    private fun choices(id:String,title:String,options:List<Pair<String,String>>,current:String,apply:(String)->Unit) {
        dropdown.show(filterAnchor(),id,title,options.map{(value,name)->
            AnchoredLogMenu.Item(name,selected=value==current){ apply(value);filterChanged() }
        },back={showFilters()}, expandFromAnchor=true)
    }
    private fun showFilters(toggle:Boolean=false) {
        val category=LogCategory.all.firstOrNull{it.key==tab.category}?.label ?: "全部分类"
        val severity=levels.firstOrNull{it.first==tab.level}?.second ?: "全部级别"
        fun field(name:String,value:String,run:()->Unit)=AnchoredLogMenu.Item(name,value,submenu=true,click=run)
        // 筛选根菜单不显示顶部标题（「筛选日志」去掉）；子菜单仍带标题与返回箭头。
        dropdown.show(filterAnchor(),"filters","",listOf(
            field("日志类型",if(kind==0) "运行日志" else "崩溃日志") {
                dropdown.show(filterAnchor(),"type","日志类型",listOf("运行日志","崩溃日志").mapIndexed{i,label->
                    AnchoredLogMenu.Item(label,selected=i==kind){ select(i) }
                },back={showFilters()}, expandFromAnchor=true) },
            field("日期",tab.date.ifBlank{"最新一天"},::dateMenu),
            field("同日时段",tab.span.label(),::timeMenu),
            field("日志级别",severity) { choices("level","日志级别",levels,tab.level){tab.level=it} },
            field("功能分类",category) { choices("category","功能分类",listOf("" to "全部分类")+LogCategory.all.map{it.key to it.label},tab.category){tab.category=it} },
            AnchoredLogMenu.Item("重置筛选") { tab.date="";tab.category="";tab.level="";tab.span=LogSpan.ALL
                syncing=true;query.setText("");syncing=false;tab.query="";filterChanged() }
        ),toggle=toggle, expandFromAnchor=true)
    }
    private fun dateMenu() {
        val owner=tab;val c=kind==1
        fun showDates(ds:List<String>){ choices("date","日期",listOf("" to "最新一天")+ds.map{it to it},owner.date){ owner.date=it } }
        dates[c]?.let{showDates(it);return}
        val token=dropdown.show(filterAnchor(),"date-loading","日期",listOf(AnchoredLogMenu.Item("正在读取日期…",enabled=false){}),back={showFilters()}, expandFromAnchor=true)
        datesTask?.cancel(true)
        datesTask=io.submit { val ds=runCatching{LogWindow.dates(c){Thread.currentThread().isInterrupted}}.getOrNull()
            main.post { if(!closed && tab===owner && dropdown.isCurrent(token)) {
                if(ds==null){dropdown.show(filterAnchor(),"date-error","日期",listOf(AnchoredLogMenu.Item("读取失败，点此重试",submenu=true,click=::dateMenu)),back={showFilters()}, expandFromAnchor=true)}
                else {dates[c]=ds;showDates(ds)}
            } }
        }
    }
    private fun timeMenu() {
        val owner=tab
        fun set(t:LogSpan){owner.span=t;filterChanged()}
        fun slot(label:String,start:Int,end:Int)=AnchoredLogMenu.Item(label,selected=owner.span.start==start&&owner.span.end==end&&owner.span!=LogSpan.ALL){set(LogSpan(start,end))}
        val options=listOf(
            AnchoredLogMenu.Item("全部时间",selected=owner.span==LogSpan.ALL){set(LogSpan.ALL)},
            slot("凌晨　00:00–05:59",0,359),slot("上午　06:00–11:59",360,719),
            slot("下午　12:00–17:59",720,1079),slot("晚上　18:00–23:59",1080,1439),
            AnchoredLogMenu.Item("自定义时段","输入开始和结束时间（HH:mm）",submenu=true) {
                dropdown.customTime(
                    filterAnchor(), AnchoredLogMenu.clock(owner.span.start), AnchoredLogMenu.clock(owner.span.end), ::timeMenu,
                    apply = { a, b ->
                        owner.span = if (a == 0 && b == 1439) LogSpan.ALL else LogSpan(a, b); filterChanged()
                    },
                    expandFromAnchor = true,
                )
            }
        )
        dropdown.show(filterAnchor(),"time","同日时段",options,back={showFilters()}, expandFromAnchor=true)
    }

    private inner class Holder {
        private val grouped=painted?.miuix==true
        private var groupShape=-1
        private val separator=View(ctx).apply{setBackgroundColor(UiTheme.sectionDivider(ctx))}
        val box=LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL;setPadding(0,0,0,if(grouped)0 else px(3));layoutParams=AbsListView.LayoutParams(-1,-2) }
        val card=NativeUi.card(ctx).apply { background=skin(fill(),if(grouped)0 else 9);elevation=0f;setPadding(px(if(grouped)16 else 12),px(9),px(if(grouped)16 else 12),px(9)) }
        val header=NativeUi.row(ctx);val badge=label("",12f,true);val tag=label("",14f,true);val metadata=label("",11f);val body=label("",12f);val expand=label("",12f,true)
        init {
            box.addView(card,LinearLayout.LayoutParams(-1,-2));card.addView(header)
            badge.gravity=Gravity.CENTER;header.addView(badge,LinearLayout.LayoutParams(px(28),px(23)))
            val words=LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL;setPadding(px(8),0,0,0)}
            tag.setSingleLine();tag.ellipsize=TextUtils.TruncateAt.END;metadata.setTextColor(secondary());words.addView(tag);words.addView(metadata)
            header.addView(words,LinearLayout.LayoutParams(0,-2,1f));expand.minHeight=px(48);expand.gravity=Gravity.CENTER;expand.setTextColor(UiTheme.accentText(ctx));header.addView(expand,LinearLayout.LayoutParams(px(56),-2))
            body.typeface=Typeface.MONOSPACE;body.setPadding(0,px(5),0,0);card.addView(body)
            if(grouped)card.addView(separator,LinearLayout.LayoutParams(-1,1).apply{topMargin=px(8)})
            box.tag=this
        }
        fun shape(first:Boolean,last:Boolean) {
            if(!grouped)return
            val shape=(if(first)1 else 0)+(if(last)2 else 0)
            if(groupShape==shape)return
            groupShape=shape;val r=UiTheme.dp(ctx,UiTheme.groupRadius(ctx));val t=if(first)r else 0f;val b=if(last)r else 0f
            card.background=GradientDrawable().apply{setColor(fill());cornerRadii=floatArrayOf(t,t,t,t,b,b,b,b)}
            separator.visibility=if(last) View.GONE else View.VISIBLE
        }
        fun bind(e:LogEntry) {
            val isOpen=e.id in tab.expanded;val max=if(kind==1)12 else 5
            val cut=e.previewEnd(max);val fold=cut<e.body.length
            body.maxLines = if (isOpen || !fold) Int.MAX_VALUE else max
            body.ellipsize = if (isOpen || !fold) null else TextUtils.TruncateAt.END
            val lv=e.level; val dark=UiTheme.isDark(ctx)
            val tone=when(lv) {
                "E","F","A" -> if(dark) 0xffffb4ab.toInt() else 0xffa82935.toInt()
                "W" -> if(dark) 0xffffbf79.toInt() else 0xff854100.toInt()
                "I" -> if(dark) 0xff85d9a7.toInt() else 0xff216943.toInt()
                "D" -> if(dark) 0xffa9c9ff.toInt() else 0xff245bb0.toInt()
                else -> if(dark) 0xffc2c6cf.toInt() else 0xff4f5863.toInt()
            }
            badge.text=lv;badge.contentDescription="日志级别 $lv";badge.background=skin(tone,5)
            badge.setTextColor(if(dark) 0xff16191d.toInt() else Color.WHITE)
            tag.text=e.tag.ifEmpty{"旧记录"};metadata.text=listOf("${e.date} ${e.time}".trim(),LogCategory.of(e.tag).label).filter{it.isNotBlank()}.joinToString(" · ")
            body.text=if(!isOpen && fold) e.body.substring(0,cut)+"…" else e.body
            body.contentDescription=null;expand.visibility=if(fold)View.VISIBLE else View.GONE;expand.text=if(isOpen)"收起" else "展开"
            listOf(expand,card).forEach { view -> if(fold){view.setOnClickListener {
                if(!tab.expanded.add(e.id)) tab.expanded.remove(e.id);bind(e)
            };view.isFocusable=true} else {view.setOnClickListener(null);view.isClickable=false;view.isFocusable=false} }
        }
    }
    private inner class EntryAdapter:BaseAdapter() {
        var rows:List<LogEntry> = emptyList()
        override fun getCount()=rows.size + if(tab.page?.next!=null)1 else 0
        override fun getItem(i:Int):LogEntry?=rows.getOrNull(i)
        override fun getItemId(i:Int)=getItem(i)?.id ?: Long.MIN_VALUE
        override fun getViewTypeCount()=2
        override fun getItemViewType(i:Int)=if(i<rows.size)0 else 1
        override fun getView(i:Int,recycled:View?,parent:ViewGroup):View {
            val item=getItem(i)
            if(item==null){val b=(recycled as? TextView) ?: chip("","载入更早的日志记录"){load(true)}; b.text=if(pending)"正在读取…" else "载入更早记录";return b}
            val holder=(recycled?.tag as? Holder) ?: Holder();holder.shape(i==0,i==rows.lastIndex);holder.bind(item);return holder.box
        }
    }
    fun close(){if(closed)return;closed=true;++revision; finishRefresh()
        if(::list.isInitialized)(list as? RubberListView)?.let{it.setPullFrozen(false);it.releasePull()}
        dropdown.dismiss(); datesTask?.cancel(true); main.removeCallbacksAndMessages(null);task?.cancel(true);io.shutdownNow()
        // ★ 2026-12-04：tab 切换动画也要取消（见 animateListFromTab 的字段注释）
        tabAnimator?.cancel(); tabAnimator = null
        if(::root.isInitialized){root.removeCallbacks(syncGeometry);root.setOnApplyWindowInsetsListener(null);if(root.viewTreeObserver.isAlive)root.viewTreeObserver.removeOnGlobalLayoutListener(windowLayout)}
        dialog?.dismiss();dialog=null;if(::list.isInitialized){list.setOnScrollListener(null);list.adapter=null};adapter.rows=emptyList();tabs.forEach{it.page=null;it.expanded.clear()};actions.detach()}
}

private data class LogSpan(val start:Int,val end:Int) {
    fun label()=if(this==ALL) "全部时间" else "${AnchoredLogMenu.clock(start)}–${AnchoredLogMenu.clock(end)}"
    fun matches(time:String):Boolean {
        if(this==ALL)return true
        val minute=AnchoredLogMenu.minute(time.take(5)) ?: return false // A legacy line without a time cannot match an interval.
        return minute in start..end
    }
    companion object { val ALL=LogSpan(0,1439) }
}
private data class LogQuery(val crash:Boolean,val date:String,val category:String,val level:String,val query:String,val span:LogSpan)
private data class LogEntry(val id:Long,val level:String,val tag:String,val date:String,val time:String,val body:String) {
    fun previewEnd(lines:Int):Int { var cnt=1;val bound=if(lines>5)1600 else 580
        for(i in 0 until minOf(body.length,bound)) if(body[i]=='\n' && ++cnt>lines)return i
        return minOf(body.length,bound)
    }
}
private data class Cursor(val file:Int,val pos:Long)
private data class LogSlice(val rows:List<LogEntry>,val selectedDate:String,val next:Cursor?)

/** Tail-first pages; only the Date chooser enumerates the complete set of dates, without retaining the lines. */
private object LogWindow {
    private const val WINDOW=384*1024L
    private const val PAGE=96
    private const val LINE=16*1024
    private val run=Regex("""^([VDIWEAF])/(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d\.\d{3})\s+([^:\s]+):\s?(.*)$""")
    private val crash=Regex("""^===\s*(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d)\s*·\s*thread=(.*?)\s*===$""")
    private val old=Regex("""^([A-Za-z_][A-Za-z0-9_]{1,24}):\s(.*)$""")
    private fun files(c:Boolean):List<File> { val base=(if(c) Logger.crashFile() else Logger.currentFile()) ?: return emptyList()
        return if(c) listOf(base) else listOf(base)+(1..3).map { File(base.parentFile,"${base.name}.$it") } }
    private fun cancel(test:()->Boolean){if(test())throw InterruptedIOException()}
    fun dates(c:Boolean,stop:()->Boolean):List<String> {
        val dates=mutableSetOf<String>();for(f in files(c)) {cancel(stop);if(!f.isFile)continue
            f.bufferedReader().useLines { lines -> lines.forEach { line -> cancel(stop)
                (if(c) crash else run).find(line.take(200))?.let { dates.add(it.groupValues[if(c)1 else 2]) }
            } }
        };return dates.sortedDescending()
    }
    fun read(q:LogQuery,from:Cursor?,stop:()->Boolean):LogSlice {
        val fs=files(q.crash);val rows=ArrayList<LogEntry>();var day=q.date;var inspected=0L
        for(index in (from?.file ?: 0) until fs.size) {
            cancel(stop);val f=fs[index];if(!f.isFile)continue
            RandomAccessFile(f,"r").use { source ->
                var pos=if(from?.file==index) minOf(from.pos,source.length()) else source.length()
                val reader=Reverse(source,pos);val tail=java.util.ArrayDeque<String>();var chars=0;var clipped=false
                val legacyDay by lazy { SimpleDateFormat("yyyy-MM-dd",Locale.US).format(Date(f.lastModified())) }
                while(pos>0) {
                    cancel(stop);val end=pos;val line=reader.previous();pos=reader.pos;inspected+=end-pos
                    val m=if(q.crash) crash.matchEntire(line) else run.matchEntire(line)
                    val legacy=if(m==null && !q.crash) old.matchEntire(line) else null
                    if(m==null && legacy==null && pos>0){
                        if(chars+line.length<LINE) {tail.addFirst(line);chars+=line.length+1} else clipped=true
                        continue
                    }
                    val g=m?.groupValues
                    val d=when { g==null -> legacyDay; q.crash -> g[1]; else -> g[2] }
                    if(day.isEmpty())day=d
                    val lv=if(q.crash)"E" else g?.get(1) ?: "L"; val tag=if(q.crash)"crash" else g?.get(4) ?: legacy?.groupValues?.get(1).orEmpty()
                    val time=if(q.crash)g?.get(2).orEmpty() else g?.get(3).orEmpty()
                    if(d==day && q.span.matches(time) && (q.level.isEmpty() || lv in q.level) && (q.category.isEmpty() || LogCategory.of(tag).key==q.category)) {
                        val first=if(q.crash)g?.get(3)?.let{"线程：$it"} ?: line else g?.get(5) ?: legacy?.groupValues?.get(2) ?: line
                        val body=buildString {append(first);if(clipped)append("\n〔过长记录，部分内容省略〕");for(s in tail){append('\n');append(s)}}.trimEnd()
                        if(q.query.isEmpty() || tag.contains(q.query,true) || body.contains(q.query,true)) rows.add(LogEntry((index.toLong() shl 52)+pos,lv,tag,d,time,body))
                    }
                    tail.clear();chars=0;clipped=false
                    val next=if(pos>0)Cursor(index,pos)else if(index<fs.lastIndex) Cursor(index+1,Long.MAX_VALUE)else null
                    if(rows.size>=PAGE || inspected>=WINDOW) return LogSlice(rows,day,next)
                }
            }
        };return LogSlice(rows,day,null)
    }
    private class Reverse(private val f:RandomAccessFile,var pos:Long) {
        private val block=ByteArray(8192);private val scratch=ByteArray(LINE);private var start=-1L;private var length=0
        private fun byte(at:Long):Byte { if(at<start || at>=start+length){start=(at/block.size)*block.size;f.seek(start);length=f.read(block);if(length<=0)throw java.io.EOFException()};return block[(at-start).toInt()] }
        fun previous():String { if(pos>0 && byte(pos-1)=='\n'.code.toByte())pos--
            val end=pos;while(pos>0 && byte(pos-1)!='\n'.code.toByte())pos--
            val n=minOf((end-pos).coerceAtLeast(0),LINE.toLong()).toInt();for(i in 0 until n)scratch[i]=byte(pos+i)
            val trimmed=if(n>0&&scratch[n-1]=='\r'.code.toByte())n-1 else n
            return String(scratch,0,trimmed,Charsets.UTF_8) + if (end-pos > LINE) "〔单行过长，已截取〕" else ""
        }
    }
}
