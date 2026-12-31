package com.bilipnp.app.feature.sponsor

// size-ok: 单一域（921 控制行按钮组 + 提交菜单）的状态机，2026-12-31 按功能块从 SponsorUi 拆出，再拆会人为互引

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * 空降助手 · 播放器 921 控制行按钮 + 提交菜单（2026-12-31 按功能块拆分：从 SponsorUi 搬出，约 1180 行）。
 *
 * 三块：
 * - 「手动跳过」后备浮层按钮（showManualButton / showManualButtonOnMain / reposition921Manual / playerAreaRect）；
 * - 921 提交按钮组：插进播放器控制行（place921Controls）或 decor 浮层兜底（ensure921Overlay / ensureSubmitButton），
 *   按钮创建/接线/刷新（createIconButton / wireButtons / refreshGroupButtons）+ 一串只记一次的诊断日志；
 * - 提交菜单（openSubmitMenu / miniButton）。
 *
 * 宿主状态仍在 [SponsorUi]（currentHost / currentActivity / currentDecor / submitClickListener / main 等，
 * 已是 internal）；这里只读写它们。对外的 showManualButton / openSubmitMenu 由 SponsorUi 留薄委托。
 */
internal object SponsorControls {

    private const val BTN_INFO = "info"
    private const val BTN_UPLOAD = "upload"
    private const val BTN_DELETE = "delete"
    private const val BTN_CANCEL = "cancel"
    private const val BTN_START = "start"

    /** 底部控制栏的 id 名候选（退化路径用；主路径是「找字幕按钮取父容器」）。 */
    private val CONTROL_BAR_ID_HINTS = listOf(
        "player_controller", "video_controller", "player_controller_parent",
        "bottom_control", "control_bottom", "media_controller",
    )

    /** 类名兜底（宿主自定义控制栏 ViewGroup）。**必须足够窄**，否则会命中评论区。 */
    private val CONTROL_BAR_CLASS_HINTS = listOf(
        "PlayerControlBar", "PlayerControlLayout", "BottomControlBar", "MediaControlBar",
    )

    /** 921 控件组挂上控制栏后的「还原」动作（恢复被隐藏的宿主控件）。 */
    private var controls921: ViewGroup? = null
    private var restoreControls921: (() -> Unit)? = null

    // ---- 手动跳过后备按钮（2026-11-01）------------------------------------------
    //
    // 根因链：手动跳过的提示走宿主 `PlayerToast`
    // （`SponsorNotice.showAction`），而它需要先捕获到 `ToastService` 实例。
    // 那个捕获钩在某些路径下（比如从推荐流直接起播、`ToastService` 早已构造完）
    // 可能一次都没触发 ⇒ `showAction` 返回 false ⇒ **按钮完全不出现**。
    //
    // 这条后备路径不依赖任何宿主内部类：直接在播放器控制行里插一个自绘按钮，
    // 命中手动片段时显示，点一下就跳。两者并存不冲突（宿主提示优先，失败才用这个）。

    internal const val MANUAL_BTN_TAG = "bilipnp.sponsor.manual"
    internal const val GROUP_OVERLAY_TAG = "bilipnp.sponsor.group.overlay"

    /**
     * 同步「手动跳过」按钮的显隐。
     *
     * ★ 2026-11-01 改：
     * 第一版把按钮塞进播放器控制行，但控制行在**播放时会自动隐藏**，
     * 而且那时可能还没构建出来 ⇒ 按钮看不见。
     * ⇒ 改成**浮层**：直接挂到 `decorView`，**右下角**定位，与控制栏显隐无关。
     *   视频里弹一次「跳过」按钮，点了就跳，离开片段自动消失。
     */
    fun showManualButton(visible: Boolean, label: String = "", onClick: (() -> Unit)? = null) {
        // ★ 必须切主线程：`showManualButton` 由 500ms 轮询线程调用，
        //   直接 addView 会抛 `CalledFromWrongThreadException`（真机已踩）。
        val act = if (SponsorUi.currentHost) SponsorUi.currentActivity ?: return else SponsorUi.currentActivity ?: SponsorUi.currentActivityViaReflection() ?: return
        val show = Runnable {
            if (!SponsorUi.currentHost || (SponsorUi.currentActivity === act && SponsorUi.hasForegroundPlayer())) showManualButtonOnMain(act, visible, label, onClick)
        }
        if (android.os.Looper.myLooper() == SponsorUi.main.looper) show.run() else SponsorUi.main.post(show)
    }

    private val mainHandler get() = SponsorUi.main

    fun reposition921Manual(decor: ViewGroup) {
        val container = decor.findViewWithTag<FrameLayout>(MANUAL_BTN_TAG) ?: return
        val button = container.findViewWithTag<View>(MANUAL_BTN_TAG + ".btn") ?: return
        val player = SponsorUi.controlContainer(decor) ?: return
        if (player.width == 0 || player.height == 0) return
        val origin = IntArray(2); val location = IntArray(2)
        decor.getLocationOnScreen(origin); player.getLocationOnScreen(location)
        val lp = button.layoutParams as? FrameLayout.LayoutParams ?: return
        val bottom = (decor.height - (location[1] - origin[1] + player.height) + dp(decor, CONTROL_BAR_CLEARANCE_DP)).coerceAtLeast(dp(decor, 8))
        val right = (decor.width - (location[0] - origin[0] + player.width) + dp(decor, 36)).coerceAtLeast(dp(decor, 8))
        if (lp.bottomMargin != bottom || lp.rightMargin != right) {
            lp.bottomMargin = bottom; lp.rightMargin = right; button.layoutParams = lp
        }
    }

    /**
     * 「跳过」按钮离播放器底边的高度（dp）。
     *
     * B 站播放器控制栏（进度条 + 全屏/清晰度那一排）在屏幕上约 110px 高（≈40dp）。
     * 之前用 12dp ⇒ 按钮正好压在**全屏按钮**上；用 100dp 又抬得太高（离控制栏 245px）。
     * 实测后取 **44dp**（≈121px）：按钮底边刚好落在控制栏上沿之上、紧贴控制栏，
     * 既不挡任何按钮，也不会飘到画面中间。
     */
    private const val CONTROL_BAR_CLEARANCE_DP = 44


    /**
     * 播放器在屏幕上的实际区域（2026-11-02）。
     *
     * 为什么要它：竖屏半屏时播放器只占**上半部分**，用整屏 `Gravity.BOTTOM`
     * 会把按钮放到评论区去（真机截图证实 y=2680，而播放器只占上半屏）。
     *
     * 取法（按可靠性）：
     * 1. **`SurfaceView` / `TextureView` 的祖先** —— 视频画面本体，任何时刻都有尺寸；
     * 2. seek 条的祖先 —— 但控制栏**收起时 seek 条宽高为 0**，只在备选；
     * 3. 都拿不到返回 null，调用方退回整屏右下。
     */
    private fun playerAreaRect(decor: View): android.graphics.Rect? = runCatching {
        val views = ArrayList<View>(256)
        SponsorUi.collect(decor, views)

        // ① 视频画面本体（最可靠）
        val surface = views.firstOrNull { v ->
            v.width > 0 && v.height > 0 &&
                (v is android.view.SurfaceView || v is android.view.TextureView)
        }
        if (surface != null) {
            val loc = IntArray(2)
            surface.getLocationOnScreen(loc)
            return@runCatching android.graphics.Rect(
                loc[0], loc[1], loc[0] + surface.width, loc[1] + surface.height,
            )
        }

        // ② seek 条的祖先
        val bar = views.firstOrNull { SponsorPosition.isSeekView(it) && it.width > 0 } ?: return@runCatching null
        val barH = bar.height.coerceAtLeast(1)
        var p: View? = bar.parent as? View
        var best: View? = null
        var depth = 0
        while (p != null && depth++ < 8) {
            if (p is ViewGroup && p.height > barH * 3 && p.width > 0) best = p
            p = p.parent as? View
        }
        val v = best ?: return@runCatching null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }.getOrNull()

