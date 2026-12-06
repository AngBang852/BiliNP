package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout

/**
 * 可拖动高度的多行输入框（2026-12-05 用户：「美化页的导入主题的输入框重写优化下，要可以拖动高度」）。
 *
 * 结构：多行 [EditText] 铺满整框，右下角叠一个 40dp 的角标手柄（三条斜线）。
 * 手指按住右下角上下拖动即可改变高度，高度约束在 [minHeightPx] ~ [maxHeightPx] 之间。
 *
 * 2026-12-05 用户二次反馈：
 * - 「拉大的地方不应该是拉右下角吗」⇒ 手柄从底部通栏改成右下角角标；
 * - 「输入框内的光标位置怎么上方有这么多空」⇒ 渲染层把 `EditText.gravity` 设为
 *   `TOP|START`，文字/光标从框顶开始。
 *
 * 角标叠在框内（不额外占高度），背景、圆角、聚焦描边由本容器统一承载
 * （[onCreateDrawableState] 把输入框的聚焦态透传进来）。
 *
 * 高度只作为**界面尺寸偏好**按行数记在 [TextAreaHeights]（键 = `UiNode.TextArea.key`），
 * 换页/重渲染/重启后恢复；只写 UI-only 库，不进模块配置/备份。
 */
internal class ResizableTextArea(
    ctx: Context,
    private val edit: EditText,
    private val minHeightPx: Int,
    private val maxHeightPx: Int,
    initialHeightPx: Int,
    private val onHeightChange: (Int) -> Unit,
) : FrameLayout(ctx) {

    private val handle = ResizeHandle(ctx)
    private val handlePx = UiTheme.dp(ctx, 48f).toInt()

    private var dragging = false
    private var dragStartY = 0f
    private var dragStartHeight = 0

    /** 当前输入框（`EditText`）高度。角标是叠层，不占额外高度。 */
    var heightPx: Int = initialHeightPx.coerceIn(minHeightPx, maxHeightPx)
        private set

    init {
        background = FeatureOverview.editSurface(ctx)
        addView(edit, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heightPx))
        addView(handle, LayoutParams(handlePx, handlePx, Gravity.BOTTOM or Gravity.END))
        // EditText 在 Material 主题下可能带 elevation / stateListAnimator；不抬高角标的话，
        // 触摸会被输入框抢走（实测：点右下角会聚焦输入框并弹键盘，高度拖不动）。
        // 这里把输入框的 Z 压到 0，角标抬到 10dp，确保触摸命中角标。
        edit.elevation = 0f
        edit.translationZ = 0f
        edit.stateListAnimator = null
        handle.elevation = 0f
        handle.translationZ = UiTheme.dp(ctx, 10f)
        handle.contentDescription = "拖动右下角调整输入框高度"
        handle.isClickable = true
        handle.setOnTouchListener { v, ev -> onHandleTouch(v, ev) }
    }

    /**
     * 输入框聚焦时把聚焦态透传给本容器的背景（[FeatureOverview.editSurface] 的聚焦描边）。
     *
     * 本容器本身不可聚焦，`super` 不会带 `state_focused`；这里手动补上，配合
     * [notifyFocusChanged] 让聚焦描边跟着输入框走。
     */
    override fun onCreateDrawableState(extraSpace: Int): IntArray {
        val focused = edit.hasFocus()
        val state = super.onCreateDrawableState(extraSpace + if (focused) 1 else 0)
        if (focused) View.mergeDrawableStates(state, intArrayOf(android.R.attr.state_focused))
        return state
    }

    /** 输入框焦点变化后调用，刷新背景的聚焦态。 */
    fun notifyFocusChanged() = refreshDrawableState()

    private fun setHeight(px: Int) {
        val h = px.coerceIn(minHeightPx, maxHeightPx)
        if (h == heightPx) return
        heightPx = h
        (edit.layoutParams as LayoutParams).height = h
        requestLayout()
    }

    private fun onHandleTouch(v: View, ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                dragStartY = ev.y
                dragStartHeight = heightPx
                handle.active = true
                disallowIntercept(v)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                setHeight((dragStartHeight + (ev.y - dragStartY)).toInt())
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    handle.active = false
                    allowIntercept(v)
                    onHeightChange(heightPx)
                }
            }
        }
        return false
    }

    /** 拖动期间让所有祖先（含 ScrollView）不要拦截触摸，避免边拖边滚。 */
    private fun disallowIntercept(v: View) {
        var p = v.parent
        while (p is ViewGroup) {
            p.requestDisallowInterceptTouchEvent(true)
            p = p.parent
        }
    }

    private fun allowIntercept(v: View) {
        var p = v.parent
        while (p is ViewGroup) {
            p.requestDisallowInterceptTouchEvent(false)
            p = p.parent
        }
    }

    /**
     * 右下角拖拽角标：三条 45° 斜线，拖动时换成强调色。
     *
     * 视觉尺寸刻意做小（约 15dp 见方、6dp 内缩、1.2dp 线宽）—— 这是文本框
     * resize 角标的常规做法：**触摸热区 48dp，视觉角标 15dp**，既好按又不喧宾夺主。
     */
    private class ResizeHandle(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        var active: Boolean = false
            set(value) {
                if (field == value) return
                field = value
                invalidate()
            }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val pad = UiTheme.dp(context, 6f)
            val step = UiTheme.dp(context, 3.5f)
            val len = UiTheme.dp(context, 10f)
            paint.strokeWidth = UiTheme.dp(context, 1.2f).coerceAtLeast(1f)
            paint.color = if (active) UiTheme.primary(context)
            else UiTheme.withAlpha(UiTheme.textDim(context), 165)
            for (i in 0..2) {
                val off = pad + i * step
                canvas.drawLine(w - off - len, h - off, w - off, h - off - len, paint)
            }
        }
    }
}

/**
 * 每个可拖动输入框的高度记忆（单位：**行数**，键 = `UiNode.TextArea.key`）。
 *
 * 用行数而不是像素：换字体缩放/密度后仍能还原成合理的高度。
 * 持久化走 [UiPrefs] 的 UI-only 库（`bilipnp_ui`），**不进**模块配置/备份；
 * 同时留一份进程内缓存，`UiPrefs` 尚未 init 时也能工作。
 */
internal object TextAreaHeights {
    private const val PREFIX = "textarea.lines."
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun linesOf(key: String): Int? {
        cache[key]?.let { return it }
        val stored = UiPrefs.uiInt(PREFIX + key, -1)
        if (stored > 0) cache[key] = stored
        return stored.takeIf { it > 0 }
    }

    fun remember(key: String, lines: Int) {
        val n = lines.coerceAtLeast(1)
        if (cache[key] == n) return
        cache[key] = n
        UiPrefs.putUiInt(PREFIX + key, n)
    }
}
