package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.EditText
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
        val submenu: Boolean = false, val enabled: Boolean = true, val click: () -> Unit)

    private var popup: PopupWindow? = null
    private var anchorView: View? = null
    private var serial = 0L
    private var screen = ""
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
    fun dismiss() { popup?.dismiss() }
    fun isCurrent(ticket: Long): Boolean = serial == ticket && popup?.isShowing == true

    /** All levels use the same physical anchor; no submenu gets a separate modal window. */
    fun show(anchor: View, page: String, title: String, items: List<Item>, back: (() -> Unit)? = null, toggle: Boolean=false): Long {
        if (toggle && popup?.isShowing==true && anchorView===anchor && screen==page) { dismiss(); return -1L }
        return open(anchor,page,title,back,false,{ itemWidth(items) }) { box,_ -> fill(box,items)+px(48) }
    }

    /** Headerless variant for settings rows. Width is measured from the exact option text. */
    fun showOptions(anchor: View, page: String, items: List<Item>): Long =
        open(anchor,page,"",null,false,{ itemWidth(items) }) { box,_ -> fill(box,items) }

    private fun fill(box: LinearLayout, items: List<Item>): Int {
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
                        val labels=LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL }
                        labels.addView(text("",15f,true).apply { maxLines=1;ellipsize=TextUtils.TruncateAt.END });labels.addView(text("",12f))
                        row.addView(labels,LinearLayout.LayoutParams(0,-2,1f));row.addView(text("",17f,true),LinearLayout.LayoutParams(-2,-2));addView(row)
                        addView(View(ctx).apply{setBackgroundColor(UiTheme.withAlpha(UiTheme.text(ctx),28))},LinearLayout.LayoutParams(-1,1).apply{marginStart=px(14);marginEnd=px(14)})
                    }
                    val item=items[i]; val row=group.getChildAt(0) as LinearLayout;val labels=row.getChildAt(0) as LinearLayout
                    group.isClickable = true
                    group.setOnClickListener { if (item.enabled) item.click() }
                    (labels.getChildAt(0) as TextView).apply { text=item.title;setTextColor(if(item.selected)UiTheme.primary(ctx) else UiTheme.text(ctx)) }
                    (labels.getChildAt(1) as TextView).apply{text=item.value;visibility=if(item.value.isBlank()) View.GONE else View.VISIBLE}
                    (row.getChildAt(1) as TextView).apply { val mark=marker(item);text=mark;setPaddingRelative(if(mark.isEmpty()) 0 else px(8),0,0,0);setTextColor(UiTheme.primary(ctx)) }
                    row.background=if(item.selected)rounded(UiTheme.secondaryContainer(ctx),10) else null
                    group.alpha=if(item.enabled)1f else .7f;group.isSelected=item.selected
                    group.getChildAt(1).visibility=if(i==items.lastIndex)View.INVISIBLE else View.VISIBLE
                    group.contentDescription=listOf(item.title,item.value,if(item.selected) "已选中" else "").filter{it.isNotBlank()}.joinToString("，")
                    return group
                }
            }
            setOnItemClickListener { _,_,p,_ -> items.getOrNull(p)?.takeIf{it.enabled}?.click?.invoke() }
        }
        box.addView(rows,LinearLayout.LayoutParams(-1,0,1f))
        // Container padding is 8dp total; rows include their 1dp inset divider. The ListView
        // itself has no vertical padding, so the top and bottom gaps are identical.
        return px(8)+px(49)*items.size.coerceIn(1,7)
    }

    fun customTime(anchor: View, from: String, to: String, back: () -> Unit, apply: (Int,Int)->Unit) {
        open(anchor,"custom","自定义时段",back,true,{
            maxOf(px(40)+2*clockFieldWidth(),px(32)+textWidth(text("",11f),"同一日期，含起止分钟。"))
        }) { box,width ->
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
                else->{dismiss();apply(a,b)}
            }}
            ok.setOnClickListener {save()};end.imeOptions=EditorInfo.IME_ACTION_DONE
            end.setOnEditorActionListener { _,action,_ -> if(action==EditorInfo.IME_ACTION_DONE){save();true}else false }
            panel.addView(ok,LinearLayout.LayoutParams(-1,px(48)));box.addView(android.widget.ScrollView(ctx).apply{addView(panel)},LinearLayout.LayoutParams(-1,0,1f))
            panel.measure(View.MeasureSpec.makeMeasureSpec((width-px(8)).coerceAtLeast(1),View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            px(56)+panel.measuredHeight
        }
    }

    private fun open(anchor:View,page:String,title:String,back:(()->Unit)?,edit:Boolean,bodyWidth:()->Int,body:(LinearLayout,Int)->Int):Long {
        dismiss(); if(!anchor.isAttachedToWindow || !anchor.isShown || anchor.windowToken==null)return -1L
        ctx = UiTheme.controlContext(host)
        val rect=Rect();anchor.getWindowVisibleDisplayFrame(rect)
        val at=IntArray(2);anchor.getLocationOnScreen(at)
        val availableWidth=(rect.width().takeIf{it>0} ?: anchor.rootView.width).coerceAtLeast(1)
        val cap=(availableWidth-px(16)).coerceAtLeast(1)
        val hasHead=title.isNotBlank()
        val titleWidth=if(hasHead)px(26)+(if(back==null) 0 else px(48))+textWidth(text("",16f,true),title) else 0
        val natural=maxOf(px(48),titleWidth,bodyWidth());val w=minOf(natural,cap)
        val container=LinearLayout(ctx).apply { orientation=LinearLayout.VERTICAL;isFocusableInTouchMode=true;setPadding(px(4),px(4),px(4),px(4)) }
        if(hasHead){
            val head=LinearLayout(ctx).apply{gravity=Gravity.CENTER_VERTICAL;setPadding(px(8),0,px(10),0)}
            if(back!=null)head.addView(text("‹",25f,true).apply{contentDescription="返回上一级菜单";gravity=Gravity.CENTER;isFocusable=true
                foreground=UiTheme.rowRipple(ctx);setOnClickListener{back()}},LinearLayout.LayoutParams(px(48),px(48)))
            head.addView(text(title,16f,true).apply{contentDescription=title;minHeight=px(48);maxLines=3;ellipsize=TextUtils.TruncateAt.END},LinearLayout.LayoutParams(0,-2,1f));container.addView(head)
        }
        val preferred=body(container,w)
        val radius=if(UiTheme.isMiuix(host)) 20 else 16
        val bg=rounded(UiTheme.container(ctx),radius,true)
        container.background=bg;container.clipToOutline=true;container.requestFocus()
        val win=PopupWindow(container,w,-2,true).apply {
            isOutsideTouchable=true;isClippingEnabled=true;elevation=px(7).toFloat();setBackgroundDrawable(rounded(UiTheme.container(ctx),radius,true))
            inputMethodMode=if(edit)PopupWindow.INPUT_METHOD_NEEDED else PopupWindow.INPUT_METHOD_NOT_NEEDED
            softInputMode=WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
        }
        val offset=px(4);val below=rect.bottom-at[1]-anchor.height-offset-px(6)
        val space=if(below>=px(125))below else win.getMaxAvailableHeight(anchor,offset)
        win.height=minOf(preferred,space.coerceAtLeast(1))
        val left=(at[0]+anchor.width-w).coerceIn(rect.left,(rect.right-w).coerceAtLeast(rect.left))
        val ticket=++serial;screen=page;popup=win;anchorView=anchor;anchor.addOnAttachStateChangeListener(detach)
        fun cleanup(){ if(popup===win){anchor.removeOnAttachStateChangeListener(detach);popup=null;anchorView=null;screen="";serial++} }
        win.setOnDismissListener { cleanup() }
        return try { win.showAsDropDown(anchor,left-at[0],offset,Gravity.LEFT)
            val frameworkDark=ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
            val density=ctx.resources.displayMetrics.density
            android.util.Log.i("BiliNP-NativeUI","log dropdown page=$page theme=${if(UiTheme.isDark(host)) "dark" else "light"} control=${if(frameworkDark) "dark" else "light"} anchored=true style=${if(UiTheme.isMiuix(host)) "miuix" else "material"} widthPx=$w widthDp=${kotlin.math.round(w/density).toInt()} naturalPx=$natural capPx=$cap")
            ticket
        } catch (_:WindowManager.BadTokenException) {cleanup();-1L}
    }
    companion object {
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