    private fun showManualButtonOnMain(
        act: Activity,
        visible: Boolean,
        label: String,
        onClick: (() -> Unit)?,
    ) {
        val decor = act.window?.decorView as? ViewGroup ?: return
        val existing = decor.findViewWithTag<View>(MANUAL_BTN_TAG)
        if (!visible) {
            if (existing != null) {
                runCatching { (existing.parent as? ViewGroup)?.removeView(existing) }
            }
            manualClick = null
            return
        }
        manualClick = onClick
        // 已存在就只更新文字（容器里那个红色按钮）
        val existingBtn = (existing as? android.widget.FrameLayout)
            ?.findViewWithTag<View>(MANUAL_BTN_TAG + ".btn") as? android.widget.TextView
        if (existingBtn != null) {
            existingBtn.text = "跳过 $label"
            existingBtn.setOnClickListener { manualClick?.invoke() }
            return
        }
        val density = act.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        // ★★ 2026-11-02 按浏览器插件样式重做（「样式不对，要和浏览器插件的样式一样，
        //   放在播放器右下角」）。
        //
        // ```
        // .sponsorSkipNoticeParent { position: absolute; bottom: 100px; right: 10px; }
        // .sponsorSkipButton {
        //     background-color: #ec1c1c;            // 红色
        //     border-radius: 28px;                  // 胶囊
        //     border: 1px solid #d31919;
        //     color: #ffffff; font-size: 14px;
        //     padding: 4px 15px;                    // 上下一行高
        //     margin-top: 5px; margin-right: 15px;
        // }
        // .sponsorSkipMessage { font-size: 14px; font-weight: bold; color: rgb(235,235,235); }
        // ```
        // ⇒ 现在：**右下角**、**红色胶囊**、**14sp 粗体白字**，与插件观感一致。
        val container = android.widget.FrameLayout(act).apply {
            tag = MANUAL_BTN_TAG
            isClickable = false
            isFocusable = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val btn = android.widget.TextView(act).apply {
            tag = MANUAL_BTN_TAG + ".btn"
            text = "跳过 $label"
            textSize = 14f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(android.graphics.Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(28).toFloat()
                setColor(0xFFEC1C1C.toInt())          // #ec1c1c
                setStroke(dp(1), 0xFFD31919.toInt())  // border #d31919
            }
            setPadding(dp(15), dp(5), dp(15), dp(5))
            elevation = dp(4).toFloat()
            setOnClickListener { manualClick?.invoke() }
        }
        //   之前用 `Gravity.BOTTOM|END` 定在**整屏**右下 ⇒ 竖屏下按钮跑到评论区里
        //   （截图实测 y=2680，而播放器只占上半屏）。
        //   ⇒ 改成**按播放器区域算坐标**：找到 seek 条的祖先（播放器容器），
        //     把按钮放在它的右下角、控制栏上方。
        val playerRect = playerAreaRect(decor)
        // ★★ 2026-11-02 坐标 bug 修复。
        //
        // 原来：`lp.bottomMargin = decor.height - playerRect.bottom` —— **混用了两套坐标系**。
        //   `playerAreaRect` 返回的是 `getLocationOnScreen` 的**屏幕坐标**（含状态栏），
        //   而 `decor.height` 是**decor 坐标**（不含状态栏）⇒ 差一个状态栏高度（125px），
        //   按钮被推到播放器底边之外（实测按钮屏幕 y=1018，播放器底边 y=935）。
        //
        // 现在：先把 playerRect 换算到 **decor 坐标**，再算 margin。
        val decorLoc = IntArray(2)
        decor.getLocationOnScreen(decorLoc)
        val lp = android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.END,
        )
        if (playerRect != null) {
            // 播放器底边在 decor 坐标系里的位置
            val playerBottomInDecor = playerRect.bottom - decorLoc[1]
            val playerRightInDecor = playerRect.right - decorLoc[0]
            //   `bottom: 100px` 把提示浮在控制栏**上方**，这里同理：
            //   抬到播放器底边往上 [CONTROL_BAR_CLEARANCE_DP]，避开整条控制栏。
            lp.bottomMargin = (decor.height - playerBottomInDecor + dp(CONTROL_BAR_CLEARANCE_DP))
                .coerceAtLeast(dp(8))
            //   之前右边距 = 播放器右边 + 12dp；全屏时播放器铺满屏幕，
            //   按钮贴到最右边缘显得太靠边。多留 24dp 让它往左挪一点。
            lp.rightMargin = (decor.width - playerRightInDecor + dp(36)).coerceAtLeast(dp(8))
        } else {
            lp.bottomMargin = dp(100)
            lp.rightMargin = dp(10)
        }
        container.addView(btn, lp)
        Logger.i(
            "sponsor",
            "manual button rect=$playerRect decorLoc=${decorLoc[0]},${decorLoc[1]} " +
                "decor=${decor.width}x${decor.height} bm=${lp.bottomMargin} rm=${lp.rightMargin}",
        )
        runCatching {
            decor.addView(container)
            if (SponsorUi.currentHost) reposition921Manual(decor)
            Logger.i("sponsor", "manual button overlaid via full-screen container")
        }.onFailure { Logger.w("sponsor", "manual button add failed: ${it.javaClass.simpleName}") }
    }

    /** 当前手动跳过按钮的点击回调。 */
    @Volatile
    internal var manualClick: (() -> Unit)? = null

    fun clear921Controls() {
        val old = controls921
        controls921 = null
        restoreControls921?.invoke()
        restoreControls921 = null
        (old?.parent as? ViewGroup)?.removeView(old)
    }

