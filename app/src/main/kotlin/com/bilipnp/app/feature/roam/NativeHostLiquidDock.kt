package com.bilipnp.app.feature.roam

import android.app.Activity
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.abs
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.DockPageStrip
import com.bilipnp.app.ui.nativeui.NativeDockOptics
import com.bilipnp.app.ui.nativeui.NativeMenuDialog
import com.bilipnp.app.ui.nativeui.UiPrefs
import com.bilipnp.app.core.hook.IHookBridge
/** Style the view-based 9.21 home frame without replacing the host tab controls. */
internal object NativeHostLiquidDock {
    private const val SITE = 176
    private const val SIG = "roam.bottom.liquid_dock(TabHost)"
    // 9.24 的 aapt 重新分配了底栏相关资源 ID（bottom_navigation 0x7f09070d→0x7f09072c、
    // tab_background 0x7f0941e3→0x7f094201 等）。不再硬编码 ID：attach 时按资源名解析一次。
    private var HOST_ID = 0 // bottom_navigation
    private var ROW_ID = 0 // container
    private var DIVIDER_ID = 0 // bottom_tab_divider
    private var CUSTOM_BG_ID = 0 // tab_background
    private var PUBLISH_ID = 0 // home_publish_icon
    private var NUMBER_BADGE_ID = 0 // bili_badge_view
    private var CONTENT_ID = 0 // content
    private var TEXT_ID = 0 // tab_text
    private var BACKGROUND_ID = 0 // tab_background
    private var ICON_LAYOUT_ID = 0 // icon_layout
    private var SVG_ID = 0 // tab_svg
    private var ICON_ID = 0 // tab_icon
    private var MALL_ROOT_ID = 0 // mall_fragment_root_view
    private var MALL_FEED_ID = 0 // id_feeds_list_view
    private var STOCK_DOCK_HEIGHT_RES = 0 // dimen/bottom_navigation_height

    private fun resolveIds(ctx: android.content.Context) {
        if (HOST_ID != 0) return
        val res = ctx.resources
        val pkg = ctx.packageName
        fun id(name: String) = res.getIdentifier(name, "id", pkg)
        HOST_ID = id("bottom_navigation")
        ROW_ID = id("container")
        DIVIDER_ID = id("bottom_tab_divider")
        CUSTOM_BG_ID = id("tab_background")
        PUBLISH_ID = id("home_publish_icon")
        NUMBER_BADGE_ID = id("bili_badge_view")
        CONTENT_ID = id("content")
        TEXT_ID = id("tab_text")
        BACKGROUND_ID = id("tab_background")
        ICON_LAYOUT_ID = id("icon_layout")
        SVG_ID = id("tab_svg")
        ICON_ID = id("tab_icon")
        MALL_ROOT_ID = id("mall_fragment_root_view")
        MALL_FEED_ID = id("id_feeds_list_view")
        STOCK_DOCK_HEIGHT_RES = res.getIdentifier("bottom_navigation_height", "dimen", pkg)
        Logger.i(
            "roam",
            "native liquid dock ids: host=$HOST_ID row=$ROW_ID div=$DIVIDER_ID bg=$CUSTOM_BG_ID " +
                "text=$TEXT_ID svg=$SVG_ID icon=$ICON_ID height=$STOCK_DOCK_HEIGHT_RES",
        )
    }
    /** 底栏图标缩放比例：210×158 → 约 160×120（0.76），比原版略小、不再挤文字。 */
    private const val ICON_SCALE = 0.76f
    /** 图标与文字之间的间隙（dp）；图标+文字作为整体在胶囊内垂直居中。 */
    private const val ICON_TEXT_GAP = 1f
    private val bindings = WeakHashMap<View, WeakReference<Binding>>()

    /**
     * ★ 2026-12-21：宿主 `TabHost.setTabs()` 会 `((HashMap) this.m).clear()` 清空图标 drawable
     *   缓存，但 tab URL 集合（preloadedKey）不变 ⇒ 旧逻辑直接 return，缓存空了也不再预热
     *   → 之后切到「关注」页，选中态 SVGA 又要现场解析，慢一点就空白。
     *   每次 setTabs 自增这里，Binding 据此重新预热主题图标。
     */
    private val tabEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * ★ 2026-12-16 性能第五轮：`MainActivityV2#dispatchTouchEvent` 钩子按 Activity 缓存绑定。
     *
     * 旧实现每个触摸事件（包括页面滚动时的每个 MOVE）都
     * `activity.window.peekDecorView().findViewById(HOST_ID)` —— 在整棵 decor 树里
     * 递归找 `bottom_navigation`。滚动时一秒几十次全树遍历，这是宿主界面掉帧的隐藏大头。
     * 绑定本身在 Activity 生命周期内不变，缓存一次即可；失效（detach）时再查。
     */
    private var cachedActivity: WeakReference<Activity>? = null
    private var cachedBinding: WeakReference<Binding>? = null

    private fun bindingFor(activity: Activity): Binding? {
        val cached = cachedBinding?.get()
        if (cached != null && cachedActivity?.get() === activity && cached.isHostAttached()) return cached
        val host = activity.window?.peekDecorView()?.findViewById<View>(HOST_ID) ?: return null
        val found = bindings[host]?.get() ?: return null
        cachedActivity = WeakReference(activity)
        cachedBinding = WeakReference(found)
        return found
    }

