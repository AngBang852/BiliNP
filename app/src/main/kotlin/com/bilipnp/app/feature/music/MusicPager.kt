package com.bilipnp.app.feature.music

import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 极简两页横向滑动容器（2026-12-19）。
 *
 * 只做一件事：左右滑动在「封面」和「歌词」两页之间切换，松手按 35% 阈值回弹/翻页。
 * 不引入 ViewPager2（避免多一层依赖与 Adapter 约束），也不拦截竖向手势。
 */
internal class MusicPager(ctx: Context) : FrameLayout(ctx) {

    private val pageA = FrameLayout(ctx)
    private val pageB = FrameLayout(ctx)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private var offset = 0f
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var animator: ValueAnimator? = null

    /** 0=第一页（封面），1=第二页（歌词）。 */
    var page = 0
        private set

    var onPageChanged: ((Int) -> Unit)? = null

    init {
        addView(pageA, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(pageB, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun setPages(a: View, b: View) {
        pageA.removeAllViews()
        pageB.removeAllViews()
        pageA.addView(a, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        pageB.addView(b, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        pageA.layout(0, 0, width, height)
        pageB.layout(0, 0, width, height)
        apply(offset)
    }

    private fun apply(o: Float) {
        offset = o
        pageA.translationX = o
        pageB.translationX = width + o
        val newPage = if (o <= -width / 2f) 1 else 0
        if (newPage != page) {
            page = newPage
            onPageChanged?.invoke(newPage)
        }
    }

    private fun cancelAnim() {
        animator?.cancel()
        animator = null
    }

    private fun animateTo(target: Float) {
        cancelAnim()
        val a = ValueAnimator.ofFloat(offset, target).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { apply(it.animatedValue as Float) }
        }
        animator = a
        a.start()
    }

    fun show(index: Int, animate: Boolean) {
        val target = if (index <= 0) 0f else -width.toFloat()
        if (!animate) {
            cancelAnim()
            apply(target)
        } else {
            animateTo(target)
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                dragging = false
                cancelAnim()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (!dragging && abs(dx) > slop && abs(dx) > abs(dy) * 1.3f) {
                    dragging = true
                    lastX = ev.x
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                lastX = ev.x
                cancelAnim()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val o = (offset + (ev.x - lastX)).coerceIn(-width.toFloat(), 0f)
                lastX = ev.x
                apply(o)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val target = if (offset < -width * 0.35f) -width.toFloat() else 0f
                animateTo(target)
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(ev)
    }
}
