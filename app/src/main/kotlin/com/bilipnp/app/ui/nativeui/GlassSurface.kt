package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 玻璃**表面层**——叠在 [GlassSection] 那张 GPU 模糊壁纸副本之上。
 *
 * 参数逐条照抄慢脚助手 `GlassPanel.onDraw` 的三笔（wash → gloss → rim），
 * 那三笔又来自 KernelSU / WeChat-LiquidGlass 的 `LiquidGlassPanel` / `HostLayout`：
 *
 * ```
 * wash  = surfaceContainer.copy(0.4f)              → 本项目的「白膜」3%（Xmark 值）
 * gloss = 顶部 45% 高度渐变 0x30FFFFFF → 透明        → 顶部反光
 * rim   = 1dp 描边 0x2EFFFFFF（亮）/ 0x1FFFFFFF（暗）→ 边缘高光
 * ```
 *
 * 外加 Xmark `.card` 的七层 box-shadow 中能用 Canvas 画的部分：
 * 外描边 1.5px/42%、内顶 62%、内底 7% 黑、内左 50%、内右 18%（光源在左上）。
 *
 * 表面层**不碰背景**：背景由 [GlassSection] 的 RT 模糊副本提供，所以这里只画半透明笔触。
 */
internal class GlassSurface(
    ctx: Context,
    private val film: Float,
    private val capsule: Boolean,
) : View(ctx) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shape = Path()
    private val bounds = RectF()
    private var gloss: Shader? = null

    init {
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_ACCESSIBILITY_NO_VALUE
    }

    private fun radius(): Float =
        if (capsule) height / 2f else UiTheme.dp(context, XmarkTheme.R_MD)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
        shape.reset()
        shape.addRoundRect(bounds, radius(), radius(), Path.Direction.CW)
        // gloss：顶部 45% 高度渐变（慢脚助手 `HostLayout` 参数）
        val dark = UiTheme.isDark(context)
        gloss = LinearGradient(
            0f, bounds.top, 0f, bounds.top + bounds.height() * 0.45f,
            if (dark) 0x1FFFFFFF else 0x30FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return

        // ① wash —— `background: rgba(255,255,255,.03)`（卡片）/ `.04`（底栏）
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = Color.WHITE
        paint.alpha = (film * 255f).roundToInt().coerceIn(0, 255)
        canvas.drawPath(shape, paint)

        // ② gloss —— 顶部反光
        gloss?.let {
            paint.shader = it
            paint.alpha = 255
            canvas.drawPath(shape, paint)
            paint.shader = null
        }

        // ③ 内高光 / 内暗边（Xmark `.card` 的 inset 四笔，光源在左上）
        drawInsetHairlines(canvas)

        // ④ rim —— 1.5px 42% 白描边
        val dark = UiTheme.isDark(context)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = min(UiTheme.dp(context, 1.5f), min(width, height) / 8f)
        paint.color = if (dark) 0x2EFFFFFF else 0x6BFFFFFF
        val half = paint.strokeWidth / 2f
        val save = canvas.save()
        canvas.translate(half, half)
        canvas.drawPath(shape, paint)
        canvas.restoreToCount(save)
        paint.style = Paint.Style.FILL
        paint.alpha = 255
    }

    private fun drawInsetHairlines(canvas: Canvas) {
        val one = UiTheme.dp(context, 1f)
        paint.shader = null
        paint.style = Paint.Style.FILL
        // inset 0 1px 0 rgba(255,255,255,.62) —— 最强的一笔
        paint.color = Color.WHITE
        paint.alpha = 158
        canvas.drawRect(0f, 0f, width.toFloat(), one, paint)
        // inset 0 -1px 0 rgba(0,0,0,.07)
        paint.color = Color.BLACK
        paint.alpha = 18
        canvas.drawRect(0f, height - one, width.toFloat(), height.toFloat(), paint)
        // inset 1px 0 0 rgba(255,255,255,.50) / inset -1px 0 0 rgba(255,255,255,.18)
        paint.color = Color.WHITE
        paint.alpha = 128
        canvas.drawRect(0f, 0f, one, height.toFloat(), paint)
        paint.alpha = 46
        canvas.drawRect(width - one, 0f, width.toFloat(), height.toFloat(), paint)
        paint.alpha = 255
    }

    private companion object {
        const val IMPORTANT_ACCESSIBILITY_NO_VALUE = 4 // View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
}
