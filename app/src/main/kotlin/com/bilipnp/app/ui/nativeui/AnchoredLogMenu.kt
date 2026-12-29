package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.TextView
import java.util.Locale

/** A single anchored component for filter fields, their options and ordinary log actions. */
internal class AnchoredLogMenu(private val host: Context) {
    // Recomputed on every open: a cached page can outlive a light/dark or system-mode change.
    private var ctx: Context = host
    data class Item(val title: String, val value: String = "", val selected: Boolean = false,
        val submenu: Boolean = false, val enabled: Boolean = true, val icon: String = "", val click: () -> Unit)

    private var popup: PopupWindow? = null
    private var anchorView: View? = null
    private var serial = 0L
    private var screen = ""
    private var containerView: View? = null
    /** 顶部按钮里正被菜单「吞掉」的图标所属按钮（筛选/更多）；菜单链全部关闭时恢复。 */
    private var animatedAnchor: View? = null
    private var animatedWindow = false
    private var collapsing = false
    private var keepGlyphHiddenOnNextDismiss = false
    private var pendingReveal: android.view.ViewTreeObserver.OnPreDrawListener? = null
    // 从按钮矩形展开/收回：起始变换（把菜单容器缩到与按钮完全重合的位置与大小）。
    private var fromTransX = 0f
    private var fromTransY = 0f
    private var fromScaleX = 1f
    private var fromScaleY = 1f
    // 按钮→菜单的 morph：按钮截图（起始外观）与菜单面板（结束外观）交叉淡入淡出。
    private var morphSnapshot: ImageView? = null
    private var morphPanel: View? = null
    private fun px(n: Int) = NativeUi.px(ctx, n)
    private fun rounded(color: Int, radius: Int = 16, edge: Boolean = false) = GradientDrawable().apply {
        cornerRadius = px(radius).toFloat(); setColor(color)
        if (edge) setStroke(px(1).coerceAtLeast(1), UiTheme.withAlpha(UiTheme.text(ctx), if (UiTheme.isDark(ctx)) 44 else 30))
    }
    private val detach = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) { dismiss() }
    }
    private fun text(s: String, size: Float, prominent: Boolean = false) = TextView(ctx).apply {
        text=s; textSize=size * UiTheme.fontScale(); includeFontPadding=false
        typeface=Typeface.create(if(prominent) "sans-serif-medium" else "sans-serif",Typeface.NORMAL)
        setTextColor(if(prominent) UiTheme.text(ctx) else UiTheme.textDim(ctx)); gravity=Gravity.CENTER_VERTICAL
    }
    // Selection is carried by the row colour/highlight; only a nested submenu needs a glyph.
    private fun marker(item:Item)=if(item.submenu) "›" else ""
    private fun textWidth(probe:TextView, value:String) = if(value.isEmpty()) 0 else
        kotlin.math.ceil(android.text.Layout.getDesiredWidth(value,probe.paint).toDouble()).toInt()
    private fun itemWidth(items:List<Item>):Int {
        // Use the exact TextViews' typefaces, module and Android text scales. LayoutParams allocate
        // the status/value on a second line, so it competes with (not adds to) the title width.
        val title=text("",15f,true);val value=text("",12f);val icon=text("",17f,true)
        return items.maxOfOrNull { item ->
            val mark=marker(item)
            // 26dp row insets + 16dp container/list padding + optional trailing glyph.
            // 28dp symmetric row insets + 16dp container/list padding; the measured text should
            // occupy the rest exactly, with no wide blank strip on the right.
            px(46) + maxOf(textWidth(title,item.title),textWidth(value,item.value)) +
                if(mark.isEmpty()) 0 else px(8)+textWidth(icon,mark)
        } ?: px(48)
    }
    private fun clockFieldWidth():Int {
        val label=text("",12f);val edit=EditText(ctx).apply{setSingleLine(true);inputType=InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME;textSize=16f*UiTheme.fontScale()}
        return maxOf(px(48),textWidth(edit,"88:88")+px(24),textWidth(label,"开始时间"),textWidth(label,"结束时间"))
    }

    // ---------------------------------------------------------------- 顶栏图标动画（2026-12-28）

    /**
     * 顶部栏按钮里被菜单「吞掉」的图标：只认 ShellView 给 glyph 打的 [GLYPH_TAG]。
     * 不能再用「ViewGroup 的第一个子 View」兜底——设置页下拉的锚点是行尾 `tail`（值文本 + 箭头），
     * 第一个子 View 是文字，当成图标隐藏/回弹会把当前值文字缩掉。
     */
    private fun glyphOf(anchor: View?): View? {
        val vg = anchor as? ViewGroup ?: return null
        for (i in 0 until vg.childCount) {
            val c = vg.getChildAt(i)
            if (c.tag == GLYPH_TAG) return c
        }
        return null
    }

    /**
     * 菜单展开时隐藏锚点上的可见内容：
     * - 顶部栏按钮（带 [GLYPH_TAG] 的图标）：图标先弹一下再缩小淡出；
     * - 其它锚点（设置页行尾的当前值文字 + 下拉箭头 / 下拉按钮）：直接把锚点自身淡出隐藏，
     *   菜单收回后再显示回来（用户要求：菜单弹出时文字和下拉符号要消失）。
     */
    private fun hideAnchorGlyph(anchor: View) {
        val g = glyphOf(anchor)
        if (g == null) { hideAnchorItself(anchor); return }
        // 子菜单替换父菜单：图标早已隐藏，保持隐藏，不要重新播放一遍消失动画。
        if (animatedAnchor === anchor && g.alpha <= 0.01f) return
        if (animatedAnchor != null && animatedAnchor !== anchor) restoreGlyphIfNeeded()
        animatedAnchor = anchor
        g.animate().cancel()
        if (!UiPrefs.motionOn()) {
            g.alpha = 0f; g.scaleX = 0.2f; g.scaleY = 0.2f
            return
        }
        g.animate().scaleX(1.14f).scaleY(1.14f).alpha(1f).setDuration(70L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction {
                if (animatedAnchor === anchor) {
                    g.animate().scaleX(0.2f).scaleY(0.2f).alpha(0f).setDuration(170L)
                        .setInterpolator(AccelerateInterpolator(1.4f)).start()
                }
            }.start()
    }

    /** 非顶部锚点（设置页行尾值文字+箭头等）：菜单打开期间直接隐藏锚点自身（文字、符号都不显示，不做任何缩放/展开动画）。 */
    private fun hideAnchorItself(anchor: View) {
        if (animatedAnchor === anchor && anchor.alpha <= 0.01f) return
        if (animatedAnchor != null && animatedAnchor !== anchor) restoreGlyphIfNeeded()
        animatedAnchor = anchor
        anchor.animate().cancel()
        anchor.scaleX = 1f; anchor.scaleY = 1f
        anchor.alpha = 0f
    }

    /** 从锚点矩形展开时：菜单首帧完全盖住锚点矩形，锚点可见内容直接隐藏（被菜单盖住），无需再播放淡出。 */
    private fun coverAnchorGlyph(anchor: View) {
        val g = glyphOf(anchor)
        if (g == null) { hideAnchorItself(anchor); return }
        if (animatedAnchor != null && animatedAnchor !== anchor) restoreGlyphIfNeeded()
        animatedAnchor = anchor
        g.animate().cancel()
        g.alpha = 0f; g.scaleX = 0.2f; g.scaleY = 0.2f
    }

    /** 菜单收回到锚点后：顶部按钮图标带回弹地重新出现；其它锚点（文字 + 下拉符号）淡入显示回来。 */
    private fun restoreGlyphIfNeeded() {
        val a = animatedAnchor ?: return
        animatedAnchor = null
        val g = glyphOf(a)
        if (g == null) {
            // 非顶部锚点（设置页行尾的当前值文字 + 下拉箭头）：菜单关闭后直接恢复显示，不做缩放/展开/淡入动画。
            a.animate().cancel()
            a.scaleX = 1f; a.scaleY = 1f
            a.alpha = 1f
            return
        }
        g.animate().cancel()
        if (!UiPrefs.motionOn()) {
            g.alpha = 1f; g.scaleX = 1f; g.scaleY = 1f
            return
        }
        g.alpha = 0f
        g.scaleX = 0.2f; g.scaleY = 0.2f
        g.animate().alpha(1f).scaleX(1.14f).scaleY(1.14f).setDuration(120L)
            .setInterpolator(DecelerateInterpolator(1.5f))
            .withEndAction {
                g.animate().scaleX(1f).scaleY(1f).setDuration(230L)
                    .setInterpolator(OvershootInterpolator(1.8f)).start()
            }.start()
    }

    private fun cancelCollapse() {
        collapsing = false
        pendingReveal?.let { l -> containerView?.viewTreeObserver?.removeOnPreDrawListener(l) }
        pendingReveal = null
        containerView?.animate()?.cancel()
        morphSnapshot?.animate()?.cancel()
        morphPanel?.animate()?.cancel()
    }

    /** 立即关掉当前这一层（用于子菜单替换父菜单：图标保持隐藏，不播放恢复）。 */
    private fun dismissExistingForReplace() {
        cancelCollapse()
        val w = popup ?: return
        keepGlyphHiddenOnNextDismiss = true
        w.dismiss()
        keepGlyphHiddenOnNextDismiss = false
        containerView = null
        animatedWindow = false
    }

    /** 立即关闭（页面销毁 / 换肤重建）。 */
    fun dismiss() {
        cancelCollapse()
        val w = popup
        if (w != null) w.dismiss()
        containerView = null
        animatedWindow = false
        restoreGlyphIfNeeded()
    }

    /** 菜单收回到顶部按钮后关闭；[onDone] 在收起动画结束后执行（选项点击先收菜单再执行动作）。 */
    fun dismissAnimated(onDone: (() -> Unit)? = null) {
        collapseAndDismiss(restoreGlyph = true, onDone = onDone)
    }

    private fun collapseAndDismiss(restoreGlyph: Boolean, onDone: (() -> Unit)? = null) {
        val w = popup
        val c = containerView
        if (w == null || c == null || collapsing) return
        if (!UiPrefs.motionOn() || !animatedWindow) {
            collapsing = false
            if (!restoreGlyph) keepGlyphHiddenOnNextDismiss = true
            w.dismiss()
            keepGlyphHiddenOnNextDismiss = false
            containerView = null
            animatedWindow = false
            if (restoreGlyph) restoreGlyphIfNeeded()
            onDone?.invoke()
            return
        }
        collapsing = true
        pendingReveal?.let { l -> c.viewTreeObserver.removeOnPreDrawListener(l) }
        pendingReveal = null
        // 顶部按钮：菜单缩回按钮矩形时面板淡出、按钮截图淡入（看起来是菜单变回按钮）；
        // 设置页行尾锚点没有截图：面板保持不透明，整块菜单直接缩回文字位置，结束后 dismiss 再显示文字+箭头。
        if (morphSnapshot?.drawable != null) {
            morphSnapshot?.let { s -> s.animate().cancel(); s.animate().alpha(1f).setDuration(220L).start() }
            morphPanel?.let { p -> p.animate().cancel(); p.animate().alpha(0f).setDuration(180L).start() }
        }
        c.animate().cancel()
        c.animate().translationX(fromTransX).translationY(fromTransY)
            .scaleX(fromScaleX).scaleY(fromScaleY)
            .setDuration(240L)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                collapsing = false
                if (popup === w) {
                    if (!restoreGlyph) keepGlyphHiddenOnNextDismiss = true
                    w.dismiss()
                    keepGlyphHiddenOnNextDismiss = false
                }
                containerView = null
                animatedWindow = false
                if (restoreGlyph) restoreGlyphIfNeeded()
                onDone?.invoke()
            }.start()
    }

    fun isCurrent(ticket: Long): Boolean = serial == ticket && popup?.isShowing == true

    /** All levels use the same physical anchor; no submenu gets a separate modal window. */
    fun show(anchor: View, page: String, title: String, items: List<Item>, back: (() -> Unit)? = null, toggle: Boolean=false, expandFromAnchor: Boolean = false): Long {
        if (toggle && popup?.isShowing==true && anchorView===anchor && screen==page) { collapseAndDismiss(true); return -1L }
        // 只有真的有标题行（title 非空 → open() 会加 48dp 的 head）时才把这段高度算进菜单高度；
        // 无标题菜单（日志页筛选根菜单、更多菜单）不再多算 48dp，否则列表下面会空出一截。
        val headHeight = if (title.isNotBlank()) px(48) else 0
        return open(anchor,page,title,back,false,{ itemWidth(items) }, expandFromAnchor) { box,_ -> fill(box,items)+headHeight }
    }

    /** Headerless variant for settings rows. Width is measured from the exact option text. */
    fun showOptions(anchor: View, page: String, items: List<Item>, expandFromAnchor: Boolean = false): Long =
        open(anchor,page,"",null,false,{ itemWidth(items) }, expandFromAnchor) { box,_ -> fill(box,items) }

    private fun fill(box: LinearLayout, items: List<Item>): Int {
        fun activate(item: Item) {
            if (!item.enabled || collapsing) return
            // 普通选项：菜单先收回按钮、图标回来，再执行动作；带 › 的子菜单：图标保持隐藏，收起后展开下一层。
            collapseAndDismiss(restoreGlyph = !item.submenu) { item.click() }
        }
        val rows=ListView(ctx).apply {
            divider=null; dividerHeight=0; isVerticalScrollBarEnabled=true; cacheColorHint=0
            selector=UiTheme.rowRipple(ctx); setPadding(px(4),0,px(4),0)
            adapter=object : BaseAdapter() {
                override fun getCount()=items.size
                override fun getItem(i:Int)=items[i]
                override fun getItemId(i:Int)=i.toLong()
                override fun areAllItemsEnabled()=items.all { it.enabled }
                override fun isEnabled(position:Int)=items[position].enabled
                override fun getView(i:Int,convert:View?,parent:ViewGroup):View {
                    val group=(convert as? LinearLayout) ?: LinearLayout(ctx).apply {
                        orientation=LinearLayout.VERTICAL
                        val row=LinearLayout(ctx).apply { gravity=Gravity.CENTER_VERTICAL; minimumHeight=px(48);setPadding(px(14),px(5),px(14),px(5)) }
                        // 第 0 格：可选的行首图标（[Item.icon]，FeatureOverview 的线性符号）；无图标时 GONE 不占位。
                        row.addView(FrameLayout(ctx).apply { visibility=View.GONE },
                            LinearLayout.LayoutParams(px(24),px(24)).apply{ marginEnd=px(12) })
                        val labels=LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL }
                        labels.addView(text("",15f,true).apply { maxLines=1;ellipsize=TextUtils.TruncateAt.END });labels.addView(text("",12f))
                        row.addView(labels,LinearLayout.LayoutParams(0,-2,1f));row.addView(text("",17f,true),LinearLayout.LayoutParams(-2,-2));addView(row)
                        addView(View(ctx).apply{setBackgroundColor(UiTheme.withAlpha(UiTheme.text(ctx),28))},LinearLayout.LayoutParams(-1,1).apply{marginStart=px(14);marginEnd=px(14)})
                    }
                    val item=items[i]; val row=group.getChildAt(0) as LinearLayout;val labels=row.getChildAt(1) as LinearLayout
                    group.isClickable = true
                    group.setOnClickListener { activate(item) }
                    val iconBox=row.getChildAt(0) as FrameLayout
                    iconBox.removeAllViews()
                    if(item.icon.isNotBlank()) {
                        iconBox.visibility=View.VISIBLE
                        iconBox.addView(FeatureOverview.glyph(ctx,item.icon),FrameLayout.LayoutParams(px(24),px(24)))
                    } else iconBox.visibility=View.GONE
                    (labels.getChildAt(0) as TextView).apply { text=item.title;setTextColor(if(item.selected)UiTheme.primary(ctx) else UiTheme.text(ctx)) }
                    (labels.getChildAt(1) as TextView).apply{text=item.value;visibility=if(item.value.isBlank()) View.GONE else View.VISIBLE}
                    (row.getChildAt(2) as TextView).apply { val mark=marker(item);text=mark;setPaddingRelative(if(mark.isEmpty()) 0 else px(8),0,0,0);setTextColor(UiTheme.primary(ctx)) }
                    row.background=if(item.selected)rounded(UiTheme.secondaryContainer(ctx),10) else null
                    group.alpha=if(item.enabled)1f else .7f;group.isSelected=item.selected
                    group.getChildAt(1).visibility=if(i==items.lastIndex)View.INVISIBLE else View.VISIBLE
                    group.contentDescription=listOf(item.title,item.value,if(item.selected) "已选中" else "").filter{it.isNotBlank()}.joinToString("，")
                    return group
                }
            }
            setOnItemClickListener { _,_,p,_ -> items.getOrNull(p)?.let { activate(it) } }
        }
        box.addView(rows,LinearLayout.LayoutParams(-1,0,1f))
        // Container padding is 8dp total; rows include their 1dp inset divider. The ListView
        // itself has no vertical padding, so the top and bottom gaps are identical.
        return px(8)+px(49)*items.size.coerceIn(1,7)
    }

    fun customTime(anchor: View, from: String, to: String, back: () -> Unit, apply: (Int,Int)->Unit, expandFromAnchor: Boolean = false) {
        open(anchor,"custom","自定义时段",back,true,{
            maxOf(px(40)+2*clockFieldWidth(),px(32)+textWidth(text("",11f),"同一日期，含起止分钟。"))
        }, expandFromAnchor) { box,width ->
            val stack=width < px(40)+2*clockFieldWidth()
            val panel=LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL;setPadding(px(12),px(3),px(12),px(10)) }
            val row=LinearLayout(ctx).apply { orientation=if(stack)LinearLayout.VERTICAL else LinearLayout.HORIZONTAL }
            fun clock(name:String,initial:String):EditText {
                val group=LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL}
                group.addView(text(name,12f));val edit=EditText(ctx).apply {
                    contentDescription=name;setSingleLine(true);inputType=InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_TIME
                    filters=arrayOf(InputFilter.LengthFilter(5));setText(initial);setSelectAllOnFocus(true);textSize=16f*UiTheme.fontScale();hint="HH:mm"
                    applyEditorPalette(this,host);setPadding(px(8),0,px(8),0);background=rounded(UiTheme.sheet(ctx),8,true)
                };group.addView(edit,LinearLayout.LayoutParams(-1,px(48)))
                val lp=if(stack) LinearLayout.LayoutParams(-1,-2).apply { if(row.childCount>0)topMargin=px(6) }
                     else LinearLayout.LayoutParams(0,-2,1f).apply { if(row.childCount>0)marginStart=px(8) }
                row.addView(group,lp);return edit
            }
            val start=clock("开始时间",from);val end=clock("结束时间",to)
            panel.addView(row);val hint=text("同一日期，含起止分钟。",11f);panel.addView(hint,LinearLayout.LayoutParams(-1,px(28)))
            val ok=text("应用时段",15f,true).apply{gravity=Gravity.CENTER;isFocusable=true;setTextColor(UiTheme.primary(ctx));background=rounded(UiTheme.secondaryContainer(ctx),10);foreground=UiTheme.rowRipple(ctx)}
            fun save(){val a=minute(start.text.toString());val b=minute(end.text.toString());when{
                a==null || b==null->{hint.text="请输入有效的 HH:mm（00:00 至 23:59）";hint.announceForAccessibility(hint.text)}
                a>b->{hint.text="结束时间应不早于开始时间";hint.announceForAccessibility(hint.text)}
                else->{dismissAnimated { apply(a,b) }}
            }}
            ok.setOnClickListener {save()};end.imeOptions=EditorInfo.IME_ACTION_DONE
            end.setOnEditorActionListener { _,action,_ -> if(action==EditorInfo.IME_ACTION_DONE){save();true}else false }
            panel.addView(ok,LinearLayout.LayoutParams(-1,px(48)));box.addView(android.widget.ScrollView(ctx).apply{addView(panel)},LinearLayout.LayoutParams(-1,0,1f))
            panel.measure(View.MeasureSpec.makeMeasureSpec((width-px(8)).coerceAtLeast(1),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            px(56)+panel.measuredHeight
        }
    }

    private fun open(anchor:View,page:String,title:String,back:(()->Unit)?,edit:Boolean,bodyWidth:()->Int,expandFromAnchor:Boolean,body:(LinearLayout,Int)->Int):Long {
        dismissExistingForReplace(); if(!anchor.isAttachedToWindow || !anchor.isShown || anchor.windowToken==null)return -1L
        ctx = UiTheme.controlContext(host)
        val rect=Rect();anchor.getWindowVisibleDisplayFrame(rect)
        val at=IntArray(2);anchor.getLocationOnScreen(at)
        val availableWidth=(rect.width().takeIf{it>0} ?: anchor.rootView.width).coerceAtLeast(1)
        val cap=(availableWidth-px(16)).coerceAtLeast(1)
        val hasHead=title.isNotBlank()
        val titleWidth=if(hasHead)px(26)+(if(back==null) 0 else px(48))+textWidth(text("",16f,true),title) else 0
        val natural=maxOf(px(48),titleWidth,bodyWidth())
        // 所有下拉菜单统一固定宽度（[MENU_WIDTH_DP]，当前 200dp）；窄屏时仍受可用宽度 cap 限制。
        val w=minOf(px(MENU_WIDTH_DP),cap)
        val container=LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL;isFocusableInTouchMode=true;setPadding(px(4),px(4),px(4),px(4)) }
        if(hasHead){
            val head=LinearLayout(ctx).apply{gravity=Gravity.CENTER_VERTICAL;setPadding(px(8),0,px(10),0)}
            if(back!=null)head.addView(text("‹",25f,true).apply{contentDescription="返回上一级菜单";gravity=Gravity.CENTER;isFocusable=true
                foreground=UiTheme.rowRipple(ctx);setOnClickListener{collapseAndDismiss(false){back()}}},LinearLayout.LayoutParams(px(48),px(48)))
            head.addView(text(title,16f,true).apply{contentDescription=title;minHeight=px(48);maxLines=3;ellipsize=TextUtils.TruncateAt.END},LinearLayout.LayoutParams(0,-2,1f));container.addView(head)
        }
        val preferred=body(container,w)
        val radius=if(UiTheme.isMiuix(host)) 20 else 16
        val bg=rounded(UiTheme.container(ctx),radius,true)
        container.background=bg;container.clipToOutline=true;container.requestFocus()
        val offset=px(4);val below=rect.bottom-at[1]-anchor.height-offset-px(6)
        // 锚点分两类：
        // ① 顶部栏按钮（带 GLYPH_TAG 的图标）：按钮截图 → 菜单的 morph 展开/收回，图标隐藏、收回时回弹；
        // ② 设置页行尾的当前值文字 + 下拉箭头等普通锚点：**菜单面板自己**从文字位置放大展开/缩回
        //    （不做「文字截图被拉伸成菜单」的展开动画）；菜单打开期间文字+箭头直接隐藏，关闭后直接恢复显示。
        val topBarGlyph = glyphOf(anchor)
        val animateFromAnchor = expandFromAnchor && UiPrefs.motionOn()
        val anchoredPlacement = expandFromAnchor
        val shift = 0
        val left=(at[0]+anchor.width-w).coerceIn(rect.left,(rect.right-w).coerceAtLeast(rect.left))
        val frame: FrameLayout? = if (animateFromAnchor) FrameLayout(ctx).apply { clipChildren = false; clipToPadding = false } else null
        val rootView: View = frame ?: container
        val win = PopupWindow(rootView, w, -2, true)
        // 菜单最终位置：锚定模式（顶部按钮 / 设置页下拉）——菜单上沿=锚点上沿、右沿=锚点右沿，
        // 直接盖住锚点（设置页就是「选项后面显示的选中项文字 + 下拉符号」处），不再挂到文字下面；
        // 若下方放不下完整菜单，则把菜单上移贴住可视区底部（仍盖住锚点）。
        // 非锚定模式保持旧行为：挂在锚点下方（空间不够 PopupWindow 自动上翻）。
        val bottomPad = px(8)
        val finalHeight: Int
        val finalTop: Int
        if (anchoredPlacement) {
            val maxH = (rect.height() - bottomPad * 2).coerceAtLeast(1)
            finalHeight = preferred.coerceIn(1, maxH)
            finalTop = if (at[1] + finalHeight + bottomPad <= rect.bottom) at[1]
            else (rect.bottom - finalHeight - bottomPad).coerceAtLeast(rect.top + bottomPad)
        } else {
            val space = if (below >= px(125)) below else win.getMaxAvailableHeight(anchor, offset)
            finalHeight = minOf(preferred, space.coerceAtLeast(1))
            finalTop = at[1] + anchor.height + offset
        }
        // showAsDropDown 的 y 偏移相对 anchor 底部：windowTop = anchor.bottom + dropY。
        val dropY = finalTop - (at[1] + anchor.height)
        var transformTarget: View = container
        if (frame != null) {
            // 按钮截图：仅顶部栏按钮（带 GLYPH_TAG）使用「按钮外观变形展开」；
            // 设置页行尾锚点不截图——后面的文字和下拉箭头不做任何缩放/展开动画（直接隐藏），
            // 只有菜单面板自己从文字位置放大展开。
            val shot = if (topBarGlyph != null) runCatching {
                val bmp = Bitmap.createBitmap(anchor.width.coerceAtLeast(1), anchor.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                anchor.draw(Canvas(bmp))
                bmp
            }.getOrNull() else null
            val snapshot = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setImageBitmap(shot)
                alpha = 1f
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val group = FrameLayout(ctx).apply {
                clipChildren = false; clipToPadding = false
                addView(container, FrameLayout.LayoutParams(w, finalHeight))
                if (shot != null) addView(snapshot, FrameLayout.LayoutParams(w, finalHeight))
            }
            frame.addView(group, FrameLayout.LayoutParams(w, finalHeight).apply { topMargin = shift })
            transformTarget = group
            morphSnapshot = snapshot
            morphPanel = container
            win.width = w
            win.height = shift + finalHeight
        } else {
            win.width = w
            win.height = finalHeight
        }
        win.apply {
            isOutsideTouchable=true;isClippingEnabled=true;elevation=px(7).toFloat()
            if (animateFromAnchor) setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            else setBackgroundDrawable(rounded(UiTheme.container(ctx),radius,true))
            inputMethodMode=if(edit)PopupWindow.INPUT_METHOD_NEEDED else PopupWindow.INPUT_METHOD_NOT_NEEDED
            softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }
        if (animateFromAnchor) {
            // 起始变换（锚点矩形 → 菜单矩形）的预估值；真正的首帧变换在 revealStart 里按窗口实际落点再校正。
            fromScaleX = anchor.width / w.toFloat()
            fromScaleY = anchor.height / finalHeight.toFloat()
            fromTransX = at[0] - left.toFloat()
            fromTransY = at[1] - finalTop.toFloat()
            // 起始外观＝锚点截图（1:1 与锚点重合），菜单面板先完全透明；
            // 设置页行尾锚点没有截图（morphSnapshot 无图），菜单面板保持不透明、由自身缩放完成展开。
            container.alpha = if (morphSnapshot?.drawable != null) 0f else 1f
            morphSnapshot?.alpha = 1f
        }
        val ticket=++serial;screen=page;popup=win;anchorView=anchor;containerView=transformTarget;animatedWindow=animateFromAnchor
        anchor.addOnAttachStateChangeListener(detach)
        fun cleanup(){ if(popup===win){anchor.removeOnAttachStateChangeListener(detach);popup=null;anchorView=null;screen="";serial++
            pendingReveal?.let { l -> container.viewTreeObserver.removeOnPreDrawListener(l) }; pendingReveal=null
            if(containerView===transformTarget) containerView=null; animatedWindow=false
            morphSnapshot?.animate()?.cancel(); morphPanel?.animate()?.cancel()
            morphSnapshot=null; morphPanel=null
            val keep=keepGlyphHiddenOnNextDismiss; keepGlyphHiddenOnNextDismiss=false
            if(!keep) restoreGlyphIfNeeded()
        } }
        win.setOnDismissListener { cleanup() }
        // 点菜单外（含窗口上沿透明区＝顶部按钮位置）或按返回键：先播收回动画再真正关闭。
        win.setTouchInterceptor { _, ev ->
            if (collapsing) return@setTouchInterceptor true
            when (ev.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> { collapseAndDismiss(true); true }
                MotionEvent.ACTION_DOWN -> {
                    val inside = ev.x >= 0 && ev.x <= w && ev.y >= shift && ev.y <= shift + finalHeight
                    if (!inside) { collapseAndDismiss(true); true } else false
                }
                else -> false
            }
        }
        container.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) { collapseAndDismiss(true); true } else false
        }
        // 展开动画必须等弹窗完成首次布局、真正要绘制时才启动：showAsDropDown 后窗口 attach/measure
        // 需要若干帧，若在 show 后立刻 start 动画，等弹窗第一次画出来时进度已过大半，看起来就不像从按钮展开。
        val revealStart = object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                container.viewTreeObserver.removeOnPreDrawListener(this)
                if (pendingReveal === this) pendingReveal = null
                if (popup !== win || !container.isAttachedToWindow) return true
                if (animateFromAnchor) {
                    // 弹窗已完成首次布局：读窗口真实落点，把起始变换设成「锚点矩形」。
                    // 顶部按钮锚点：窗口上沿=按钮上沿；设置页下拉锚点：窗口可能在锚点下方或翻到上方，
                    // 用实际 origin 反算，保证首帧截图 1:1 盖在锚点矩形上，再放大/平移到菜单最终位置。
                    val origin = IntArray(2)
                    rootView.getLocationOnScreen(origin)
                    fromScaleX = anchor.width / w.toFloat()
                    fromScaleY = anchor.height / finalHeight.toFloat()
                    fromTransX = at[0] - origin[0].toFloat()
                    fromTransY = at[1] - origin[1].toFloat()
                    transformTarget.pivotX = 0f; transformTarget.pivotY = 0f
                    transformTarget.scaleX = fromScaleX; transformTarget.scaleY = fromScaleY
                    transformTarget.translationX = fromTransX; transformTarget.translationY = fromTransY
                    // 顶部按钮隐藏图标（带回弹恢复）；设置页行尾锚点隐藏文字+下拉箭头（淡入恢复）。
                    coverAnchorGlyph(anchor)
                    transformTarget.animate().cancel()
                    // 首帧＝锚点外观（截图 1:1 铺在锚点矩形上）；慢起慢停 320ms 展开到最终菜单位置与大小，
                    // 同时锚点截图淡出、菜单面板淡入 —— 锚点本身变成菜单。
                    transformTarget.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                        .setDuration(320L).setInterpolator(AccelerateDecelerateInterpolator()).start()
                    morphSnapshot?.animate()?.cancel()
                    morphSnapshot?.animate()?.alpha(0f)?.setDuration(200L)?.setStartDelay(40L)?.start()
                    container.animate().cancel()
                    container.animate().alpha(1f).setDuration(200L).setStartDelay(40L).start()
                } else if (anchoredPlacement) {
                    // 动效关闭时的设置页下拉：菜单直接出现，文字+箭头直接隐藏（无动画）。
                    coverAnchorGlyph(anchor)
                }
                return true
            }
        }
        if (animateFromAnchor || anchoredPlacement) { pendingReveal = revealStart; container.viewTreeObserver.addOnPreDrawListener(revealStart) }
        return try {
            // 锚定模式（顶部按钮 / 设置页下拉）：窗口上沿落在 finalTop（=锚点上沿，放不下时上移），盖住锚点；
            // 非锚定模式：仍挂在锚点下方 offset 处（空间不够 PopupWindow 自动上翻）。
            if (anchoredPlacement) win.showAsDropDown(anchor,left-at[0],dropY,Gravity.LEFT)
            else win.showAsDropDown(anchor,left-at[0],offset,Gravity.LEFT)
            if (!animateFromAnchor && expandFromAnchor) hideAnchorGlyph(anchor)
            val frameworkDark=ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
            val density=ctx.resources.displayMetrics.density
            android.util.Log.i("BiliNP-NativeUI","log dropdown page=$page theme=${if(UiTheme.isDark(host)) "dark" else "light"} control=${if(frameworkDark) "dark" else "light"} anchored=true style=${if(UiTheme.isMiuix(host)) "miuix" else "material"} widthPx=$w widthDp=${kotlin.math.round(w/density).toInt()} naturalPx=$natural capPx=$cap expand=$anchoredPlacement")
            ticket
        } catch (_:WindowManager.BadTokenException) {cleanup();-1L}
    }

    companion object {
        /** 所有下拉菜单的固定宽度（dp）：先取 200dp（300dp 实测太宽）；后续要调只改这一处。 */
        internal const val MENU_WIDTH_DP = 200
        /** ShellView 顶部按钮图标打的 tag；只有带它的子 View 才会被菜单当作「被吞掉的图标」隐藏/回弹。 */
        internal const val GLYPH_TAG = "bilinp:top_action_glyph"
        /** Use public framework drawables only. API 27–28 inherit the matching controlContext handles. */
        fun applyEditorPalette(editor: EditText, host: Context) {
            val primary=UiTheme.primary(host)
            editor.setTextColor(UiTheme.text(host)); editor.setHintTextColor(UiTheme.textDim(host))
            editor.highlightColor=UiTheme.withAlpha(primary, if(UiTheme.isDark(host)) 98 else 70)
            editor.backgroundTintList=null
            if(Build.VERSION.SDK_INT>=29) {
                val cursor=GradientDrawable().apply { setColor(primary);setSize(NativeUi.px(host,2).coerceAtLeast(1),-1) }
                editor.textCursorDrawable=cursor
                fun tint(d:android.graphics.drawable.Drawable?)=d?.constantState?.newDrawable(editor.resources)?.mutate()?.apply{setTint(primary)}
                tint(editor.textSelectHandle)?.let { editor.setTextSelectHandle(it) }
                tint(editor.textSelectHandleLeft)?.let { editor.setTextSelectHandleLeft(it) }
                tint(editor.textSelectHandleRight)?.let { editor.setTextSelectHandleRight(it) }
            }
        }
        fun minute(raw:String):Int? {
            if(raw.length!=5 || raw[2]!=':' || raw.withIndex().any{(i,c)->i!=2 && c !in '0'..'9'})return null
            val h=raw.substring(0,2).toInt();val m=raw.substring(3).toInt();return if(h in 0..23 && m in 0..59)h*60+m else null
        }
        fun clock(minute:Int):String=String.format(Locale.ROOT,"%02d:%02d",minute/60,minute%60)
    }
}
