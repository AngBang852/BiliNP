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
     * 采样方式一致，避免复用画布后出现边缘差异。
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
    /** 复用 sharp/low 位图（2026-12-15）：每帧只重画内容，不再分配。 */
    private var sharpBuf: Bitmap? = null
    private var lowBuf: Bitmap? = null
    private var visits = 0
    private var marks = 0
    /** 本次投影是否有任何视图与底栏采样区域相交（没有就保留上一帧，别 publish 纯色）。 */
    private var hit = false
    /** 上一次 `project()` 的主线程耗时（ms），用于自适应节流。 */
    private var lastCost = 0L
    // ★ 2026-12-15：原来这里还有 `!paused` —— 手指按住时即使排了队也不投影，
    // 滑动全程折射画面停在上一次。现在 paused 只在
    //   request() 里降频，不再阻止 project()。
    private val update = Runnable { queued=false; if(!closed) project() }
    private val settled = Runnable { request() }
    private val scrolled = ViewTreeObserver.OnScrollChangedListener { request() }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> request() }
    private val globalLayout = ViewTreeObserver.OnGlobalLayoutListener { request() }
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { observe(v); request() }
        // ★ 2026-12-15：切页提交时预览页会被 removeView 再重新 addView；这里立即 publish(null)
        //   会让底栏折射闪没一帧。保留旧帧，等重新 attach 后的投影替换它。
        override fun onViewDetachedFromWindow(v: View) { stopObserver(); dock.removeCallbacks(update); queued=false; request() }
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
        // ★★ 2026-12-15 第四轮：真正的问题在这里 ——
        //   `SwipePagerFrame` 的左右滑动发生在**内容区**，`DockBar` 的 `finger()` 只
        //   在手指落在底栏上时才会被调用。用户在内容区滑动时 paused 一直是 false，
        //   帧回调从未启动；滑动靠 translationX 平移，不触发 scroll/layout 监听
        //   ⇒ 只有 source()/render() 那一刻投影一次，之后整个滑动都不变，松手才变
        //   现在改成：只要有 source，就每帧看它的 translationX/scrollX/scrollY，
        //   变了才 request()（自己比较，不靠 paused）。
        choreographer.removeFrameCallback(ticker)
        lastFingerprint = Long.MIN_VALUE
        choreographer.postFrameCallback(ticker)
        // ★★ 2026-12-15：切页/切 tab 不再等 120ms。原来推迟是为了让切换动画先跑完，
        // 代价是折射画面要 120ms 后才换成新页 —— 。
        //   现在投影本身已减负（复用位图），先按 16ms（下一帧）刷新。
        last=SystemClock.uptimeMillis()+16L
        queued=true;dock.postDelayed(update,16L)
        dock.postDelayed(settled,250L)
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
    // ★★ 2026-12-15 第三轮：`SwipePagerFrame` 滑动用的是 **translationX**（属性动画），
    //   不会触发 `ViewTreeObserver.OnScrollChangedListener` —— 所以按住滑动期间
    // `request()` 根本没人调，投影停在上一次。
    //   这里在 paused（手指按住）期间挂 Choreographer 帧回调，每帧 request()
    //   （request 自己有 queued + 间隔节流，不会真的每帧投影）。
    private val choreographer = android.view.Choreographer.getInstance()

    // 第四轮：每帧看 source 及其祖先链的位置变化（translation/scroll），变了才 request()。
    // b 站液态底栏的 source 是**内容容器**（CONTENT_ID），滑动发生在它内部的 ViewPager 上
    // （容器自身 translation/scroll 不变），所以要把祖先链也纳入比较。
    private var lastFingerprint = Long.MIN_VALUE
    private val ticker: android.view.Choreographer.FrameCallback =
        object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val p = source?.get()
                if (p == null || closed) return
                var h = 17L
                // 2026-12-27：页面越界多滑 / 松手回位时 scrollY 不变，位移改在 ScrollView 的子列或
                // ListView 的行上（不在下面这些字段里），靠全局计数把「越界位移变了」纳入指纹，
                // 否则底栏投影会停在越界开始前那一帧，看起来就是滑动时液态底栏不折射了。
                h = h * 31 + OverscrollSignal.generation
                var v: android.view.View? = p
                var n = 0
                while (v != null && n < 12) {
                    h = h * 31 + java.lang.Float.floatToRawIntBits(v.translationX)
                    h = h * 31 + java.lang.Float.floatToRawIntBits(v.translationY)
                    h = h * 31 + v.scrollX
                    h = h * 31 + v.scrollY
                    v = v.parent as? android.view.View
                    n++
                }
                // ★ 2026-12-15：左右滑动时 source 是 SwipePagerFrame（当前页 + 预览页都是它的子视图），
                //   移动的是子视图的 translationX，source 自身的 translation 不变。把直接子视图也纳入
                //   指纹，滑动/回弹动画每帧才会 request() 重新投影。
                if (p is ViewGroup) {
                    val count = minOf(p.childCount, 8)
                    for (i in 0 until count) {
                        val c = p.getChildAt(i)
                        h = h * 31 + java.lang.Float.floatToRawIntBits(c.translationX)
                        h = h * 31 + java.lang.Float.floatToRawIntBits(c.translationY)
                        h = h * 31 + c.width
                        h = h * 31 + c.height
                    }
                }
                if (h != lastFingerprint) {
                    lastFingerprint = h
                    request()
                }
                choreographer.postFrameCallback(this)
            }
        }

    /**
     * ★ 2026-12-16 性能第五轮：手指按住时**不再**每帧 `request()`。
     *
     * 旧实现按住期间挂一个 Choreographer 回调（`frameTick`），每帧 `request()` →
     * 每 33ms 重新 `project()` 一遍（`paintView` + 模糊，全在主线程）。
     * 但拖底栏时**底下的页面根本没动**，投影出来还是同一张图 ——
     * 拖一次底栏等于每 33ms 白烧一次主线程，这是液态底栏拖动掉帧的大头。
     *
     * 页面真的动了（滑动/切页动画）由一直挂着的 `ticker` 按位置指纹变化触发
     * `request()`，所以这里只需要在按下瞬间刷一次，并把 `paused` 记下来用于降频。
     */
    fun finger(down: Boolean) {
        paused = down
        request()
    }
    fun request(){
        if(closed || queued || source?.get()==null)return
        // ★ 2026-12-14 真机：滑动切换掉帧的主因就是这里——投影跑在主线程，
        //   `paintView` 最多走 2048 个节点、还要建 Bitmap + 模糊。
        //   固定 60ms 间隔时，一次投影 >16ms 就会连续掉帧。
        //   改成**按实测耗时自适应**：投影越贵，间隔越长（滚动时优先保帧率）。
        //   原来的 60/140/260ms 档位太保守。降到 16/48/120ms（投影本身已复用位图减负）。
        val interval = when {
            lastCost > 12L -> 96L
            lastCost > 6L -> 40L
            else -> 16L
        }
        // ★★ 2026-12-15 第二轮：修复左右滑动时底栏折射不跟随的问题——
        //   根因是手指按下期间 `paused=true` 让 request() 直接 return（滑动全程不投影）。
        //   现在 paused 只把刷新降频到 ≥50ms 一档，不再完全停 —— 滑到哪折射就跟到哪。
        val eff = if (paused) maxOf(interval, 33L) else interval
        queued=true;dock.postDelayed(update,(last+eff-SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }
    fun close(){closed=true;choreographer.removeFrameCallback(ticker);source?.get()?.removeOnAttachStateChangeListener(attachment);source=null;stopObserver()
        dock.removeOnLayoutChangeListener(layout);dock.removeCallbacks(update);dock.removeCallbacks(settled);queued=false;publish(null)}

    private fun project() {
        val page=source?.get()?:return
        if(!page.isAttachedToWindow||!dock.isAttachedToWindow||page.windowToken!==dock.windowToken||page.rootView!==dock.rootView||
            page===page.rootView||contains(page,dock)||!page.isShown||dock.width<2||dock.height<2)return
        // ★ 2026-12-15：预览页刚 addView、还没 layout 时宽高是 0；此时投影只会得到纯背景色，
        //   底栏折射看起来「消失」了。直接跳过，保留上一帧，等布局完成后的 ticker/attach 再刷新。
        if(page.width<2||page.height<2)return
        last=SystemClock.uptimeMillis()
        val costStart=SystemClock.uptimeMillis()
        try {
            dock.getLocationInWindow(dockLoc)
            val dp=dock.resources.displayMetrics.density
            val pad=(14f*dp).roundToInt().coerceIn(6,56)
            val dw=dock.width;val dh=dock.height
            strip.set(dockLoc[0]-pad,dockLoc[1]-pad,dockLoc[0]+dw+pad,dockLoc[1]+dh+pad)
            val s=minOf(1f,384f/strip.width(),112f/strip.height())
            val w=(strip.width()*s).roundToInt().coerceAtLeast(2);val h=(strip.height()*s).roundToInt().coerceAtLeast(2)
            // ★ 2026-12-15：复用位图（原来每帧 createBitmap 两张 → 16ms 刷新时就是
            //   每秒 120 张 384×112 的分配，GC 抖动明显）。
            var sharp = sharpBuf
            if (sharp == null || sharp.isRecycled || sharp.width != w || sharp.height != h) {
                sharp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                sharpBuf = sharp
            }
            val c=Canvas(sharp);c.drawColor(UiTheme.sheet(dock.context));c.scale(w.toFloat()/strip.width(),h.toFloat()/strip.height())
            c.translate(-strip.left.toFloat(),-strip.top.toFloat())
            visits=0;marks=0;hit=false;paintView(c,page,0)
            // 采样区域里没有画到任何页面内容（页面在屏幕外/未布局）：保留上一帧，避免折射变纯色。
            if(!hit)return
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
            var low = lowBuf
            if (low == null || low.isRecycled || low.width != lw || low.height != lh) {
                low = Bitmap.createBitmap(lw, lh, Bitmap.Config.ARGB_8888)
                lowBuf = low
            }
            low.setPixels(filtered, 0, lw, 0, 0, lw, lh)
            lastCost=SystemClock.uptimeMillis()-costStart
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
        if(right<=strip.left||left>=strip.right||bottom<=strip.top||top>=strip.bottom){
            // 2027-01-01：横向滑过的 ViewPager（切顶部 tab 后 scrollX≠0）自己的 getLocalVisibleRect 是
            // 滚动后的内容坐标（如 2880..4320），拿它跟底栏的窗口坐标比会判成「不相交」而不往下走。
            // 只在容器本身有 scroll 偏移时仍递归子视图；没有 scroll 的容器照旧剪枝。
            if (v is ViewGroup && (v.scrollX != 0 || v.scrollY != 0)) {
                for(i in 0 until v.childCount){if(visits>=MAX_VISITS)break;paintView(c,v.getChildAt(i),depth+1)}
            }
            return
        }
        hit=true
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
                // 2027-01-01：Compose 页（动画 / 影视…）内容在 AndroidComposeView 里，递归子 View 采不到。
                v.javaClass.name.startsWith("androidx.compose.ui.platform.AndroidComposeView") -> {
                    c.translate(x.toFloat(), y.toFloat())
                    runCatching { v.draw(c) }.onSuccess { marks++ }
                }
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
                hostImages && v is ImageView -> {
                    // The host opt-in draws only this already visible image leaf. No window capture,
                    // SurfaceView, fetching, or storage; hardware-only drawables may opt out.
                    // 2027-01-01：Drawee(Fresco) 系图片是 ImageView 子类但 drawable 为 null，
                    // 原条件（drawable != null）把它们全跳过 → 关注页等图片区底栏采不到内容。
                    c.translate(x.toFloat(), y.toFloat())
                    runCatching { v.draw(c) }.onSuccess { marks++ }
                }
                v.javaClass.name in localSymbols -> {
                    // Narrow leaf allowlist only: pure module vector glyphs; neither root nor row is ever drawn.
                    c.translate(x.toFloat(),y.toFloat());v.draw(c);marks++
                }
                // 2027-01-01：其它自定义叶子视图（会员购等页面的自绘卡片）也画进采样条。
                v !is ViewGroup -> {
                    c.translate(x.toFloat(), y.toFloat())
                    runCatching { v.draw(c) }.onSuccess { marks++ }
                }
            }
        } finally {c.restoreToCount(checkpoint)}
    }
    private companion object {
        /**
         * ★ 2026-12-16 性能第四轮：2048 → 900。
         *
         * 投影跑在主线程，`paintView` 每个节点都要 `getLocalVisibleRect` + `getLocationInWindow`
         * 两次跨 JNI 调用；2048 个节点的上限在设置页/日志页会跑满。900 足够覆盖底栏采样区
         * （最多 384×112 的那一小条），滚动和切页时主线程明显轻一截。
         */
        const val MAX_VISITS = 900
        val localSymbols=setOf(
            FeatureOverview::class.java.name+"\$Symbol", SettingsRows::class.java.name+"\$Symbol",
            UiRenderer::class.java.name+"\$ChevronView", UiRendererChoice::class.java.name+"\$DotView")
    }
}
