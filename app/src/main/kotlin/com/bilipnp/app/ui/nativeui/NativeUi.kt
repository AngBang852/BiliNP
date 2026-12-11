package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 组件库，视觉规范逐条对应 Xmark-Tools（见 `docs/Xmark-Tools-UI界面详细报告.md` §7）。
 *
 * | 本项目 | Xmark 对应 | 关键数值 |
 * | --- | --- | --- |
 * | [card] | `.card` | 玻璃面 + 16px 内距 + 16px 圆角 + 16px 间距 |
 * | [header] | `.global-header` | 大标题 27 / 副标 12 / 上负边距 |
 * | [sectionTitle] | `.section-title` | 17px / 700 / `letter-spacing:-.3px` |
 * | [row] | `.sys-row` | 纵向两行 + 1px `rgba(0,0,0,.06)` 分隔 |
 * | [switchRow] | `.toggle` 42×24 | 选中 `--ok` 绿 + 滑块右移 18px |
 * | [button] | `.btn` | 10×12 内距 / 10px 圆角 / 18% 白底 + 内高光 |
 * | [chipButton] / `.touch-btn` | 4 列 grid | `.active` 绿底 + `0 0 8px` 绿光 |
 * | [note] | `.func-switch-desc` | 11px / `--tx3` / `line-height 1.5` |
 */
internal object NativeUi {
    enum class Tone { MAIN, MUTED, ACCENT, SUCCESS }

    private data class TextStyle(val size: Float, val tone: Tone, val bold: Boolean, val mono: Boolean)

    fun px(ctx: Context, value: Int) = UiTheme.dp(ctx, value.toFloat()).toInt()

    /**
     * 状态栏高度（px）。
     *
     * 2026-12-11：首页/功能/设置的标题栏要**盖住状态栏**（膜铺到屏幕最顶，状态栏透明），
     * 所以页面需要在测量阶段就知道状态栏高度。这里直接读系统 dimen，
     * 不依赖 `WindowInsets` 回调 —— 首帧就能算对，不需要为了 inset 重新构建页面
     * （之前为了传 inset 在 `geometry()` 里反复 `render()`，把底栏动效打断了）。
     */
    fun statusBarHeight(ctx: Context): Int {
        val res = ctx.resources
        val id = runCatching {
            res.getIdentifier("status_bar_height", "dimen", "android")
        }.getOrDefault(0)
        if (id > 0) {
            val h = runCatching { res.getDimensionPixelSize(id) }.getOrDefault(0)
            if (h > 0) return h
        }
        return px(ctx, 24)
    }
    /** Material settings list: 16dp margins on phones and a readable max width on tablets. */
    fun paneWidth(ctx: Context, totalPx: Int): Int = (totalPx - px(ctx,if(UiTheme.isMiuix(ctx)) 40 else 32)).coerceIn(1,px(ctx,600))
    private fun layoutGap(ctx: Context): Int = px(ctx,16)
    private val body = Typeface.create("sans-serif",Typeface.NORMAL)
    private val medium = Typeface.create("sans-serif-medium",Typeface.NORMAL)

    fun text(
        ctx: Context, label: String, size: Float = XmarkTheme.FS_SM, tone: Tone = Tone.MAIN,
        bold: Boolean = false, mono: Boolean = false,
    ): TextView = TextView(ctx).apply {
        text = label
        tag = TextStyle(size, tone, bold, mono)
        includeFontPadding = false
        // Xmark 正文 `line-height:1.5`；这里用 4dp 行距逼近
        setLineSpacing(px(ctx, 4).toFloat(), 1f)
        refreshText(this)
    }

    fun refreshText(view: View) {
        if (view is TextView) (view.tag as? TextStyle)?.let { s ->
            view.textSize = s.size * UiTheme.fontScale()
            view.typeface = when {
                s.mono -> UiTheme.monoTypeface()
                else -> if(s.bold) medium else body
            }
            view.setTextColor(when (s.tone) {
                Tone.MAIN -> UiTheme.text(view.context)
                Tone.MUTED -> UiTheme.textDim(view.context)
                Tone.ACCENT -> UiTheme.primary(view.context)
                Tone.SUCCESS -> XmarkTheme.ok(view.context)
            })
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) refreshText(view.getChildAt(i))
    }

