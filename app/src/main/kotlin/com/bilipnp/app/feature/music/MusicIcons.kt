package com.bilipnp.app.feature.music

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import com.bilipnp.app.ui.nativeui.UiTheme
import kotlin.math.min

/** 音乐播放器用到的线性图标（Canvas 手绘，24×24 坐标系，不依赖资源文件）。 */
internal enum class MusicIcon {
    BACK, PLAY, PAUSE, PREV, NEXT, REPEAT, REPEAT_ONE, SHUFFLE, LIST, SEARCH,
    FOLDER, LYRIC, PLUS, CLOSE, TRASH, REFRESH, CHEVRON_RIGHT, NOTE, SLIDERS, MORE,
}

internal object MusicIcons {

    fun draw(canvas: Canvas, kind: MusicIcon, color: Int, w: Float, h: Float) {
        if (w <= 0f || h <= 0f) return
        val s = min(w, h) / 24f
        val save = canvas.save()
        canvas.translate((w - 24f * s) / 2f, (h - 24f * s) / 2f)
        canvas.scale(s, s)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 1.9f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        val path = Path()
        when (kind) {
            MusicIcon.BACK -> {
                path.moveTo(5f, 9f); path.lineTo(12f, 16f); path.lineTo(19f, 9f)
                canvas.drawPath(path, stroke)
            }
            MusicIcon.PLAY -> {
                path.moveTo(8f, 5.5f); path.lineTo(19f, 12f); path.lineTo(8f, 18.5f); path.close()
                canvas.drawPath(path, fill)
            }
            MusicIcon.PAUSE -> {
                canvas.drawRoundRect(RectF(7f, 5f, 10.5f, 19f), 1.2f, 1.2f, fill)
                canvas.drawRoundRect(RectF(13.5f, 5f, 17f, 19f), 1.2f, 1.2f, fill)
            }
            MusicIcon.PREV -> {
                path.moveTo(19f, 6f); path.lineTo(9.5f, 12f); path.lineTo(19f, 18f); path.close()
                canvas.drawPath(path, fill)
                canvas.drawRoundRect(RectF(5f, 6f, 6.8f, 18f), 0.9f, 0.9f, fill)
            }
            MusicIcon.NEXT -> {
                path.moveTo(5f, 6f); path.lineTo(14.5f, 12f); path.lineTo(5f, 18f); path.close()
                canvas.drawPath(path, fill)
                canvas.drawRoundRect(RectF(17.2f, 6f, 19f, 18f), 0.9f, 0.9f, fill)
            }
            MusicIcon.REPEAT, MusicIcon.REPEAT_ONE -> {
                path.moveTo(17f, 3f); path.lineTo(21f, 7f); path.lineTo(17f, 11f)
                path.moveTo(21f, 7f); path.lineTo(8f, 7f); path.cubicTo(5.2f, 7f, 3f, 9.2f, 3f, 12f)
                path.moveTo(7f, 21f); path.lineTo(3f, 17f); path.lineTo(7f, 13f)
                path.moveTo(3f, 17f); path.lineTo(16f, 17f); path.cubicTo(18.8f, 17f, 21f, 14.8f, 21f, 12f)
                canvas.drawPath(path, stroke)
                if (kind == MusicIcon.REPEAT_ONE) {
                    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        this.color = color
                        textSize = 8f
                        typeface = Typeface.DEFAULT_BOLD
                        textAlign = Paint.Align.CENTER
                    }
                    canvas.drawText("1", 12f, 14.5f, tp)
                }
            }
            MusicIcon.SHUFFLE -> {
                path.moveTo(3f, 7f); path.lineTo(7f, 7f); path.cubicTo(10f, 7f, 12f, 17f, 15f, 17f); path.lineTo(21f, 17f)
                path.moveTo(18f, 14f); path.lineTo(21f, 17f); path.lineTo(18f, 20f)
                path.moveTo(3f, 17f); path.lineTo(7f, 17f); path.cubicTo(10f, 17f, 12f, 7f, 15f, 7f); path.lineTo(21f, 7f)
                path.moveTo(18f, 4f); path.lineTo(21f, 7f); path.lineTo(18f, 10f)
                canvas.drawPath(path, stroke)
            }
            MusicIcon.LIST -> {
                for (y in floatArrayOf(6f, 12f, 18f)) {
                    canvas.drawCircle(4.5f, y, 1.2f, fill)
                    canvas.drawLine(8.5f, y, 20f, y, stroke)
                }
            }
            MusicIcon.SEARCH -> {
                canvas.drawCircle(10.5f, 10.5f, 6f, stroke)
                canvas.drawLine(15.2f, 15.2f, 20f, 20f, stroke)
            }
            MusicIcon.FOLDER -> {
                path.moveTo(3f, 7f); path.lineTo(9f, 7f); path.lineTo(11f, 9.5f); path.lineTo(21f, 9.5f)
                path.lineTo(21f, 19f); path.lineTo(3f, 19f); path.close()
                canvas.drawPath(path, stroke)
            }
            MusicIcon.LYRIC -> {
                canvas.drawRoundRect(RectF(4f, 4f, 20f, 20f), 3f, 3f, stroke)
                for (y in floatArrayOf(9f, 13f, 17f)) canvas.drawLine(8f, y, 16f, y, stroke)
            }
            MusicIcon.PLUS -> {
                canvas.drawLine(12f, 5f, 12f, 19f, stroke)
                canvas.drawLine(5f, 12f, 19f, 12f, stroke)
            }
            MusicIcon.CLOSE -> {
                canvas.drawLine(6f, 6f, 18f, 18f, stroke)
                canvas.drawLine(18f, 6f, 6f, 18f, stroke)
            }
            MusicIcon.TRASH -> {
                canvas.drawLine(4f, 7f, 20f, 7f, stroke)
                path.moveTo(9f, 7f); path.lineTo(9f, 4f); path.lineTo(15f, 4f); path.lineTo(15f, 7f)
                canvas.drawPath(path, stroke)
                path.reset()
                path.moveTo(6f, 7f); path.lineTo(7f, 20f); path.lineTo(17f, 20f); path.lineTo(18f, 7f)
                canvas.drawPath(path, stroke)
                canvas.drawLine(10f, 11f, 10f, 16f, stroke)
                canvas.drawLine(14f, 11f, 14f, 16f, stroke)
            }
            MusicIcon.REFRESH -> {
                path.addArc(RectF(4f, 4f, 20f, 20f), -60f, 300f)
                canvas.drawPath(path, stroke)
                path.reset()
                path.moveTo(20f, 4f); path.lineTo(20f, 10f); path.lineTo(14f, 10f)
                canvas.drawPath(path, stroke)
            }
            MusicIcon.CHEVRON_RIGHT -> {
                path.moveTo(9f, 5f); path.lineTo(16f, 12f); path.lineTo(9f, 19f)
                canvas.drawPath(path, stroke)
            }
            MusicIcon.NOTE -> {
                canvas.drawOval(RectF(5f, 15f, 11f, 20f), fill)
                canvas.drawOval(RectF(15f, 13f, 21f, 18f), fill)
                canvas.drawLine(10.5f, 17.5f, 10.5f, 6f, stroke)
                canvas.drawLine(20.5f, 15.5f, 20.5f, 4f, stroke)
                canvas.drawLine(10.5f, 6f, 20.5f, 4f, stroke)
            }
            MusicIcon.SLIDERS -> {
                // 三根推子：竖线 + 滑块
                for (x in floatArrayOf(6f, 12f, 18f)) canvas.drawLine(x, 4f, x, 20f, stroke)
                canvas.drawRoundRect(RectF(4.4f, 7f, 7.6f, 12f), 1.4f, 1.4f, fill)
                canvas.drawRoundRect(RectF(10.4f, 13f, 13.6f, 18f), 1.4f, 1.4f, fill)
                canvas.drawRoundRect(RectF(16.4f, 5f, 19.6f, 10f), 1.4f, 1.4f, fill)
            }
            MusicIcon.MORE -> {
                // 三个点
                for (x in floatArrayOf(6f, 12f, 18f)) canvas.drawCircle(x, 12f, 1.9f, fill)
            }
        }
        canvas.restoreToCount(save)
    }
}

/** 图标 View：默认用主题文字色，可 setTint 改色。 */
internal class MusicIconView(
    ctx: Context,
    val kind: MusicIcon,
    sizeDp: Int = 24,
    private var tint: Int = 0,
) : View(ctx) {

    init {
        val px = UiTheme.dp(ctx, sizeDp.toFloat()).toInt().coerceAtLeast(1)
        layoutParams = android.view.ViewGroup.LayoutParams(px, px)
    }

    fun setTint(color: Int) {
        if (tint != color) {
            tint = color
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        MusicIcons.draw(
            canvas, kind,
            if (tint != 0) tint else UiTheme.text(context),
            width.toFloat(), height.toFloat(),
        )
    }
}
