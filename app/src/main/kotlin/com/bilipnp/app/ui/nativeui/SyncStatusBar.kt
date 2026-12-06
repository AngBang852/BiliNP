package com.bilipnp.app.ui.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.feature.entry.menu.MenuKit
import com.bilipnp.app.feature.roam.sync.SyncEngine
import com.bilipnp.app.feature.roam.sync.SyncPhase
import com.bilipnp.app.feature.roam.sync.kindLabel
import java.util.Locale

/**
 * **可展开的同步面板**（2026-12-05 重做）。
 *
 * 取代原来的「dock 上方状态条 + 独立 AlertDialog」两套 UI：
 *
 * ```
 * 收起态：● 拉取本地装扮库 62% · 2480/4000 · 1.8/s · 剩 12m
 *          ▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁▁
 * 展开态：拉取本地装扮库 · 62%
 *          ████████████░░░░░░
 *          完成 2480/4000 · 成功 2412 · 空壳 31 · 失败 4
 *          速度 1.8 条/秒 · 剩余约 12 分钟
 *          当前：#40834 偶像梦幻祭2-二周年庆
 *          [暂停] [停止] [取消并回滚] [收起]
 * ```
 *
 * - 点击状态条：展开/收起；
 * - 任务开始：由 [SyncPanel] 调 [expand] 自动展开；
 * - 任务结束：显示结果 8 秒后自动收起；
 * - 高度用 [ValueAnimator] 做 240ms 动画，风格/主题色每 800ms 重刷。
 */
internal class SyncStatusBar(ctx: Context) : LinearLayout(ctx) {

    private val handler = Handler(Looper.getMainLooper())

    // ---- 收起态 -------------------------------------------------------------

    private val label = NativeUi.text(ctx, "", 12f, NativeUi.Tone.MUTED).apply {
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private val miniBar = SyncProgressView(ctx).apply {
        barHeightDp = 3
    }

    private val collapsed = LinearLayout(ctx).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        addView(label, LayoutParams(-1, -2))
        addView(miniBar, LayoutParams(-1, dp(3)).apply { topMargin = dp(4) })
        setOnClickListener { toggle() }
    }

    // ---- 展开态 -------------------------------------------------------------

    private val title = NativeUi.text(ctx, "", 14f, NativeUi.Tone.MAIN, bold = true)
    private val bigBar = SyncProgressView(ctx).apply { barHeightDp = 8 }
    private val stats = NativeUi.text(ctx, "", 12f, NativeUi.Tone.MAIN)
    private val speed = NativeUi.text(ctx, "", 11f, NativeUi.Tone.MUTED)
    private val current = NativeUi.text(ctx, "", 11f, NativeUi.Tone.MUTED).apply {
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private val btnPause: TextView = actionButton("暂停") { }
    private val btnStop: TextView = actionButton("停止") { }
    private val btnCancel: TextView = actionButton("取消并回滚") { }
    private val btnCollapse: TextView = actionButton("收起") { collapse() }

    private val expanded = LinearLayout(ctx).apply {
        orientation = VERTICAL
        visibility = GONE
        addView(title)
        addView(bigBar, LayoutParams(-1, dp(8)).apply { topMargin = dp(8) })
        addView(stats, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addView(speed, LayoutParams(-1, -2).apply { topMargin = dp(3) })
        addView(current, LayoutParams(-1, -2).apply { topMargin = dp(3) })
        val row = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
            addView(btnPause, LayoutParams(-2, -2).apply { marginStart = dp(6) })
            addView(btnStop, LayoutParams(-2, -2).apply { marginStart = dp(6) })
            addView(btnCancel, LayoutParams(-2, -2).apply { marginStart = dp(6) })
            addView(btnCollapse, LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        addView(row)
    }

    private var expandedNow = false
    private var animating = false
    private var lastPhase: SyncPhase = SyncPhase.IDLE
    /** 收起态高度（展开时 collapsed 会 GONE，必须提前缓存）。 */
    private var collapsedHeightPx = 0

    private val tick = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 800L)
        }
    }