    /** 页面骨架：Xmark `.container`（`max-width:420px; padding: 90px 16px 100px`）。 */
    /**
     * 页面骨架：`ScrollView` + 居中列。
     *
     * @param onPullRefresh 非空时换成 [PullScroll]：**滚到顶部再继续下拉**超过阈值就回调一次。
     *   2026-12-04 用户：「历史主题仓库的重新拉取列表改成下拉拉取」。
     */
    fun page(
        ctx: Context,
        bottomPadding: Int = 110,
        onPullRefresh: (() -> Unit)? = null,
    ): Pair<ScrollView, LinearLayout> {
        val scroll = (if (onPullRefresh != null) PullScroll(ctx, onPullRefresh) else ScrollView(ctx)).apply {
            isFillViewport = true; clipToPadding = false
            isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_ALWAYS
            tag = "bilinp.scroll"
        }
        val column = object : LinearLayout(ctx) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val available = MeasureSpec.getSize(widthMeasureSpec)
                val width = (paneWidth(ctx,available)+paddingLeft+paddingRight).coerceAtMost(available)
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(layoutGap(ctx), px(ctx, 12), layoutGap(ctx), px(ctx,bottomPadding))
        }
        scroll.addView(column, android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL))
        return scroll to column
    }

    /**
     * 页头：Xmark `.global-header` + `.main-title` + `.sub-title`。
     * 大标题 27px 强调色粗体，副标 12px 弱色（也就是那句格言的位置）。
     */
    fun header(ctx: Context, title: String, subtitle: String): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val mi = UiTheme.isMiuix(ctx)
        setPadding(px(ctx, if(mi) 8 else 4), px(ctx, if(mi) 22 else 10), px(ctx, 4), px(ctx, if(mi) 16 else 10))
        addView(text(ctx, title, if(mi) 34f else 30f, Tone.MAIN, mi))
        if (subtitle.isNotBlank()) addView(text(ctx, subtitle, 12f, Tone.MUTED).apply {
            setPadding(0, px(ctx, 6), 0, px(ctx, 2))
        })
    }

    /**
     * 玻璃卡：Xmark `.card` 的视觉 + 慢脚助手 App 的模糊结构。
     *
     * 返回的 [GlassSection] 自带三层（GPU 模糊壁纸副本 → 玻璃表面 → 内容），
     * 所以对调用方来说它就是一个普通 `LinearLayout`，`addView` 会自动进内容层。
     */
    fun cardGroup(ctx: Context, title: String? = null): GlassSection =
        GlassSection(ctx, XmarkTheme.R_MD, XmarkTheme.FILM_CARD).apply {
            content.setPadding(px(ctx, XmarkTheme.PAD_CARD), px(ctx, XmarkTheme.PAD_CARD),
                px(ctx, XmarkTheme.PAD_CARD), px(ctx, XmarkTheme.PAD_CARD))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = px(ctx, XmarkTheme.GAP_CARD) }
            if (title != null) {
                content.addView(text(ctx, title, XmarkTheme.FS_MD, Tone.MAIN, true).apply {
                    // Xmark `.section-title`：`letter-spacing:-.3px`
                    letterSpacing = -0.011f
                    setPadding(0, 0, 0, px(ctx, 12))
                })
            }
        }

    /** Standalone card: one HWUI drawable sampling the shared wallpaper; safe to add to any native page. */
    fun card(ctx: Context, title: String? = null): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { cornerRadius=UiTheme.dp(ctx,UiTheme.groupRadius(ctx));setColor(UiTheme.container(ctx)) }
        clipToOutline = true
        val pad = layoutGap(ctx)
        setPadding(pad,pad,pad,pad)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin=pad }
        if (title!=null) addView(text(ctx,title,XmarkTheme.FS_MD,Tone.MAIN,true).apply { setPadding(0,0,0,px(ctx,8)) })
    }


    /** Xmark `.sys-row` 的 1px 分隔线：`border-bottom:1px solid rgba(0,0,0,.06)`。 */
    fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(XmarkTheme.hairline(ctx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
            topMargin = px(ctx, 4); bottomMargin = px(ctx, 4)
        }
    }

    /**
     * 按钮：Xmark `.btn`
     * ```
     * padding:10px 12px; border-radius:10px;
     * background:rgba(255,255,255,.18);
     * box-shadow: inset 0 1px 0 rgba(255,255,255,.4), 0 0 0 .5px rgba(255,255,255,.28);
     * ```
     * 选中态用强调色的 12% 底 + 强调色文字（Xmark 用 `--ok` 绿表示"当前档位"）。
     */
    fun button(ctx: Context, label: String, selected: Boolean = false, action: () -> Unit): TextView =
        text(ctx, label, 13f, if (selected) Tone.ACCENT else Tone.MAIN, selected).apply {
            gravity = Gravity.CENTER
            minimumHeight = px(ctx, 40)
            setPadding(px(ctx, 12), px(ctx, 10), px(ctx, 12), px(ctx, 10))
            background = GradientDrawable().apply {
                cornerRadius = px(ctx, XmarkTheme.R_SM.toInt()).toFloat()
                if (selected) {
                    setColor(UiTheme.withAlpha(UiTheme.accent(), 32))
                } else {
                    setColor(if (UiTheme.isDark(ctx)) 0x2EFFFFFF else 0x2EFFFFFF.toInt())
                }
                // `0 0 0 .5px rgba(255,255,255,.28)` 外描边
                setStroke(1, UiTheme.withAlpha(Color.WHITE, if (selected) 90 else 71))
            }
            foreground = UiTheme.rowRipple(ctx)
            isClickable = true; isFocusable = true
            setOnClickListener {
                if (UiPrefs.motionOn()) {
                    animate().scaleX(0.94f).scaleY(0.94f).setDuration(90L).withEndAction {
                        animate().scaleX(1f).scaleY(1f).setDuration(180L)
                            .setInterpolator(XmarkTheme.SPRING_SM).start()
                    }.start()
                }
                action()
            }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Button"; info.isSelected = selected
                }
            }
        }


    fun row(ctx: Context) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
    }

    fun addEqual(parent: LinearLayout, view: View, gap: Int = 8) {
        parent.addView(view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (parent.childCount > 0) marginStart = px(parent.context, gap)
        })
    }

    /** Xmark `.func-switch-desc`：11px / `--tx3` / `line-height 1.5`。 */
    fun note(ctx: Context, label: String) = text(ctx, label, XmarkTheme.FS_XS, Tone.MUTED).apply {
        setPadding(px(ctx, 2), px(ctx, 10), px(ctx, 2), px(ctx, 2))
    }


    private fun runningLedPulse(v: View) {
        if (!UiPrefs.motionOn() || !v.isAttachedToWindow) return
        v.animate().alpha(1f).setDuration(600L).withEndAction {
            v.animate().alpha(0.45f).setDuration(600L).withEndAction { runningLedPulse(v) }.start()
        }.start()
    }

    /** Xmark `.toggle`：42×24 胶囊，选中 `--ok` 绿，滑块右移。 */
    fun switchView(ctx: Context, checked: Boolean, onChange: (Boolean) -> Unit): View =
        XmarkSwitch(ctx, checked, onChange)

    /**
     * 支持「下拉刷新」的 `ScrollView`（2026-12-04）。
     *
     * ## 为什么手写而不是用 SwipeRefreshLayout
     * 项目没引 `androidx.swiperefreshlayout`（离线构建加依赖要重新拉包），
     * 而且这里只需要「滚到顶再往下拉一段」这一个语义，自己判比引一整套刷新控件更轻。
     *
     * ## 判定
     * - `ACTION_DOWN` 时记录起点，只有 `scrollY == 0`（已经在顶部）才武装；
     * - `ACTION_MOVE` 里纵向位移超过 [thresholdDp] 且尚未触发 → 回调一次并置位，
     *   一次手势只触发一次（`fired`）；
     * - 抬手/取消清武装，下次重新计。
     *
     * 触发时给一次 `CLOCK_TICK` 触感 —— 页面重建（`refresh()`）会把列表刷掉，
     * 没有触感的话用户会觉得「下拉了但什么都没发生」。
     */
    private class PullScroll(
        ctx: Context,
        private val onRefresh: () -> Unit,
    ) : ScrollView(ctx) {
        private val thresholdDp = 72
        private var downY = 0f
        private var armed = false
        private var fired = false

        override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
            when (ev.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downY = ev.y
                    armed = scrollY == 0
                    fired = false
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (armed && !fired) {
                        val threshold = px(context, thresholdDp)
                        if (ev.y - downY > threshold) {
                            fired = true
                            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                            onRefresh()
                        }
                    }
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    armed = false
                }
            }
            return super.onTouchEvent(ev)
        }
    }
}
