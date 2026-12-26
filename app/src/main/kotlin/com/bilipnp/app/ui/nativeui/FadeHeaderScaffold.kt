package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView

/** A measured header over a page that can scroll beneath it. */
internal class FadeHeaderScaffold(
    private val ctx: Context,
    private val content: View,
    private val scroll: ScrollView,
    private var header: FrostedBar,
    private var statusInset: Int = 0,
) : FrameLayout(ctx) {
    private val topPadding = content.paddingTop
    private val fadeSpan = UiTheme.dp(ctx, 36f).coerceAtLeast(1f)
    var scrollShortContent = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    init {
        setBackgroundColor(UiTheme.sheet(ctx))
        isFocusableInTouchMode = true
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        attachHeader()
        // 越界回弹（2026-12-26）：内容被手指多拖出去时 scrollY 不变，表头不会收到滚动回调；
        // 这里直接跟着越界位移重画模糊底图，底部越界时玻璃条里的内容才和列表同步。
        (scroll as? RubberScrollView)?.onOverscrollChanged = { syncHeader(contentMoved = true) }
    }

    val scrollPosition: Int get() = scroll.scrollY

    fun restoreScrollPosition(y: Int) { scroll.scrollTo(0, y) }

    fun setStatusInset(inset: Int) {
        if (statusInset == inset) return
        statusInset = inset
        header.setStatusInset(inset)
    }

    /** Feature search: title moves out first, then returns with a small overshoot. */
    fun slideHeaderOut() {
        header.animate().cancel()
        val h = (header.height.takeIf { it > 0 } ?: UiTheme.dp(ctx, 100f).toInt()).toFloat() + UiTheme.dp(ctx, 8f)
        header.animate().translationY(-h).setDuration(180L)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f)).start()
    }

    fun slideHeaderIn() {
        header.animate().cancel()
        val h = (header.height.takeIf { it > 0 } ?: UiTheme.dp(ctx, 100f).toInt()).toFloat() + UiTheme.dp(ctx, 8f)
        header.translationY = -h
        header.animate().translationY(0f).setDuration(300L)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.15f)).start()
    }

    /** A settings theme/style change can replace the title without rebuilding the scroll container. */
    fun replaceHeader(newHeader: FrostedBar) {
        removeView(header)
        header = newHeader
        attachHeader()
    }

    private fun attachHeader() {
        header.setStatusInset(statusInset)
        header.setUnderlay(content)
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        syncHeader()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (header.parent === this) {
            header.measure(
                getChildMeasureSpec(widthMeasureSpec, paddingLeft + paddingRight, LayoutParams.MATCH_PARENT),
                getChildMeasureSpec(heightMeasureSpec, paddingTop + paddingBottom, LayoutParams.WRAP_CONTENT),
            )
            val top = topPadding + header.measuredHeight
            if (content.paddingTop != top) {
                content.setPaddingRelative(content.paddingStart, top, content.paddingEnd, content.paddingBottom)
            }
            if (scrollShortContent && content === scroll && MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) {
                // Standalone pages sometimes have only one card, or fit on a tall screen. Allow
                // one header's worth of actual scroll so those cards can also slide behind it.
                val viewport = (MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom -
                    scroll.paddingTop - scroll.paddingBottom).coerceAtLeast(0)
                scroll.getChildAt(0)?.let { column ->
                    val minimum = viewport + header.measuredHeight
                    if (column.minimumHeight != minimum) column.minimumHeight = minimum
                }
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        syncHeader(contentMoved = true)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (header.scrollEffect) scroll.setOnScrollChangeListener { _, _, y, _, oldY ->
            if (y != oldY) syncHeader(contentMoved = true)
        }
        syncHeader()
    }

    override fun onDetachedFromWindow() {
        scroll.setOnScrollChangeListener(null)
        super.onDetachedFromWindow()
    }

    private fun syncHeader(contentMoved: Boolean = false) {
        // Progress depends on scroll position, not finger contact or fling state. This also
        // covers restored positions after switching pages and clears on return to the top.
        val p = (scroll.scrollY / fadeSpan).coerceIn(0f, 1f)
        header.updateScroll(p * p * (3f - 2f * p), contentMoved)
    }
}
