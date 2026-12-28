package com.bilipnp.app.feature.music

import com.bilipnp.app.core.util.Logger
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.bilipnp.app.ui.nativeui.UiTheme
import kotlin.math.exp

/**
 * 歌词视图（2026-12-19 第三版）。
 *
 * - **逐帧驱动** + 整句停住：位移目标只跟行号，换句才用阻尼滑到位；
 * - **上下滑动浏览**：手指上下拖可翻看前后句，松手 2.6s 后自动回当前句（有动画）；
 * - **双语**：原文 + 译文，或只显示译文（[LyricMode]）；
 * - 逐字上色直接用连续时间戳判断。
 */
internal class LyricsView(ctx: Context) : View(ctx) {

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 15f)
        color = UiTheme.textDim(ctx)
    }
    private val curPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 19f)
        color = UiTheme.text(ctx)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 19f)
        color = UiTheme.primary(ctx)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val sungPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 19f)
        color = UiTheme.primary(ctx)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val transPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 12.5f)
        color = UiTheme.textDim(ctx)
    }
    private val transCurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 13f)
        color = UiTheme.primary(ctx)
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 15f)
        color = UiTheme.textDim(ctx)
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = UiTheme.sp(ctx, 12f)
        color = UiTheme.textFaint(ctx)
        textAlign = Paint.Align.CENTER
    }
    private val fadePaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    private var doc: LyricDoc? = null
    private var offsetMs = 0L
    private var mode = LyricMode.ORIGINAL
    private var scroll = 0f
    private var snapNext = true
    private var lastFrameAt = 0L
    private var running = false
    private var lastPos = 0L

    // 手动浏览
    private var dragOffset = 0f
    private var dragging = false
    private var downY = 0f
    private var downX = 0f
    private var lastY = 0f
    private var dragStartScroll = 0f
    private var releaseAt = 0L

    var positionProvider: (() -> Long)? = null
    var onSeek: ((Long) -> Unit)? = null

    private val lineHeight: Float
        get() = if (mode == LyricMode.BILINGUAL) UiTheme.dp(context, 66f) else UiTheme.dp(context, 54f)

    private val frame = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            val dt = if (lastFrameAt == 0L) 16f else (now - lastFrameAt).toFloat().coerceIn(4f, 80f)
            lastFrameAt = now
            lastPos = runCatching { positionProvider?.invoke() ?: lastPos }.getOrDefault(lastPos)
            step(dt, now)
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setLyric(doc: LyricDoc?, offsetMs: Long) {
        this.doc = doc
        this.offsetMs = offsetMs
        this.snapNext = true
        this.scroll = 0f
        this.dragOffset = 0f
        Logger.d("music", "lyric view source=${doc?.source} lines=${doc?.lines?.size ?: 0} " +
                "words=${doc?.lines?.count { it.words.isNotEmpty() } ?: 0} " +
                "trans=${doc?.translations?.size ?: 0} roman=${doc?.roman?.size ?: 0}",
        )
        start()
        invalidate()
    }

    fun setMode(m: LyricMode) {
        if (mode == m) return
        mode = m
        snapNext = true
        invalidate()
    }

    fun setPosition(ms: Long) {
        lastPos = ms
        invalidate()
    }

    private fun start() {
        if (running) return
        running = true
        lastFrameAt = 0L
        postOnAnimation(frame)
    }

    private fun stop() {
        running = false
        removeCallbacks(frame)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (doc != null) start()
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) { if (doc != null) start() } else stop()
    }

    // ---------------------------------------------------------------- 进度 → 位移

    private fun currentIndex(lines: List<LyricLine>, pos: Long): Int {
        var lo = 0
        var hi = lines.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].startMs <= pos) {
                ans = mid
                lo = mid + 1
            } else hi = mid - 1
        }
        return ans
    }

    private fun step(dt: Float, now: Long) {
        val lines = doc?.lines.orEmpty()
        if (lines.isEmpty()) return
        // 手动浏览中：不跟随播放进度；手指松开 2.6s 后自动回位
        if (dragging) return
        if (dragOffset != 0f && releaseAt > 0L && now - releaseAt > 2_600L) {
            // 回位动画（阻尼），回到 0
            dragOffset += (0f - dragOffset) * (1.0 - exp(-dt / 90.0)).toFloat().coerceIn(0.08f, 1f)
            if (kotlin.math.abs(dragOffset) < 0.6f) { dragOffset = 0f; releaseAt = 0L }
        }
        if (dragOffset != 0f) return
        val pos = lastPos + offsetMs
        val idx = currentIndex(lines, pos)
        val target = if (idx < 0) 0f else idx * lineHeight
        if (snapNext) {
            scroll = target
            snapNext = false
            return
        }
        if (kotlin.math.abs(target - scroll) < 0.5f) {
            scroll = target
            return
        }
        val k = (1.0 - exp(-dt / 70.0)).toFloat().coerceIn(0.08f, 1f)
        scroll += (target - scroll) * k
        if (kotlin.math.abs(target - scroll) < 0.5f) scroll = target
    }

    // ---------------------------------------------------------------- 触摸：上下滑动浏览 / 点击跳转

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.y
                downX = event.x
                lastY = event.y
                dragStartScroll = scroll
                dragging = false
                releaseAt = 0L
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastY
                if (!dragging) {
                    val dyTotal = event.y - downY
                    val dxTotal = event.x - downX
                    // 2026-12-28：只有竖向占优才进入竖向拖动并禁掉父容器拦截；横向滑动留给外层
                    // MusicPager 翻页（原来只看 |dy|>6dp，斜滑会被这里抢走，导致「不好滑动切换」）。
                    if (kotlin.math.abs(dyTotal) > UiTheme.dp(context, 6f) &&
                        kotlin.math.abs(dyTotal) > kotlin.math.abs(dxTotal) * 0.8f) {
                        dragging = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                if (dragging) {
                    dragOffset -= dy
                    lastY = event.y
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    dragging = false
                    releaseAt = SystemClock.elapsedRealtime()
                } else {
                    // 轻点某行：跳到那一句
                    val lines = doc?.lines.orEmpty()
                    if (lines.isNotEmpty()) {
                        val centerY = height / 2f
                        val idx = Math.round((event.y - centerY + scroll + dragOffset) / lineHeight)
                        if (idx in lines.indices) onSeek?.invoke((lines[idx].startMs - offsetMs).coerceAtLeast(0L))
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                releaseAt = SystemClock.elapsedRealtime()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    // ---------------------------------------------------------------- 绘制

    private fun translationFor(line: LyricLine): String {
        val trans = doc?.translations.orEmpty()
        if (trans.isEmpty()) return ""
        var best = ""
        var bestDelta = Long.MAX_VALUE
        for (t in trans) {
            val d = kotlin.math.abs(t.startMs - line.startMs)
            if (d < bestDelta && d <= 1_200L) {
                bestDelta = d
                best = t.text
            }
        }
        return best
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val lines = doc?.lines.orEmpty()
        val w = width.toFloat()
        val h = height.toFloat()
        if (lines.isEmpty()) {
            canvas.drawText("暂无歌词", w / 2f, h / 2f - UiTheme.dp(context, 8f), emptyPaint)
            canvas.drawText("右上角「更多」可换源 / 调偏移", w / 2f, h / 2f + UiTheme.dp(context, 16f), hintPaint)
            return
        }
        val pos = lastPos + offsetMs
        val idx = currentIndex(lines, pos)
        val centerY = h / 2f
        val eff = scroll + dragOffset
        val lh = lineHeight

        val layer = canvas.saveLayer(0f, 0f, w, h, null)
        val first = ((eff / lh).toInt() - 8).coerceAtLeast(0)
        val last = ((eff / lh).toInt() + 9).coerceAtMost(lines.size - 1)
        if (first <= last) {
            for (i in first..last) {
                val line = lines[i]
                val y = centerY + i * lh - eff + curPaint.textSize / 3f
                if (y < -lh * 2 || y > h + lh * 2) continue
                val trans = if (mode == LyricMode.ORIGINAL) "" else translationFor(line)
                val showTransAsMain = mode == LyricMode.TRANSLATION && trans.isNotBlank()
                val text = if (showTransAsMain) trans else line.text
                if (i == idx && line.words.isNotEmpty() && !showTransAsMain) {
                    drawWords(canvas, line, y, w, pos)
                } else {
                    val p = when {
                        i == idx -> if (showTransAsMain) transCurPaint else linePaint
                        else -> textPaint
                    }
                    val dist = kotlin.math.abs(y - centerY) / lh
                    p.alpha = if (i == idx) 255 else (200 - dist * 46).toInt().coerceAtLeast(38)
                    canvas.drawText(text, (w - p.measureText(text)) / 2f, y, p)
                    p.alpha = 255
                }
                // 双语：原文下面再画一行译文
                if (mode == LyricMode.BILINGUAL && trans.isNotBlank()) {
                    val tp = if (i == idx) transCurPaint else transPaint
                    val dist = kotlin.math.abs(y - centerY) / lh
                    tp.alpha = if (i == idx) 230 else (150 - dist * 40).toInt().coerceAtLeast(30)
                    canvas.drawText(trans, (w - tp.measureText(trans)) / 2f, y + UiTheme.dp(context, 18f), tp)
                    tp.alpha = 255
                }
            }
        }
        // 上下渐隐
        val top = UiTheme.dp(context, 60f)
        val bottom = h - UiTheme.dp(context, 60f)
        fadePaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0x00000000, -0x1000000, -0x1000000, 0x00000000),
            floatArrayOf(0f, (top / h).coerceIn(0f, 0.42f), (bottom / h).coerceIn(0.58f, 1f), 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, fadePaint)
        canvas.restoreToCount(layer)
    }

    private fun drawWords(canvas: Canvas, line: LyricLine, y: Float, w: Float, pos: Long) {
        val words = line.words
        var total = 0f
        for (wd in words) total += curPaint.measureText(wd.text)
        var x = (w - total) / 2f
        val clipTop = y + curPaint.ascent() - 2f
        val clipBottom = y + curPaint.descent() + 2f
        for ((i, wd) in words.withIndex()) {
            val width = curPaint.measureText(wd.text)
            // 未唱底色
            canvas.drawText(wd.text, x, y, curPaint)
            val endMs = when {
                wd.endMs > wd.startMs -> wd.endMs
                i + 1 < words.size -> words[i + 1].startMs
                else -> line.endMs
            }
            val frac = karaokeFill(pos, wd.startMs, endMs)
            if (frac > 0f && width > 0f) {
                val save = canvas.save()
                // 按当前时间从左到右裁出已唱部分：字/词不是到点整块变色，而是平滑填满
                canvas.clipRect(x, clipTop, x + width * frac, clipBottom)
                canvas.drawText(wd.text, x, y, sungPaint)
                canvas.restoreToCount(save)
            }
            x += width
        }
    }
}
