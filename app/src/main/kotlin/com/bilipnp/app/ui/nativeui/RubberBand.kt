package com.bilipnp.app.ui.nativeui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.ListView
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 橡皮筋越界（overscroll rubber band）的纯数学部分：所有页面共用的阻尼与回位曲线。
 *
 * - 拖动：内容位移 [displacement] 是手指越界距离 [raw] 的阻尼映射，起步斜率 [INITIAL_SLOPE]，
 *   上界 [MAX_PULL_DP] 只是渐近线，拖得再远也到不了，所以一直有「还能再拉一点」的手感。
 * - 松手：临界阻尼缓慢回位（850ms），从静止出发单调收回、不过冲不跳动，最后精确回到 0
 *   （见 [returnFraction]）。
 */
internal object RubberBand {
    /**
     * 越界位移的渐近上限（dp）。2026-12-26 调参：120 → 200 → 320。
     * 真机（411dp 宽）上：越界 800px 时内容多走 ~467px（约 133dp），越界 1000px 约 528px，
     * 拖满一屏（2800px）约 800px（约 229dp，接近屏幕高度的 26%）。
     */
    const val MAX_PULL_DP = 320f
    /** 起步阻尼：手指移动 1px，内容先跟 1px（1.0 = 完全跟手），越往外越跟不动。 */
    const val INITIAL_SLOPE = 1.0f
    /**
     * 松手回位总时长（ms）。460（弹簧）→ 800 → 1150 → 1100（临界阻尼单调回位）→ 850（1100 太慢，提速一点）。
     * 曲线形状不变（仍不过冲），约 212ms 回 39%，425ms 回 76%，638ms 回 93%，765ms 回 98%，850ms 停稳。
     */
    const val RETURN_DURATION_MS = 850L
    /** 临界阻尼系数：越大越早回位；5.2 配合 850ms 是平缓、平滑、两端速度为零的曲线。 */
    private const val RETURN_DAMPING = 5.2f

    /** 有符号越界位移：正 = 顶部下拉（内容下移），负 = 底部上拉（内容上移）。 */
    fun displacement(raw: Float, maxPull: Float): Float {
        if (raw == 0f || maxPull <= 0f) return 0f
        val x = abs(raw)
        // 等价于 maxPull * (1 - 1 / (1 + c·x / maxPull))，写成乘法形式避免小位移时的浮点抵消。
        val t = INITIAL_SLOPE * x
        val pulled = maxPull * t / (maxPull + t)
        return if (raw > 0f) pulled else -pulled
    }

    /** [displacement] 的反函数：回位动画被手指打断时，由当前位移还原出等价的原始拖动量。 */
    fun rawFor(displacement: Float, maxPull: Float): Float {
        if (displacement == 0f || maxPull <= 0f) return 0f
        val d = abs(displacement).coerceAtMost(maxPull * 0.98f)
        val raw = (maxPull / INITIAL_SLOPE) * d / (maxPull - d)
        return if (displacement > 0f) raw else -raw
    }

    /**
     * 0→1 的临界阻尼回位进度（归一化到末尾恰好 1）：
     * `1 - (1 + a t) e^(-a t)`。单调递增、永不超过 1（没有过冲/跳动），
     * 两端速度为零（t=0 处导数 0，t=1 处速度≈0），所以是「缓慢滑回原位」而不是弹簧。
     */
    fun returnFraction(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        fun curve(u: Float) = 1f - (1f + RETURN_DAMPING * u) * exp(-RETURN_DAMPING * u)
        return curve(x) / curve(1f)
    }
}

/**
 * 越界状态机 + 回位动画。View 只负责把 [offset] 画出来（ScrollView 改子视图 translationY，
 * ListView 在 dispatchDraw 里平移画布），并在 [onOffset] 回调里刷新表头模糊底图。
 */
