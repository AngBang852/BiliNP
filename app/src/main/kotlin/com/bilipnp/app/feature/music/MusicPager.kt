package com.bilipnp.app.feature.music

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 极简两页横向滑动容器（2026-12-19）。
 *
 * 只做一件事：左右滑动在「封面」和「歌词」两页之间切换。
 *
 * 2026-12-28 手感修复：
 * - 横向拦截判定从 `|dx| > |dy| * 1.3` 放宽到 `* 0.8`（稍微斜一点也能滑）；
 * - 松手阈值改为**对称 50%**（原来 `offset < -width * 0.35` 只方便封面→歌词，
 *   歌词→封面要滑过 65% 宽度才回得去）；
 * - 加 VelocityTracker 快速轻扫（fling）：方向对就翻页，不用滑到一半；
 * - 新增 [onSettled]：动画结束/直接定位后回调，歌词页据此把下方控件区域让给歌词。
 */
internal class MusicPager(ctx: Context) : FrameLayout(ctx) {

    private val pageA = FrameLayout(ctx)
    private val pageB = FrameLayout(ctx)
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    // 2026-12-28：fling 阈值 1000px/s（600 太低——adb/真机慢拖 35% 也会被判成轻扫直接翻页）。
    private val flingMin = maxOf(ViewConfiguration.get(ctx).scaledMinimumFlingVelocity.toFloat(), 1000f)
    private var offset = 0f
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    /** 本次手势开始时所在的页（0/1）：松手阈值按「从当前页滑出多少」算，两个方向对称 30%。 */
    private var startPage = 0
    private var animator: ValueAnimator? = null
    private var tracker: VelocityTracker? = null

    /** 0=第一页（封面），1=第二页（歌词）。 */
    var page = 0
        private set

    var onPageChanged: ((Int) -> Unit)? = null

    /** 动画结束/直接定位后回调（参数为最终页 0/1）。 */
    var onSettled: ((Int) -> Unit)? = null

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
        val a = animator
        animator = null
        a?.cancel()
    }

    private fun animateTo(target: Float) {
        cancelAnim()
        val a = ValueAnimator.ofFloat(offset, target).apply {
            duration = 260L
            interpolator = DecelerateInterpolator()
            addUpdateListener { apply(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animator === animation) {
                        animator = null
                        onSettled?.invoke(page)
                    }
                }
            })
        }
        animator = a
        a.start()
    }

    fun show(index: Int, animate: Boolean) {
        val target = if (index <= 0) 0f else -width.toFloat()
        if (!animate) {
            cancelAnim()
            apply(target)
            onSettled?.invoke(page)
        } else {
            animateTo(target)
        }
    }

    private fun recycleTracker() {
        tracker?.recycle()
        tracker = null
    }

    private fun track(ev: MotionEvent) {
        if (tracker == null) tracker = VelocityTracker.obtain()
        tracker?.addMovement(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                startPage = page
                dragging = false
                cancelAnim()
                recycleTracker()
                track(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                track(ev)
                val dx = ev.x - downX
                val dy = ev.y - downY
                // 2026-12-28：横向判定放宽到 0.8 倍（原来 1.3 倍太苛刻，稍微斜一点就滑不动）。
                if (!dragging && abs(dx) > slop && abs(dx) > abs(dy) * 0.8f) {
                    dragging = true
                    // 拦截点之前的位移也要算进拖动（lastX 从 downX 起算，不然会丢掉 slop 那一段，
                    // 慢拖 35% 实际只累计到 27%，30% 阈值判不过去）。
                    lastX = downX
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                recycleTracker()
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                lastX = ev.x
                startPage = page
                cancelAnim()
                recycleTracker()
                track(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                track(ev)
                val o = (offset + (ev.x - lastX)).coerceIn(-width.toFloat(), 0f)
                lastX = ev.x
                apply(o)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                var vx = 0f
                tracker?.let {
                    it.computeCurrentVelocity(1000)
                    vx = it.xVelocity
                }
                recycleTracker()
                val w = width.coerceAtLeast(1).toFloat()
                val fling = abs(vx) > flingMin
                val target = if (startPage == 0) {
                    when {
                        // 快速轻扫：方向对就翻页（哪怕没滑到阈值）
                        fling && vx < 0f && offset < -w * 0.02f -> -w
                        // 慢拖：从封面滑出 30% 即翻到歌词
                        offset < -w * 0.3f -> -w
                        else -> 0f
                    }
                } else {
                    when {
                        fling && vx > 0f && offset > -w * 0.98f -> 0f
                        // 慢拖：从歌词滑回 30% 即回封面（对称，原来要滑 65% 宽度）
                        offset > -w * 0.7f -> 0f
                        else -> -w
                    }
                }
                animateTo(target)
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(ev)
    }
}