    init {
        orientation = VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = pillBackground()
        addView(collapsed, LayoutParams(-1, -2))
        addView(expanded, LayoutParams(-1, -2))
        visibility = GONE
        isClickable = true
        contentDescription = "拉取进度"
        setOnClickListener {
            android.util.Log.i("BiliNP", "syncbar: click expanded=$expandedNow")
            toggle()
        }
        collapsed.setOnClickListener {
            android.util.Log.i("BiliNP", "syncbar: collapsed click expanded=$expandedNow")
            toggle()
        }
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.action == android.view.MotionEvent.ACTION_UP) {
            android.util.Log.i("BiliNP", "syncbar: touch up expanded=$expandedNow")
            toggle()
            return true
        }
        return true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    // ---- 展开 / 收起 --------------------------------------------------------

    fun toggle() {
        if (expandedNow) collapse() else expand()
    }

    fun expand() {
        if (expandedNow || animating) return
        expandedNow = true
        visibility = VISIBLE
        if (collapsedHeightPx <= 0) {
            collapsedHeightPx = if (collapsed.height > 0) collapsed.height else dp(34)
        }
        // ★ 收起态和展开态是**互斥**的：同时显示会叠字、两条进度条重叠
        collapsed.visibility = GONE
        expanded.visibility = VISIBLE
        background = pillBackground()
        expanded.alpha = 0f
        post {
            if (!expandedNow) return@post
            val target = expandedHeight()
            animateHeight(layoutParams?.height ?: dp(42), target)
            expanded.animate().alpha(1f).setDuration(200L).start()
        }
    }

    fun collapse() {
        if (!expandedNow || animating) return
        expandedNow = false
        background = pillBackground()
        expanded.animate().alpha(0f).setDuration(140L).start()
        val target = if (collapsedHeightPx > 0) collapsedHeightPx else dp(34)
        animateHeight(layoutParams?.height ?: expandedHeight(), target) {
            if (!expandedNow) {
                expanded.visibility = GONE
                collapsed.visibility = VISIBLE
            }
        }
    }