    /** Install once into the currently displayed Gemini layout; never pin a group to the player edge. */
    fun place921Controls(activity: Activity, root: ViewGroup, views: List<View>): Boolean {
        if (!SponsorFeature.submissionAllowed()) { clear921Controls(); return false }
        val full = views.firstOrNull { it.resourceName() == "bottom_end_widget_group" && it.isShown && it is LinearLayout } as? LinearLayout
        val subtitle = full?.let { row -> (0 until row.childCount).map(row::getChildAt).firstOrNull {
            it.javaClass.simpleName == "SubtitleAndAiWidget" || it.resourceName() == "bbplayer_fullscreen_edit_subtitle"
        } }
        val time = views.firstOrNull { it.resourceName() == "gemini_halfscreen_progress_text" && it.isShown && it.width > 0 }
        val expand = views.firstOrNull { it.resourceName() == "gemini_halfscreen_expand" && it.isShown && it.width > 0 }
        val half = time?.parent as? ViewGroup
        val design = if (full != null) full else half?.takeIf { expand?.parent === it && it !== root }
        if (design == null) {
            if (controls921?.isAttachedToWindow == false) clear921Controls()
            return false
        }
        if (controls921?.parent === design) { refreshGroupButtons(); return true }
        clear921Controls()
        val group = LinearLayout(activity).apply {
            id = View.generateViewId()
            tag = SponsorUi.GROUP_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnSize = dp(group, if (full == null) 40 else 44)
        for (key in BUTTON_ORDER) group.addView(createIconButton(activity, key, if (full == null) 20 else 22).apply {
            isFocusable = true
        }, LinearLayout.LayoutParams(btnSize, btnSize))
        wireButtons(activity, group)
        if (full != null) {
            val anchor = subtitle ?: (0 until full.childCount).map(full::getChildAt).firstOrNull {
                it.javaClass.simpleName.contains("Speed") || it.javaClass.simpleName == "saq2"
            }
            full.addView(group, anchor?.let(full::indexOfChild)?.coerceAtLeast(0) ?: 0, rowParams(full))
        } else {
            val clock = time ?: return false
            val edge = views.firstOrNull { it.resourceName() == "bbplayer_halfscreen_story" && it.parent === design && it.isShown && it.width > 0 }
                ?: expand ?: return false
            val original = clock.layoutParams ?: return false
            val type = original.javaClass
            if (!type.name.contains("ConstraintLayout")) return false
            val rightToLeft = type.getField("rightToLeft")
            val endToStart = type.getField("endToStart")
            val right = rightToLeft.getInt(original)
            val end = endToStart.getInt(original)
            val originalTarget = when {
                right > 0 -> right
                end > 0 -> end
                else -> edge.id
            }
            val layout = type.getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT) as ViewGroup.LayoutParams
            fun link(name: String, value: Int) = type.getField(name).setInt(layout, value)
            // ★ 9.24：`topToTop + bottomToBottom` 双约束下 group 高度按 wrap（140px）算，
            //   而 clock 在控制栏底部 ⇒ 140px 高的按钮组有 100 多像素被视频区裁掉，
            //   表现就是「插进去了但看不见」。改成只对齐 clock 的底边（向上展开）。
            link("bottomToBottom", clock.id)
            if (right > 0) link("rightToLeft", originalTarget)
            else if (end > 0) link("endToStart", originalTarget)
            else {
                // This variant lays out clock from the left. Only use the measured free slot.
                if (edge.left - clock.right < btnSize * 3) return false
                link("leftToRight", clock.id)
            }
            design.addView(group, layout)
            if (right > 0 || end > 0) {
                if (right > 0) rightToLeft.setInt(original, group.id) else endToStart.setInt(original, group.id)
                clock.layoutParams = original
                restoreControls921 = {
                    if (clock.layoutParams === original) {
                        if (rightToLeft.getInt(original) == group.id) rightToLeft.setInt(original, right)
                        if (endToStart.getInt(original) == group.id) endToStart.setInt(original, end)
                        clock.layoutParams = original
                    }
                }
            }
        }
        controls921 = group
        refreshGroupButtons()
        Logger.i("sponsor", "9.21 segment tools mounted mode=${if (full == null) "half" else "full"}")
        // 诊断（原生 Log，绕过 Logger 脱敏）：确认按钮组真的在屏内、宽高非 0。
        group.post {
            val r = android.graphics.Rect()
            val vis = group.getGlobalVisibleRect(r)
            Logger.d("ui", "submitGroup wh=" + group.width + "x" + group.height +
                    " vis=" + group.visibility + " visible=" + vis + " rect=" + r +
                    " parent=" + (group.parent as? android.view.View)?.javaClass?.simpleName +
                    " parentWh=" + (group.parent as? android.view.View)?.width + "x" +
                    (group.parent as? android.view.View)?.height +
                    " parentVis=" + (group.parent as? android.view.View)?.visibility,
            )
        }
        return true
    }