internal class RubberBandController(
    private val maxPull: Float,
    private val onOffset: (Float) -> Unit,
) {
    var raw = 0f
        private set
    var offset = 0f
        private set
    private var animator: ValueAnimator? = null

    /**
     * 喂入一次原生滚动增量（ScrollView 语义：正 = 手指上推 / scrollY 增大，负 = 手指下拉），
     * 返回真正应该交给原生滚动的那部分。
     *
     * 越界期间手指往回推：先把越界量抵消掉，剩下的才交还给原生滚动；越界量归零后继续
     * 朝同方向滚动又撞到边界，剩下的增量再次转成越界量（短内容时直接换到另一端）。
     */
    fun consume(deltaY: Int, scrollY: Int, scrollRange: Int): Int {
        var dy = deltaY
        if (raw > 0f) {                               // 顶部越界中：内容被手指往下拉
            if (dy < 0) { raw -= dy; dy = 0 }         // 继续下拉
            else if (dy > 0) {                        // 往回推：先抵消越界位移
                val next = raw - dy
                if (next > 0f) { raw = next; dy = 0 }
                else { raw = 0f; dy = round(-next).toInt() }
            }
        } else if (raw < 0f) {                        // 底部越界中：内容被手指往上推
            if (dy > 0) { raw -= dy; dy = 0 }         // 继续上推
            else if (dy < 0) {                        // 往回推（dy 为负）：先用越界量抵消
                val consume = minOf(-raw, -dy.toFloat())
                raw += consume
                dy = round(dy + consume).toInt()
            }
        }
        if (dy != 0) {
            val target = scrollY + dy
            if (dy < 0 && target < 0) {               // 正常下拉撞到顶部，余量转为越界
                raw = -target.toFloat()
                dy = -scrollY
            } else if (dy > 0 && target > scrollRange) { // 正常上推撞到底部
                raw = -(target - scrollRange).toFloat()
                dy = scrollRange - scrollY
            }
        }
        publish()
        return dy
    }

    /** 没有滚动余量的短页面：整段手指位移直接累积（正 = 下拉）。 */
    fun pullBy(dy: Float) {
        if (dy == 0f) return
        raw += dy
        publish()
    }

    /** 新手指按下：回位动画若还在跑，就停在当前位移处，由这根手指接着拖。 */
    fun hold() {
        val running = animator ?: return
        animator = null
        running.cancel()
        raw = RubberBand.rawFor(offset, maxPull)
    }

    /** 松手：临界阻尼单调、缓慢地滑回 0（不过冲、不跳动、不振荡）。 */
    fun release() {
        animator?.let { animator = null; it.cancel() }
        if (raw == 0f && offset == 0f) return
        val from = offset
        val animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = RubberBand.RETURN_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                publish(from * (1f - RubberBand.returnFraction(a.animatedValue as Float)))
            }
        }
        animation.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (animator === animation) { animator = null; raw = 0f; publish(0f) }
            }
        })
        animator = animation
        animation.start()
    }

    /** 立即清空（页面销毁）。 */
    fun cancel() {
        animator?.let { animator = null; it.cancel() }
        raw = 0f
        publish(0f)
    }

    private fun publish(value: Float = RubberBand.displacement(raw, maxPull)) {
        if (value == offset) return
        offset = value
        OverscrollSignal.bump()
        onOffset(value)
    }
}

/**
 * 越界位移变化信号（2026-12-27）：每次位移真正改变（拖动累积 / 回位动画每帧 / 清空）就 +1。
 *
 * 为什么需要它：液态底栏的投影 [DockPageStrip] 靠两种方式发现页面动了 ——
 * ① ViewTreeObserver 的 OnScrollChanged（越界期间 scrollY 不变，不会触发）；
 * ② 每帧指纹里 source 及其祖先的 translation/scroll、source 直接子视图的 translation/尺寸
 *    （越界改的是 ScrollView 的子列 translationY 或 ListView 的行 translationY，都不在指纹里）。
 * 两条路都看不到越界位移 ⇒ 底栏投影会停在越界开始前那一帧，看起来就是「滑动时底栏不折射了」。
 * 指纹里加进这个计数，越界拖动与回位期间底栏就会继续重新投影、折射跟着内容走。
 */
internal object OverscrollSignal {
    @Volatile var generation: Long = 0L
        private set

    fun bump() { generation++ }
}

/**
 * 所有 ScrollView 页面的越界回位：首页、功能（含子页）、设置、版本支持、免 root 打包页。
 *
 * 系统自带的 EdgeEffect（Android 12+ 的拉伸）只有几十像素且不可调，这里关掉它
 * （OVER_SCROLL_NEVER），改由 [RubberBandController] 把越界位移加到内容列上：
 * 手指拖到顶 / 底后继续拖，内容跟着多走一段并逐渐变沉；松手后缓慢回位（不跳动）。
 */
