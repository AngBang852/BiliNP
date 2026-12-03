package com.bilipnp.app.feature.sponsor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/**
 * 播放器底部按钮的**图标**（2026-11-01）。
 *
 * ## 为什么不用 VectorDrawable
 *
 * 上游的图标是 `viewBox="4 4 80 80"` 的 SVG（带 viewBox 偏移）。转成 VectorDrawable 后
 * 真机实测**完全不渲染**（用户：「有了不过是透明的」——按钮在、能点、但看不见）。
 * 排查成本高于收益，于是改成**代码绘制**：形状仍在，但完全由 [Canvas] 画，
 * 不依赖 aapt 的矢量解析、不依赖 `<group translate>` 的语义。
 *
 * ## 形状
 *
 * 外壳统一是「盾牌」（与上游 PlayerButton 系列一致），内部按角色换符号：
 * - [ROLE_START] 播放三角
 * - [ROLE_STOP] 实心方块
 * - [ROLE_UPLOAD] 上箭头
 * - [ROLE_DELETE] 垃圾桶
 * - [ROLE_CANCEL] 叉号
 * - [ROLE_INFO] 感叹号圆点（上游 info 是圆圈里一个 i）
 *
 * 全部**白色描边 + 白色填充**，与宿主控制栏其它图标一致（用户：「其他所有图标都是白色」）。
 */
internal class SponsorIconView(
    context: Context,
    role: Int,
    private val glyphSizeDp: Int? = null,
) : View(context) {

    /** 当前角色（可变：start ↔ stop 要在原 View 上切换，不重建）。 */
    private var role: Int = role

    fun setRole(newRole: Int) {
        if (role == newRole) return
        role = newRole
        invalidate()
    }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val shield = Path()
    private val symbol = Path()
    private val tmpRect = RectF()

    init {
        // 让 View 自己可点（父容器靠它派发点击）
        isClickable = true
        isFocusable = false
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 统一按「正方形内 2dp 内边距」画，盾牌留 6% 视觉留白
        val size = minOf(w, h, glyphSizeDp?.let { it * resources.displayMetrics.density } ?: Float.MAX_VALUE)
        val inset = size * 0.06f
        val left = (w - size) / 2f + inset
        val top = (h - size) / 2f + inset
        val right = left + size - inset * 2f
        val bottom = top + size - inset * 2f
        val sw = size * 0.075f

        // ---- 盾牌外壳（描边版：比实心更容易与宿主线稿图标协调）----
        shield.reset()
        val cx = (left + right) / 2f
        val shieldTop = top
        val shoulder = top + (bottom - top) * 0.16f
        val taper = bottom
        shield.moveTo(cx, shieldTop)
        // 左肩
        shield.cubicTo(
            left + (right - left) * 0.26f, top + (bottom - top) * 0.05f,
            left + (right - left) * 0.10f, top + (bottom - top) * 0.08f,
            left, shoulder,
        )
        shield.lineTo(left, top + (bottom - top) * 0.46f)
        // 左下收尖
        shield.cubicTo(
            left, top + (bottom - top) * 0.72f,
            left + (right - left) * 0.30f, taper - (bottom - top) * 0.06f,
            cx, taper,
        )
        // 右下收尖（镜像）
        shield.cubicTo(
            right - (right - left) * 0.30f, taper - (bottom - top) * 0.06f,
            right, top + (bottom - top) * 0.72f,
            right, top + (bottom - top) * 0.46f,
        )
        shield.lineTo(right, shoulder)
        shield.cubicTo(
            right - (right - left) * 0.10f, top + (bottom - top) * 0.08f,
            right - (right - left) * 0.26f, top + (bottom - top) * 0.05f,
            cx, shieldTop,
        )
        shield.close()

        stroke.strokeWidth = sw
        canvas.drawPath(shield, stroke)

        // ---- 内部符号 ----
        symbol.reset()
        val icx = cx
        val icy = top + (bottom - top) * 0.50f
        val r = (right - left) * 0.20f

        when (role) {
            ROLE_START -> {
                // 播放三角（指向右）
                symbol.moveTo(icx - r * 0.62f, icy - r)
                symbol.lineTo(icx + r * 0.90f, icy)
                symbol.lineTo(icx - r * 0.62f, icy + r)
                symbol.close()
                canvas.drawPath(symbol, fill)
            }
            ROLE_STOP -> {
                // 实心方块
                tmpRect.set(icx - r * 0.85f, icy - r * 0.85f, icx + r * 0.85f, icy + r * 0.85f)
                canvas.drawRoundRect(tmpRect, r * 0.18f, r * 0.18f, fill)
            }
            ROLE_UPLOAD -> {
                // 上箭头：竖杆 + 箭羽
                val shaftW = r * 0.34f
                tmpRect.set(icx - shaftW / 2f, icy - r * 0.10f, icx + shaftW / 2f, icy + r)
                canvas.drawRect(tmpRect, fill)
                symbol.moveTo(icx - r * 0.82f, icy - r * 0.05f)
                symbol.lineTo(icx, icy - r * 1.0f)
                symbol.lineTo(icx + r * 0.82f, icy - r * 0.05f)
                symbol.close()
                canvas.drawPath(symbol, fill)
            }
            ROLE_DELETE -> {
                // 垃圾桶：桶身 + 盖子 + 提手
                tmpRect.set(icx - r * 0.62f, icy - r * 0.42f, icx + r * 0.62f, icy + r)
                canvas.drawRoundRect(tmpRect, r * 0.10f, r * 0.10f, stroke)
                canvas.drawLine(icx - r * 0.95f, icy - r * 0.55f, icx + r * 0.95f, icy - r * 0.55f, stroke)
                canvas.drawLine(icx - r * 0.30f, icy - r * 0.55f, icx - r * 0.30f, icy - r * 0.95f, stroke)
                canvas.drawLine(icx + r * 0.30f, icy - r * 0.55f, icx + r * 0.30f, icy - r * 0.95f, stroke)
                canvas.drawLine(icx - r * 0.30f, icy - r * 0.95f, icx + r * 0.30f, icy - r * 0.95f, stroke)
            }
            ROLE_CANCEL -> {
                canvas.drawLine(icx - r * 0.75f, icy - r * 0.75f, icx + r * 0.75f, icy + r * 0.75f, stroke)
                canvas.drawLine(icx + r * 0.75f, icy - r * 0.75f, icx - r * 0.75f, icy + r * 0.75f, stroke)
            }
            else -> {
                // INFO：竖线 + 点（i）
                symbol.reset()
                symbol.moveTo(icx, icy - r * 0.92f)
                symbol.addCircle(icx, icy - r * 0.92f, r * 0.20f, Path.Direction.CW)
                canvas.drawPath(symbol, fill)
                val barW = r * 0.34f
                tmpRect.set(icx - barW / 2f, icy - r * 0.40f, icx + barW / 2f, icy + r)
                canvas.drawRoundRect(tmpRect, barW / 2f, barW / 2f, fill)
            }
        }
    }

    companion object {
        const val ROLE_START = 0
        const val ROLE_STOP = 1
        const val ROLE_UPLOAD = 2
        const val ROLE_DELETE = 3
        const val ROLE_CANCEL = 4
        const val ROLE_INFO = 5
    }
}