    fun install(xp: IHookBridge, cl: ClassLoader) {
        val type = Class.forName("com.bilibili.lib.homepage.widget.TabHost", false, cl)
        val attached = type.getDeclaredMethod("onAttachedToWindow")
        val currentItem = type.getMethod("getCurrentItem").also { check(it.returnType == Integer.TYPE) }
        xp.hook(attached)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, SIG))
            .intercept { chain ->
                val result = chain.proceed()
                val host = chain.thisObject as? ViewGroup
                if (host != null) {
                    runCatching { resolveIds(host.context) }
                }
                if (host != null && HOST_ID != 0 && host.id == HOST_ID) runCatching {
                    val row = host.findViewById<ViewGroup>(ROW_ID) ?: return@runCatching
                    val divider = host.findViewById<View>(DIVIDER_ID) ?: return@runCatching
                    val custom = host.findViewById<View>(CUSTOM_BG_ID) ?: return@runCatching
                    check(row.parent === divider.parent)
                    if (bindings[host]?.get() == null) bindings[host] = WeakReference(Binding(host, row, divider, custom, { currentItem.invoke(host) as Int }))
                }.onFailure { Logger.w("roam", "native liquid dock bind failed: ${it.javaClass.simpleName}") }
                result
            }
        // 2026-12-21：setTabs() 清图标缓存后重新触发主题图标预热（见 [tabEpoch]）。
        runCatching {
            val setTabs = type.getMethod("setTabs", java.util.List::class.java)
            xp.hook(setTabs)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, "$SIG/setTabs"))
                .intercept { chain ->
                    val result = chain.proceed()
                    tabEpoch.incrementAndGet()
                    result
                }
        }.onFailure { Logger.w("roam", "native liquid dock setTabs hook failed: ${it.javaClass.simpleName}") }
        runCatching {
            val main = Class.forName("tv.danmaku.bili.MainActivityV2", false, cl)
            val dispatch = main.getMethod("dispatchTouchEvent", MotionEvent::class.java)
            xp.hook(dispatch).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, "$SIG/drag"))
                .intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (activity == null || !main.isInstance(activity)) return@intercept chain.proceed()
                    val event = chain.getArg(0) as? MotionEvent ?: return@intercept chain.proceed()
                    if (NativeMenuDialog.isShowing(activity)) {
                        cachedBinding?.get()?.cancelHostGesture()
                        return@intercept chain.proceed()
                    }
                    val binding = bindingFor(activity) ?: return@intercept chain.proceed()
                    when (binding.gesture(event)) {
                        Gesture.START -> {
                            val cancel = MotionEvent.obtain(event)
                            try {
                                cancel.action = MotionEvent.ACTION_CANCEL
                                chain.proceed(arrayOf<Any?>(cancel))
                            } finally { cancel.recycle() }
                            true
                        }
                        Gesture.CONSUME -> true
                        Gesture.PASS -> chain.proceed()
                    }
                }
        }.onFailure { Logger.w("roam", "native liquid dock drag install failed: ${it.javaClass.simpleName}") }
        HookRegistry.register(HookRegistry.FEATURE_ROAM, SITE, SIG, true, true, "native bottom_navigation attach")

        // ★ 2026-12-31 9.26：宿主新增 `TabHost#getGarbBackgroundExtraHeight()`，用它把「装扮背景」往下延伸
        //   —— TabHost 高度 266→373（9.25 对照实测），并在手势条区多画一条 `home_garb_navigation_background`。
        //   真机表现就是「底栏比原来高一截 + 手势条那块出现一条被拉伸的彩带」。
        //   这里让它返回 0，底栏回到 9.25 的高度；装扮背景/胶囊/玻璃这些观感一律不动。
        runCatching {
            val tabHost = Class.forName("com.bilibili.lib.homepage.widget.TabHost", false, cl)
            val extra = tabHost.getDeclaredMethod("getGarbBackgroundExtraHeight")
            extra.isAccessible = true
            xp.hook(extra)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, "dock.garb_extra_zero"))
                .intercept { 0 }
            Logger.i("roam", "bottom dock: getGarbBackgroundExtraHeight() -> 0 (9.26 装扮背景延伸已关闭)")
        }.onFailure {
            Logger.d("roam", "bottom dock: garb extra hook skipped (${it.javaClass.simpleName})")
        }
    }


    private enum class Gesture { PASS, START, CONSUME }

    private class Binding(
        private val host: ViewGroup,
        private val row: ViewGroup,
        private val divider: View,
        private val custom: View,
        private val currentItem: () -> Int,
    ) : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        /** 主题底栏的全宽背景 `tab_background`（`TabHost.f`），主题模式下被整层透明化。 */
        private val background: View get() = host.findViewById<View>(BACKGROUND_ID) ?: custom
        private var backgroundAlpha: Float? = null
        /** 液态底栏开启时被缩放的图标视图（恢复时归位）。 */
        private val iconOriginal = java.util.IdentityHashMap<View, Unit>()
        /** 液态底栏开启时被上提的 tab 文字（恢复时归位）。 */
        private val textOriginal = java.util.IdentityHashMap<View, Unit>()
        /** 主题模式下被改过的 tab 文字原色（切回默认底栏时还原）。 */
        private val textColorOriginal = java.util.IdentityHashMap<android.widget.TextView, Int>()
        /** 当前是否主题模式（`tab_background` 可见 = 主题底栏）。 */
        private var themed = false
        private val store = Prefs.checkedBackupStore()
        private val preference = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == Prefs.K_MASTER || key == Prefs.K_FEAT_ROAM || key == Prefs.K_ROAM_BOTTOM_LIQUID_DOCK || key == Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT || key == Prefs.K_ROAM_IMMERSIVE_NAV) {
                refreshPreference()
            }
        }
        private val coords = IntArray(2)
        private val tabCoords = IntArray(2)
        private var observer: ViewTreeObserver? = null
        private var glassEnabled = false
        private var immersiveNav = false
        private var cleanBadges = false
        private val hiddenBadges = IdentityHashMap<View, Float>()
        private var material: NativeDockOptics? = null
        private var glass: Drawable? = null
        private var originalBg: Drawable? = null
        private var lens: Drawable? = null
        private var dividerAlpha: Float? = null
        private var lastPill: HostLiquidDockLayout.Indicator? = null
        /** 复用折射墨迹 bitmap（切 tab 时不再每次新建）。 */
        private var inkBuf: Bitmap? = null
        private var inkStamp: String = ""
        private var lastRailOrigin: Int? = null
        private var railLayout: DockRailLayout? = null
        /** 隐藏「装扮背景延伸条」(home_garb_navigation) 的已隐藏次数（只报前几次）。 */
        private var garbNaviHidden = 0
        private var mallFeed: ViewGroup? = null
        private var mallClipToPadding = true
        private val page: View? get() = (host.parent as? ViewGroup)?.findViewById(CONTENT_ID)
        private data class Foreground(val original: Drawable, val quiet: Drawable)
        private val foregrounds = IdentityHashMap<View, Foreground>()
        private var sampling: DockPageStrip? = null
        private val touchSlop = ViewConfiguration.get(host.context).scaledTouchSlop
        private var pointer = -1
        private var dragging = false
        private var discardDrag = false
        private var startX = 0f
        private var startY = 0f
        private var lastX = 0f
        private var lastAt = 0L
        private var speed = 0f
        private val touchOrigin = IntArray(2)
        /** 2026-12-16 性能第五轮：onPreDraw 的节流状态（见 [onPreDraw] 注释）。 */
        private var lastBadgeAt = 0L
        private var lastMallLookupAt = 0L
        private var mallStock = 0
        private var lastThemeAt = 0L
        private var lastRailKey = ""
        private var lastThemed = false

        /**
         * 9.26 判据：宿主 TabHost 由它自己按子 View 算高度（9.25=266px / 行 224px，9.26=373px）。
         * 这种宿主上不撑高，改由 [DockRailLayout] 直接写回 9.25 实测高度（行高 64dp + lift 12dp = 76dp）。
         */
        private fun hostTallerThanRail(): Boolean = runCatching {
            host.javaClass.declaredMethods.any { it.name == "getGarbBackgroundExtraHeight" } ||
                host.height > (row.height.coerceAtLeast(1) * 1.2f).toInt()
        }.getOrDefault(false)

        fun isHostAttached(): Boolean = host.isAttachedToWindow

        /**
         * 隐藏宿主底栏下方那条「装扮背景延伸条」(`app:id/home_garb_navigation_background`)。
         *
         * 它宽 1440、高 84，正好铺在手势条区域，把装扮图按 FIT_XY 拉伸 ⇒ 视觉上是一条彩色变形带。
         * 用户要求手势条那一行「原样显示实时内容」⇒ 这层必须不显示，改由内容自己铺到屏幕底
         * （见 [extendContentUnderNavBar]）。宿主会随装扮刷新把它重新设回可见，所以每帧检查。
         */
        private fun hideGarbNaviBand() {
            // 真机层级（9.26 dump）：TabHost → … → content_layout → RootFrameLayout#drawer，
            // 而 `home_garb_navigation_background` 是 **drawer 的直接子**（与 TabHost 不同父、差 2~3 层）。
            // 所以沿着 host 往上找最多 6 层父容器，每层扫一遍直接子，命中前缀即隐藏。
            var node: View = host
            var depth = 0
            var n = 0
            while (depth < 6) {
                val parent = node.parent as? ViewGroup ?: break
                for (i in 0 until parent.childCount) {
                    val child = parent.getChildAt(i) ?: continue
                    if (child === node) continue
                    val id = child.id
                    if (id == View.NO_ID) continue
                    val name = runCatching { child.resources.getResourceEntryName(id) }.getOrNull() ?: continue
                    if (!name.startsWith("home_garb_navigation")) continue
                    if (child is android.widget.ImageView && child.visibility != View.GONE) {
                        child.visibility = View.GONE
                        n++
                    }
                }
                node = parent
                depth++
            }
            if (n > 0) {
                garbNaviHidden += n
                if (garbNaviHidden <= 9) Logger.i("roam", "garb navi band hidden: $n (home_garb_navigation*)")
            }
            // 用户要求：手势条那一行必须**原样显示实时内容**（不要玻璃、不要加色）。
            // 宿主那层拉伸装扮图置 GONE 后，再把内容真正铺到屏幕底（见 extendContentUnderNavBar）。
            if (glassEnabled || immersiveNav) {
                extendContentUnderNavBar()
                // ★ 2026-12-31「小白条沉浸」：窗口导航条透明 + 关掉系统对比度遮罩，白条浮在实时内容上。
                applyImmersiveNavigationBar()
            }
        }

        // 小白条沉浸（内容铺到屏幕底）改过的宿主参数原始值，关闭开关/视图分离时还原。
        private var navCoord: ViewGroup? = null
        private var navCoordOrigHeight = Int.MIN_VALUE
        private var navClipParent: ViewGroup? = null
        private var navClipParentOrig = true
        private var navHostOrigBottomMargin = Int.MIN_VALUE

        private fun navBarInset(): Int = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                host.rootView?.rootWindowInsets
                    ?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
            } else 0
        }.getOrDefault(0)

        /**
         * 2027-01-01「小白条沉浸」：把首页内容真正铺到屏幕底（手势条那一行），让那一行显示实时滚动的内容。
         *
         * 根因（真机 dump 实证）：
         *   - 9.26 宿主把 `content_layout` 的 paddingBottom 设成导航条高度（84px），且 clipToPadding=true
         *     ⇒ 即使把 CoordinatorLayout 撑到屏幕高，子视图仍被裁在 3084（= 屏幕高 − 84）；
         *   - `home_garb_navigation_background` 把装扮图 FIT_XY 拉伸铺在 3084~3168（彩色变形带）。
         *
         * 做法（只改布局参数，不动宿主结构）：
         *   1) `content_layout.clipToPadding = false`（解除 3084 的裁剪）；
         *   2) CoordinatorLayout 高度 → 屏幕高（内容链 match_parent 自动跟着到屏幕底）；
         *   3) TabHost 加 bottomMargin = 导航条高度，底栏位置保持不动。
         */
        private fun extendContentUnderNavBar() {
            val root = host.rootView ?: return
            val screenH = root.height
            if (screenH <= 0) return
            val navH = navBarInset()
            if (navH <= 0) return
            val coord = host.parent as? ViewGroup ?: return
            val clipParent = coord.parent as? ViewGroup
            if (clipParent != null && clipParent.clipToPadding) {
                if (navClipParent == null) {
                    navClipParent = clipParent
                    navClipParentOrig = clipParent.clipToPadding
                }
                clipParent.clipToPadding = false
            }
            val clp = coord.layoutParams
            if (clp != null) {
                if (navCoord == null) {
                    navCoord = coord
                    navCoordOrigHeight = clp.height
                }
                if (clp.height != screenH) {
                    clp.height = screenH
                    coord.layoutParams = clp
                }
            }
            val hlp = host.layoutParams as? ViewGroup.MarginLayoutParams
            if (hlp != null) {
                if (navHostOrigBottomMargin == Int.MIN_VALUE) navHostOrigBottomMargin = hlp.bottomMargin
                if (hlp.bottomMargin != navH) {
                    hlp.bottomMargin = navH
                    host.layoutParams = hlp
                }
            }
        }

        /**
         * 2027-01-01：宿主在切页 / 从详情页返回后会重新设置 navigationBarColor（我的页、回首页时都会），
         * 只在绑定那一刻设一次不够 —— 这里每帧（onPreDraw）检查，被改回去就立刻再设回透明。
         */
        private fun applyImmersiveNavigationBar() {
            val activity = contextActivity(host) ?: return
            runCatching {
                val w = activity.window ?: return@runCatching
                var changed = false
                if (w.navigationBarColor != android.graphics.Color.TRANSPARENT) {
                    w.navigationBarColor = android.graphics.Color.TRANSPARENT
                    changed = true
                }
                if (android.os.Build.VERSION.SDK_INT >= 29 && w.isNavigationBarContrastEnforced) {
                    w.isNavigationBarContrastEnforced = false
                    changed = true
                }
                if (changed) Logger.i("roam", "navigation bar: transparent + contrast off (immersive dock)")
            }
        }

        private fun contextActivity(view: View): android.app.Activity? {
            var c: android.content.Context? = view.context
            var depth = 0
            while (c != null && depth < 6) {
                if (c is android.app.Activity) return c
                c = (c as? android.content.ContextWrapper)?.baseContext
                depth++
            }
            return null
        }

        init {
            host.addOnAttachStateChangeListener(this)
            store.registerOnSharedPreferenceChangeListener(preference)
            refreshPreference()
        }

        private fun refreshPreference() {
            val roam = RoamFeature.enabled()
            glassEnabled = roam && Prefs.bool(Prefs.K_ROAM_BOTTOM_LIQUID_DOCK)
            cleanBadges = roam && Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
            immersiveNav = roam && Prefs.bool(Prefs.K_ROAM_IMMERSIVE_NAV)
            if (!glassEnabled) restore()
            if (!cleanBadges) restoreBadges()
            if (glassEnabled || cleanBadges || immersiveNav) {
                if (observer?.isAlive != true) {
                    observer = host.viewTreeObserver.also { it.addOnPreDrawListener(this) }
                }
                host.invalidate()
            } else {
                stopObserving()
            }
        }

        override fun onPreDraw(): Boolean {
            // ★ 2026-12-16 性能第五轮：这里是 ViewTreeObserver 的全局预绘制回调 ——
            //   宿主**每一帧**（滚动、视频、任何动画）都会跑。原来每帧都在做全量状态同步：
            //   `findViewById` 遍历整棵页面树找商城 feed、每个 tab 找角标、反射读 currentItem、
            //   主题分支每帧解析一次装扮 JSON 并 setTextColor……
            //   现在按「状态变了才做」+ 时间片节流，稳态每帧只剩几次字段比较。
            val now = android.os.SystemClock.uptimeMillis()
            // ★ 2026-12-31：宿主在底栏下方多画了一条 `home_garb_navigation`（装扮背景延伸条），
            //   它把装扮图拉伸铺在手势条那 84px 上 —— 真机就是「底栏下方一条彩色变形带」。
            //   这里只把那**一层**隐藏，底栏本身（结构/宽度/高度/样式）一律不碰。与液态玻璃开关无关。
            // 宿主会随装扮刷新把这层重新设回可见，所以这里**每帧**强制隐藏（只遍历不到 6 层、子 View 极少）。
            if (host.isShown) {
                hideGarbNaviBand()
            }
            if (cleanBadges && host.isShown && now - lastBadgeAt >= 250L) {
                lastBadgeAt = now
                updateBadges()
            }
            themed = background.isShown
            // 与 9.25 行为一致：主题底栏时把宿主那层 `tab_background` 透明化，交给我们的玻璃/胶囊来画。
            if (!glassEnabled) {
                restore()
            } else if (host.isShown) {
                if (themed) {
                    if (backgroundAlpha == null) backgroundAlpha = background.alpha
                    if (background.alpha != 0f) background.alpha = 0f
                    if (divider.alpha != 0f) { dividerAlpha = divider.alpha; divider.alpha = 0f }
                } else if (backgroundAlpha != null) {
                    background.alpha = backgroundAlpha!!
                    backgroundAlpha = null
                }
                val holder = row.parent as? View
                if (holder != null && holder.layoutParams is FrameLayout.LayoutParams && row.layoutParams is LinearLayout.LayoutParams) {
                    // 尺寸/子项数没变就不用重算（原来每帧都算一遍 nativeRail）。
                    val railKey = "${host.width}:${row.width}:${row.height}:${row.childCount}"
                    if (railKey != lastRailKey) {
                        lastRailKey = railKey
                        val layout = railLayout ?: DockRailLayout(host, row, holder).also { railLayout = it }
                        layout.apply(row.resources.displayMetrics.density, divider.height, keepHostHeight = hostTallerThanRail())
                    }
                }
                updateMaterial()
                updateMallFeedEdge(now)
                quietPressFeedback()
                val themeChanged = themed != lastThemed
                lastThemed = themed
                if (themed) {
                    // 主题图标缩放 / 预加载 / 文字色：换主题或布局变了才需要，稳态 300ms 一次兜底。
                    if (themeChanged || now - lastThemeAt >= 300L) {
                        lastThemeAt = now
                        scaleThemeIcons()
                        preloadThemeIcons()
                        applyThemeTextColors()
                    }
                } else if (themeChanged || iconOriginal.isNotEmpty() || textColorOriginal.isNotEmpty()) {
                    restoreThemeIcons()
                    restoreThemeTextColors()
                }
                if (!row.isLayoutRequested && !host.isLayoutRequested && row.width > 0 && row.height > 0) updateSelection()
            }
            return true
        }

        /**
         * 预加载主题图标。
         *
         * 根因（`TabHost.o` / `TabHost.m` 反编译 + 真机）：主题的**选中态图标**如果是 `.svga`
         * 或远程 PNG，宿主第一次点它时才异步 `SVGAParser.parse` / `BiliImageLoader`；解析
         * 完成前 `SVGAImageView` 没有新图、旧图又被 `clearAnimation` 清掉 → 视觉上先消失
         * 再出现。只有「选中态图标不是静态 PNG」的主题才会这样，所以用户看到「部分主题」。
         *
         * 这里在底栏绑定时用**离屏临时 View** 把每个 tab 的普通/选中图标都走一遍宿主的
         * `m()`/`n()`（PNG）与 `p()`/`o()`（SVGA 动画解析，9.24 叫 p、9.21 叫 o）加载，
         * 把 drawable 填进 `TabHost.m` 缓存；真正点击时直接命中缓存，瞬时切到选中态。
         * 临时 View 的 `isSelected` 必须与请求的 `z` 一致，否则宿主回调会提前 return。
         * ★ 2026-12-21：宿主 `setTabs()` 会清空该缓存，所以 [tabEpoch] 变化后要重新预热。
         */
        private var preloadedKey = ""
        /** 已预热到的 [tabEpoch]；宿主 setTabs() 自增 epoch 后这里不等 ⇒ 重新预热。 */
        private var preloadedEpoch = -1

        private fun preloadThemeIcons() {
            val tabs = runCatching {
                host.javaClass.getMethod("getTabs").invoke(host) as? List<*>
            }.getOrNull() ?: return
            if (tabs.isEmpty()) return
            val loader = host.javaClass.classLoader
            val hCls = runCatching {
                Class.forName("com.bilibili.lib.homepage.widget.TabHost\$h", false, loader)
            }.getOrNull() ?: runCatching {
                Class.forName("com.bilibili.lib.homepage.widget.h", false, loader)
            }.getOrNull() ?: return
            val svgaCls = runCatching {
                Class.forName("com.opensource.svgaplayer.SVGAImageView", false, loader)
            }.getOrNull() ?: return
            // 9.24 的 tab 模型字段名整体重排（9.21 的 m/l/d/e 不存在了），
            // 不猜字段名：从实例 String 字段里挑出图标来源（.svga / hdslb / file:// / http）。
            // ★ 2026-12-21：旧实现只认 http(s) —— 9.24 的 SVGA 主题图标是本地 file:// 路径，
            //   全被过滤掉，key 恒为空、SVGA 也从未预热。现在本地路径也算进 key。
            fun iconSources(tab: Any?): List<String> {
                if (tab == null) return emptyList()
                return runCatching {
                    tab.javaClass.fields
                        .asSequence()
                        .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }
                        .filter { it.type == String::class.java }
                        .sortedBy { it.name }
                        .mapNotNull { f -> runCatching { f.get(tab) as? String }.getOrNull()?.trim() }
                        .filter {
                            it.isNotEmpty() && (
                                it.contains(".svga", true) || it.contains("hdslb", true) ||
                                    it.startsWith("file:", true) || it.startsWith("http", true) ||
                                    it.startsWith("//") || it.startsWith("/")
                                )
                        }
                        .distinct()
                        .take(8)
                        .toList()
                }.getOrDefault(emptyList())
            }
            val sourcesByTab = tabs.map { iconSources(it) }
            val key = sourcesByTab.joinToString("|") { it.joinToString(",") }
            val epoch = tabEpoch.get()
            if (key == preloadedKey && epoch == preloadedEpoch) return

            // PNG 面：9.21 叫 m(...)，9.24 改名 n(ImageView,h,boolean,int,int)
            val imgMethod = listOf("m", "n").firstNotNullOfOrNull { name ->
                runCatching {
                    host.javaClass.getMethod(
                        name, android.widget.ImageView::class.java, hCls,
                        Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    )
                }.getOrNull()
            }
            // ★ 2026-12-21：SVGA 面。9.24 的 o(Context, SVGAImageView, String, h, int) 只解
            //   本地静态图（BitmapFactory.decodeFile），不解析动画；真正解析 SVGA 的是
            //   p(SVGAImageView, boolean, int, h)（9.21 里叫 o）。旧预热只调 o(...) 且只挑
            //   http URL ⇒ SVGA 主题图标（file://）从未被预热。这里改为直接调宿主自己的
            //   p()（回退 o()），用临时 SVGAImageView 触发普通/选中态解析，完成后
            //   SVGADrawable 进宿主 m 缓存，切到「关注」页即可命中。
            val svgaPlay = listOf("p", "o").firstNotNullOfOrNull { name ->
                runCatching {
                    host.javaClass.getMethod(
                        name, svgaCls, Boolean::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType, hCls,
                    )
                }.getOrNull()
            }
            // 方法一个都没解析出来时不写 preloadedKey，下一轮还能重试。
            if (imgMethod == null && svgaPlay == null) return
            preloadedKey = key
            preloadedEpoch = epoch
            val ctx = host.context
            val normalImg = android.widget.ImageView(ctx).apply { isSelected = false }
            val selectedImg = android.widget.ImageView(ctx).apply { isSelected = true }
            val color = com.bilipnp.app.ui.nativeui.UiTheme.primary(ctx)
            for ((i, t) in tabs.withIndex()) {
                if (t == null) continue
                runCatching { imgMethod?.invoke(host, normalImg, t, false, i, color) }
                runCatching { imgMethod?.invoke(host, selectedImg, t, true, i, color) }
                if (svgaPlay != null) {
                    for (selected in booleanArrayOf(false, true)) {
                        val tmp = runCatching {
                            // SVGAImageView 继承 ImageView；按 ImageView 持有才能调 clearAnimation/setImageDrawable
                            svgaCls.getConstructor(android.content.Context::class.java).newInstance(ctx)
                                as? android.widget.ImageView
                        }.getOrNull() ?: continue
                        runCatching { svgaPlay.invoke(host, tmp, selected, i, t) }
                        // 解析完成后宿主会在临时视图上 startAnimation()；它不在窗口里，
                        // 留着会离屏空转。分几个时间点清掉动画/drawable（宿主 m 缓存里的
                        // SVGADrawable 不受影响）。
                        for (delay in longArrayOf(1200L, 2500L, 4000L, 6000L, 9000L)) {
                            host.postDelayed({
                                runCatching {
                                    tmp.clearAnimation()
                                    tmp.setImageDrawable(null)
                                }
                            }, delay)
                        }
                    }
                }
            }
            Logger.i(
                "roam",
                "bottom liquid dock preloaded theme icons (${tabs.size} tabs, epoch=$epoch, " +
                    "png=${imgMethod != null} svga=${svgaPlay != null})",
            )
        }

        /**
         * 底栏图标缩小
         * + 「改来改去的图标大小一点变化没有啊」）。
         *
         * 两轮没生效的原因（真机 dumpsys 实证）：
         * 1. 改 `icon_layout` 的 LayoutParams：宿主每次重绑都恢复 210×158；
         * 2. 对 `icon_layout` 做 scaleX/scaleY：宿主在 `TabHost.p()` 里给它设了
         *    动画/变换（`..S.....` 标志位 = PFLAG3_...），且 `themed` 判定要求
         *    `custom` 不可见——本机 9.21 上 `custom`（0x7f0941e3）与 `tab_background`
         *    是**同一个 View**，`themed` 永远为 false，分支根本没进。
         *
         * 现在直接缩放**真正画图标的 `tab_svg`**（SVGAImageView）/ `tab_icon`（BiliImageView），
         * 不再区分主题/默认模式：液态底栏开启就一律按 ICON_SCALE 缩小、垂直贴近文字。
         */
        private fun scaleThemeIcons() {
            val density = row.resources.displayMetrics.density
            for (i in 0 until row.childCount) {
                val tab = row.getChildAt(i) as? ViewGroup ?: continue
                val icon = tab.findViewById<View>(ICON_LAYOUT_ID) ?: continue
                // 容器 210×158：以底边中线为锚点缩小 → 图标底边不动、顶边下移，
                // 缩出的 ~57px 全部留给上方，文字（y=163）与图标之间自然拉开。
                val target = icon.findViewById<View>(SVG_ID)?.takeIf { it.visibility == View.VISIBLE }
                    ?: icon.findViewById<View>(ICON_ID)?.takeIf { it.visibility == View.VISIBLE }
                    ?: icon
                iconOriginal[target] = Unit
                // 210×158 以中心为锚点缩放：图标实际占高 = 158×ICON_SCALE。
                target.pivotX = target.width / 2f
                target.pivotY = target.height / 2f
                target.scaleX = ICON_SCALE
                target.scaleY = ICON_SCALE
                //   布局事实（dumpsys）：胶囊内 row 高 224，icon_layout 0..158，文字 163..214。
                //   现在把图标和文字当成一个整体在 224 内垂直居中，中间只留 ICON_TEXT_GAP：
                //   整体高 = 158×s + ICON_TEXT_GAP + 文字高(51)；图标顶边 = (224 - 整体高)/2，
                //   文字上移 = 163 - (图标顶边 + 158×s + ICON_TEXT_GAP)。
                val scaled = target.height * ICON_SCALE
                val text = tab.findViewById<View>(TEXT_ID)
                val textH: Float = text?.height?.takeIf { it > 0 }?.toFloat() ?: (15f * density)
                val gap = ICON_TEXT_GAP * density
                val block = scaled + gap + textH
                val top = ((row.height - block) / 2f).coerceAtLeast(0f)
                target.translationY = top - (target.height - scaled) / 2f
                if (text != null) {
                    textOriginal[text] = Unit
                    text.translationY = (top + scaled + gap) - text.top
                }
            }
        }

        private fun restoreThemeIcons() {
            for (icon in iconOriginal.keys) {
                icon.scaleX = 1f
                icon.scaleY = 1f
                icon.translationY = 0f
            }
            iconOriginal.clear()
            for (text in textOriginal.keys) text.translationY = 0f
            textOriginal.clear()
        }

        /** 主题底栏下 tab 文字的颜色：读当前 Garb 的 tailIconColor / tailIconColorSelected。 */
        private fun applyThemeTextColors() {
            // 只有主题模式才改文字色；默认底栏由宿主自己上色（`TabHost.i()`）。
            // 旧判断 `custom.visibility == VISIBLE` 在本机永远成立不了（`custom` 与
            // `tab_background` 是同一个 View，默认模式是 GONE），于是关闭皮肤后
            // 仍拿上一套 `theme_garb` 的颜色去覆盖默认文字 —— 深色主题色落在默认底栏上
            // 就是「只有图标没有文字」。改为由调用方按 `themed` 决定是否进入。
            if (!themed) return
            val garb = runCatching { org.json.JSONObject(Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB)) }.getOrNull()
            //   文字色用的是 `tailIconColor`（图标 tint），有些主题的图标色是透明/近背景色，
            //   文字直接消失。宿主的文字色字段是 `tailColor`（普通）/ `tailSelectedColor`
            //   （选中，`Garb.getTailSelectedColor()`），这里按 文字色 → 图标色 → 模块文字色
            //   依次回落，保证文字始终可见。
            val normal = argb(garb?.opt("tailColor"))?.takeIf { it != 0 }
                ?: argb(garb?.opt("tailIconColor"))?.takeIf { it != 0 }
                ?: com.bilipnp.app.ui.nativeui.UiTheme.text(host.context)
            val selected = argb(garb?.opt("tailSelectedColor"))?.takeIf { it != 0 }
                ?: argb(garb?.opt("tailColor"))?.takeIf { it != 0 }
                ?: argb(garb?.opt("tailIconColorSelected"))?.takeIf { it != 0 }
                ?: normal
            val night = argb(garb?.opt("tailColorNight"))?.takeIf { it != 0 }
                ?: argb(garb?.opt("tailIconColorNight"))?.takeIf { it != 0 }
            val nightSelected = argb(garb?.opt("tailSelectedColorNight"))?.takeIf { it != 0 }
                ?: argb(garb?.opt("tailColorNight"))?.takeIf { it != 0 }
                ?: argb(garb?.opt("tailIconColorSelectedNight"))?.takeIf { it != 0 }
                ?: selected
            val current = runCatching(currentItem).getOrNull() ?: return
            for (i in 0 until row.childCount) {
                val text = row.getChildAt(i).findViewById<android.widget.TextView>(TEXT_ID) ?: continue
                // 先记宿主原色，切回默认底栏时还原。
                if (!textColorOriginal.containsKey(text)) textColorOriginal[text] = text.currentTextColor
                // 夜间判定不直接引用宿主类（编译期不可见），用模块自己的 UiTheme 口径。
                val isNight = com.bilipnp.app.ui.nativeui.UiTheme.isDark(text.context)
                val sel = i == HostLiquidDockLayout.committedChildIndex(current, row.childCount)
                text.setTextColor(
                    when {
                        sel && isNight && nightSelected != null -> nightSelected
                        sel -> selected
                        isNight && night != null -> night
                        else -> normal
                    },
                )
            }
        }

        /** 撤掉主题文字色，恢复宿主原来的默认色。 */
        private fun restoreThemeTextColors() {
            if (textColorOriginal.isEmpty()) return
            for ((text, color) in textColorOriginal) text.setTextColor(color)
            textColorOriginal.clear()
        }

        /** 主题 JSON 里的颜色可能是 int、"#RRGGBB" 或 `{"alpha","red","green","blue"}`。 */
        private fun argb(v: Any?): Int? = runCatching {
            when (v) {
                is Number -> v.toInt()
                is org.json.JSONObject -> android.graphics.Color.argb(
                    (v.optDouble("alpha", 1.0) * 255).toInt(),
                    v.optInt("red"), v.optInt("green"), v.optInt("blue"),
                )
                is String -> v.removePrefix("#").toLong(16).let { (0xFF000000L or it).toInt() }
                else -> null
            }
        }.getOrNull()

        private fun updateBadges() {
            val iterator = hiddenBadges.entries.iterator()
            while (iterator.hasNext()) {
                val (badge, original) = iterator.next()
                if (!badge.isAttachedToWindow) {
                    if (badge.alpha == 0f) badge.alpha = original
                    iterator.remove()
                }
            }
            for (i in 0 until row.childCount) {
                val cell = row.getChildAt(i)
                val badge = cell.findViewById<View>(NUMBER_BADGE_ID)
                    ?: findBadgeView(cell)
                    ?: continue
                if (badge.alpha == 0f) continue
                hiddenBadges[badge] = badge.alpha
                badge.alpha = 0f
            }
        }

        /** 9.24 兜底：角标不一定挂在 `bili_badge_view` 上，按类名/资源名找。 */
        private fun findBadgeView(cell: View): View? {
            if (cell.javaClass.simpleName.contains("Badge")) return cell
            if (cell is ViewGroup) {
                for (i in 0 until cell.childCount) {
                    findBadgeView(cell.getChildAt(i))?.let { return it }
                }
            }
            return null
        }

        private fun restoreBadges() {
            for ((badge, alpha) in hiddenBadges) if (badge.alpha == 0f) badge.alpha = alpha
            hiddenBadges.clear()
        }

        private fun updateMallFeedEdge(now: Long) {
            // ★ 2026-12-16 性能第五轮：`page.findViewById(MALL_ROOT_ID)` 会遍历整棵页面树，
            //   原来每帧都做一遍。现在：已经盯住的 feed 每帧只做 isShown/字段比较；
            //   没找到时 500ms 才搜一次（切到会员购 tab 最多晚 0.5s 生效，无感）。
            val tracked = mallFeed
            if (tracked != null) {
                if (!tracked.isAttachedToWindow || !tracked.isShown || mallStock <= 0 ||
                    tracked.paddingBottom != mallStock) {
                    restoreMallFeedEdge()
                    return
                }
                if (tracked.clipToPadding) tracked.clipToPadding = false
                return
            }
            if (now - lastMallLookupAt < 500L) return
            lastMallLookupAt = now
            val feed = page?.findViewById<View>(MALL_ROOT_ID)?.takeIf { it.isShown }
                ?.findViewById<ViewGroup>(MALL_FEED_ID)?.takeIf { it.isShown } ?: return
            // HomeFragmentV3 reserves the former opaque 48dp dock with RecyclerView padding.
            // Keep the scroll clearance for the last item, but let cards draw through it.
            val stock = feed.resources.getDimensionPixelOffset(STOCK_DOCK_HEIGHT_RES)
            if (stock <= 0 || feed.paddingBottom != stock) return
            if (feed.clipToPadding) {
                mallClipToPadding = feed.clipToPadding
                mallFeed = feed
                mallStock = stock
                Logger.i("roam", "bottom liquid dock mall feed: draw through stock padding=${feed.paddingBottom}px")
                feed.clipToPadding = false
                sampling?.request()
            }
        }

        private fun restoreMallFeedEdge() {
            val feed = mallFeed ?: return
            mallFeed = null
            mallStock = 0
            if (!feed.clipToPadding) feed.clipToPadding = mallClipToPadding
        }

        private fun quietPressFeedback() {
            val old = foregrounds.entries.iterator()
            while (old.hasNext()) {
                val (view, saved) = old.next()
                if (view.parent !== row || view.foreground !== saved.quiet) {
                    if (view.foreground === saved.quiet) view.foreground = saved.original
                    old.remove()
                }
            }
            val density = row.resources.displayMetrics.density
            for (i in 0 until row.childCount) {
                val tab = row.getChildAt(i)
                val ripple = tab.foreground as? RippleDrawable ?: continue
                // Replace only the verified host foreground ripple. Pressed draws nothing; a
                // keyboard-focused tab still has a non-flashing outline. Clicks stay on the host.
                val radius = 22f * density
                val outline = GradientDrawable().apply {
                    cornerRadius = radius
                    setColor(Color.TRANSPARENT)
                    setStroke((density * 1.5f).toInt().coerceAtLeast(1), 0xFFA9B8CD.toInt())
                }
                val quiet = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), outline)
                    addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
                }
                tab.foreground = quiet
                foregrounds[tab] = Foreground(ripple, quiet)
            }
        }

        private fun updateMaterial() {
            val live = material
            if (live != null) {
                // 9.21 TabHost.r() reapplies the default theme color, including on page/garb changes.
                // A host repaint is not a new rail; keep the optics, sampling and spring state.
                if (row.background !== glass) {
                    originalBg = row.background
                    (originalBg as? ColorDrawable)?.color?.takeIf { Color.alpha(it) == 255 }?.let(live::hostTone)
                    row.background = glass
                }
                updateLens(live)
                if (divider.alpha != 0f) { dividerAlpha = divider.alpha; divider.alpha = 0f }
                return
            }
            val tone = (row.background as? ColorDrawable)?.color?.takeIf { Color.alpha(it) == 255 }
            originalBg = row.background
            val optics = NativeDockOptics(row.context, row)
            tone?.let(optics::hostTone)
            sampling = DockPageStrip(row, optics::backdrop, hostImages = true).also { it.source(page) }
            val drawable = object : Drawable() {
                override fun draw(canvas: Canvas) = optics.drawMaterial(canvas)
                override fun setAlpha(alpha: Int) = Unit
                override fun setColorFilter(colorFilter: ColorFilter?) = Unit
                @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
            }
            material = optics
            glass = drawable
            row.background = drawable
            updateLens(optics)
            if (dividerAlpha == null) dividerAlpha = divider.alpha
            divider.alpha = 0f
            Logger.i("roam", "bottom liquid dock applied: native TabHost, items=${row.childCount}, size=${row.width}x${row.height}")
        }

        private fun updateLens(optics: NativeDockOptics) {
            // A host foreground always wins. If the host clears it later, reuse our layer
            // without rebuilding the material or interrupting the moving capsule.
            if (row.foreground != null) return
            val overlay = lens ?: object : Drawable() {
                override fun draw(canvas: Canvas) = optics.drawHostLens(canvas)
                override fun setAlpha(alpha: Int) = Unit
                override fun setColorFilter(colorFilter: ColorFilter?) = Unit
                @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
            }.also { lens = it }
            row.foreground = overlay
        }

        private fun updateSelection() {
            val optics = material ?: return
            // Both TabHost.a.onClick and TabHost.w commit getCurrentItem(). A reused child may
            // still have a stale isSelected flag after setTabs; the committed index is authoritative.
            val current = runCatching(currentItem).getOrNull() ?: return
            val index = HostLiquidDockLayout.committedChildIndex(current, row.childCount) ?: return
            val tab = row.getChildAt(index) ?: return
            if (tab.isLayoutRequested) return
            row.getLocationInWindow(coords)
            val former = lastRailOrigin
            val origin = coords[0]
            val delta = if (former == null) 0 else former - origin
            val previous = if (former == null) lastPill else lastPill?.let {
                HostLiquidDockLayout.translateX(it, former, origin)
            }
            val unselectable = tab.visibility != View.VISIBLE || tab.findViewById<View>(PUBLISH_ID)?.visibility == View.VISIBLE
            if (!unselectable) tab.getLocationInWindow(tabCoords)
            val pill = if (unselectable) null else HostLiquidDockLayout.measuredIndicator(row.width, row.height,
                row.resources.displayMetrics.density, tabCoords[0] - origin, tabCoords[1] - coords[1], tab.width, tab.height)
            if (pill == null && !unselectable) return // Preserve the prior capsule until cells are really measured.
            val motion = UiPrefs.motionOn()
            val placement = HostLiquidDockLayout.placement(previous, pill, motion = motion)
            if (delta != 0 && placement != HostLiquidDockLayout.Placement.CLEAR) optics.rebaseHostX(delta.toFloat())
            if (!dragging || discardDrag) {
                when (placement) {
                    HostLiquidDockLayout.Placement.KEEP -> if (delta != 0 && pill != null) {
                        optics.place(pill.x, pill.y, pill.width, pill.height, animated = motion)
                    } else Unit
                    HostLiquidDockLayout.Placement.CLEAR -> optics.clearSelection()
                    HostLiquidDockLayout.Placement.SNAP, HostLiquidDockLayout.Placement.ANIMATE -> pill?.let {
                        val animated = placement == HostLiquidDockLayout.Placement.ANIMATE
                        if (animated && previous?.x != it.x) captureInk(optics)
                        optics.place(it.x, it.y, it.width, it.height, animated)
                    }
                }
                lastPill = pill
            } else {
                // Track the gesture in the painted capsule while keeping the latest resting target.
                lastPill = pill ?: previous
            }
            lastRailOrigin = origin
        }
        private fun captureInk(optics: NativeDockOptics) {
            if (lens == null || row.foreground !== lens || android.os.Build.VERSION.SDK_INT < 33 || !UiPrefs.values.refractionOn || row.width < 8 || row.height < 8) return
            val scale = minOf(1f, 960f / row.width, 192f / row.height)
            // ★ 2026-12-14 性能：原来每次切 tab 都 `Bitmap.createBitmap` + 逐个子 View `draw`，
            //   切页瞬间直接掉帧。这里做两件事：①按尺寸复用 bitmap；②只在内容真的可能变时才重建
            //   （tab 数量/宽度/选中态不变就复用上一张）。
            val w = (row.width * scale).toInt().coerceAtLeast(1)
            val h = (row.height * scale).toInt().coerceAtLeast(1)
            val stamp = "${row.width}x${row.height}:${row.childCount}:${lastPill?.x?.toInt()}:${lastPill?.width}"
            var ink = inkBuf
            if (ink == null || ink.isRecycled || ink.width != w || ink.height != h) {
                runCatching { ink?.recycle() }
                ink = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                inkBuf = ink
                inkStamp = ""
            }
            if (stamp == inkStamp) { optics.atlas(ink); return }
            val canvas = Canvas(ink)
            canvas.scale(ink.width.toFloat() / row.width, ink.height.toFloat() / row.height)
            for (i in 0 until row.childCount) {
                val tab = row.getChildAt(i)
                if (tab.visibility != View.VISIBLE) continue
                val save = canvas.save()
                try { canvas.translate(tab.x, tab.y); tab.draw(canvas) } finally { canvas.restoreToCount(save) }
            }
            inkStamp = stamp
            optics.atlas(ink)
        }

        fun gesture(event: MotionEvent): Gesture {
            val optics = material ?: return Gesture.PASS
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                finishDrag()
                if (!row.isShown || !UiPrefs.motionOn()) return Gesture.PASS
                row.getLocationOnScreen(touchOrigin)
                val x = event.rawX - touchOrigin[0]
                val y = event.rawY - touchOrigin[1]
                if (x < 0f || x >= row.width || y < 0f || y >= row.height || lastPill == null) return Gesture.PASS
                pointer = event.getPointerId(0)
                startX = x; startY = y; lastX = x; lastAt = event.eventTime; speed = 0f
                captureInk(optics)
                optics.contact(x, y, 0f, 0f)
                optics.press(true)
                return Gesture.PASS // Keep the host's tap action; only the glass geometry reacts.
            }
            if (pointer < 0) return Gesture.PASS
            val i = event.findPointerIndex(pointer)
            val x = event.rawX - touchOrigin[0] - event.x + if (i >= 0) event.getX(i) else event.x
            val y = event.rawY - touchOrigin[1] - event.y + if (i >= 0) event.getY(i) else event.y
            val dx = abs(x - startX)
            val dy = abs(y - startY)
            if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
                val consume = dragging
                val target = if (dragging && !discardDrag && action == MotionEvent.ACTION_UP && i >= 0 &&
                    x in 0f..row.width.toFloat() && y in -touchSlop.toFloat()..(row.height + touchSlop).toFloat()) {
                    nearestTab(x)
                } else null
                finishDrag()
                if (target != null && !target.isSelected) target.performClick()
                return if (consume) Gesture.CONSUME else Gesture.PASS
            }
            if (action == MotionEvent.ACTION_POINTER_DOWN || i < 0) {
                if (dragging) {
                    discardDrag = true
                    settle()
                    return Gesture.CONSUME
                }
                finishDrag()
                return Gesture.PASS
            }
            if (discardDrag) return Gesture.CONSUME
            if (action != MotionEvent.ACTION_MOVE) return if (dragging) Gesture.CONSUME else Gesture.PASS
            if (!dragging && dy > touchSlop && dy >= dx) {
                finishDrag()
                return Gesture.PASS
            }
            val started = !dragging && dx > touchSlop && dx > dy * 1.2f
            if (started) {
                dragging = true
                sampling?.finger(true)
                optics.contact(startX, startY, 0f, 0f)
            }
            if (!dragging) return Gesture.PASS
            val span = row.width.coerceAtLeast(1).toFloat()
            val dt = (event.eventTime - lastAt).coerceAtLeast(1).toFloat()
            val instantaneous = ((x - lastX) * 1000f / (dt * span * 2.4f)).coerceIn(-1f, 1f)
            speed = .55f * speed + .45f * instantaneous
            lastX = x; lastAt = event.eventTime
            optics.contact(x, y, (x - startX) / (span * .45f), speed)
            val pill = lastPill
            if (pill != null) {
                val inset = pill.width / 2f + 5f * row.resources.displayMetrics.density
                optics.place(x.coerceIn(inset, (span - inset).coerceAtLeast(inset)), pill.y, pill.width, pill.height,
                    animated = false, tracking = true)
            }
            return if (started) Gesture.START else Gesture.CONSUME
        }

        private fun nearestTab(x: Float): View? {
            var closest: View? = null
            var distance = Float.MAX_VALUE
            for (i in 0 until row.childCount) {
                val tab = row.getChildAt(i)
                if (tab.visibility != View.VISIBLE || !tab.isEnabled || !tab.hasOnClickListeners() ||
                    tab.findViewById<View>(PUBLISH_ID)?.visibility == View.VISIBLE) continue
                val dx = abs(x - (tab.x + tab.width / 2f))
                if (dx < distance) { distance = dx; closest = tab }
            }
            return closest
        }

        private fun settle() {
            sampling?.finger(false)
            val optics = material ?: return
            optics.press(false)
            lastPill?.let { optics.place(it.x, it.y, it.width, it.height, animated = true) }
        }

        fun cancelHostGesture() = finishDrag()

        private fun finishDrag() {
            if (pointer >= 0 && !discardDrag) {
                if (dragging) settle() else material?.press(false)
            }
            pointer = -1
            dragging = false
            discardDrag = false
        }

        /** 还原小白条沉浸改过的宿主布局参数（Coordinator 高度 / content_layout 裁剪 / TabHost 底边距）。 */
        private fun restoreNavStretch() {
            navClipParent?.let { v ->
                if (v.clipToPadding != navClipParentOrig) v.clipToPadding = navClipParentOrig
            }
            navClipParent = null
            navCoord?.let { v ->
                val lp = v.layoutParams
                if (lp != null && navCoordOrigHeight != Int.MIN_VALUE && lp.height != navCoordOrigHeight) {
                    lp.height = navCoordOrigHeight
                    v.layoutParams = lp
                }
            }
            navCoord = null
            navCoordOrigHeight = Int.MIN_VALUE
            val hlp = host.layoutParams as? ViewGroup.MarginLayoutParams
            if (hlp != null && navHostOrigBottomMargin != Int.MIN_VALUE && hlp.bottomMargin != navHostOrigBottomMargin) {
                hlp.bottomMargin = navHostOrigBottomMargin
                host.layoutParams = hlp
            }
            navHostOrigBottomMargin = Int.MIN_VALUE
        }

        private fun restore() {
            if (!immersiveNav) restoreNavStretch()
            restoreMallFeedEdge()
            finishDrag()
            sampling?.close()
            sampling = null
            railLayout?.restore()
            railLayout = null
            for ((tab, saved) in foregrounds) if (tab.foreground === saved.quiet) tab.foreground = saved.original
            foregrounds.clear()
            restoreThemeIcons()
            restoreThemeTextColors()
            backgroundAlpha?.let { if (background.alpha == 0f) background.alpha = it }
            backgroundAlpha = null
            val ours = glass ?: return
            if (row.background === ours) row.background = originalBg
            if (lens != null && row.foreground === lens) row.foreground = null
            lens = null
            material?.release()
            dividerAlpha?.let { if (divider.alpha == 0f) divider.alpha = it }
            glass = null
            originalBg = null
            dividerAlpha = null
            material = null
            lastPill = null
            lastRailOrigin = null
        }

        private fun stopObserving() {
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            observer = null
        }

        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            // A real window detach ends this binding; do not carry pixels across windows or recreated Activities.
            stopObserving()
            restore()
            restoreBadges()
            store.unregisterOnSharedPreferenceChangeListener(preference)
            host.removeOnAttachStateChangeListener(this)
            if (bindings[host]?.get() === this) bindings.remove(host)
        }
    }
}