internal open class RubberScrollView(ctx: Context) : ScrollView(ctx) {
    private val enabled = UiPrefs.motionOn()
    private val maxPull = UiTheme.dp(ctx, RubberBand.MAX_PULL_DP)
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val rubber = RubberBandController(maxPull) { applyOffset(it) }

    /** 越界位移变化时通知表头刷新模糊底图（FadeHeaderScaffold 注入）。 */
    var onOverscrollChanged: (() -> Unit)? = null

    // 内容不足一屏时 ScrollView 自己不接管手势（onInterceptTouchEvent 提前返回 false），
    // 由这里补上：越过 touchSlop 的纵向拖动直接转成越界位移。
    private var shortDragging = false
    private var shortDownX = 0f
    private var shortDownY = 0f
    private var shortLastY = 0f

    init {
        overScrollMode = if (enabled) View.OVER_SCROLL_NEVER else View.OVER_SCROLL_ALWAYS
    }

    private fun applyOffset(offset: Float) {
        getChildAt(0)?.translationY = offset
        onOverscrollChanged?.invoke()
    }

    private fun scrollRange(): Int {
        val child = getChildAt(0) ?: return 0
        return (child.height - (height - paddingTop - paddingBottom)).coerceAtLeast(0)
    }

    override fun overScrollBy(
        deltaX: Int, deltaY: Int, scrollX: Int, scrollY: Int,
        scrollRangeX: Int, scrollRangeY: Int, maxOverScrollX: Int, maxOverScrollY: Int,
        isTouchEvent: Boolean,
    ): Boolean {
        if (!enabled || !isTouchEvent) {
            return super.overScrollBy(
                deltaX, deltaY, scrollX, scrollY, scrollRangeX, scrollRangeY,
                maxOverScrollX, maxOverScrollY, isTouchEvent,
            )
        }
        val dy = rubber.consume(deltaY, scrollY, scrollRangeY)
        return super.overScrollBy(deltaX, dy, scrollX, scrollY, scrollRangeX, scrollRangeY, maxOverScrollX, 0, isTouchEvent)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (enabled && !shortDragging && scrollRange() <= 0) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    shortDownX = ev.x
                    shortDownY = ev.y
                    shortLastY = ev.y
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(ev.x - shortDownX)
                    val dy = abs(ev.y - shortDownY)
                    if (dy > touchSlop && dy > dx) {
                        rubber.hold()
                        shortDragging = true
                        // 与 ScrollView 自己起拖时一样，先把 touchSlop 吃掉。
                        shortLastY = shortDownY + if (ev.y > shortDownY) touchSlop.toFloat() else -touchSlop.toFloat()
                        return true
                    }
                }
            }
            return false
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!enabled) return super.onTouchEvent(ev)
        if (shortDragging) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.y - shortLastY
                    shortLastY = ev.y
                    rubber.pullBy(dy)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    shortDragging = false
                    rubber.release()
                }
            }
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> rubber.hold()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val handled = super.onTouchEvent(ev)
                rubber.release()
                return handled
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        rubber.cancel()
        shortDragging = false
        super.onDetachedFromWindow()
    }
}

/**
 * 日志页 ListView 的越界回弹。AbsListView 自带的 overscroll 依赖
 * ViewConfiguration.overscrollDistance，Android 12+ 起恒为 0，所以这里自己跟踪手指：
 *
 * - 列表滚到边界后继续拖，超出部分记入 [RubberBandController]，写到每个行视图的 translationY 上；
 * - 越界中往回推：先用越界量抵消，再让 ListView 原生滚动（原生多滚的部分用 scrollListBy 撤回）；
 * - 松手后临界阻尼缓慢回位（不过冲、不跳动）。滚动时用“锚点行”的 top 变化量出原生实际滚了多少像素。
 */
internal class RubberListView(ctx: Context) : ListView(ctx) {
    private val enabled = UiPrefs.motionOn()
    private val maxPull = UiTheme.dp(ctx, RubberBand.MAX_PULL_DP)
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val rubber: RubberBandController = RubberBandController(maxPull) { offset ->
        shiftChildren(offset)
        invalidate()
        onOverscrollChanged?.invoke()
        // 2026-12-28：只在下拉手势或菜单刷新的下滑出场动画进行中通知刷新图标；
        // 松手/回位动画期间不再回调，免得刷新很快完成时又被回位动画里的旧位移重新点亮图标。
        if (dragging || revealAnimator != null) onPullChanged?.invoke(rubber.raw, offset)
    }

