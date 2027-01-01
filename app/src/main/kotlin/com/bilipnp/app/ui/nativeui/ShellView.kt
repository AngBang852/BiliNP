package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.entry.ModuleMenu
import com.bilipnp.app.feature.entry.menu.BeautySubMenus
import com.bilipnp.app.feature.entry.menu.CacheExportMenu
import com.bilipnp.app.feature.entry.menu.SponsorServerMenuRefresh
import kotlin.math.min

/** Framework-only, wallpaper-backed reproduction of the four web pages. All callbacks belong to this opening. */
internal class ShellView(private val ctx: Context, private val cl: ClassLoader,
    private val onThemeChanged: () -> Unit = {}, private val onCloseRequested: () -> Unit = {},
    private val onRestartRequested: () -> Unit = {}) {
    private data class Page(val id: String?, val title: String)
    private val featureStack = arrayListOf(Page(null, "功能"))
    private val titles = HashMap<String, String>()
    private val positions = HashMap<String, Int>()
    private var tab = Tabs.Tab.HOME
    private var shown: String? = null
    private var lastTab: Tabs.Tab? = null
    private var lastDepth = 0
    private lateinit var motion: NativePageMotion
    private var activePage: View? = null
    private var closed = false
    private lateinit var root: WallpaperSurface
    private lateinit var content: FrameLayout
    private lateinit var actions: LinearLayout
    private var searchButton: View? = null
    private var filterButton: View? = null
    private var moreButton: View? = null
    private var searchOpen = false
    private var featureSearchBar: View? = null
    private var featureSearchPanel: FrameLayout? = null
    private var pendingFeatureSearchBar: View? = null
    private var featureSearchClosing = false
    private var pendingFeatureSearchEnter = false
    private var pendingFeatureSearchShow = false
    private lateinit var dock: DockBar
    private var appearance: AppearanceScreen? = null
    private var logPage: NativeLogPage? = null
    /** 滑动预览构建出的页面（目标页 + 视图）；提交后 render() 直接接管，不再重建。 */
    private var previewBuilt: Pair<Tabs.Tab, View>? = null
    /** 滑动预览时提前构建的日志页；提交时若目标还是 LOG 就复用，避免 close/重建抢跑闪一下。 */
    private var previewLogPage: NativeLogPage? = null
    /** 滑动预览时提前构建的设置页（独立缓存面，与 appearance 同一套生命周期）。 */
    private var previewAppearance: AppearanceScreen? = null
    /** 「版本支持」子页覆盖层（2026-12-15）：盖在整个模块菜单之上，返回键/返回按钮关闭。 */
    private lateinit var versionsOverlay: VersionSupportOverlay
    private var statusInset = 0
    /** 「拉取数据」的全局进度条（2026-12-05）：跨页面可见，任务不活跃时自动隐藏。 */
    private var syncBar: SyncStatusBar? = null
    private var syncBarLp: FrameLayout.LayoutParams? = null
    private val handler = Handler(Looper.getMainLooper())
    /** 2026-12-31：当前已渲染功能页的节点结构签名（类型/键/标题/summary），用于开关切换时判断要不要整页重建。 */
    private var shownFeatureSig: String? = null
    private fun featureSig(nodes: List<UiNode>): String = buildString {
        for (n in nodes) {
            append(n::class.simpleName).append('|').append(n.key).append('|').append(n.title)
                .append('|').append(detail(n)).append('\n')
        }
    }
    private val refreshFrame = Runnable {
        if (closed || tab != Tabs.Tab.FEATURE) return@Runnable
        val top = featureStack.lastOrNull() ?: return@Runnable
        // 2026-12-31 修「有些页面的菜单项开启关闭页面会闪烁」：开关只改值、页面结构没变时，
        // 开关控件自己已经把新状态画出来了；旧实现无条件 render() 会整页 removeAllViews 重建
        // （新视图先以 scroll=0 画一帧、post 里才滚回原位）⇒ 肉眼就是闪一下。
        // 这里比对节点结构签名：没变就不重建；真变了（开关会增减行）才 render()。
        if (featureSig(collect(top.id)) == shownFeatureSig) return@Runnable
        render()
    }
    private val refreshHook: () -> Unit = { handler.removeCallbacks(refreshFrame); handler.postDelayed(refreshFrame, 80) }
    private val searchIndex = ArrayList<SearchItem>()
    private var indexReady = false
    private var indexTask: Runnable? = null
    private var chosenTarget: String? = null
    private var query = ""
    private var swipeSkipMotion = false
    private fun px(n: Int) = NativeUi.px(ctx, n)

    /**
     * 打开动画只动 [content]（页面区域），不动 [root]：`layoutWindow()` 依赖
     * `root.getLocationOnScreen()`，如果缩放/位移 root 会让状态栏内边距首帧算错。
     * 页面内容上移 22dp + 淡入，dock/右上角动作按钮保持原位。
     */
    fun playOpen() {
        if (!UiPrefs.motionOn()) return
        val dy = px(22).toFloat()
        content.translationY = dy
        content.alpha = 0f
        content.animate().cancel()
        content.animate()
            .alpha(1f).translationY(0f)
            .setDuration(260L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.7f))
            .start()
    }

    fun playClose(onEnd: () -> Unit) {
        if (!UiPrefs.motionOn()) { onEnd(); return }
        content.animate().cancel()
        content.animate()
            .alpha(0f).translationY(px(16).toFloat())
            .setDuration(180L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
            .withEndAction(onEnd)
            .start()
    }

    fun build(): View {
        check(!closed && !::root.isInitialized)
        UiPrefs.init(ctx)
        root = WallpaperSurface(ctx, themeOnly = true)
        versionsOverlay = VersionSupportOverlay(ctx, root) { statusInset }
        content = SwipePagerFrame(ctx).apply {
            onSwipe = { direction ->
                if (tab != Tabs.Tab.FEATURE || featureStack.size == 1) {
                    Tabs.Tab.entries.getOrNull(tab.ordinal + direction)?.let {
                        swipeSkipMotion = true // the drag already put the page in place
                        pick(it)
                    }
                }
            }
            pageProvider = { direction -> previewPage(direction) }
            // ★ 2026-12-15：左右滑动时投影源切到整个 pager 容器（同时包含当前页 + 预览页），
            //   避免只指向屏幕外的预览页导致底栏采样区只剩纯背景色、折射消失。
            onDragState = { dragging ->
                if (dragging) dock.setBackdropSource(content)
                else dock.setBackdropSource(activePage ?: content)
            }
        }
        motion = NativePageMotion(content)
        root.addView(content, FrameLayout.LayoutParams(-1, -1))
        // clipChildren=false：筛选/更多/搜索等图标的点击回弹与菜单收回时的图标恢复都会过冲到
        // scale≈1.14（36dp→41dp），而 36dp 图标在 48dp 按钮里是右对齐（Gravity.END，右沿与按钮
        // 右沿齐平）。默认裁剪会把过冲时超出按钮右沿约 2.5dp 的圆形底板右侧削平，等缩回 1.0
        // 才恢复正常——看起来就是「按钮回弹时右边先被削掉一点」。这里让图标可以短暂溢出按钮。
        actions = LinearLayout(ctx).apply { gravity = Gravity.END; orientation = LinearLayout.HORIZONTAL; clipChildren = false }
        fun action(symbol: String, label: String, fn: () -> Unit): View {
            val box = FrameLayout(ctx).apply {
                clipChildren = false
                contentDescription = label; isClickable = true; isFocusable = true
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(v: View, i: android.view.accessibility.AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(v, i); i.className = "android.widget.Button"
                    }
                }
            }
            val glyph = object : View(ctx) {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
                }
                override fun onDraw(c: Canvas) {
                    val u = minOf(width,height)/36f
                    if (u <= 0f) return
                    val save = c.save(); c.scale(u,u)
                    p.color = if (symbol == "close" || (symbol == "filter" && isSelected)) UiTheme.primary(ctx) else UiTheme.text(ctx)
                    p.strokeWidth = if (symbol == "close") 1.5f else 1.9f
                    when (symbol) {
                        "close" -> { c.drawLine(12f,12f,24f,24f,p); c.drawLine(12f,24f,24f,12f,p) }
                        "search" -> { c.drawCircle(15.8f,15.8f,4.6f,p); c.drawLine(19f,19f,24f,24f,p) }
                        "filter" -> {
                            val funnel = Path().apply {
                                moveTo(12f, 11f); lineTo(24f, 11f); lineTo(20f, 17.5f)
                                lineTo(20f, 25f); lineTo(16f, 23.5f); lineTo(16f, 17.5f); close()
                            }
                            c.drawPath(funnel, p)
                        }
                        "more" -> {
                            val old = p.style; p.style = Paint.Style.FILL
                            c.drawCircle(12.2f,18f,1.4f,p); c.drawCircle(18f,18f,1.4f,p); c.drawCircle(23.8f,18f,1.4f,p)
                            p.style = old
                        }
                        else -> { c.drawLine(18f,11f,18f,18f,p); c.drawArc(11.8f,12.3f,24.2f,24.7f,-51f,282f,false,p) }
                    }
                    c.restoreToCount(save)
                }
            }.apply {
                background = UiTheme.pill(ctx, UiTheme.container(ctx),0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                // AnchoredLogMenu 只把带这个 tag 的子 View 当作「被菜单吞掉的顶部图标」隐藏/回弹，
                // 不再误把设置页下拉锚点里的文字当图标。
                tag = AnchoredLogMenu.GLYPH_TAG
            }
            box.addView(glyph, FrameLayout.LayoutParams(px(36),px(36), Gravity.CENTER_VERTICAL or Gravity.END))
            // 顶部按钮点击：图标先压扁再回弹（2026-12-28）。筛选/更多接着由 AnchoredLogMenu 接管：
            // 菜单从按钮处展开时图标被盖住/缩小消失，菜单收回时图标回弹出现。
            box.setOnClickListener {
                if (!closed) {
                    bounceTopAction(glyph)
                    fn()
                }
            }
            actions.addView(box, LinearLayout.LayoutParams(px(48), px(48)))
            return box
        }
        searchButton = action("search", "搜索功能") {
            if (tab == Tabs.Tab.LOG) {
                logPage?.toggleSearchFromTop()
            } else if (tab == Tabs.Tab.FEATURE && featureStack.size == 1) {
                if (searchOpen) closeFeatureSearchAnimated() else openFeatureSearchAnimated()
            }
        }
        filterButton = action("filter", "筛选日志") { logPage?.showFiltersFromTop() }
        moreButton = action("more", "更多日志操作") { logPage?.showMoreFromTop() }
        action("power", "重启哔哩哔哩", onRestartRequested); action("close", "关闭菜单", onCloseRequested)
        val actionsLp = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END)
        root.addView(actions, actionsLp)
        dock = DockBar(ctx, Tabs.Tab.entries.toList(), ::pick)
        val bar = dock.build(); val dockLp = FrameLayout.LayoutParams(-1, px(UiTheme.DOCK_HEIGHT), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        root.addView(bar, dockLp)
        // 拉取数据的进度条：挂在 dock 上方，跨页面可见（点它打开进度面板）
        syncBar = SyncStatusBar(ctx).also { sb ->
            val lp = FrameLayout.LayoutParams(px(320), px(56), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            syncBarLp = lp
            root.addView(sb, lp)
            SyncStatusBar.attach(sb)
        }
        fun geometry(width: Int, top: Int, bottom: Int) {
            if (width <= 0) return
            // ★ 2026-12-13：液态玻璃模式壳宽贴内容（tab 少时不再撑满 84%），与宿主面同口径。
            val pane = minOf(dock.contentWidthPx(), (width * .84f).toInt().coerceAtMost(px(400)))
            val gap = ((width-NativeUi.paneWidth(ctx,width))/2).coerceAtLeast(px(12))
            if (content.paddingBottom != bottom) content.setPadding(0, 0, 0, bottom)
            if (statusInset != top) {
                statusInset = top
                (activePage as? FadeHeaderScaffold)?.setStatusInset(top)
                logPage?.setStatusInset(top)
            }
            if (actionsLp.marginEnd != gap || actionsLp.topMargin != top + px(5)) {
                actionsLp.marginEnd = gap; actionsLp.topMargin = top + px(5); actions.layoutParams = actionsLp
            }
            val dockMode = StyleOptions.dockMode(ctx)
            bar.visibility = if (dockMode == StyleOptions.HIDDEN) View.GONE else View.VISIBLE
            // 官方 FloatingToolbar 的离屏外部间距是 Space200 = 16dp，Expressive 按这个来；其它模式沿用 12dp。
            val dockBottom = when (dockMode) {
                StyleOptions.DOCKED -> bottom
                StyleOptions.EXPRESSIVE -> bottom + px(16)
                else -> bottom + px(12)
            }
            val dockWidth = when (dockMode) {
                StyleOptions.DOCKED -> width
                // Expressive 的悬浮胶囊贴内容宽度，药丸到容器边只留 4dp，不会被撑出大块空白。
                StyleOptions.EXPRESSIVE -> FrameLayout.LayoutParams.WRAP_CONTENT
                else -> pane
            }
            if (dockLp.width != dockWidth || dockLp.bottomMargin != dockBottom) {
                dockLp.width = dockWidth; dockLp.bottomMargin = dockBottom; bar.layoutParams = dockLp
            }
            syncBarLp?.let { slp ->
                // 展开态要放统计/当前条目，宽度跟内容列一致；收起态也保持同宽，
                // 避免「展开时突然变宽」的跳变
                val sbWidth = pane
                val sbBottom = dockBottom + px(UiTheme.DOCK_HEIGHT) + px(8)
                if (slp.width != sbWidth || slp.bottomMargin != sbBottom) {
                    slp.width = sbWidth; slp.bottomMargin = sbBottom; syncBar?.layoutParams = slp
                }
            }
        }
        fun layoutWindow() {
            if (root.width <= 0 || root.height <= 0) return
            val loc = IntArray(2); root.getLocationOnScreen(loc)
            val visible = Rect(); root.getWindowVisibleDisplayFrame(visible)
            val rawBottom = (loc[1] + root.height - visible.bottom).coerceIn(0, px(48))
            // 2027-01-01「沉浸小白条」：开关开着时模块菜单也不给导航条留空——内容与底栏都铺到屏幕底
            // （只扣掉导航条那一段，输入法弹起时仍保留 IME 的可见区）。
            val bottom = if (com.bilipnp.app.core.config.Prefs.bool(com.bilipnp.app.core.config.Prefs.K_ROAM_IMMERSIVE_NAV)) {
                val nav = if (android.os.Build.VERSION.SDK_INT >= 30) {
                    runCatching {
                        root.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
                    }.getOrDefault(0)
                } else 0
                (rawBottom - nav).coerceAtLeast(0)
            } else rawBottom
            geometry(root.width, MenuSystemBars.statusInset(root), bottom)
        }
        root.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> layoutWindow() }
        root.setOnApplyWindowInsetsListener { v, insets -> v.post { if (!closed) layoutWindow() }; insets }
        root.post { if (!closed) { root.requestApplyInsets(); layoutWindow() } }
        root.onFrameReady = { if (!closed && tab == Tabs.Tab.SETTING) appearance?.updateStatus() }
        SponsorServerMenuRefresh.hook = refreshHook; BeautySubMenus.hook = refreshHook
        CacheExportMenu.hook = refreshHook
        if (com.bilipnp.app.core.util.DebugMode.on) android.util.Log.i("BiliNP-NativeUI", "native menu palette=${UiPrefs.themeMode()} dark=${UiTheme.isDark(ctx)} scale=${UiTheme.fontScale()} uiStyle=${StyleOptions.uiStyle(ctx)}")
        Logger.i("entry", "native theme ready: imageBackground=false")
        render(); onThemeChanged()
        return root
    }

    private fun pick(next: Tabs.Tab) {
        if (tab != next) {
            if (next != Tabs.Tab.FEATURE) { searchOpen = false; query = "" }
            if (next != Tabs.Tab.LOG) logPage?.closeSearch()
            tab = next; render()
        }
    }
    private fun nav(id: String) { searchOpen = false; query = ""; featureStack.add(Page(id, titles[id] ?: id)); tab = Tabs.Tab.FEATURE; render() }
    private fun key() = if (tab == Tabs.Tab.FEATURE) "feature:${featureStack.last().id ?: "root"}" else tab.name
    private fun scroll(v: View = activePage ?: content): ScrollView? {
        if (v is ScrollView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) scroll(v.getChildAt(i))?.let { return it }
        return null
    }
    private fun appearanceChanged() {
        if (closed) return
        if (com.bilipnp.app.core.util.DebugMode.on) android.util.Log.i("BiliNP-NativeUI", "native menu palette=${UiPrefs.themeMode()} dark=${UiTheme.isDark(ctx)} scale=${UiTheme.fontScale()} uiStyle=${StyleOptions.uiStyle(ctx)}")
        root.refresh(); dock.refreshAppearance(); logPage?.themeChanged()
        for (i in 0 until actions.childCount) {
            val icon=(actions.getChildAt(i) as? ViewGroup)?.getChildAt(0) ?: continue
            icon.background=UiTheme.pill(ctx,UiTheme.container(ctx),0); icon.invalidate()
        }
        onThemeChanged()
    }
    /** 顶部按钮图标点击弹跳：快速缩到 0.82，再带回弹过冲到 1。 */
    private fun bounceTopAction(glyph: View) {
        if (!UiPrefs.motionOn()) return
        glyph.animate().cancel()
        glyph.animate().scaleX(0.82f).scaleY(0.82f).setDuration(70L)
            .setInterpolator(android.view.animation.DecelerateInterpolator(1.8f))
            .withEndAction {
                glyph.animate().scaleX(1f).scaleY(1f).setDuration(280L)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2.2f)).start()
            }.start()
    }

    private fun afterConfigurationChanged() {
        if (closed) return
        // Re-read the original preference sources only after confirmed import/reset. No host restart.
        indexTask?.let(handler::removeCallbacks); indexTask=null; indexReady=false; searchIndex.clear()
        appearanceChanged(); if (tab==Tabs.Tab.SETTING) render()
    }
    private fun previewPage(direction: Int): View? {
        if (tab == Tabs.Tab.FEATURE && featureStack.size > 1) return null
        val target = Tabs.Tab.entries.getOrNull(tab.ordinal + direction) ?: return null
        if (target == tab) return null
        // 预览直接构建真页面，并把产物缓存进
        //   [previewBuilt]；提交时 render() 原位接管，不再 close/重建第二遍。
        return runCatching {
            val view = when (target) {
                Tabs.Tab.LOG -> NativeLogPage(ctx, statusInset).also { previewLogPage = it }.build()
                Tabs.Tab.SETTING -> {
                    val owner = com.bilipnp.app.core.util.HostActivity.unwrap(ctx)
                    (if (owner == null) AppearanceScreen(ctx, ::appearanceChanged, statusInset = statusInset)
                    else AppearanceScreen(ctx, ::appearanceChanged,
                        onExportConfig = { MenuBackupActions.requestExport(owner) },
                        onImportConfig = { MenuBackupActions.requestImport(owner, ::afterConfigurationChanged) },
                        onClearConfig = { MenuBackupActions.requestClear(owner, ::afterConfigurationChanged) },
                        statusInset = statusInset)).also { previewAppearance = it }.build()
                }
                else -> buildPage(target)
            }
            view
        }.getOrNull()?.also {
            previewBuilt = target to it
            // ★ 2026-12-15：预览页构建时不再切投影源（它可能还在屏幕外）；
            //   滑动开始后由 onDragState(true) 把源切到整个 content 容器。
        } ?: previewPlaceholder(target)
    }

    private fun previewPlaceholder(target: Tabs.Tab): View = FrameLayout(ctx).apply {
        setBackgroundColor(UiTheme.sheet(ctx))
        addView(
            NativeUi.text(
                ctx,
                when (target) {
                    Tabs.Tab.HOME -> "首页"
                    Tabs.Tab.FEATURE -> "功能"
                    Tabs.Tab.LOG -> "日志"
                    Tabs.Tab.SETTING -> "设置"
                },
                24f,
                NativeUi.Tone.MUTED,
                true,
            ),
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER),
        )
    }

    /**
     * 绑定日志页的顶栏动作按钮（筛选/更多）与搜索显隐回调。
     * buildPage(LOG) 新建日志页后、以及滑动提交把 previewLogPage 转正后都要调用——
     * 否则滑动进入日志页的实例没绑 onSearchVisibilityChanged，点搜索时顶栏按钮不隐藏，
     * 会与滑入的搜索框重合（2026-12-28 修）。
     */
    private fun bindLogPage() {
        val lp = logPage ?: return
        filterButton?.let { f -> moreButton?.let { m -> lp.bindTopActions(f, m) } }
        lp.onSearchVisibilityChanged = { open ->
            if (tab == Tabs.Tab.LOG) animateLogActions(!open)
        }
    }

    private fun buildPage(target: Tabs.Tab): View = when (target) {
        Tabs.Tab.HOME -> OverviewScreen.build(ctx, ::pick, statusInset = statusInset, onSupportedVersions = { openSupportedVersions() })
        Tabs.Tab.SETTING -> {
            // A cached root can be reattached after a swipe without a full measure pass. Build a
            // fresh settings page so its scroll column and header always have their children.
            appearance?.close(); appearance = null
            val owner = com.bilipnp.app.core.util.HostActivity.unwrap(ctx)
            (if(owner==null) AppearanceScreen(ctx, ::appearanceChanged, statusInset = statusInset) else AppearanceScreen(ctx, ::appearanceChanged,
                onExportConfig = { MenuBackupActions.requestExport(owner) },
                onImportConfig = { MenuBackupActions.requestImport(owner, ::afterConfigurationChanged) },
                onClearConfig = { MenuBackupActions.requestClear(owner, ::afterConfigurationChanged) },
                statusInset = statusInset)
                ).also { appearance = it }.build()
        }
        Tabs.Tab.LOG -> {
            logPage?.close(); logPage = null
            val page = NativeLogPage(ctx, statusInset).also { logPage = it }.build()
            bindLogPage()
            page
        }
        Tabs.Tab.FEATURE -> {
            val top = featureStack.last()
            val root = featureStack.size == 1
            if (!root) { searchOpen = false; query = "" }
            val plain = collect(top.id)
            plain.forEach { n -> destination(n)?.let { titles[it] = n.title } }
            shownFeatureSig = featureSig(plain)
            val nodes = if (!root) listOf(UiNode.Action("返回上一页", "feature:back", run = { goBack() })) + plain else plain
            val k = key()
            pendingFeatureSearchBar = null
            UiRenderer.render(ctx, nodes, header = top.title, subtitle = "",
                onNav = ::nav, onChanged = { if (!closed && shown == k) refreshHook() }, ownBackground = false,
                bottomPadding = UiTheme.DOCK_HEIGHT + 36, rootFeature = root,
                initialQuery = if (root) query else "",
                search = { q, show -> query = q.trim(); search(query, plain, show) },
                searchOpen = root && searchOpen,
                onSearchClose = { closeFeatureSearchAnimated() },
                onSearchBar = { pendingFeatureSearchBar = it },
                statusInset = statusInset)
        }
    }

    private fun installFeatureSearchPanel() {
        val bar = pendingFeatureSearchBar ?: return
        pendingFeatureSearchBar = null
        if (!searchOpen || tab != Tabs.Tab.FEATURE || featureStack.size != 1) return
        val panel = FrameLayout(ctx).apply {
            setPadding(px(16), statusInset, px(16), 0)
            visibility = View.VISIBLE
            translationY = if (pendingFeatureSearchEnter) -((statusInset + px(140)).toFloat()) else 0f
        }
        panel.addView(bar, FrameLayout.LayoutParams(-1, px(46)))
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        featureSearchPanel = panel
        featureSearchBar = bar
        if (!pendingFeatureSearchEnter) focusFeatureSearch(panel)
    }

    private fun focusFeatureSearch(panel: View) {
        val input = panel.findViewWithTag<EditText>(FeatureOverview.SEARCH_TAG) ?: return
        input.requestFocus()
        input.post {
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun openFeatureSearchAnimated() {
        if (closed || searchOpen || featureSearchClosing) return
        searchOpen = true; query = ""; featureSearchClosing = false; pendingFeatureSearchEnter = true
        render()
        pendingFeatureSearchEnter = false
        (activePage as? FadeHeaderScaffold)?.slideHeaderOut()
        animateLogActions(false)
        val panel = featureSearchPanel ?: return
        panel.animate().cancel()
        val start = -(panel.height.takeIf { it > 0 } ?: (statusInset + px(140))).toFloat()
        panel.translationY = start
        panel.visibility = View.VISIBLE
        panel.animate().translationY(0f).setStartDelay(185L).setDuration(300L)
            .setInterpolator(android.view.animation.OvershootInterpolator(0.8f))
            .withEndAction {
                if (!closed && searchOpen && !featureSearchClosing) focusFeatureSearch(panel)
            }.start()
    }

    private fun closeFeatureSearchAnimated() {
        if (!searchOpen || featureSearchClosing) return
        featureSearchClosing = true
        featureSearchPanel?.findViewWithTag<EditText>(FeatureOverview.SEARCH_TAG)?.let { input ->
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.hideSoftInputFromWindow(input.windowToken, 0)
            input.clearFocus()
            if (input.text.isNotEmpty()) input.setText("")
        }
        fun finish() {
            if (closed || !searchOpen) return
            searchOpen = false; query = ""; featureSearchClosing = false; pendingFeatureSearchShow = true
            render()
            pendingFeatureSearchShow = false
            (activePage as? FadeHeaderScaffold)?.slideHeaderIn()
            animateLogActions(true)
        }
        val panel = featureSearchPanel
        if (panel == null) {
            finish()
            return
        }
        panel.animate().cancel()
        val target = -(panel.height.takeIf { it > 0 } ?: (statusInset + px(140))).toFloat()
        panel.animate().translationY(target).setDuration(170L)
            .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
            .withEndAction { finish() }.start()
    }

    private fun animateLogActions(show: Boolean) {
        actions.animate().cancel()
        val travel = (actions.height.takeIf { it > 0 } ?: px(48)).toFloat() + px(16)
        if (show) {
            actions.visibility = View.VISIBLE
            actions.translationY = -travel
            actions.alpha = 1f
            actions.animate().translationY(0f).alpha(1f).setDuration(300L)
                .setInterpolator(android.view.animation.OvershootInterpolator(1.15f)).start()
        } else {
            actions.visibility = View.VISIBLE
            actions.animate().translationY(-travel).alpha(0f).setDuration(180L)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.5f))
                .withEndAction {
                    if (tab == Tabs.Tab.LOG && logPage?.isSearchOpen == true) {
                        actions.visibility = View.INVISIBLE
                        actions.translationY = 0f
                        actions.alpha = 1f
                    }
                }.start()
        }
    }

    private fun render() {
        if (closed) return
        val showFeatureSearch = tab == Tabs.Tab.FEATURE && featureStack.size == 1
        val showLogActions = tab == Tabs.Tab.LOG
        if (!showFeatureSearch) {
            searchOpen = false; query = ""; featureSearchClosing = false
            pendingFeatureSearchEnter = false; pendingFeatureSearchShow = false
        }
        searchButton?.let { button ->
            button.visibility = if (showFeatureSearch || showLogActions) View.VISIBLE else View.GONE
            button.contentDescription = if (showLogActions) "搜索日志" else "搜索功能"
        }
        filterButton?.visibility = if (showLogActions) View.VISIBLE else View.GONE
        moreButton?.visibility = if (showLogActions) View.VISIBLE else View.GONE
        val logSearchActive = showLogActions && logPage?.isSearchOpen == true
        val featureSearchActive = showFeatureSearch && searchOpen
        if (!logSearchActive && !featureSearchActive && !pendingFeatureSearchShow &&
            (actions.visibility != View.VISIBLE || actions.translationY != 0f || actions.alpha != 1f)) {
            actions.animate().cancel()
            actions.visibility = View.VISIBLE
            actions.translationY = 0f
            actions.alpha = 1f
        }
        featureSearchPanel?.let { it.animate().cancel(); root.removeView(it) }
        featureSearchPanel = null; featureSearchBar = null; pendingFeatureSearchBar = null
        indexTask?.let(handler::removeCallbacks); indexTask = null
        shown?.let { positions[it] = scroll()?.scrollY ?: 0 }
        val k = key(); dock.select(tab); dock.refreshAppearance()
        // ★ 滑动提交：预览构建的真页面直接接管（Kind.NONE 原位），不再走 buildPage 重建。
        //   日志页/设置页的状态面对象一并转正（previewLogPage→logPage 等），否则预览期
        //   已启动的日志异步加载会被 close 掉再启一遍 —— 那就是日志页「闪一下」的根因。
        val taken = previewBuilt?.takeIf { (target, view) -> swipeSkipMotion && target == tab && view.parent == null }
        previewBuilt = null
        if (taken != null) {
            val view = taken.second
            view.translationX = 0f; view.alpha = 1f
            previewLogPage?.let { logPage?.close(); logPage = it; previewLogPage = null }
            previewAppearance?.let { appearance?.close(); appearance = it; previewAppearance = null }
            // 滑动提交转正的日志页要重新绑定顶栏按钮与搜索显隐回调（否则点搜索时顶栏按钮不隐藏，和搜索框重合）。
            if (tab == Tabs.Tab.LOG) bindLogPage()
            motion.swap(view, NativePageMotion.Kind.NONE, forward = true, enabled = false)
            activePage = view
            swipeSkipMotion = false
            dock.setBackdropSource(view)
            lastTab = tab; lastDepth = if (tab == Tabs.Tab.FEATURE) featureStack.size else 1; shown = k
            Logger.i("entry", "native menu: page=$k (preview take-over)")
            installFeatureSearchPanel()
            return
        }
        // 手势取消（未提交）：预览里建的状态面直接关掉，不留泄漏。
        previewLogPage?.let { it.close(); previewLogPage = null }
        previewAppearance?.let { it.close(); previewAppearance = null }
        val view = buildPage(tab)
        val prior=lastTab; val depth=if(tab==Tabs.Tab.FEATURE) featureStack.size else 1
        val kind=if (swipeSkipMotion) NativePageMotion.Kind.NONE else when {
            prior == null || k == shown -> NativePageMotion.Kind.NONE
            prior != tab -> NativePageMotion.Kind.TAB
            depth < lastDepth -> NativePageMotion.Kind.POP
            else -> NativePageMotion.Kind.PUSH
        }
        val forward=if (kind==NativePageMotion.Kind.TAB && prior!=null) tab.ordinal>prior.ordinal else kind!=NativePageMotion.Kind.POP
        motion.swap(view,kind,forward,UiPrefs.motionOn(),StyleOptions.pageMotion(ctx).uppercase(java.util.Locale.ROOT)); activePage=view
        swipeSkipMotion=false
        dock.setBackdropSource(view) // Active module page only, never Activity decor or the host UI.
        lastTab=tab; lastDepth=depth; shown=k
        Logger.i("entry", "native menu: page=$k depth=${if (tab == Tabs.Tab.FEATURE) featureStack.size else 1}")
        installFeatureSearchPanel()
        val target = chosenTarget; chosenTarget = null
        view.post { if (!closed && shown == k) {
            val sc = scroll()
            if (tab == Tabs.Tab.FEATURE && featureStack.size == 1 && searchOpen) {
                sc?.scrollTo(0, 0)
            } else {
                val hit = target?.let { view.findViewWithTag<View>(it) }
                if (sc != null && hit != null) { val rect = Rect(); hit.getDrawingRect(rect); sc.offsetDescendantRectToMyCoords(hit,rect); sc.scrollTo(0,(rect.top-px(56)).coerceAtLeast(0)) }
                else sc?.scrollTo(0, positions[k] ?: 0)
            }
        } }
    }
    private fun collect(id: String?): List<UiNode> = synchronized(NativeScreen::class.java) {
        val list = NativeScreen.begin()
        try { ModuleMenu.fill(Any(),ctx,cl,id); list.nodes.toList() }
        catch (e: Exception) { listOf(UiNode.Note("页面加载失败：${e.javaClass.simpleName}")) }
        finally { NativeScreen.end() }
    }
    private fun destination(n: UiNode) = when(n) { is UiNode.Nav -> n.pageId; is UiNode.Link -> n.pageId; else -> null }
    private data class SearchItem(val title: String, val detail: String, val key: String, val route: List<Page>, val dest: Page?)
    private fun detail(n: UiNode): String = when(n) {
        is UiNode.Nav -> n.summary; is UiNode.Link -> n.summary; is UiNode.Switch -> n.summary; is UiNode.Action -> n.summary
        is UiNode.Cycle -> n.summary; is UiNode.Text -> n.summary.ifBlank { n.hint }; is UiNode.Range -> n.summary
        is UiNode.TextArea -> n.summary.ifBlank { n.hint }
        is UiNode.Slider -> n.summary; is UiNode.Color -> n.summary; is UiNode.Radio -> n.summary; is UiNode.CheckList -> n.summary
        is UiNode.Info -> n.summary; is UiNode.Buttons -> n.summary; is UiNode.SearchBox -> n.hint; else -> ""
    }
    /** The original indexes title/summary to depth three. Build only on demand, yielding between pages. */
    private fun search(q: String, first: List<UiNode>, publish: (List<UiNode>, Boolean) -> Unit) {
        indexTask?.let(handler::removeCallbacks); indexTask = null
        if (q.isEmpty() || closed) return
        fun matches() {
            val hits = searchIndex.mapNotNull { item ->
                val rank = when { item.title.equals(q,true) -> 0; item.title.startsWith(q,true) -> 1
                    item.title.contains(q,true) -> 2; item.detail.contains(q,true) -> 3; else -> return@mapNotNull null }
                rank to item
            }.sortedWith(compareBy<Pair<Int,SearchItem>> { it.first }.thenBy { it.second.title.length }).take(60)
            publish(hits.map { (_,it) -> UiNode.Action(it.title, "search:${it.key}", it.route.drop(1).joinToString(" › ") { p -> p.title }.ifBlank { it.detail }, run = {
                featureStack.clear(); featureStack.addAll(it.route); it.dest?.let(featureStack::add)
                chosenTarget = if (it.dest == null) it.key else null
                if (searchOpen) closeFeatureSearchAnimated() else render()
            }) }, false)
        }
        if (indexReady) { matches(); return }
        searchIndex.clear(); val queue = java.util.ArrayDeque<List<Page>>(); queue.add(listOf(Page(null, "功能")))
        val seen = hashSetOf<String?>(null); publish(emptyList(), true)
        val visit = object : Runnable {
            override fun run() {
                if (closed || q != query || tab != Tabs.Tab.FEATURE || featureStack.size != 1) return
                val path = queue.poll() ?: kotlin.run { indexReady = true; indexTask = null; matches(); return }
                val nodes = if (path.size == 1) first else collect(path.last().id)
                for (n in nodes) {
                    if (n is UiNode.Section || n is UiNode.Note || n.title.isBlank()) continue
                    val child = destination(n)?.let { Page(it,n.title) }
                    searchIndex.add(SearchItem(n.title,detail(n),n.key,path,child))
                    if (child != null && path.size < 4 && seen.size < 192 && child.id != null &&
                        !child.id.startsWith("pick:") && !child.id.startsWith("checklist:") &&
                        !child.id.startsWith("beauty:skin_detail:") && !child.id.startsWith("beauty:item:") && seen.add(child.id)) queue.add(path + child)
                    if (searchIndex.size >= 6000) { queue.clear(); break }
                }
                handler.postDelayed(this, 16)
            }
        }; indexTask = visit; handler.postDelayed(visit, 140)
    }
    /** 打开「版本支持」子页：全屏覆盖在模块菜单之上，不切底部 tab。 */
    private fun openSupportedVersions() {
        if (closed || !::versionsOverlay.isInitialized) return
        versionsOverlay.open()
    }

    private fun closeSupportedVersions() {
        if (::versionsOverlay.isInitialized) versionsOverlay.close()
    }

    fun goBack(): Boolean {
        if (!closed && ::versionsOverlay.isInitialized && versionsOverlay.close()) return true
        if (!closed && tab == Tabs.Tab.LOG && logPage?.closeSearch() == true) return true
        if (!closed && tab == Tabs.Tab.FEATURE && featureStack.size == 1 && searchOpen) {
            closeFeatureSearchAnimated(); return true
        }
        if (!closed && tab == Tabs.Tab.FEATURE && featureStack.size > 1) { featureStack.removeAt(featureStack.lastIndex); render(); return true }
        return false
    }
    fun close() {
        if (closed) return
        closed = true; handler.removeCallbacksAndMessages(null)
        syncBar?.let { SyncStatusBar.detach(it) }
        com.bilipnp.app.core.util.HostActivity.unwrap(ctx)?.let(MenuBackupActions::cancel)
        if (SponsorServerMenuRefresh.hook === refreshHook) SponsorServerMenuRefresh.hook = null
        if (BeautySubMenus.hook === refreshHook) BeautySubMenus.hook = null
        if (CacheExportMenu.hook === refreshHook) CacheExportMenu.hook = null
        if (::root.isInitialized) { root.onFrameReady = null; root.setOnApplyWindowInsetsListener(null) }
        if (::dock.isInitialized) dock.close()
        appearance?.close(); appearance = null
        logPage?.close(); logPage = null
        if (::versionsOverlay.isInitialized) versionsOverlay.destroy()
        if (::motion.isInitialized) motion.clear(); activePage=null
        if (::content.isInitialized) content.removeAllViews()
        if (::root.isInitialized) root.removeAllViews()
        searchIndex.clear(); positions.clear(); titles.clear(); UiPrefs.save()
    }
}