    /**
     * 空降按钮组的 **decor 浮层兜底版**（只在容器版插不进去时使用）。
     *
     * 容器版（[place921Controls]）贴在宿主自己的控制栏里，位置才是对的，优先使用。
     * 当页面找不到可用的容器（例如 `control_container` / `bottom_end_widget_group` /
     * 半屏进度条都不可用）时，才退回浮层：挂到 decor 上，按**可见的 seek 条**定位，
     * 压在视频上方；seek 条不在（控制栏收起）时整组隐藏，与宿主行为一致。
     */
    internal val idDiag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 一次性取证：遍历 decor，把所有带 id 的 View 打出来（定位 9.24 的播放器控制栏结构）。 */
    fun dumpIds(root: View) {
        var n = 0
        fun walk(v: View, d: Int) {
            if (n >= 120 || d > 25) return
            val name = runCatching { if (v.id == View.NO_ID) "" else v.resources.getResourceEntryName(v.id) }
                .getOrDefault("")
            if (name.isNotEmpty()) {
                n++
                Logger.d("ui", "id " + name + " cls=" + v.javaClass.simpleName + " vis=" + v.visibility +
                        " wh=" + v.width + "x" + v.height + " shown=" + v.isShown + " depth=" + d,
                )
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
        }
        walk(root, 0)
    }

    internal val hostDiag = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 一次性取证：把播放页里与进度条/控制栏相关的 View 打出来（id 名/类名/大小/可见性/alpha）。 */
    fun dumpPlayerTree(views: List<View>) {
        runCatching {
            for (v in views) {
                val name = v.resourceName().orEmpty()
                if (name.isEmpty()) continue
                if (name.contains("seek") || name.contains("progress") || name.contains("control") ||
                    name.contains("widget_group") || name.contains("expand") || name.contains("player")
                ) {
                    Logger.d("ui", "view " + name + " cls=" + v.javaClass.simpleName + " vis=" + v.visibility +
                            " wh=" + v.width + "x" + v.height + " shown=" + v.isShown +
                            " alpha=" + v.alpha + " parent=" + (v.parent as? View)?.javaClass?.simpleName,
                    )
                }
            }
        }
    }

    fun ensure921Overlay(activity: Activity, decor: ViewGroup, views: List<View>): Boolean {
        val existing = decor.findViewWithTag<LinearLayout>(GROUP_OVERLAY_TAG)
        val seek = views.firstOrNull { SponsorPosition.isSeekView(it) && it.isShown && it.width > 0 }
        if (!SponsorFeature.submissionAllowed() || seek == null) {
            existing?.let { runCatching { decor.removeView(it) } }
            return false
        }
        val group = existing ?: LinearLayout(activity).apply {
            tag = GROUP_OVERLAY_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            for (id in BUTTON_ORDER) addView(createIconButton(activity, id), buttonParams(activity))
            decor.addView(this, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = Gravity.TOP or Gravity.END })
            wireButtons(activity, this)
        }
        // 状态同步（upload/delete/cancel 只在有待提交片段时出现）
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_UPLOAD")?.visibility =
            if (SegmentDraft.showUpload()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_DELETE")?.visibility =
            if (SegmentDraft.showDelete()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_CANCEL")?.visibility =
            if (SegmentDraft.showCancel()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_START")?.let { v ->
            val marking = SegmentDraft.isMarking()
            (v as? SponsorIconView)?.setRole(
                if (marking) SponsorIconView.ROLE_STOP else SponsorIconView.ROLE_START,
            )
            v.contentDescription = if (marking) "结束标记" else "开始标记"
        }
        // 贴到 seek 条上方、右对齐（与宿主控制栏同一视觉层级）
        val loc = IntArray(2)
        val origin = IntArray(2)
        decor.getLocationOnScreen(origin)
        seek.getLocationOnScreen(loc)
        val density = decor.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()
        val lp = group.layoutParams as FrameLayout.LayoutParams
        val right = (decor.width - (loc[0] - origin[0] + seek.width) + dp(4)).coerceAtLeast(dp(4))
        val top = (loc[1] - origin[1] - group.height - dp(6)).coerceAtLeast(dp(4))
        if (lp.rightMargin != right || lp.topMargin != top) {
            lp.rightMargin = right
            lp.topMargin = top
            group.layoutParams = lp
        }
        if (group.visibility != View.VISIBLE) group.visibility = View.VISIBLE
        return true
    }

    fun ensureSubmitButton(activity: Activity, views: List<View>) {
        val decor = activity.window?.decorView as? ViewGroup ?: return
        if (decor.findViewWithTag<ViewGroup>(SponsorUi.GROUP_TAG) != null) {
            refreshGroupButtons()
            return
        }
        val anchor = findSubtitleButton(views)
        val bar = anchor?.parent as? ViewGroup ?: findGeminiRow(views) ?: findControlRow(views)
        // ★★ 9.20.0：Gemini 半屏播放器的控制栏**默认就是 GONE**（自动隐藏，点一下视频才出来）。
        //   旧逻辑「等可见再插」在这里等于永远不插 —— 这就是 9.20 上图标一直不出现的根因。
        //   ⇒ 改成**挂到容器上就算成功**：容器 GONE 时插进去的按钮跟着容器一起显示，
        //     这正是宿主自己的行为（字幕/倍速那些按钮也一样在 GONE 容器里）。
        if (bar != null) logBarChainOnce(bar)
        if (bar == null) {
            // ★ 2026-11-02：浮层版按钮组兜底已删除。
            //   原设计就是挂在**字幕按钮旁边**，控制栏没出来时本来就不该显示，
            //   这是与宿主一致的正常行为，不是 bug。
            // 只在视图树「已经长起来」时才打诊断，否则早期那几次空树会把日志刷满
            if (views.size >= FULL_TREE_THRESHOLD) {
                Logger.d("sponsor", "sponsor buttons skipped: no subtitle button / control row (n=${views.size})")
                logScanOnce(views)
            } else {
                Logger.d("sponsor", "sponsor buttons waiting: tree small (n=${views.size})")
            }
            return
        }
        val group = LinearLayout(activity).apply {
            tag = SponsorUi.GROUP_TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (id in BUTTON_ORDER) {
            group.addView(createIconButton(activity, id), buttonParams(activity))
        }
        insertBefore(bar, anchor, group)
        wireButtons(activity, group)
        refreshGroupButtons()
        Logger.d("sponsor", "sponsor buttons attached near=${anchor?.resourceName()} parent=${bar.javaClass.name}")
        logRowOnce(bar)
        // 布局完成后回读实际尺寸 —— 「插进去了但看不见」最常见的原因就是宽高被算成 0、
        // 或者父容器把它裁掉了。**用 getGlobalVisibleRect 量绝对坐标**，
        // 这比截图可靠：能直接判断「在不在屏幕内、可见面积是多少」。
        group.post {
            val kids = StringBuilder()
            for (i in 0 until group.childCount) {
                val k = group.getChildAt(i)
                val kr = android.graphics.Rect()
                val kv = k.getGlobalVisibleRect(kr)
                kids.append("\n    [").append(i).append("] wh=").append(k.width).append('x').append(k.height)
                    .append(" vis=").append(k.visibility).append(" rect=$kv $kr")
            }
            val r = android.graphics.Rect()
            val visible = group.getGlobalVisibleRect(r)
            val screenW = group.resources.displayMetrics.widthPixels
            val screenH = group.resources.displayMetrics.heightPixels
            Logger.i(
                "sponsor",
                "group wh=${group.width}x${group.height} vis=${group.visibility} " +
                    "visibleRect=$visible $r screen=${screenW}x$screenH " +
                    "parentWh=${(group.parent as? View)?.width}x${(group.parent as? View)?.height} " +
                    "parentVis=${(group.parent as? View)?.visibility} kids=$kids",
            )
        }
    }

    /** 只打一次的诊断：把那一排的子 View 的 id 名/文案/类名记下来（真机排查用）。 */
    private var rowLogged = false

    private fun logRowOnce(bar: ViewGroup) {
        if (rowLogged) return
        rowLogged = true
        val sb = StringBuilder("row children(${bar.childCount}):")
        for (i in 0 until bar.childCount) {
            val c = bar.getChildAt(i) ?: continue
            sb.append("\n  [$i] id=${c.resourceName()} text=${textOf(c).orEmpty()} cls=${c.javaClass.simpleName}")
        }
        Logger.i("sponsor", sb.toString())
    }

    /** 只打一次：把 bar 往上的**祖先链**打出来（9.20 排查用）。 */
    private var chainLogged = false

    private fun logBarChainOnce(bar: ViewGroup) {
        if (chainLogged) return
        chainLogged = true
        val sb = StringBuilder("bar chain:")
        var p: View? = bar
        var depth = 0
        while (p != null && depth < 9) {
            sb.append("\n  ").append(depth).append(". id=").append(p.resourceName())
                .append(" cls=").append(p.javaClass.simpleName)
                .append(" vis=").append(p.visibility)
                .append(" ").append(p.width).append('x').append(p.height)
                .append(" children=").append((p as? ViewGroup)?.childCount ?: -1)
            p = p.parent as? View
            depth++
        }
        Logger.i("sponsor", sb.toString())
        // 同一层里 bar 的兄弟（用来判断「可见的那一排」是不是另一个容器）
        val parent = bar.parent as? ViewGroup
        if (parent != null) {
            val sib = StringBuilder("bar siblings(${parent.childCount}):")
            for (i in 0 until parent.childCount) {
                val c = parent.getChildAt(i) ?: continue
                sib.append("\n  [").append(i).append("] id=").append(c.resourceName())
                    .append(" cls=").append(c.javaClass.simpleName)
                    .append(" vis=").append(c.visibility)
                    .append(" ").append(c.width).append('x').append(c.height)
            }
            Logger.i("sponsor", sib.toString())
        }
    }

    /**
     * 只打一次的**全树扫描**诊断（2026-11-01）：
     * 把 decorView 里所有 `bbplayer` / `player` / `subtitle` 相关的 id 名记下来，
     * 用于确认真机上那些按钮到底叫什么、在不在当前视图树里。
     */
    private var scanLogged = false

    private fun logScanOnce(views: List<View>) {
        if (scanLogged) return
        scanLogged = true
        // 全量 dump：所有**有 id** 的 View + 所有可点的短文本控件。
        // 这是唯一能确定「真机上控制栏那一排到底叫什么」的手段。
        val ids = views.mapNotNull { v ->
            val n = v.resourceName()
            if (n.isEmpty()) return@mapNotNull null
            "$n|${v.javaClass.simpleName}|${textOf(v).orEmpty()}"
        }.distinct()
        val clickable = views.filter { it.isClickable }
            .map { "${it.resourceName().ifEmpty { "-" }}|${it.javaClass.simpleName}|${textOf(it).orEmpty()}" }
            .distinct()
        Logger.i(
            "sponsor",
            "scan total=${views.size} ids=${ids.size} clickable=${clickable.size}\n" +
                "== ids ==\n" + ids.joinToString("\n") +
                "\n== clickable ==\n" + clickable.joinToString("\n"),
        )
    }

    /**
     * 找字幕按钮 —— 以及**它所在的那一排**。
     *
     * ★ 给出了真机那一排按钮的完整清单：
     * ```
     * 暂停/播放 · 下一集 · 弹幕开启/关闭 · 弹幕设置 · 输入框 · 字幕 · 选集 · 倍速 · 清晰度
     * ```
     * 与宿主 APK 资源表里 `bbplayer_fullscreen_edit_*` 系列一一对应：
     *
     * | 按钮 | id |
     * |---|---|
     * | 弹幕开启/关闭 | `bbplayer_fullscreen_edit_danmuku_switch` |
     * | 弹幕设置 | `bbplayer_fullscreen_edit_danmuku_setting` |
     * | 输入框 | `bbplayer_fullscreen_edit_danmaku` |
     * | **字幕** | **`bbplayer_fullscreen_edit_subtitle`** |
     * | 选集 | `bbplayer_fullscreen_edit_pages` |
     * | 倍速 | `bbplayer_fullscreen_edit_speed` |
     * | 清晰度 | `bbplayer_fullscreen_edit_quality` |
     *
     * ⇒ **不再靠文案猜**：只要找到任意一个 `bbplayer_fullscreen_edit_*`，它的 `parent`
     *   就是那一排；再在那排里找 `edit_subtitle` 当插入锚点。
     *   这条路径同时给 `_quality` / `_speed` 等作退化锚点 —— 任何一个存在就能定位。
     */
    /**
     * 找字幕按钮 —— 用**类名**，这是真机日志实测出来的唯一可靠锚点。
     *
     * ★★ 2026-11-01 真机 View 树实测（`row children(7)` 全量 dump）：
     * ```
     * [0] LinearLayout                     ← 本模块插入的按钮组
     * [1] 字幕      PlayerSubtitleWidget    ← 字幕按钮：**没有 id**，类名未混淆
     * [2] 选集      VideoListSelectorWidget  (id=bbplayer_fullscreen_listselector)
     * [3] 进度回溯  InteractHistoriesWidget
     * [4] 倍速      PlayerSpeedWidget        (id=bbplayer_fullscreen_playbackrate)
     * [5] 大会员    AudioControlWidget
     * [6] 4K        PlayerQualitySwitchWidget (id=bbplayer_fullscreen_switchquality)
     * ```
     *
     * 结论：**字幕按钮没有 android:id**（`resourceName()` 为空），所以按 id 名匹配永远不会命中；
     * 但它的**类名 `PlayerSubtitleWidget` 没有被混淆** —— 这才是稳定的锚点。
     * 同理 `PlayerSpeedWidget` / `PlayerQualitySwitchWidget` 也可作退化锚点。
     */
    private fun findSubtitleButton(views: List<View>): View? {
        //
        // 日志铁证：
        // ```
        // sponsor buttons attached near=senior_comment_subtitle
        //   parent=tv.danmaku.bili.widget.ForegroundConstraintLayout
        // ```
        // `senior_comment_subtitle` 是**评论区的字幕筛选控件**，不是播放器字幕按钮！
        // 它命中的是「③ 文案 = 字幕」这条兜底（评论区有「字幕」字样）。
        //
        // 而且 `playerAreaRect` 当时返回 null，`insidePlayer` 就 `return true`
        // 放行了一切 —— 区域校验等于没做。
        //
        // ⇒ 三重收紧：
        // 1. **区域校验 fail-closed**：拿不到播放器区域就**不认**（宁可不挂，也不挂错地方）；
        // 2. **显式黑名单**：id 名含 comment / senior_comment / reply 的一律排除；
        // 3. 文案兜底只在「区域确认 + 非评论区」时才用。
        val player = SponsorUi.currentDecor?.let { playerAreaRect(it) } ?: return null
        fun insidePlayer(v: View): Boolean {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val cy = loc[1] + v.height / 2
            return cy in player.top..player.bottom
        }
        fun inCommentArea(v: View): Boolean {
            val id = v.resourceName().lowercase()
            if (id.contains("comment") || id.contains("reply") || id.contains("danmaku_filter")) {
                return true
            }
            // 祖先也查一层（评论区的容器 id 常常带 comment）
            var p: android.view.ViewParent? = v.parent
            var depth = 0
            while (p is View && depth++ < 4) {
                val pid = p.resourceName().lowercase()
                if (pid.contains("comment") || pid.contains("reply")) return true
                // ★ 必须显式转型：`p` 同时是 View 和 ViewParent，
                //   直接写 `p.parent` 会 Overload resolution ambiguity（编译期实证）。
                p = (p as View).parent
            }
            return false
        }
        fun usable(v: View): Boolean = insidePlayer(v) && !inCommentArea(v)

        // ① 类名（真机实测最可靠）
        views.firstOrNull { v ->
            usable(v) && SUBTITLE_CLASS_HINTS.any {
                v.javaClass.simpleName.contains(it, ignoreCase = true)
            }
        }?.let { return it }
        // ② id 名（备用；有些版本可能有 id）
        views.firstOrNull { v ->
            usable(v) && v.resourceName().contains(EDIT_ROW_PREFIX + "subtitle", ignoreCase = true)
        }?.let { return it }
        // ③ 文案（最后兜底）：必须区域确认 + 非评论区 + 有尺寸
        views.firstOrNull { v ->
            usable(v) && textOf(v) == SUBTITLE_TEXT && v.width > 0 && v.height > 0
        }?.let { return it }
        return null
    }

    /**
     * 字幕按钮的**类名**（真机实测未混淆）。
     *
     * `PlayerSubtitleWidget` 是底部控制栏里的字幕按钮本体；
     * 其余几个是同排的兄弟（字幕找不到时用它们定位「那一排」）。
     */
    private val SUBTITLE_CLASS_HINTS = listOf("PlayerSubtitleWidget", "SubtitleWidget")

    /** 同排兄弟的类名（只要命中任一，其 parent 就是那一排）。 */
    private val SIBLING_CLASS_HINTS = listOf(
        "PlayerSubtitleWidget", "PlayerSpeedWidget", "PlayerQualitySwitchWidget",
        "VideoListSelectorWidget", "InteractHistoriesWidget",
        // ★ 9.20.0 Gemini 控制栏（Theseus 重写）
        "PlayerPlayPauseWidget", "PlayerProgressTextWidget", "GeminiPlayerFullscreenWidget",
        "GeminiWatchpointTextWidget", "GeminiPlayerFullStoryWidget",
    )

    /**
     * 找那一排按钮的容器。
     *
     * 真机实测：那一排是字幕/选集/倍速/清晰度等 `*Widget` 的共同父容器。
     * 只要命中**任意一个**兄弟（按类名），它的 parent 就是那一排。
     */
    /**
     * ★ 9.20.0：Gemini 播放器（全新 Theseus/Gemini 控制栏）。
     *
     * 9.20 竖屏半屏播放器**没有字幕按钮**，旧 `bbplayer_fullscreen_edit_*` 那一排
     * 在视图树里已经不存在（资源 id 还在，但控件没实例化）。
     * 真机 scan 实测控制栏里的稳定容器是：
     * ```
     * control_container|ControlContainer
     *   right_bottom_widget_group|LinearLayout   ← 右下角按钮组
     * ```
     * 返回 `right_bottom_widget_group` 作为按钮组的挂载点；找不到再退 `control_container`。
     */
    private fun findGeminiRow(views: List<View>): ViewGroup? {
        // ⓪ ★ 9.20.0：真正可见的底部控制栏 = `gemini_halfscreen_seekbar` 的**可见祖先**。
        //   旧 ① 拿 `gemini_halfscreen_play` 的父级，实测那是一个 GONE 0x0 的
        //   ConstraintLayout（全屏专用布局），插进去永远量不到宽高。
        views.firstOrNull { it.resourceName() == "gemini_halfscreen_seekbar" }?.let { sb ->
            var p: View? = sb
            var depth = 0
            while (p != null && depth < 5) {
                val vg = p as? ViewGroup
                if (vg != null && vg !== sb && vg.width > 0 && vg.height > 0 &&
                    vg.visibility == View.VISIBLE
                ) {
                    return vg
                }
                p = p.parent as? View
                depth++
            }
        }
        // ① 半屏播放键 `gemini_halfscreen_play` 的父容器 = 底部控制栏那一排（实测可见）
        views.firstOrNull { it.resourceName() == "gemini_halfscreen_play" }
            ?.let { v -> (v.parent as? ViewGroup)?.let { return it } }
        // ② 右下角按钮组
        views.firstOrNull { it.resourceName() == "right_bottom_widget_group" }
            ?.let { v -> (v as? ViewGroup)?.let { if (it.width > 0 && it.height > 0) return it } }
        // ③ 控制容器兜底
        views.firstOrNull { it.resourceName() == "control_container" }
            ?.let { v -> (v as? ViewGroup)?.let { if (it.width > 0 && it.height > 0) return it } }
        return null
    }

    private fun findControlRow(views: List<View>): ViewGroup? {
        // ★ 2026-11-02：同样要限制在播放器区域内（否则评论区里的
        //   `*Widget` 也会被当成控制栏那一排）。
        val player = SponsorUi.currentDecor?.let { playerAreaRect(it) } ?: return null
        fun insidePlayer(v: View): Boolean {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val cy = loc[1] + v.height / 2
            return cy in player.top..player.bottom
        }
        views.firstOrNull { v ->
            v.parent is ViewGroup &&
                insidePlayer(v) &&
                SIBLING_CLASS_HINTS.any { v.javaClass.simpleName.contains(it, ignoreCase = true) }
        }?.let { return it.parent as ViewGroup }
        return findControlBar(views)
    }

    /** 自身或**直接子** View 的文本（取第一个非空的短文本）。 */
    private fun textOf(v: View): String? {
        if (v is TextView) {
            val t = v.text?.toString()?.trim().orEmpty()
            if (t.isNotEmpty() && t.length <= 4) return t
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c is TextView && c.visibility == View.VISIBLE) {
                    val t = c.text?.toString()?.trim().orEmpty()
                    if (t.isNotEmpty() && t.length <= 4) return t
                }
            }
        }
        return null
    }

    /** 字幕按钮的文案。 */
    private const val SUBTITLE_TEXT = "字幕"

    /** 那一排按钮的 id 名前缀（实查自宿主 APK 资源表）。 */
    private const val EDIT_ROW_PREFIX = "bbplayer_fullscreen_edit_"

    /**
     * 「视图树已经长起来」的阈值。
     *
     * 真机实测：视频页刚 onResume 时 decorView 只有 **64** 个 View（连标题都没挂上），
     * 这时候扫不到任何 `bbplayer_*` 是正常的。等树大到这个量级再判定「真的没有」，
     * 避免把「还没加载完」误报成「找不到控制栏」。
     */
    private const val FULL_TREE_THRESHOLD = 150

    /** 按 id 名/类名找底部控制栏（字幕按钮找不到时的退化路径）。 */
    /**
     * 找那一排按钮的容器。
     *
     *
     * 根因：类名兜底 `CONTROL_BAR_CLASS_HINTS` 里的 `ControlPanel` 太宽 ——
     * 评论区/推荐卡里也有名字含 `Control` 的容器，`firstOrNull` 恰好先命中它，
     * 图标就被插到评论区的「热门评论」下面去了。
     *
     * ⇒ 现在**必须落在播放器区域内**（用 [playerAreaRect] 判定），
     *   评论区在播放器下方，自然被排除。
     */
    private fun findControlBar(views: List<View>): ViewGroup? {
        // ★ 2026-11-02：**fail-closed** —— 拿不到播放器区域就返回 null，
        //   不再「不限制」（那样会把图标挂到评论区）。
        val player = SponsorUi.currentDecor?.let { playerAreaRect(it) } ?: return null
        fun insidePlayer(v: View): Boolean {
            val loc = IntArray(2)
            v.getLocationOnScreen(loc)
            val cy = loc[1] + v.height / 2
            return cy in player.top..player.bottom
        }
        views.firstOrNull { v ->
            v is ViewGroup &&
                CONTROL_BAR_ID_HINTS.any { v.resourceName().contains(it, ignoreCase = true) } &&
                insidePlayer(v)
        }?.let { return it as ViewGroup }
        return views.firstOrNull { v ->
            v is ViewGroup &&
                CONTROL_BAR_CLASS_HINTS.any { v.javaClass.name.contains(it, ignoreCase = true) } &&
                insidePlayer(v)
        } as? ViewGroup
    }

    private fun insertBefore(bar: ViewGroup, anchor: View?, group: View) {
        val idx = if (anchor != null) bar.indexOfChild(anchor) else -1
        if (idx >= 0) bar.addView(group, idx, rowParams(bar)) else bar.addView(group, 0, rowParams(bar))
        // ★ 9.20.0：Gemini 控制栏是 **ConstraintLayout**。`addView(..., ViewGroup.LayoutParams)`
        //   会被它换成「没有任何约束」的 LayoutParams ⇒ 子 View 落到 (0,0) 并和别的按钮叠在一起。
        //   这里用反射把三条约束补上（竖向居中、贴右），不引 constraintlayout 依赖。
        constrainEndCenter(group, bar)
        // ★★ 2026-11-01 真机实测：插进去后 `group wh=0x0 visibleRect=false` ——
        //   插入时机在宿主本次 layout **之后**，没人再触发测量，于是宽高永远是 0（看不见）。
        //   ⇒ 必须**主动**发起一次 layout。三层一起 requestLayout 最稳：
        //   自己、父容器、以及祖先（宿主的控制栏可能是被包在两层 ViewGroup 里）。
        group.requestLayout()
        bar.requestLayout()
        (bar.parent as? View)?.requestLayout()
    }

    /**
     * 给 [child] 补上 ConstraintLayout 的默认约束（竖向居中 + 贴右）。
     *
     * 不走编译期依赖：宿主的 ConstraintLayout 是 `androidx.constraintlayout`，
     * 本模块不引它，直接用反射写 `topToTop / bottomToBottom / endToEnd = PARENT_ID(0)`。
     * 其它类型容器（LinearLayout/FrameLayout）原样跳过 —— 它们的 params 已经带 gravity。
     */
    private fun constrainEndCenter(child: View, bar: ViewGroup) {
        val lp = child.layoutParams ?: return
        if (!lp.javaClass.name.contains("ConstraintLayout", ignoreCase = true)) return
        runCatching {
            val gap = (4 * bar.resources.displayMetrics.density).toInt()
            fun setInt(name: String, value: Int) {
                runCatching { lp.javaClass.getField(name).setInt(lp, value) }
            }
            // PARENT_ID == 0
            setInt("topToTop", 0)
            setInt("bottomToBottom", 0)
            setInt("endToEnd", 0)
            setInt("marginEnd", gap)
            child.layoutParams = lp
        }.onFailure { Logger.w("sponsor", "constrain failed: ${it.javaClass.simpleName}") }
    }

    /**
     * 给按钮组用的 LayoutParams —— **按父容器的类型生成**。
     *
     * 直接 `addView(v, index)` 会走 `generateDefaultLayoutParams()`，
     * 部分宿主容器（尤其 ConstraintLayout / 自定义 Layout）会返回 null 导致宽高 0。
     * 这里显式按类型构造，并用 `WRAP_CONTENT` 让三个数字按内容算。
     */
    private fun rowParams(bar: ViewGroup): ViewGroup.LayoutParams {
        val w = ViewGroup.LayoutParams.WRAP_CONTENT
        val h = ViewGroup.LayoutParams.WRAP_CONTENT
        // 组整体左右各留 4dp：左边界不贴前一个按钮，右边界与「字幕」之间也留一点
        val gap = (4 * bar.resources.displayMetrics.density).toInt()
        return when (bar) {
            is LinearLayout -> LinearLayout.LayoutParams(w, h).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = gap
                marginEnd = gap
            }
            is FrameLayout -> FrameLayout.LayoutParams(w, h).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = gap
                marginEnd = gap
            }
            else -> {
                // 其它容器（ConstraintLayout / RelativeLayout / 自定义）：
                // generateDefaultLayoutParams 是 protected，只能退到 WRAP_CONTENT。
                // 这类容器不认 WRAP_CONTENT 时仍可能算出 0 —— 那就靠 requestLayout 补救。
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    /**
     * 按钮的固定顺序。
     *
     * 原来第一个是 **info（打开片段面板）** —— 整个去掉：
     * 那个面板里的功能（看片段列表、点赞点踩）在手机上没有用，
     * 而**提交**已经由 upload 按钮的对话框承担，不需要第二个入口。
     *
     * ⇒ 现在只剩 4 个：上传 → 删除 → 取消 → 开始/结束。
     */
    private val BUTTON_ORDER = listOf(BTN_UPLOAD, BTN_DELETE, BTN_CANCEL, BTN_START)

    /**
     * 按钮之间的间距。
     *
     * 宿主自己的 `player_controller_item_spacing` 是 1dp（资源表实查 `d=0x00000001`），
     * 那是因为它的按钮自带大内边距；我们自绘的图标没有内边距，1dp 会挤在一起。
     * ⇒ 每个图标左右各留 6dp，视觉间隔 12dp，与宿主按钮的观感一致。
     */
    private fun buttonParams(activity: Activity): LinearLayout.LayoutParams {
        val density = activity.resources.displayMetrics.density
        val size = (26 * density).toInt()
        // 每个图标左右各 10dp ⇒ 相邻两个间隔 20dp，看得出是「两个独立按钮」而不是一坨
        val gap = (10 * density).toInt()
        return LinearLayout.LayoutParams(size, size).apply {
            gravity = Gravity.CENTER_VERTICAL
            marginStart = gap
            marginEnd = gap
        }
    }

    /**
     * 造按钮：**代码绘制**的盾牌图标（2026-11-01）。
     *
     * 按钮在、能点、但看不见。
     * 现在改成 [SponsorIconView] 自绘，不依赖 aapt 的矢量解析。
     */
    private fun createIconButton(activity: Activity, id: String, glyphSizeDp: Int? = null): View {
        val role = when (id) {
            BTN_INFO -> SponsorIconView.ROLE_INFO
            BTN_UPLOAD -> SponsorIconView.ROLE_UPLOAD
            BTN_DELETE -> SponsorIconView.ROLE_DELETE
            BTN_CANCEL -> SponsorIconView.ROLE_CANCEL
            else -> SponsorIconView.ROLE_START
        }
        return SponsorIconView(activity, role, glyphSizeDp).apply {
            tag = "$SponsorUi.GROUP_TAG:$id"
            contentDescription = when (id) {
                BTN_INFO -> "空降助手"
                BTN_UPLOAD -> "提交片段"
                BTN_DELETE -> "清空待提交"
                BTN_CANCEL -> "取消标记"
                else -> "开始/结束标记"
            }
        }
    }

    /**
     * 挂点击。**每个按钮的语义都直接对应 [SegmentDraft] 的一个动作** ——
     * 点一下就生效，不弹任何对话框。
     */
    private fun wireButtons(activity: Activity, group: ViewGroup) {
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_INFO")?.setOnClickListener {
            // info：打开面板（这是唯一还弹窗的，因为它承载「看片段列表/投票/改名」）
            SponsorUi.submitClickListener?.invoke(activity)
        }
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_START")?.setOnClickListener {
            val pos = if (SponsorUi.currentHost) SponsorFeature.currentDraftPositionMs() ?: return@setOnClickListener
                else SponsorFeature.currentPositionMs()
            val cat = Prefs.string(Prefs.K_SPONSOR_DEFAULT_CATEGORY, "sponsor")
            val msg = SegmentDraft.toggle(pos, cat)
            SponsorNotice.toast(msg)
            SegmentDraft.logState("toggle")
            refreshGroupButtons()
        }
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_CANCEL")?.setOnClickListener {
            SponsorNotice.toast(SegmentDraft.cancel())
            refreshGroupButtons()
        }
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_DELETE")?.setOnClickListener {
            SponsorNotice.toast(SegmentDraft.clear())
            refreshGroupButtons()
        }
        // upload：**打开提交对话框**（2026-11-01 「点提交菜单按钮要和浏览器插件一样
        // 弹出窗口可以选择类别，显示时长，有删除有提交有关闭」）。
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_UPLOAD")?.setOnClickListener {
            if (SegmentDraft.submitArgs() == null) {
                SponsorNotice.toast("没有可提交的片段")
                return@setOnClickListener
            }
            openSubmitMenu(activity)
        }
    }

    /**
     * 按 [SegmentDraft] 状态刷新显隐 + 换图标。
     *
     * 每次全局布局都会调一次（`render` 里）—— 所以标记中→完成后按钮会自动切过来，
     * 不需要额外的状态广播。
     */
    private fun refreshGroupButtons() {
        val decor = SponsorUi.currentDecor ?: return
        // 容器版优先：按钮组贴在宿主自己的控制栏里，位置才对；只有容器版没插进去时
        // 才刷新 decor 浮层（浮层位置不对，只做兜底）。
        val container = if (SponsorUi.currentHost) controls921?.takeIf { it.parent != null } else null
        val group = container
            ?: decor.findViewWithTag<ViewGroup>(GROUP_OVERLAY_TAG)
            ?: decor.findViewWithTag<ViewGroup>(SponsorUi.GROUP_TAG)
            ?: return
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_UPLOAD")?.visibility =
            if (SegmentDraft.showUpload()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_DELETE")?.visibility =
            if (SegmentDraft.showDelete()) View.VISIBLE else View.GONE
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_CANCEL")?.visibility =
            if (SegmentDraft.showCancel()) View.VISIBLE else View.GONE
        // start ↔ stop：标记中换成「方块」图标。
        // ★ 2026-11-01：图标改成自绘后不能 setImageResource，改为**换 role 后重绘**。
        group.findViewWithTag<View>("$SponsorUi.GROUP_TAG:$BTN_START")?.let { v ->
            val marking = SegmentDraft.isMarking()
            (v as? SponsorIconView)?.setRole(
                if (marking) SponsorIconView.ROLE_STOP else SponsorIconView.ROLE_START,
            )
            v.contentDescription = if (marking) "结束标记" else "开始标记"
        }
    }

    private fun dp(view: View, v: Int): Int =
        (v * view.resources.displayMetrics.density).toInt()

    /**
     * **提交对话框**（2026-11-01 「点提交菜单按钮要和浏览器插件一样弹出窗口
     * 可以选择类别，显示时长，有删除有提交有关闭」）。
     *
     * 第二轮样式修正：
     * - **宽度**：`WRAP_CONTENT` + 最大 280dp，不再是全屏宽；
     * - **关闭按钮**：移到**右上角**（一个 ✕，不再是右下角的「关闭」文字按钮）；
     * - **半透明**：对话框背景换成 `#CC1C1C1E`（80% 深灰），并去掉 AlertDialog 自带的
     *   不透明窗口底 —— 用 `GradientDrawable` 圆角 + `setBackgroundDrawable(透明)` 组合。
     *
     *
     * |---|---|
     * | 类别 `<select>` | `Spinner`（12 分类，预选草稿里那个） |
     * | 起止时间 + 时长 | 只读显示 `03:20 - 03:35（15 秒）` |
     * | Delete | 左下「删除」 |
     * | Submit | 右下「提交」 |
     * | closeListener | **右上角 ✕** |
     */
    fun openSubmitMenu(activity: Activity) {
        val draft = SegmentDraft.get() ?: return
        val video = if (SponsorUi.currentHost) SponsorFeature.currentSubmissionVideo() ?: return else null
        val end = draft.endMs ?: return
        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        // 外层：半透明圆角卡片
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xCC1C1C1E.toInt())      // ★ 80% 深灰 = 半透明
            }
        }

        // ---- 顶栏：标题 + 右上角关闭 ✕ ----
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(activity).apply {
            text = "提交空降片段"
            textSize = 15f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val dialogRef = arrayOfNulls<android.app.AlertDialog>(1)
        header.addView(TextView(activity).apply {
            text = "\u2715"                        // ✕
            textSize = 16f
            setTextColor(0xFFAAAAAA.toInt())
            setPadding(dp(10), dp(2), dp(2), dp(2))
            setOnClickListener { dialogRef[0]?.dismiss() }
        })
        card.addView(header)

        // ---- 时长（只读）----
        val seconds = ((end - draft.startMs) / 1000L).coerceAtLeast(1L)
        card.addView(TextView(activity).apply {
            text = "${SponsorUi.formatTime(draft.startMs)} - ${SponsorUi.formatTime(end)}（${seconds} 秒）"
            textSize = 13f
            setTextColor(0xFF9E9E9E.toInt())
            setPadding(0, dp(4), 0, dp(10))
        })

        // ---- 类别 ----
        card.addView(TextView(activity).apply {
            text = "类别"
            textSize = 11f
            setTextColor(0xFF9E9E9E.toInt())
        })
        val categories = SponsorCategory.entries.toTypedArray()
        val initial = categories.indexOfFirst { it.key == draft.category }.coerceAtLeast(0)
        val spinner = Spinner(activity).apply {
            adapter = android.widget.ArrayAdapter(
                activity, android.R.layout.simple_spinner_dropdown_item,
                categories.map { it.label },
            )
            setSelection(initial, false)
        }
        card.addView(spinner)

        // ---- 底部动作：删除（左） + 提交（右）----
        var submitted = false
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(12), 0, 0)
        }
        actions.addView(miniButton(activity, "删除") {
            SponsorNotice.toast(SegmentDraft.clear())
            refreshGroupButtons()
            dialogRef[0]?.dismiss()
        })
        actions.addView(miniButton(activity, "提交", primary = true) {
            if (SponsorUi.currentHost && (SponsorFeature.currentSubmissionVideo() != video || SegmentDraft.get() !== draft)) {
                SponsorNotice.toast("视频已切换，请重新标记")
                dialogRef[0]?.dismiss()
                return@miniButton
            }
            val cat = categories[spinner.selectedItemPosition.coerceIn(0, categories.lastIndex)]
            SponsorNotice.toast("正在提交…")
            SponsorFeature.submitSegment(
                cat.key, draft.startMs.toInt(), end.toInt(),
                SponsorFeature.currentDurationMs().toInt(),
            ) { msg ->
                SponsorUi.main.post {
                    SponsorNotice.toast(msg)
                    if (msg.startsWith("提交成功")) {
                        submitted = true
                        if (SegmentDraft.get() === draft) SegmentDraft.clearAfterSubmit()
                        refreshGroupButtons()
                        dialogRef[0]?.dismiss()
                    }
                }
            }
        })
        card.addView(actions)

        // ---- 对话框：窄 + 半透明窗口底 ----
        dialogRef[0] = android.app.AlertDialog.Builder(activity)
            .setView(card)
            .create()
        dialogRef[0]?.apply {
            setOnDismissListener {
                if (!submitted) SegmentDraft.logState("submit-dismiss")
            }
            show()
            // ★ 宽度：WRAP_CONTENT，并夹到屏幕 82%
            val screenW = activity.resources.displayMetrics.widthPixels
            window?.setLayout(
                (screenW * 0.82f).toInt(),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            // ★ 半透明：把 AlertDialog 自带的窗口底去掉，只留我们那张半透明卡片
            window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        }
    }

    private fun miniButton(
        activity: Activity,
        text: String,
        primary: Boolean = false,
        onClick: () -> Unit,
    ): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = 8 * activity.resources.displayMetrics.density
            setColor(if (primary) 0xFF00A1D6.toInt() else 0x33FFFFFF)
        }
        val px = (16 * activity.resources.displayMetrics.density).toInt()
        val py = (8 * activity.resources.displayMetrics.density).toInt()
        setPadding(px, py, px, py)
        val m = (6 * activity.resources.displayMetrics.density).toInt()
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = m }
        setOnClickListener { onClick() }
    }

    // ---- 纯逻辑（JVM 可测）----------------------------------------------------

    /** "mm:ss"/"h:mm:ss"/纯秒 → 毫秒；非法返回 null。 */
}