    private fun expandedHeight(): Int {
        val width = (width - paddingLeft - paddingRight).coerceAtLeast(dp(240))
        expanded.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
        )
        return paddingTop + paddingBottom + expanded.measuredHeight + dp(2)
    }

    private fun animateHeight(from: Int, to: Int, end: (() -> Unit)? = null) {
        animating = true
        ValueAnimator.ofInt(from, to).apply {
            duration = 240L
            interpolator = android.view.animation.DecelerateInterpolator(1.5f)
            addUpdateListener { a ->
                val h = a.animatedValue as Int
                layoutParams?.let {
                    if (it.height != h) {
                        it.height = h
                        requestLayout()
                    }
                }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    animating = false
                    end?.invoke()
                }
            })
            start()
        }
    }

    // ---- 渲染 ---------------------------------------------------------------

    private fun render() {
        val s = SyncEngine.snapshot()
        // 阶段切换时给一次明确提示：完成/停止/失败不能「无预兆消失」
        if (s.phase != lastPhase) {
            if (s.phase.finished && s.phase != SyncPhase.CANCELLED) {
                val msg = when (s.phase) {
                    SyncPhase.DONE -> "拉取完成：新增 " + s.added + " · 更新 " + s.updated + " · 空壳 " + s.empty
                    SyncPhase.STOPPED -> "已停止：完成 " + s.done + "/" + s.total
                    SyncPhase.FAILED -> "拉取失败：" + s.message.ifBlank { "任务异常结束" }
                    else -> ""
                }
                if (msg.isNotBlank()) MenuKit.toast(context, msg)
            }
            lastPhase = s.phase
        }
        if (!s.active) {
            val at = SyncEngine.finishedAt()
            // 完成态：用户手动展开的面板保留 30 秒再自动收起；
            // 不能 2.5 秒就收 —— 用户点了状态条，面板一闪就没了，看起来像「没反应」。
            if (expandedNow && at > 0L && System.currentTimeMillis() - at > 30_000L) {
                collapse()
            }
            // 完成态只留 8 秒：够看到 Toast 和结果，又不长期占着 dock 上方
            val fresh = at > 0L && System.currentTimeMillis() - at < 8_000L
            if (!fresh || !s.phase.finished) {
                if (!expandedNow) visibility = GONE
                return
            }
            visibility = VISIBLE
            label.text = when (s.phase) {
                SyncPhase.DONE -> s.message.ifBlank {
                    "完成 · 新增 " + s.added + " · 更新 " + s.updated + " · 空壳 " + s.empty
                }
                SyncPhase.STOPPED -> "已停止 · 完成 " + s.done + "/" + s.total
                SyncPhase.FAILED -> "失败 · " + s.message.ifBlank { "任务异常结束" }
                SyncPhase.CANCELLED -> "已取消并回滚"
                else -> ""
            }
            label.setTextColor(if (s.phase == SyncPhase.FAILED) AMBER else UiTheme.textDim(context))
            miniBar.setProgress(
                s.percent,
                active = false,
                paused = false,
                done = s.phase == SyncPhase.DONE,
                indeterminate = false,
            )
            miniBar.progressTint = if (s.phase == SyncPhase.FAILED) AMBER else 0
            background = pillBackground()
            return
        }

        visibility = VISIBLE
        // 收起态
        val head = when {
            s.autoPaused -> "限速暂停"
            s.phase == SyncPhase.PAUSED -> "已暂停"
            s.indeterminate -> s.phase.label
            else -> "拉取" + kindLabel(s.kind)
        }
        val tail = when {
            s.autoPaused && s.autoResumeInSec > 0 -> " · " + s.autoResumeInSec + "s 后继续"
            s.indeterminate -> " · 已收 " + s.scanned
            s.etaSec > 0 && s.phase != SyncPhase.PAUSED -> " · 剩 " + etaText(s.etaSec)
            else -> ""
        }
        val rate = if (s.rate > 0.05) String.format(Locale.US, " · %.1f/s", s.rate) else ""
        label.text = head + (if (s.indeterminate) "" else " " + s.percent + "%") +
            " · " + s.done + "/" + s.total + rate + tail
        label.setTextColor(if (s.autoPaused) AMBER else UiTheme.textDim(context))
        miniBar.setProgress(
            s.percent,
            active = s.phase.busy,
            paused = s.phase == SyncPhase.PAUSED,
            done = s.phase == SyncPhase.DONE,
            indeterminate = s.indeterminate,
        )
        miniBar.progressTint = if (s.autoPaused || s.phase == SyncPhase.PAUSED) AMBER else 0

        // 展开态
        title.text = "拉取" + kindLabel(s.kind) + " · " + s.phase.label +
            (if (s.indeterminate) " · 已收 " + s.scanned else " · " + s.percent + "%")
        title.setTextColor(UiTheme.text(context))
        bigBar.setProgress(
            s.percent,
            active = s.phase.busy,
            paused = s.phase == SyncPhase.PAUSED,
            done = s.phase == SyncPhase.DONE,
            indeterminate = s.indeterminate,
        )
        bigBar.progressTint = if (s.autoPaused || s.phase == SyncPhase.PAUSED) AMBER else 0
        stats.text = "完成 " + s.done + " / " + s.total +
            " · 成功 " + s.ok + " · 空壳 " + s.empty + " · 失败 " + s.failed +
            (if (s.skipped > 0) " · 跳过 " + s.skipped else "") +
            (if (s.added + s.updated > 0) "\n新增 " + s.added + " · 更新 " + s.updated else "")
        stats.setTextColor(UiTheme.text(context))
        speed.text = buildString {
            if (s.rate > 0.05) append("速度 ").append(String.format(Locale.US, "%.1f", s.rate)).append(" 条/秒")
            if (s.etaSec > 0) {
                if (isNotEmpty()) append(" · ")
                append("剩余约 ").append(etaText(s.etaSec))
            }
            if (s.message.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(s.message)
            }
            if (s.autoPaused && s.pauseReason.isNotBlank()) {
                if (isNotEmpty()) append("\n")
                append(s.pauseReason)
            }
        }
        speed.setTextColor(if (s.autoPaused) AMBER else UiTheme.textDim(context))
        current.text = when {
            s.currentName.isNotBlank() -> "当前：#" + s.currentId + " " + s.currentName
            s.currentId > 0 -> "当前：#" + s.currentId
            else -> ""
        }
        current.setTextColor(UiTheme.textDim(context))
        btnPause.text = when {
            s.autoPaused -> "立即继续"
            s.phase == SyncPhase.PAUSED -> "继续"
            else -> "暂停"
        }
        btnPause.isEnabled = s.phase.busy || s.phase == SyncPhase.PAUSED
        btnStop.isEnabled = s.active
        btnCancel.isEnabled = s.active
        styleButtons()
        background = pillBackground()
    }

    // ---- 按钮 ---------------------------------------------------------------

    private fun actionButton(label: String, run: () -> Unit): TextView =
        NativeUi.text(context, label, 12f, NativeUi.Tone.MAIN).apply {
            setPadding(dp(10), dp(7), dp(10), dp(7))
            isClickable = true
            setOnClickListener { run() }
        }.also { b ->
            when (label) {
                "暂停" -> b.setOnClickListener { togglePause() }
                "停止" -> b.setOnClickListener {
                    SyncEngine.stop()
                    MenuKit.toast(context, "正在停止：已完成的会保留")
                }
                "取消并回滚" -> b.setOnClickListener { confirmCancel() }
            }
        }

    private fun styleButtons() {
        val primary = UiTheme.primary(context)
        val container = UiTheme.container(context)
        val text = UiTheme.text(context)
        for (b in listOf(btnPause, btnStop, btnCancel, btnCollapse)) {
            b.background = UiTheme.pill(context, container, 0)
            b.setTextColor(text)
        }
        btnCollapse.background = UiTheme.pill(context, primary, 0)
        btnCollapse.setTextColor(if (UiTheme.isDark(context)) Color.BLACK else Color.WHITE)
    }

    private fun togglePause() {
        val s = SyncEngine.snapshot()
        if (s.phase == SyncPhase.PAUSED) SyncEngine.resume() else SyncEngine.pause()
    }

    private fun confirmCancel() {
        val act = HostActivity.resolve(context) ?: return
        val dlg = SyncDialog(act)
        val col = dlg.content
        col.addView(NativeUi.text(act, "取消并回滚？", 16f, NativeUi.Tone.MAIN, bold = true))
        col.addView(
            NativeUi.text(act, "会丢弃本次已核验的结果，索引恢复到任务开始前。", 13f, NativeUi.Tone.MUTED)
                .apply { setPadding(0, dp(8), 0, 0) },
        )
        val row = LinearLayout(act).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        fun b(label: String, primary: Boolean, run: () -> Unit): TextView =
            NativeUi.text(act, label, 13f, NativeUi.Tone.MAIN, bold = primary).apply {
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = UiTheme.pill(
                    act,
                    if (primary) UiTheme.primary(act) else UiTheme.container(act),
                    0,
                )
                setTextColor(
                    if (primary) {
                        if (UiTheme.isDark(act)) Color.BLACK else Color.WHITE
                    } else {
                        UiTheme.text(act)
                    },
                )
                isClickable = true
                setOnClickListener { run() }
            }
        row.addView(b("继续拉取", false) { dlg.dismiss() }, LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        row.addView(b("回滚", true) { dlg.dismiss(); SyncEngine.cancel() })
        col.addView(row)
        dlg.show()
    }

    // ---- 工具 ---------------------------------------------------------------

    private fun pillBackground(): android.graphics.drawable.GradientDrawable {
        // 收起态是胶囊（圆角≈高度/2）；展开态用小圆角，否则两侧会变成大弧形、文字被挤
        val radius = if (expandedNow) dp(12).toFloat() else dp(21).toFloat()
        return android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(UiTheme.container(context))
            setStroke(dp(1), UiTheme.withAlpha(UiTheme.textDim(context), 0x22))
        }
    }

    private fun dp(v: Int): Int = NativeUi.px(context, v)

    private fun etaText(sec: Long): String {
        val s = sec.coerceAtLeast(0)
        return when {
            s < 60 -> s.toString() + "s"
            s < 3600 -> (s / 60).toString() + "m"
            else -> (s / 3600).toString() + "h" + ((s % 3600) / 60).toString() + "m"
        }
    }

    companion object {
        @Volatile private var attached: SyncStatusBar? = null

        fun attach(bar: SyncStatusBar) {
            attached = bar
        }

        fun detach(bar: SyncStatusBar) {
            if (attached === bar) attached = null
        }

        /** 任务开始时由 [SyncPanel] 调用：有状态条就自动展开。 */
        fun expandAttached(): Boolean {
            val bar = attached ?: return false
            bar.visibility = VISIBLE
            bar.expand()
            return true
        }

        fun collapseAttached() {
            attached?.collapse()
        }

        private const val AMBER = 0xFFFFB300.toInt()
    }
}
