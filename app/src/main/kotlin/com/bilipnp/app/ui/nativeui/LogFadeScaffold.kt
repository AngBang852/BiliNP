package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Log-page counterpart of [FadeHeaderScaffold] for a paged ListView.
 *
 * The title bar overlays the list; tabs/search/status remain fixed on an opaque strip below it.
 * The list draws into its top padding (clipToPadding=false), so rows slide behind the frosted
 * header while the header draws only its own strip of the underlay.
 */
internal class LogFadeScaffold(
    ctx: Context,
    private val list: ListView,
    private val topArea: LinearLayout,
    private val header: FrostedBar,
    private var statusInset: Int = 0,
) : FrameLayout(ctx) {
    private val fadeSpan = UiTheme.dp(ctx, 36f).coerceAtLeast(1f)
    private val sheet = UiTheme.sheet(ctx)
    private val lift = UiTheme.dp(ctx, 10f).toInt()

    // 刷新（2026-12-28）：
    // - 图标用「识别 APK」过程同一个 M3 Expressive LoadingIndicator（PatchWaveView）；
    // - 下拉：图标跟着列表内容一起下移、从透明慢慢显现；转角随手指越界量慢速线性变化；
    //   拉到阈值前提示「下拉刷新」，到阈值变「松开刷新」并高亮；不到阈值松手只回弹不刷新；
    //   到阈值松手：列表冻结在松手位置，图标留在原地播放加载动画 +「正在刷新」；
    // - 菜单「刷新」：列表用出场动画整体下滑，图标跟着一起滑出来并渐显，播放加载动画 +「正在刷新」；
    // - 刷新结束：列表上滑、图标随之上移淡出，一起回位（同 duration、同插值器）。
    private val rowSize = UiTheme.dp(ctx, 48f).toInt().coerceAtLeast(1)
    private val refreshWave = PatchWaveView(ctx)
    private val refreshText = TextView(ctx).apply {
        textSize = 13f * UiTheme.fontScale()
        includeFontPadding = false
        setTextColor(UiTheme.textDim(ctx))
        maxLines = 1
        text = "下拉刷新"
    }
    private val refreshRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.INVISIBLE
        alpha = 0f
        addView(refreshWave, LinearLayout.LayoutParams(rowSize, rowSize))
        addView(refreshText, LinearLayout.LayoutParams(-2, -2).apply {
            marginStart = UiTheme.dp(context, 6f).toInt()
        })
    }
    private var contentTop = 0f
    private var refreshing = false
    /** 菜单刷新的下滑出场阶段：onPull 只更新图标位置/透明度，保持「正在刷新」与加载动画。 */
    private var menuReveal = false
    private var spinStartedAt = 0L
    private var stopPending: Runnable? = null

    /** 刷新结束回位开始时回调：NativeLogPage 用它让列表越界位移和图标一起收回原位。 */
    var onRefreshEnded: (() -> Unit)? = null

    private companion object {
        /** 刷新完成太快时也让加载动画至少露个脸（日志是本地读取，通常几十毫秒就读完）。 */
        const val MIN_SPIN_MS = 520L
    }

    init {
        setBackgroundColor(sheet)
        isFocusableInTouchMode = true
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Header draws over the list; the compact tab pill sits above both and is lifted
        // slightly into the title bar's lower fade so it no longer forms a separate block.
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        addView(topArea, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        addView(refreshRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        header.setStatusInset(statusInset)
        header.setUnderlay(list)
        // 越界回弹（2026-12-26）：列表被多拖出去时滚动位置不变，跟着越界位移重画模糊底图。
        (list as? RubberListView)?.onOverscrollChanged = { sync(contentMoved = true) }
    }

    private fun hiddenTranslationY(): Float = contentTop - UiTheme.dp(context, 6f) - rowSize

    private fun clearRefreshState() {
        stopPending?.let { removeCallbacks(it); stopPending = null }
        refreshRow.animate().cancel()
        refreshWave.setRunning(false)
        menuReveal = false
    }

    /** 手指顶部下拉中：图标跟着内容下移、从透明慢慢显现，按手指下拉量慢速线性转动。 */
    fun onPull(rawPx: Float, offsetPx: Float) {
        if (menuReveal) {
            // 菜单刷新的下滑出场动画：图标跟着列表一起滑出来、渐显；文字和加载动画保持不变。
            // 注意：日志读取很快，stopRefresh() 会先把 refreshing 置 false 再延迟回位；出场动画期间
            // 仍必须继续更新图标位置/透明度，否则图标会停在 alpha=0 看不见。
            val density = resources.displayMetrics.density
            val alpha = PullRefresh.alphaForOffset(offsetPx, density)
            refreshRow.alpha = alpha
            refreshRow.visibility = if (alpha > 0f) View.VISIBLE else View.INVISIBLE
            refreshRow.translationY = contentTop + offsetPx - UiTheme.dp(context, 6f) - rowSize
            return
        }
        if (refreshing || stopPending != null) return
        clearRefreshState()
        val density = resources.displayMetrics.density
        val alpha = PullRefresh.alphaForOffset(offsetPx, density)
        val armed = PullRefresh.shouldRefresh(rawPx, density)
        refreshText.text = if (armed) "松开刷新" else "下拉刷新"
        refreshText.setTextColor(if (armed) UiTheme.primary(context) else UiTheme.textDim(context))
        refreshWave.rotation = PullRefresh.rotationForPull(rawPx, density)
        refreshRow.alpha = alpha
        refreshRow.visibility = if (alpha > 0f) View.VISIBLE else View.INVISIBLE
        // 贴在第一行上方 6dp：列表内容被越界位移推下去多少，图标就跟着走多少。
        refreshRow.translationY = contentTop + offsetPx - UiTheme.dp(context, 6f) - rowSize
    }

    /** 松手但不触发刷新（取消 / 没到阈值 / 底部越界）：淡出收起。 */
    fun cancelPull() {
        if (refreshing) return
        clearRefreshState()
        refreshRow.animate().alpha(0f).setDuration(140L).withEndAction {
            if (!refreshing) refreshRow.visibility = View.INVISIBLE
        }.start()
    }

    /** 下拉刷新到阈值松手：图标停在松手位置 [offsetPx]，播放加载动画 +「正在刷新」。 */
    fun startRefresh(offsetPx: Float) {
        clearRefreshState()
        refreshing = true
        spinStartedAt = android.os.SystemClock.uptimeMillis()
        refreshText.text = "正在刷新"
        refreshText.setTextColor(UiTheme.primary(context))
        refreshRow.visibility = View.VISIBLE
        refreshRow.alpha = 1f
        refreshRow.translationY = contentTop + offsetPx - UiTheme.dp(context, 6f) - rowSize
        refreshRow.contentDescription = "正在刷新日志"
        refreshWave.setRunning(true)
    }

    /**
     * 菜单「刷新」：先进入「正在刷新」状态，随后由 RubberListView.animateReveal 把列表整体下滑，
     * onPull 回调让图标跟着滑出来并渐显（见 [onPull]）。
     */
    fun beginMenuRefresh() {
        clearRefreshState()
        refreshing = true
        menuReveal = true
        spinStartedAt = android.os.SystemClock.uptimeMillis()
        refreshText.text = "正在刷新"
        refreshText.setTextColor(UiTheme.primary(context))
        refreshRow.visibility = View.VISIBLE
        refreshRow.alpha = 0f
        refreshRow.translationY = hiddenTranslationY()
        refreshRow.contentDescription = "正在刷新日志"
        refreshWave.rotation = 0f
        refreshWave.setRunning(true)
    }

    /** 刷新结束：至少播放 [MIN_SPIN_MS]；之后列表和图标一起回位（同 duration、同插值器）。 */
    fun stopRefresh() {
        if (!refreshing) return
        refreshing = false
        val elapsed = android.os.SystemClock.uptimeMillis() - spinStartedAt
        val finish = Runnable {
            stopPending = null
            menuReveal = false
            refreshWave.setRunning(false)
            // 列表越界位移收回 + 图标上移淡出，同步进行 → 图标和日志一起回位。
            onRefreshEnded?.invoke()
            refreshRow.animate().cancel()
            refreshRow.animate()
                .translationY(hiddenTranslationY())
                .setDuration(PullRefresh.COLLAPSE_DURATION_MS)
                .setInterpolator(DecelerateInterpolator(1.2f))
                // 淡出比上移快：在图标升到顶部标签栏之前就隐掉，避免盖到标签胶囊上。
                .alpha(0f)
                .setDuration(150L)
                .withEndAction { if (!refreshing) refreshRow.visibility = View.INVISIBLE }
                .start()
        }
        stopPending = finish
        val delay = (MIN_SPIN_MS - elapsed).coerceAtLeast(0L)
        if (delay > 0L) postDelayed(finish, delay) else finish.run()
    }

    override fun onDetachedFromWindow() {
        stopPending?.let { removeCallbacks(it); stopPending = null }
        refreshWave.setRunning(false)
        if (refreshing) {
            refreshing = false
            onRefreshEnded?.invoke()
        }
        super.onDetachedFromWindow()
    }

    fun setStatusInset(inset: Int) {
        if (statusInset == inset) return
        statusInset = inset
        header.setStatusInset(inset)
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        header.measure(
            getChildMeasureSpec(widthMeasureSpec, paddingLeft + paddingRight, LayoutParams.MATCH_PARENT),
            getChildMeasureSpec(heightMeasureSpec, paddingTop + paddingBottom, LayoutParams.WRAP_CONTENT),
        )
        topArea.measure(
            getChildMeasureSpec(widthMeasureSpec, paddingLeft + paddingRight, LayoutParams.MATCH_PARENT),
            getChildMeasureSpec(heightMeasureSpec, paddingTop + paddingBottom, LayoutParams.WRAP_CONTENT),
        )
        val top = header.measuredHeight
        val raised = (top - lift).coerceAtLeast(0)
        (topArea.layoutParams as LayoutParams).topMargin = raised
        val reserve = raised + topArea.measuredHeight
        contentTop = reserve.toFloat()
        if (list.paddingTop != reserve) {
            list.setPadding(list.paddingLeft, reserve, list.paddingRight, list.paddingBottom)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        sync(contentMoved = true)
    }

    /** 0 at the top; ramps over 36dp as the first row slides under the title. */
    fun sync(contentMoved: Boolean = false) {
        val first = list.getChildAt(0)
        val offset = if (first == null) 0 else (list.paddingTop - first.top).coerceAtLeast(0)
        val p = (offset.toFloat() / fadeSpan).coerceIn(0f, 1f)
        header.updateScroll(p * p * (3f - 2f * p), contentMoved)
    }
}