    /** 越界位移变化时通知表头刷新模糊底图（LogFadeScaffold 注入）。 */
    var onOverscrollChanged: (() -> Unit)? = null

    /**
     * 顶部下拉刷新（2026-12-28）：下拉手势进行中回调。
     * @param raw 手指越界原始量（px，正 = 顶部下拉，负 = 底部上拉）
     * @param offset 阻尼后的视觉位移（px）
     */
    var onPullChanged: ((raw: Float, offset: Float) -> Unit)? = null

    /**
     * 松手：pulled = true 表示「顶部下拉达到刷新阈值后正常抬起」（ACTION_UP 且 raw 达到阈值）；
     * offset 是松手瞬间的视觉位移（px），刷新动画要停在这个位置（原位），不回弹。
     * 取消 / 没拉到阈值 / 底部越界为 false。
     */
    var onPullReleased: ((pulled: Boolean, offset: Float) -> Unit)? = null

    private var downY = 0f
    private var lastY = 0f
    private var dragging = false

    /** 刷新进行中：冻结列表手势，保持松手时的越界位移，直到 [releasePull] 再回弹。 */
    private var pullFrozen = false
    private var revealAnimator: ValueAnimator? = null
    private var collapseAnimator: ValueAnimator? = null

    fun setPullFrozen(frozen: Boolean) {
        pullFrozen = frozen
    }

