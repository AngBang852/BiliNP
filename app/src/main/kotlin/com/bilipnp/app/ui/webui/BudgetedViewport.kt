package com.bilipnp.app.ui.webui

import android.content.Context
import android.view.ViewGroup
import android.webkit.WebView
import kotlin.math.roundToInt

/** Bound Chromium's physical tile budget separately from the CSS layout and from the lens texture. */
internal class BudgetedViewport(ctx: Context, private val child: WebView) : ViewGroup(ctx) {
    init { addView(child); child.pivotX=0f; child.pivotY=0f }
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w=MeasureSpec.getSize(wSpec).coerceAtLeast(1); val h=MeasureSpec.getSize(hSpec).coerceAtLeast(1)
        val ratio=scaleFor(w,h); val cw=(w*ratio).roundToInt().coerceAtLeast(1); val ch=(h*ratio).roundToInt().coerceAtLeast(1)
        setMeasuredDimension(w,h)
        child.measure(MeasureSpec.makeMeasureSpec(cw,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(ch,MeasureSpec.EXACTLY))
        child.scaleX=w.toFloat()/cw; child.scaleY=h.toFloat()/ch
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = child.layout(0,0,child.measuredWidth,child.measuredHeight)
    companion object {
        // At 1440 x 3088, a single full-screen color buffer can cost ~17 MiB before mipmaps/temporary layers.
        fun scaleFor(w: Int,h: Int): Double = minOf(1.0,672.0/minOf(w,h).coerceAtLeast(1))
        fun withLogicalViewport(html: String, ctx: Context): String {
            val m=ctx.resources.displayMetrics
            val w=(ctx as? android.app.Activity)?.findViewById<android.view.View>(android.R.id.content)?.width?.takeIf { it > 0 } ?: m.widthPixels
            val h=(ctx as? android.app.Activity)?.findViewById<android.view.View>(android.R.id.content)?.height?.takeIf { it > 0 } ?: m.heightPixels
            val dp=(w/m.density).roundToInt().coerceAtLeast(1)
            val ratio=scaleFor(w,h)
            val viewport="width=$dp, initial-scale=$ratio, minimum-scale=$ratio, maximum-scale=$ratio, user-scalable=no, viewport-fit=cover"
            val original="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no, viewport-fit=cover"
            require(html.contains(original)) { "Missing packaged viewport contract" }
            return html.replaceFirst(original,viewport)
        }
    }
}
