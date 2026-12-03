package com.bilipnp.app.ui.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.sin

/** A dock-sized optical plane: persistent selected capsule, independently moving shell, uniform tab ink.
 * Inputs are confined to the module page's narrow visible strip and the four tab symbols/labels. */
internal class NativeDockOptics(ctx: Context, private val layerOwner: View? = null) : View(ctx) {
    // The host ComposeView owns the ink. Use the very same material as its background, not an overlay.
    private val clock: View get() = layerOwner ?: this
    private val hostLayer get() = layerOwner != null
    private var hostTone: Int? = null
    private val emptyInk by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888) }
    private fun redraw() = clock.invalidate()
    fun hostTone(value: Int) { if (hostTone != value) { hostTone = value; redraw() } }
    fun clearSelection() {
        stop(); center = Float.NaN; target = Float.NaN; cw = 0f; ch = 0f; redraw()
    }
    fun drawMaterial(canvas: Canvas) = onDraw(canvas)
    fun hostLensActive(canvas: Canvas): Boolean = hostLayer && Build.VERSION.SDK_INT >= 33 &&
        canvas.isHardwareAccelerated && !failed && !released && ink != null &&
        page?.let { it.contentWidth == clock.width && it.contentHeight == clock.height } == true &&
        UiPrefs.values.refractionOn && (pressure > .015f || abs(drop.direction) > .035f || drop.neck > .018f)

    fun drawHostLens(canvas: Canvas) {
        if (hostLensActive(canvas)) drawOptics(canvas, foreground = true)
    }
    private var ink: Bitmap? = null
    private var page: DockPageStrip.Frame? = null
    private var material = "glass"
    private val pageDest = RectF()
    private val pageClip = android.graphics.Path()
    private var gpu: Gpu33? = null
    private var foregroundGpu: Gpu33? = null
    private var hostInkLogged = false
    private var failed = false
    private var released = false
    private var center = Float.NaN; private var cy = 0f; private var cw = 0f; private var ch = 0f
    private var target = Float.NaN; private var focusX = Float.NaN
    private var tx = .5f; private var ty = .5f; private var drag = 0f; private var speed = 0f
    private var pressure = 0f; private var spring = 0f
    private var positionAnim: ValueAnimator? = null; private var pressAnim: ValueAnimator? = null
    private var positionShift = 0f
    private val drop = DockDropMotion()
    private var lastTick = 0L
    private var pendingTick = false
    private var dragLogged = false
    private var lastDirection = 0
    private var returnPending = false
    private val animateDrop = object : Runnable {
        override fun run() {
            pendingTick=false
            if(released || material!="glass" || !clock.isAttachedToWindow)return
            val now=System.nanoTime()
            val seconds=if(lastTick==0L) 1f/60f else (now-lastTick)*1e-9f
            lastTick=now
            val moving=drop.step(seconds)
            center=drop.center;redraw()
            if(moving){startDrop()}else{
                lastTick=0L
                if(returnPending && !drop.held){markDrop("settled");returnPending=false}
            }
        }
    }
    private fun startDrop(){if(!pendingTick&&!released&&clock.isAttachedToWindow){pendingTick=true;clock.postOnAnimation(animateDrop)}}
    private fun stopDrop(){clock.removeCallbacks(animateDrop);pendingTick=false;lastTick=0L}
    // Non-sensitive distances only; no pointer location, text or image data.
    private fun markDrop(phase: String) {
        if(!drop.valid)return
        val d=resources.displayMetrics.density.coerceAtLeast(.1f)
        Log.i(TAG,"native dock waterdrop phase=$phase spanPct=${(100f*drop.ratio).toInt()} neckPct=${(100f*drop.neck).toInt()} " +
            "endsDpPerS=${(drop.leftSpeed/d).toInt()}/${(drop.rightSpeed/d).toInt()} frame=${page!=null}")
    }
    private val shell = RectF()
    private val basic = Paint(Paint.ANTI_ALIAS_FLAG)
    private val inkTarget = RectF()
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO; isClickable = false; isFocusable = false
        isLongClickable = false; setWillNotDraw(false)
    }
    fun atlas(bitmap: Bitmap?) { ink = bitmap; redraw() }
    fun backdrop(value: DockPageStrip.Frame?) { page=value;redraw() }
    fun mode(value: String) {
        material=when(value){"docked","hidden"->value;else->"glass"}
        stopDrop(); drop.press(false)
        if(!target.isNaN() && cw>0f){center=target;drop.reset(target,cw,0f,clock.width.coerceAtLeast(1).toFloat())}
        redraw()
    }
    fun keyboardFocus(x: Float?) { focusX = x ?: Float.NaN; redraw() }

    // Called immediately before place() when a host rail moves within the same window. Rebase
    // the painted center/edges (and any in-flight fallback animation), not just the prior target.
    fun rebaseHostX(delta: Float) {
        if (!hostLayer || !delta.isFinite() || delta == 0f || center.isNaN()) return
        center += delta; target += delta
        positionShift += delta
        drop.translate(delta)
    }

    fun place(x: Float, y: Float, w: Float, h: Float, animated: Boolean, tracking: Boolean = false) {
        if (released) return
        cy=y;cw=w;ch=h
        if(material=="glass" && Build.VERSION.SDK_INT>=33 && !failed){
            positionAnim?.cancel();positionAnim=null
            val cap=clock.width.toFloat().coerceAtLeast(w)
            if(!drop.valid || (!animated && !tracking) || !UiPrefs.motionOn()){
                stopDrop();drop.reset(x,w,0f,cap);center=x
            }else{drop.aim(x,w,0f,cap);startDrop()}
            target=x;redraw();return
        }
        val animate = animated && UiPrefs.motionOn()
        if (animate && target == x && positionAnim?.isRunning == true) { redraw(); return }
        val from=center;target=x;positionAnim?.cancel();positionAnim=null;positionShift=0f
        // Follow each selected page even at rest; selection does not change button ink or create a ripple.
        if (from.isNaN() || !animate || abs(x-from)<.6f) {
            center=x; redraw(); return
        }
        positionAnim=ValueAnimator.ofFloat(from,x).apply {
            duration=190L;interpolator=XmarkTheme.SPRING_SM
            addUpdateListener{ center=(it.animatedValue as Float)+positionShift;redraw() };start()
        }
    }
    fun contact(x: Float, y: Float, dx: Float, vx: Float) {
        tx=(x/clock.width.coerceAtLeast(1)).coerceIn(0f,1f);ty=(y/clock.height.coerceAtLeast(1)).coerceIn(0f,1f)
        drag=dx.coerceIn(-1f,1f);speed=vx.coerceIn(-1f,1f)
        if(material=="glass" && UiPrefs.motionOn()){
            drop.velocity(speed)
            val direction=when{speed>.18f->1;speed<-.18f->-1;else->0}
            if(drop.held && direction!=0){
                if(lastDirection!=0 && direction!=lastDirection)markDrop("reverse")
                lastDirection=direction
                if(!dragLogged && abs(drop.ratio-1f)>.10f){markDrop("stretch");dragLogged=true}
            }
        }
        redraw()
    }
    fun press(down: Boolean) {
        if(released)return
        pressAnim?.cancel();pressAnim=null
        val from=pressure
        if(material=="glass"){
            drop.press(down)
            if(down){dragLogged=false;lastDirection=0;returnPending=false}else{returnPending=true;markDrop("release")}
            if(drop.valid && UiPrefs.motionOn())startDrop()
        }
        if(!UiPrefs.motionOn()){pressure=if(down).48f else 0f;spring=0f;if(!down){drag=0f;speed=0f};redraw();return}
        if(down){
            // A quick tap gets an immediate optical response; the short ramp only avoids a hard pop.
            // 135 ms previously made the refraction visibly arrive after the finger.
            pressure=maxOf(from,.34f);spring=0f;redraw()
            pressAnim=ValueAnimator.ofFloat(pressure,1f).apply {
                duration=62L;interpolator=DecelerateInterpolator()
                addUpdateListener{pressure=it.animatedValue as Float;redraw()};start()
            }
        }else{
            val d0=drag;val v0=speed;val initialSpring=spring
            pressAnim=ValueAnimator.ofFloat(0f,1f).apply {
                duration=310L;interpolator=android.view.animation.LinearInterpolator()
                addUpdateListener{
                    val t=it.animatedValue as Float;val f=1f-t
                    pressure=from*f*f;drag=d0*f;speed=v0*f
                    spring=initialSpring*f*f + (sin(t*6.283185f).toFloat()*f*from*.65f)
                    redraw()
                };start()
            }
        }
    }
    override fun onDraw(canvas: Canvas) = drawOptics(canvas, foreground = false)

    private fun drawOptics(canvas: Canvas, foreground: Boolean) {
        val width=clock.width;val height=clock.height
        if(released||width<8||height<8)return
        val d=resources.displayMetrics.density
        // The resting silhouette leaves a few pixels for stretching along its whole length. The rounded
        // clip actually moves; this isn't a ripple/colour overlay or a scaled screenshot.
        val margin=minOf(3.6f*d,height*.09f)
        val pull=if(material=="glass") pressure+spring else 0f
        val along=(tx-.5f)*2f
        val shift=(along*.66f+speed*.34f)*pull*margin*.82f
        val widening=(.65f+abs(drag)*.22f)*pull*margin
        val vertical=(ty-.5f)*pull*margin*.85f
        val thick=(1f-abs(speed)*.6f)*pull*margin*.64f
        shell.set((margin+shift-widening).coerceAtLeast(.5f), (margin+vertical-thick).coerceAtLeast(.5f),
            (width-margin+shift+widening).coerceAtMost(width-.5f), (height-margin+vertical+thick).coerceAtMost(height-.5f))
        val bm=if(hostLayer && !foreground) emptyInk else ink
        val hasDrop=material=="glass"&&drop.valid&&!failed&&cw>0f
        val bodyX=if(hasDrop)drop.center else if(center.isNaN())tx*width else center
        val bodyW=if(hasDrop)drop.right-drop.left else cw
        val skew=if(hasDrop)drop.direction else 0f
        val neck=if(hasDrop)drop.neck else 0f
        val dark=hostTone?.let { Color.luminance(it)<.45f } ?: UiTheme.isDark(context)
        val sheetTone=hostTone ?: UiTheme.sheet(context)
        val baseTone=hostTone?.let { UiTheme.blend(it, if(dark) Color.WHITE else Color.BLACK, if(dark) .06f else .045f) } ?: UiTheme.container(context)
        val ok=if(material=="glass" && Build.VERSION.SDK_INT>=33 && canvas.isHardwareAccelerated && !failed && bm!=null && !bm.isRecycled){
            try{
                val g=if(foreground) foregroundGpu?:Gpu33().also{foregroundGpu=it} else gpu?:Gpu33().also{gpu=it}
                g.draw(canvas,shell,bm,page,width,height,d,baseTone,sheetTone,dark,
                    tx,ty,drag,speed,pressure,spring,bodyX,cy,bodyW,ch,UiPrefs.values,material,skew,neck,
                    if(hasDrop)drop.ratio else 1f,hostLayer,foreground)
                if(!logged){logged=true;Log.i(TAG,"native dock shell gpu active=1 source=${if(hostLayer) "host-backdrop" else "page-strip+tab-ink"} backdrop=${page!=null} mode=$material atlas=${bm.width}x${bm.height}")}
                if(pressure>.12f && material=="glass" && !pressedLogged){pressedLogged=true;Log.i(TAG,"native dock shell press=1 whole-shell=true backdrop=${page!=null}")}
                if(foreground && !hostInkLogged){hostInkLogged=true;Log.i(TAG,"native dock lens host ink active=1 backdrop=${page!=null} atlas=${bm.width}x${bm.height}")}
                true
            }catch(_:RuntimeException){fallback();false}catch(_:OutOfMemoryError){fallback();false}
        }else false
        if(foreground)return
        if(!ok) {
            // Plain/older devices retain a persistent clear-outline capsule, not a transient click flash.
            basic.shader=null;basic.style=Paint.Style.FILL;basic.color=baseTone
            basic.alpha=if(hostLayer) 224 else if(bm!=null&&!bm.isRecycled)255 else 44
            canvas.drawRoundRect(shell,shell.height()/2,shell.height()/2,basic)
            val f=page
            if (material=="glass" && f!=null && bm!=null) {
                val save=canvas.save();pageClip.reset();pageClip.addRoundRect(shell,shell.height()/2,shell.height()/2,android.graphics.Path.Direction.CW)
                canvas.clipPath(pageClip);pageDest.set(-f.pad.toFloat(),-f.pad.toFloat(),(width+f.pad).toFloat(),(height+f.pad).toFloat())
                basic.color=Color.WHITE;basic.alpha=186;basic.isFilterBitmap=true
                canvas.drawBitmap(f.low,null,pageDest,basic);canvas.restoreToCount(save)
            }
            if (!center.isNaN() && cw>0 && ch>0) {
                val margin=1.2f*d; val r=(ch/2-margin).coerceAtLeast(1f)
                val l=center-cw/2+margin;val t=cy-ch/2+margin;val right=center+cw/2-margin;val bottom=cy+ch/2-margin
                basic.style=Paint.Style.FILL;basic.color=UiTheme.withAlpha(if(dark) Color.WHITE else UiTheme.primary(context),if(dark)28 else 22)
                canvas.drawRoundRect(l,t,right,bottom,r,r,basic)
                basic.style=Paint.Style.STROKE;basic.strokeWidth=d.coerceAtLeast(1f)
                basic.color=UiTheme.withAlpha(if(dark) Color.WHITE else UiTheme.textDim(context),if(dark)94 else 87)
                canvas.drawRoundRect(l,t,right,bottom,r,r,basic)
            }
            basic.style=Paint.Style.STROKE;basic.strokeWidth=d;basic.color=UiTheme.withAlpha(if(dark)Color.WHITE else Color.GRAY,65)
            canvas.drawRoundRect(shell,shell.height()/2,shell.height()/2,basic)
            if(!hostLayer&&bm!=null&&!bm.isRecycled){basic.color=Color.WHITE;basic.alpha=255;basic.style=Paint.Style.FILL;basic.isFilterBitmap=true
                inkTarget.set(0f,0f,width.toFloat(),height.toFloat());canvas.drawBitmap(bm,null,inkTarget,basic)}
        }
        if(!focusX.isNaN() && !isInTouchMode && cw>0f && ch>0f){
            basic.shader=null;basic.style=Paint.Style.STROKE;basic.strokeWidth=2f*d;basic.color=UiTheme.primary(context)
            val hw=cw/2f-d;canvas.drawRoundRect(focusX-hw,cy-ch/2f+d,focusX+hw,cy+ch/2f-d,ch/2f,ch/2f,basic)
        }
    }
    private fun fallback(){failed=true;gpu=null;if(!failedLogged){failedLogged=true;Log.w(TAG,"native dock shell gpu active=0 fallback=basic")}}
    fun release(){if(released)return;released=true;stop();ink=null;page=null;gpu=null;foregroundGpu=null}
    private fun stop(){stopDrop();drop.press(false);positionAnim?.cancel();pressAnim?.cancel();positionAnim=null;pressAnim=null;pressure=0f;spring=0f;drag=0f;speed=0f}
    override fun onDetachedFromWindow(){stop();super.onDetachedFromWindow()}

    @RequiresApi(33)
    private class Gpu33 {
        private val effect=RuntimeShader(SOURCE)
        private val brush=Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply{color=Color.WHITE}
        private var last:Bitmap?=null
        private var sampled:DockPageStrip.Frame?=null
        private var inputsSet=false
        fun draw(canvas:Canvas,box:RectF,bm:Bitmap,frame:DockPageStrip.Frame?,w:Int,h:Int,d:Float,base:Int,page:Int,dark:Boolean,
                 x:Float,y:Float,drag:Float,speed:Float,press:Float,bounce:Float,cx:Float,cy:Float,cw:Float,ch:Float,v:AppearanceValues,mode:String,skew:Float,neck:Float,stretch:Float,hostLayer:Boolean,foreground:Boolean){
            if(last!==bm){val s=BitmapShader(bm,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP).apply{setFilterMode(BitmapShader.FILTER_MODE_LINEAR)}
                effect.setInputShader("ink",s);last=bm}
            if(!inputsSet || sampled!==frame){
                fun bitmapShader(b: Bitmap)=BitmapShader(b,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP).apply{setFilterMode(BitmapShader.FILTER_MODE_LINEAR)}
                // The no-source branch never samples these; valid inputs still have to be bound on Android.
                effect.setInputShader("menuSharp",bitmapShader(frame?.sharp?:bm));effect.setInputShader("menuLow",bitmapShader(frame?.low?:bm))
                inputsSet=true;sampled=frame
            }
            val liveFrame=frame?.takeIf { it.contentWidth==w && it.contentHeight==h }
            val pad=liveFrame?.pad?:0
            val rw=(w+2*pad).toFloat().coerceAtLeast(1f);val rh=(h+2*pad).toFloat().coerceAtLeast(1f)
            effect.setFloatUniform("stripInfo",pad.toFloat(),if(liveFrame!=null)1f else 0f,if(mode=="glass")2f else 1f,v.blur.coerceIn(0,40)/40f)
            effect.setFloatUniform("stripMap",(liveFrame?.sharp?.width?:1)/rw,(liveFrame?.sharp?.height?:1)/rh,
                (liveFrame?.low?.width?:1)/rw,(liveFrame?.low?.height?:1)/rh)
            effect.setFloatUniform("outline",box.left,box.top,box.width(),box.height())
            effect.setFloatUniform("mapping",bm.width.toFloat()/w,bm.height.toFloat()/h,w.toFloat(),h.toFloat())
            effect.setFloatUniform("finger",x,y,drag,speed)
            effect.setFloatUniform("pulse",if(mode=="glass")press else 0f,if(mode=="glass")bounce else 0f,d,if(dark)1f else 0f)
            effect.setFloatUniform("mobileLens",cx,cy,cw,ch)
            effect.setFloatUniform("dropBody",skew,neck,stretch)
            effect.setFloatUniform("surfaceAlpha",if(hostLayer && liveFrame==null).88f else 1f)
            effect.setFloatUniform("hostComposite", if(foreground)2f else if(hostLayer)1f else 0f)
            effect.setFloatUniform("baseTone",Color.red(base)/255f,Color.green(base)/255f,Color.blue(base)/255f)
            effect.setFloatUniform("pageTone",Color.red(page)/255f,Color.green(page)/255f,Color.blue(page)/255f)
            effect.setFloatUniform("optics",if(v.refractionOn)(.32f+v.refraction*.024f).coerceAtMost(1.8f) else 0f,
                v.aberration*.01f,(.68f+v.rimWidth*.23f)*d,(.12f+v.rimBrightness*.007f).coerceAtMost(.58f))
            brush.shader=effect;canvas.drawRoundRect(box,box.height()/2f,box.height()/2f,brush)
        }
    }
    private companion object {
        const val TAG="BiliNP-NativeUI"
        @Volatile var logged=false;@Volatile var pressedLogged=false;@Volatile var failedLogged=false
        const val SOURCE="""
            uniform shader ink;
            uniform shader menuSharp;
            uniform shader menuLow;
            uniform float4 stripInfo;
            uniform float4 stripMap;
            uniform float4 outline;
            uniform float4 mapping;
            uniform float4 finger;
            uniform float4 pulse;
            uniform float4 mobileLens;
            uniform float3 dropBody;
            uniform float3 baseTone;
            uniform float3 pageTone;
            uniform float4 optics;
            uniform float surfaceAlpha;
            uniform float hostComposite;
            // Implicit cap with an asymmetric head/tail and a continuous waist. Return distance
            // and its own outward analytic normal; mask, highlight and optical displacement share it.
            float3 liquidShape(float2 p,float2 h,float skew,float neck,float ratio,float press){
                float R=min(h.x,h.y)*clamp(1.0-.21*(ratio-1.0)+.045*press,.84,1.08);
                float spine=max(h.x-R,0.0);
                float u=clamp(p.x/h.x,-1.0,1.0);
                float z=(u+.30*skew)/.46;
                float k=max(0.0,1.0-z*z);
                float waist=k*k;
                float shape=1.0+.19*skew*u-neck*waist;
                float ds=(abs(p.x)<h.x)?(.19*skew+neck*(4.0/.46)*z*k)/h.x:0.0;
                float sy=p.y/shape;
                float cx=clamp(p.x,-spine,spine);
                float2 v=float2(p.x-cx,sy);
                float len=max(.0001,length(v));
                float2 sn=v/len;
                float2 g=float2(sn.x-sn.y*p.y*ds/(shape*shape),sn.y/shape);
                float m=max(.001,length(g));
                // At the centerline g may vanish; distance is strictly interior, never uses a rim normal.
                return float3((len-R)/max(.65,m),g/m);
            }
            half4 main(float2 xy){
                float2 uv=clamp(xy/mapping.zw,0.0,1.0);
                float2 halfBox=outline.zw*.5;
                float2 p=xy-outline.xy-halfBox;
                float r=min(halfBox.x,halfBox.y);
                float2 q=abs(p)-halfBox+r;
                float2 v=max(q,float2(0.0)); float l=length(v);
                float depth=max(0.0,r-l-min(max(q.x,q.y),0.0));
                float2 normal=l>.0001?sign(p)*v/max(l,.0001):(q.x>q.y?float2(sign(p.x),0.0):float2(0.0,sign(p.y)));
                float live=pulse.x, rebound=pulse.y, dp=pulse.z;
                float xdist=uv.x-finger.x;
                float wave=sin(xdist*5.5-finger.z*.8+rebound*2.0);
                float edge=1.0-smoothstep(0.0,max(1.0,14.0*dp),depth);
                float2 at=xy;
                // Physical flow field across the WHOLE rail. At rest the multiplier is exactly zero.
                float flow=live+rebound*.54;
                at.x-=dp*flow*optics.x*((finger.x-.5)*1.7+finger.w*2.0+wave*(.45+.70*edge));
                at.y-=dp*flow*optics.x*((finger.y-.5)*1.8+wave*1.25+edge*normal.y*1.8);
                // The moving selection has its own rounded lens even at rest; pressing never paints a click ripple.
                float2 lp=xy-mobileLens.xy;
                float2 pillHalf=max(float2(1.0),mobileLens.zw*.5-float2(dp));
                float isGlass=step(1.5,stripInfo.z);
                float3 liquid=liquidShape(lp,pillHalf,dropBody.x*isGlass,dropBody.y*isGlass,
                                          mix(1.0,dropBody.z,isGlass),live*isGlass);
                float pd=liquid.x;
                float2 pn=liquid.yz;
                float aa=max(.7,dp*.42);
                float inside=(1.0-smoothstep(-aa,aa,pd))*step(2.0,mobileLens.z);
                float opticalDepth=min(pillHalf.y*.85,(10.0+4.5*live)*dp);
                float ramp=1.0-clamp(-pd/max(1.0,opticalDepth),0.0,1.0);
                // Curvature (edge slope), not the surface colour, determines the relative index shift.
                // The capsule only refracts while pressed/moving. At rest its top/bottom must read as a
                // plain glass pill; a constant edge term here left a visible double image.
                float capsuleMotion=clamp(live+abs(dropBody.x)*.45+dropBody.y*1.8,0.0,1.0);
                float bend=inside*ramp*ramp/(1.0+1.9*(1.0-ramp));
                float motionBend=mix(capsuleMotion,max(.34,capsuleMotion),step(.5,hostComposite));
                float edgeBend=dp*(8.5+4.5*live)*optics.x*isGlass*bend*motionBend;
                // The capsule is a moving liquid lens for the glyphs/icons it passes over: a small
                // centre-preserving magnification + directional drag, strongest at its edge but
                // present across the whole pill. The centre stays crisp because the mapping is smooth.
                float lensMag=inside*isGlass*(.055*live+.020*capsuleMotion+.12*step(1.5,hostComposite)*capsuleMotion);
                float2 lensAt=mobileLens.xy+(xy-mobileLens.xy)/(1.0+lensMag);
                lensAt.x+=dropBody.x*inside*isGlass*dp*.95;
                float2 inkAt=mix(at,lensAt,inside)-pn*edgeBend*.72;
                float2 k=inkAt*mapping.xy;
                float2 buv=clamp(at/mapping.zw,0.0,1.0);
                float neutral=(1.0-buv.y)*.24+.06*(1.0-abs(buv.x-.42));
                float3 glass=mix(baseTone,pageTone,neutral);
                if(stripInfo.y>.5){
                    // Coordinate origin is the actual dock in this window, plus a guard band for edge sampling.
                    // The shell and active capsule have independent normal fields acting on the same real strip.
                    float2 bgAt=at+stripInfo.x;
                    bgAt-=normal*dp*edge*edge*(1.8+3.3*live)*optics.x*isGlass;
                    bgAt-=pn*edgeBend;
                    float3 low=float3(menuLow.eval(bgAt*stripMap.zw).rgb);
                    float3 body=low;
                    if(isGlass>.5){
                        float3 sharp=float3(menuSharp.eval(bgAt*stripMap.xy).rgb);
                        // Housing stays frosted; water-drop transmits more fine detail without hiding the page.
                        float frost=clamp(.56+.33*stripInfo.w-.29*inside-.17*bend,.18,.94);
                        body=mix(sharp,low,frost);
                    }
                    glass=mix(body,glass,.22-.10*inside);
                }
                // Persistent, theme-neutral capsule: restrained inner lens and two narrow border peaks.
                float pillRim=inside*(1.0-smoothstep(0.0,max(.9,1.5*dp),-pd));
                float inner=inside*(1.0-smoothstep(0.0,max(1.0,4.3*dp),-pd));
                float lit=clamp(-pn.y*.50+.52,0.0,1.0);
                if(pulse.w>.5)glass=mix(glass,float3(.92,.94,.98),inside*.10+inner*.09+pillRim*(.11+.16*lit));
                else {glass=mix(glass,float3(.12,.14,.18),inside*.055+pillRim*(.08+.065*(1.0-lit)));
                    glass=mix(glass,float3(1.0),inner*.14+pillRim*.38*lit);}
                // Twin strip-wide moving surface lights are functions of the current touch, not selected index.
                float glint=1.0-smoothstep(0.0,max(.8,optics.z),depth);
                float light=dot(normal,normalize(float2(-.37+(finger.x-.5)*flow+.22*finger.w*live,-.93)));
                float dual=pow(max(light,0.0),3.0)+.55*pow(max(-light,0.0),4.0);
                float crest=.35+.65*(.5+.5*cos(xdist*6.0-finger.z*1.3+rebound*2.4));
                float quiet=1.0-step(.5,hostComposite);
                glass+=float3(glint*optics.w*(.31+.30*dual+.68*crest*live*quiet)+.018*flow*wave*quiet);
                half4 src=ink.eval(k);float a=float(src.a);
                float3 glyph=a>.0001?float3(src.rgb)/max(a,.0001):float3(0.0);
                float3 col=mix(glass,glyph,a);
                if(live>.03&&optics.x>.001&&optics.y>.001){
                    float2 delta=pn*min(1.35*dp,edgeBend*.16)*live*optics.y*mapping.xy;
                    float ar=float(ink.eval(k+delta).a);float ab=float(ink.eval(k-delta).a);
                    col+=clamp(float3(ar-a,0.0,ab-a),-.55,.55)*.12;
                }
                float opacity=surfaceAlpha*mix(1.0,inside,step(1.5,hostComposite));
                return half4(half3(clamp(col,float3(0.0),float3(1.0))*opacity),half(opacity));
            }
        """
    }
}
