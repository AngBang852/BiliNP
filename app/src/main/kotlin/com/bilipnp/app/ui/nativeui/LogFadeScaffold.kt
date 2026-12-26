package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView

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

    init {
        setBackgroundColor(sheet)
        isFocusableInTouchMode = true
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Header draws over the list; the compact tab pill sits above both and is lifted
        // slightly into the title bar's lower fade so it no longer forms a separate block.
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        addView(topArea, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
        header.setStatusInset(statusInset)
        header.setUnderlay(list)
        // 越界回弹（2026-12-26）：列表被多拖出去时滚动位置不变，跟着越界位移重画模糊底图。
        (list as? RubberListView)?.onOverscrollChanged = { sync(contentMoved = true) }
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
