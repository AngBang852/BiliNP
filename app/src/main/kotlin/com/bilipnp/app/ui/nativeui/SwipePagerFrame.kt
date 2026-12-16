package com.bilipnp.app.ui.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.SeekBar
import kotlin.math.abs

/** Interactive horizontal pager for main pages: the current page follows the finger and the
 * adjacent page is built once per gesture, so there is no blank gap and no release-only jump. */
internal class SwipePagerFrame(context: Context) : FrameLayout(context) {
    var onSwipe: ((Int) -> Unit)? = null
    var pageProvider: ((Int) -> View?)? = null
    /** 拖动开始/结束（含取消与提交动画结束）。底栏据此把投影源切到整个容器（同时包含当前页与预览页）。 */
    var onDragState: ((Boolean) -> Unit)? = null

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val minDistance = resources.displayMetrics.widthPixels * 0.10f
    private val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity * 1.1f
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var horizontal = false
    private var startedOnControl = false
    private var direction = 0
    private var base: View? = null
    private var pending: View? = null
    private var velocity: VelocityTracker? = null
    private var animator: ValueAnimator? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (animator?.isRunning == true) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x; downY = ev.y
                tracking = childCount == 1
                base = if (tracking) getChildAt(0) else null
                horizontal = false
                startedOnControl = hasHorizontalControl(ev.x, ev.y)
                velocity?.recycle(); velocity = VelocityTracker.obtain().also { it.addMovement(ev) }
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(ev)
                if (tracking && !startedOnControl) {
                    val dx = abs(ev.x - downX)
                    val dy = abs(ev.y - downY)
                    if (!horizontal && dx > slop * .8f && dx > dy * 1.15f) {
                        if (begin(if (ev.x < downX) 1 else -1)) return true
                        tracking = false
                    }
                    if (dy > slop && dy > dx) tracking = false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!horizontal) { velocity?.recycle(); velocity = null }
                tracking = false
            }
        }
        return false
    }

    private fun begin(dir: Int): Boolean {
        val current = base ?: return false
        // ★ 2026-11-29 用户「设置页向右滑动直接滑出空白」：pageProvider 返回 null
        //   表示这个方向没有可预览的页面（页签边界 / SETTING/LOG 这类有副作用页）。
        //   以前 null 会被替换成一张空白 sheet，手势照样滑出空白再弹回；现在直接不让
        //   这个方向开始拖拽，页面保持原位。
        val next = pageProvider?.invoke(dir) ?: return false
        direction = dir
        pending = next
        next.translationX = if (dir > 0) width.toFloat() else -width.toFloat()
        addView(next, LayoutParams(-1, -1))
        horizontal = true
        onDragState?.invoke(true)
        return true
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!horizontal) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(ev)
                val d = ev.x - downX
                base?.translationX = d
                pending?.translationX = (if (direction > 0) width.toFloat() else -width.toFloat()) + d
            }
            MotionEvent.ACTION_UP -> {
                velocity?.addMovement(ev)
                val d = ev.x - downX
                val vx = velocity?.xVelocity ?: 0f
                val forward = if (direction > 0) -d else d
                val forwardVelocity = if (direction > 0) -vx else vx
                finish(commit = forward > minDistance || forwardVelocity > minFling)
            }
            MotionEvent.ACTION_CANCEL -> finish(commit = false)
        }
        return true
    }

    private fun finish(commit: Boolean) {
        val current = base
        val next = pending
        if (current == null || next == null) { reset(); return }
        velocity?.recycle(); velocity = null
        val targetX = if (commit) -direction * width.toFloat() else 0f
        val nextX = if (commit) 0f else direction * width.toFloat()
        val currentStart = current.translationX
        val nextStart = next.translationX
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (commit) 190L else 210L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                val t = it.animatedValue as Float
                current.translationX = currentStart + (targetX - currentStart) * t
                next.translationX = nextStart + (nextX - nextStart) * t
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (commit) {
                        removeView(current); removeView(next)
                        base = null; pending = null; horizontal = false; tracking = false
                        android.util.Log.i("BiliNP-NativeUI", "native pager drag commit direction=$direction")
                        onSwipe?.invoke(direction)
                        onDragState?.invoke(false)
                    } else {
                        removeView(next); pending = null
                        current.translationX = 0f; horizontal = false; tracking = false
                        onDragState?.invoke(false)
                    }
                }
            })
            start()
        }
    }

    private fun reset() {
        animator?.cancel(); animator = null
        pending?.let(::removeView); pending = null
        base?.translationX = 0f; base = null
        val wasDragging = horizontal
        horizontal = false; tracking = false
        velocity?.recycle(); velocity = null
        if (wasDragging) onDragState?.invoke(false)
    }

    private fun hasHorizontalControl(x: Float, y: Float): Boolean {
        var v: View? = findDeepChild(this, x, y)
        while (v != null) {
            if (v is SeekBar || v is EditText || v is CompoundButton || v is HorizontalScrollView) return true
            v = v.parent as? View
        }
        return false
    }

    private fun findDeepChild(parent: ViewGroup, x: Float, y: Float): View? {
        for (i in parent.childCount - 1 downTo 0) {
            val child = parent.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            val lx = x + parent.scrollX - child.left
            val ly = y + parent.scrollY - child.top
            if (lx >= 0f && lx < child.width && ly >= 0f && ly < child.height) {
                if (child is ViewGroup) findDeepChild(child, lx, ly)?.let { return it }
                return child
            }
        }
        return null
    }
}