    /**
     * 菜单「刷新」的出场动画（2026-12-28）：把列表越界位移从当前位置平滑推到 [targetOffsetPx]，
     * 列表内容整体下滑、刷新图标跟着一起滑出来；结束后冻结在该位置，直到 [collapsePull] 回位。
     * 期间通过 [onPullChanged] 通知图标更新位置/透明度。
     */
    fun animateReveal(targetOffsetPx: Float, durationMs: Long = 240L) {
        revealAnimator?.cancel()
        collapseAnimator?.cancel()
        revealAnimator = null
        collapseAnimator = null
        if (!enabled) return
        pullFrozen = true
        val startOffset = rubber.offset
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                val want = RubberBand.rawFor(startOffset + (targetOffsetPx - startOffset) * f, maxPull)
                val delta = want - rubber.raw
                if (delta != 0f) rubber.pullBy(delta)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (revealAnimator === animation) revealAnimator = null
                }
            })
        }
        revealAnimator = anim
        anim.start()
    }

    /**
     * 刷新结束回位（2026-12-28）：把越界位移平滑收回到 0，列表内容上滑回到原位。
     * 与 LogFadeScaffold 里图标的 translationY/alpha 回位动画同 duration、同插值器，保证「图标和日志一起回位」。
     */
    fun collapsePull(durationMs: Long = 260L) {
        revealAnimator?.cancel()
        revealAnimator = null
        collapseAnimator?.cancel()
        collapseAnimator = null
        if (!enabled) {
            rubber.cancel()
            pullFrozen = false
            return
        }
        val startOffset = rubber.offset
        if (startOffset <= 0f) {
            rubber.cancel()
            pullFrozen = false
            return
        }
        pullFrozen = true
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { a ->
                val remain = 1f - (a.animatedValue as Float)
                val want = RubberBand.rawFor(startOffset * remain, maxPull)
                val delta = want - rubber.raw
                if (delta != 0f) rubber.pullBy(delta)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (collapseAnimator === animation) {
                        collapseAnimator = null
                        rubber.cancel()
                        pullFrozen = false
                    }
                }
            })
        }
        collapseAnimator = anim
        anim.start()
    }

    /** 刷新结束（无动画场景/页面关闭）：解除冻结并让内容从松手时的位置临界阻尼回位。 */
    fun releasePull() {
        revealAnimator?.cancel()
        revealAnimator = null
        collapseAnimator?.cancel()
        collapseAnimator = null
        pullFrozen = false
        rubber.release()
    }

    init {
        overScrollMode = if (enabled) View.OVER_SCROLL_NEVER else View.OVER_SCROLL_ALWAYS
    }

    /**
     * 把越界位移写到每个行视图的 translationY 上（而不是平移画布）：
     * getLocationInWindow / getLocalVisibleRect 都会把子视图的 translationY 算进去，
     * 液态底栏的投影（DockPageStrip 按窗口坐标逐视图重绘）才能跟着越界内容走。
     * 回收复用的新行、回位动画结束归零，都由这里在绘制前统一对齐。
     */
    private fun shiftChildren(offset: Float) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.translationY != offset) child.translationY = offset
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        val offset = if (enabled) rubber.offset else 0f
        shiftChildren(offset)
        super.dispatchDraw(canvas)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (pullFrozen) return true
        if (!enabled) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                rubber.hold()
                downY = ev.y
                lastY = ev.y
                dragging = false
                return super.onTouchEvent(ev)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                // 先取松手前的越界量与视觉位移：没到阈值要回弹（release 会清 raw）；到阈值则冻结在原地。
                val pulled = ev.actionMasked == MotionEvent.ACTION_UP &&
                    PullRefresh.shouldRefresh(rubber.raw, resources.displayMetrics.density)
                val offset = rubber.offset
                val handled = super.onTouchEvent(ev)
                if (!pulled) rubber.release()
                onPullReleased?.invoke(pulled, offset)
                return handled
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val handled = super.onTouchEvent(ev)
                    // 越过 touchSlop 才算起拖；起拖的这一段位移交给 ListView 自己吃。
                    if (abs(ev.y - downY) > touchSlop) {
                        dragging = true
                        lastY = ev.y
                    }
                    return handled
                }
                return drag(ev)
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun drag(ev: MotionEvent): Boolean {
        val dy = ev.y - lastY
        lastY = ev.y
        if (dy == 0f) return super.onTouchEvent(ev)
        // dy > 0 手指往下（内容往顶部走）：最上面一行不会被回收，拿它当锚点。
        // dy < 0 手指往上（内容往底部走）：最下面一行不会被回收。
        val anchor = if (dy > 0f) getChildAt(0) else getChildAt(childCount - 1)
        if (anchor == null) {
            // 空列表没有任何行可作锚点：下拉整段都算越界（否则日志为空时拉不动、没法下拉刷新）。
            val handled = super.onTouchEvent(ev)
            if (dy > 0f) rubber.pullBy(dy)
            return handled
        }
        val anchorTop = anchor.top
        val raw = rubber.raw

        if (raw > 0f && dy < 0f) {                    // 顶部越界中往回推
            val consume = minOf(raw, -dy)
            rubber.pullBy(-consume)
            val handled = super.onTouchEvent(ev)
            val undo = minOf(consume, scrolledBy(anchor, anchorTop, dy).toFloat()).roundToInt()
            if (undo > 0) scrollListBy(-undo)         // 撤回被越界量吃掉的那段原生滚动
            return handled
        }
        if (raw < 0f && dy > 0f) {                    // 底部越界中往回推
            val consume = minOf(-raw, dy)
            rubber.pullBy(consume)
            val handled = super.onTouchEvent(ev)
            val undo = minOf(consume, scrolledBy(anchor, anchorTop, dy).toFloat()).roundToInt()
            if (undo > 0) scrollListBy(undo)
            return handled
        }

        val handled = super.onTouchEvent(ev)
        val scrolled = scrolledBy(anchor, anchorTop, dy)
        val leftover = abs(dy) - scrolled
        if (leftover > 0.5f) {
            // 原生滚到头以后剩下的位移才转成越界（短列表上界判定同样成立）。
            if (dy > 0f && !canScrollList(-1)) rubber.pullBy(leftover)
            else if (dy < 0f && !canScrollList(1)) rubber.pullBy(-leftover)
        }
        return handled
    }

    /** 原生这次实际滚了多少像素（沿手指方向为正）。锚点被回收时按整段都已滚动处理。 */
    private fun scrolledBy(anchor: View?, top: Int, dy: Float): Int {
        if (anchor == null || anchor.parent !== this) return abs(dy).toInt()
        return if (dy > 0f) anchor.top - top else top - anchor.top
    }

    override fun onDetachedFromWindow() {
        revealAnimator?.cancel()
        revealAnimator = null
        collapseAnimator?.cancel()
        collapseAnimator = null
        rubber.cancel()
        dragging = false
        pullFrozen = false
        super.onDetachedFromWindow()
    }
}
