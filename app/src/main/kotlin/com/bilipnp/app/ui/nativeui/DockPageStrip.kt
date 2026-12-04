package com.bilipnp.app.ui.nativeui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlin.math.min
import kotlin.math.roundToInt

/** Low-frequency projection of the active *module menu page* into the optical strip. No root/window
 * draw, screenshots or private text/file lookups. Repaint only visible static labels, own symbols and
 * section colours at their actual coordinates; never call draw on a ViewGroup. Host mode also
 * projects visible image leaves, in memory only; editable inputs are always excluded. */
internal class DockPageStrip(private val dock: View, private val publish: (Frame?) -> Unit, private val hostImages: Boolean = false) {
    data class Frame(val sharp: Bitmap, val low: Bitmap, val pad: Int, val contentWidth: Int, val contentHeight: Int)
    private var source: WeakReference<View>? = null
    private var observer: ViewTreeObserver? = null
    private var last = 0L
    private var queued = false
    private var paused = false
    private var closed = false
    private var reported = false
    private var reportedInk = false
    private val loc = IntArray(2)
    private val dockLoc = IntArray(2)
    private val visible = Rect()
    private val strip = Rect()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    /**
     * 缩放专用的 Paint（只开 FILTER，不开 ANTI_ALIAS）—— 与 `Bitmap.createScaledBitmap(…, true)`
     * 的采样方式一致，避免复用画布后出现边缘差异。
     */
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)

    /**
     * 复用缓冲。
     *
     * ★ 2026-12-04：`project()` 每 60ms 跑一次，原来每次新建
     * `tmp` Bitmap + `pix` IntArray（`sharp` / `low` 要 publish 出去，不能复用）。
     * 尺寸只在布局变化时改变，按尺寸复用即可，滚动时的 GC 压力能降下来。
     */
    private var tmpBuf: Bitmap? = null
    private var pixBuf: IntArray? = null
    private var visits = 0
    private var marks = 0
    private val update = Runnable { queued=false; if(!paused && !closed) project() }
    private val settled = Runnable { request() }
    private val scrolled = ViewTreeObserver.OnScrollChangedListener { request() }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> request() }
    private val globalLayout = ViewTreeObserver.OnGlobalLayoutListener { request() }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { observe(v); request() }
        override fun onViewDetachedFromWindow(v: View) { stopObserver(); dock.removeCallbacks(update);queued=false;publish(null) }
    }
    init { dock.addOnLayoutChangeListener(layout) }

    /** Pass the Shell's active page, NOT its content container, outer root, decor or dock sibling ancestry. */
    fun source(view: View?) {
        val old=source?.get()
        if(old===view){request();return}
        old?.removeOnAttachStateChangeListener(attachment);stopObserver();dock.removeCallbacks(update);dock.removeCallbacks(settled)
        queued=false;reported=false;reportedInk=false;source=null
        if(closed || view==null){publish(null);return}
        if(view===view.rootView || view===dock || contains(view,dock) || contains(dock,view)){publish(null);return}
        // Keep the previous narrow strip while the replacement page is projected. Clearing it here
        // made refraction disappear for one or more frames on every tab/page switch.
        source=WeakReference(view);view.addOnAttachStateChangeListener(attachment)
        if(view.isAttachedToWindow)observe(view)
        last=0L;request();dock.postDelayed(settled,250L)
    }
    private fun contains(group: View, child: View): Boolean {
        var p: View?=child
        while(p!=null){if(p===group)return true;p=p.parent as? View}
        return false
    }
    private fun observe(v: View) {
        stopObserver();observer=v.viewTreeObserver.takeIf{it.isAlive}?.also{
            it.addOnScrollChangedListener(scrolled);it.addOnGlobalLayoutListener(globalLayout)
        }
    }
    private fun stopObserver(){observer?.takeIf{it.isAlive}?.let{
        it.removeOnScrollChangedListener(scrolled);it.removeOnGlobalLayoutListener(globalLayout)
    };observer=null}
    fun finger(down: Boolean){paused=down;if(!down)request()}
    fun request(){
        if(closed || paused || queued || source?.get()==null)return
        // 135 ms was slow enough to see the refracted text lag behind a scrolling page.
        queued=true;dock.postDelayed(update,(last+60L-SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }
    fun close(){closed=true;source?.get()?.removeOnAttachStateChangeListener(attachment);source=null;stopObserver()
        dock.removeOnLayoutChangeListener(layout);dock.removeCallbacks(update);dock.removeCallbacks(settled);queued=false;publish(null)}

    private fun project() {
        val page=source?.get()?:return
        if(!page.isAttachedToWindow||!dock.isAttachedToWindow||page.windowToken!==dock.windowToken||page.rootView!==dock.rootView||
            page===page.rootView||contains(page,dock)||!page.isShown||dock.width<2||dock.height<2)return
        last=SystemClock.uptimeMillis()
        try {
            dock.getLocationInWindow(dockLoc)
            val dp=dock.resources.displayMetrics.density
            val pad=(14f*dp).roundToInt().coerceIn(6,56)
            val dw=dock.width;val dh=dock.height
            strip.set(dockLoc[0]-pad,dockLoc[1]-pad,dockLoc[0]+dw+pad,dockLoc[1]+dh+pad)
            val s=minOf(1f,384f/strip.width(),112f/strip.height())
            val w=(strip.width()*s).roundToInt().coerceAtLeast(2);val h=(strip.height()*s).roundToInt().coerceAtLeast(2)
            val sharp=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
            val c=Canvas(sharp);c.drawColor(UiTheme.sheet(dock.context));c.scale(w.toFloat()/strip.width(),h.toFloat()/strip.height())
            c.translate(-strip.left.toFloat(),-strip.top.toFloat())
            visits=0;marks=0;paintView(c,page,0)
            // Real, twice-directional box low-pass on the narrow source, NOT a smooth tint over the ink.
            val tw = maxOf(2, w / 2)
            val th = maxOf(2, h / 2)
            var tmp = tmpBuf
            if (tmp == null || tmp.isRecycled || tmp.width != tw || tmp.height != th) {
                runCatching { tmp?.recycle() }
                tmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
                tmpBuf = tmp
            }
            val tmpBitmap = tmp ?: return
            val tmpCanvas = Canvas(tmpBitmap)
            tmpCanvas.drawBitmap(sharp, null, Rect(0, 0, tw, th), scalePaint)
            val lw=tmpBitmap.width;val lh=tmpBitmap.height
            var pix = pixBuf
            if (pix == null || pix.size != lw * lh) {
                pix = IntArray(lw * lh)
                pixBuf = pix
            }
            tmpBitmap.getPixels(pix,0,lw,0,0,lw,lh)
            val radius=(min(lw.toFloat()/strip.width(),lh.toFloat()/strip.height())*dp*7f).roundToInt().coerceIn(1,12)
            val filtered=WallpaperPixels.blur(pix,lw,lh,radius)
            val low=Bitmap.createBitmap(filtered,lw,lh,Bitmap.Config.ARGB_8888)
            publish(Frame(sharp,low,pad,dw,dh))
            if(!reported||(!reportedInk&&marks>0)){
                reported=true;if(marks>0)reportedInk=true
                Log.i("BiliNP-NativeUI","native dock backdrop ready=1 source=${if(hostImages) "host-page" else "module-page"} region=${strip.width()}x${strip.height()} " +
                    "sample=${w}x${h} low=${lw}x${lh} labelsOrIcons=$marks")
            }
        } catch (_: RuntimeException) { publish(null) } catch (_: OutOfMemoryError) { publish(null) }
    }
    private fun paintView(c:Canvas,v:View,depth:Int) {
        if(visits++>=MAX_VISITS || depth>18 || v===dock || v.visibility!=View.VISIBLE || v.alpha<=.02f || v.width<=0||v.height<=0)return
        if(!v.getLocalVisibleRect(visible))return
        v.getLocationInWindow(loc);val x=loc[0];val y=loc[1]
        val left=x+visible.left;val top=y+visible.top;val right=x+visible.right;val bottom=y+visible.bottom
        if(right<=strip.left||left>=strip.right||bottom<=strip.top||top>=strip.bottom)return
        val checkpoint=c.save()
        try {
            c.clipRect(left,top,right,bottom)
            val bg=v.background
            val color=when(bg){is ColorDrawable->bg.color;is GradientDrawable->bg.color?.let{it.getColorForState(v.drawableState,it.defaultColor)};else->null}
            if(color!=null && Color.alpha(color)>0){
                paint.style=Paint.Style.FILL;paint.color=color
                if(bg is GradientDrawable && bg.shape==GradientDrawable.OVAL) c.drawOval(x.toFloat(),y.toFloat(),(x+v.width).toFloat(),(y+v.height).toFloat(),paint)
                else {val radius=if(bg is GradientDrawable) bg.cornerRadius.coerceAtLeast(0f) else 0f
                    c.drawRoundRect(x.toFloat(),y.toFloat(),(x+v.width).toFloat(),(y+v.height).toFloat(),radius,radius,paint)}
            }
            when {
                v is ViewGroup -> {
                    for(i in 0 until v.childCount){if(visits>=MAX_VISITS)break;paintView(c,v.getChildAt(i),depth+1)}
                }
                v is EditText -> Unit // no editable values, selections, caret, hints or user data
                v is CompoundButton -> {
                    val d=dock.resources.displayMetrics.density;val height=min(v.height*.61f,23*d);val width=min(v.width*.92f,41*d)
                    val l=x+v.width-width;val t=y+(v.height-height)/2;val radius=height/2
                    paint.color=if(v.isChecked)UiTheme.primary(dock.context) else UiTheme.secondaryContainer(dock.context)
                    c.drawRoundRect(l,t,l+width,t+height,radius,radius,paint)
                    paint.color=if(v.isChecked)UiTheme.onPrimary(dock.context) else UiTheme.textDim(dock.context)
                    c.drawCircle(if(v.isChecked)l+width-radius else l+radius,t+radius,radius*.67f,paint);marks++
                }
                v is SeekBar -> {
                    val d=dock.resources.displayMetrics.density;val l=(x+v.paddingLeft).toFloat();val r=(x+v.width-v.paddingRight).toFloat();val mid=y+v.height*.5f
                    if(r>l){val n=(v.progress-v.min).toFloat()/(v.max-v.min).coerceAtLeast(1)
                        paint.color=UiTheme.secondaryContainer(dock.context);c.drawRoundRect(l,mid-d,r,mid+d,d,d,paint)
                        paint.color=UiTheme.primary(dock.context);c.drawCircle(l+(r-l)*n,mid,4*d,paint);marks++}
                }
                v is TextView -> {
                    // Render the framework's already-laid-out menu LABEL at its exact baseline, no harvesting,
                    // string copies, view-draw, IO or log payload. Spans stay in the module's own rendered layout.
                    val layout=v.layout?:return
                    if(layout.lineCount<1||layout.text.isEmpty())return
                    val dx=x+v.compoundPaddingLeft-v.scrollX
                    val dy=y+v.baseline-layout.getLineBaseline(0)-v.scrollY
                    c.translate(dx.toFloat(),dy.toFloat());layout.draw(c);marks++
                }
                hostImages && v is ImageView && v.drawable != null -> {
                    // The host opt-in draws only this already visible image leaf. No window capture,
                    // SurfaceView, fetching, or storage; hardware-only drawables may opt out.
                    c.translate(x.toFloat(), y.toFloat())
                    runCatching { v.draw(c) }.onSuccess { marks++ }
                }
                v.javaClass.name in localSymbols -> {
                    // Narrow leaf allowlist only: pure module vector glyphs; neither root nor row is ever drawn.
                    c.translate(x.toFloat(),y.toFloat());v.draw(c);marks++
                }
            }
        } finally {c.restoreToCount(checkpoint)}
    }
    private companion object {
        const val MAX_VISITS=2048
        val localSymbols=setOf(
            FeatureOverview::class.java.name+"\$Symbol", WeKitSettingsRows::class.java.name+"\$Symbol",
            UiRenderer::class.java.name+"\$ChevronView", UiRenderer::class.java.name+"\$DotView")
    }
}
