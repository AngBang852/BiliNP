package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Xmark 的 `.toggle` 开关，42×24 胶囊。
 *
 * ```
 * .toggle{position:relative;display:inline-block;width:42px;height:24px;}
 * .toggle-slider{background:rgba(120,140,160,.35);border-radius:34px;
 *                transition:.3s;border:1px solid rgba(255,255,255,.5);}
 * input:checked+.toggle-slider{background:var(--ok);}          // iOS #34c759
 * input:checked+.toggle-slider::before{transform:translateX(18px);}
 * ```
 *
 * 用自绘 View 而不是 `android.widget.Switch`：系统 Switch 在国产 ROM 上会被主题改得面目全非
 * （Samsung / OPPO 都会换掉 thumb 与 track），而且尺寸固定 52×32 无法对齐 Xmark 的 42×24。
 */
internal class XmarkSwitch(
    ctx: Context,
    checked: Boolean,
    private val onChange: (Boolean) -> Unit,
) : View(ctx) {

    private val track = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var progress: Float = if (checked) 1f else 0f
    private var checkedState = checked

    init {
        isClickable = true
        isFocusable = true
        contentDescription = if (checked) "已开启" else "已关闭"
        setOnClickListener { toggle() }
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Switch"
                info.isCheckable = true
                info.isChecked = checkedState
            }
        }
    }

    fun toggle() {
        checkedState = !checkedState
        contentDescription = if (checkedState) "已开启" else "已关闭"
        val target = if (checkedState) 1f else 0f
        if (UiPrefs.motionOn()) {
            // Xmark `transition:.3s` —— 用 220ms + 弹簧曲线，观感一致但更跟手
            animate().alpha(1f).setDuration(0L).withEndAction {}
            animateProgress(target)
        } else {
            progress = target
            invalidate()
        }
        onChange(checkedState)
    }

    private fun animateProgress(target: Float) {
        val start = progress
        val startTime = System.currentTimeMillis()
        val duration = 220L
        post(object : Runnable {
            override fun run() {
                val t = ((System.currentTimeMillis() - startTime).toFloat() / duration).coerceIn(0f, 1f)
                progress = start + (target - start) * t
                invalidate()
                if (t < 1f) postOnAnimation(this) else progress = target
            }
        })
    }


    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = UiTheme.dp(context, 42f).roundToInt()
        val h = UiTheme.dp(context, 24f).roundToInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        rect.set(0f, 0f, w, h)

        // 轨道：关闭 35% 蓝灰，开启 --ok 绿
        val offColor = 0x59788C9F
        val onColor = XmarkTheme.ok(context)
        track.color = blendColor(offColor, onColor, progress)
        canvas.drawRoundRect(rect, r, r, track)
        // `border:1px solid rgba(255,255,255,.5)`
        track.style = Paint.Style.STROKE
        track.strokeWidth = UiTheme.dp(context, 1f)
        track.color = UiTheme.withAlpha(Color.WHITE, 128)
        canvas.drawRoundRect(rect, r, r, track)
        track.style = Paint.Style.FILL

        // 滑块：24-4=20dp 圆，行程 (42-4-20)=18dp —— 与 Xmark `translateX(18px)` 一致
        val inset = UiTheme.dp(context, 2f)
        val knobSize = h - inset * 2
        val travel = w - inset * 2 - knobSize
        val cx = inset + knobSize / 2f + travel * progress
        knobPaint.color = Color.WHITE
        knobPaint.setShadowLayer(if (UiPrefs.motionOn()) UiTheme.dp(context, 2f) else 0f,
            0f, UiTheme.dp(context, 1f), 0x33000000)
        setLayerType(LAYER_TYPE_SOFTWARE, knobPaint)
        canvas.drawCircle(cx, h / 2f, knobSize / 2f, knobPaint)
        knobPaint.clearShadowLayer()
    }

    private fun blendColor(from: Int, to: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(from) * (1 - f) + Color.red(to) * f).toInt(),
            (Color.green(from) * (1 - f) + Color.green(to) * f).toInt(),
            (Color.blue(from) * (1 - f) + Color.blue(to) * f).toInt(),
        )
    }
}
