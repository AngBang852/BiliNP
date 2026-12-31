package com.bilipnp.app.feature.music

import android.content.Context


/**
 * 正方形子视图：宽取父容器宽度，高按 [fraction] 上限收缩，保证封面永远是正方形（不裁成竖长条）。
 */
internal class SquareView(ctx: Context, private val fraction: Float) : android.widget.FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val availH = if (mode == MeasureSpec.UNSPECIFIED) w else MeasureSpec.getSize(heightMeasureSpec)
        val side = kotlin.math.min(w, (availH * fraction).toInt().coerceAtLeast(1))
        val spec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
        super.onMeasure(spec, spec)
    }
}
