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
import io.github.libxposed.api.XposedInterface

/** Style the view-based 9.21 home frame without replacing the host tab controls. */
internal object NativeHostLiquidDock {
    private const val SITE = 176
    private const val SIG = "roam.bottom.liquid_dock(TabHost)"
    private const val HOST_ID = 0x7f09070d // bottom_navigation
    private const val ROW_ID = 0x7f090936 // container, under the divider's parent
    private const val DIVIDER_ID = 0x7f090722
    private const val CUSTOM_BG_ID = 0x7f0941e3
    private const val PUBLISH_ID = 0x7f091aa9
    private const val NUMBER_BADGE_ID = 0x7f090513 // bili_badge_view on the native bottom cell
    private const val CONTENT_ID = 0x7f090965 // direct sibling content hosts all five pages
    private const val MALL_ROOT_ID = 0x7f0928d7 // mall_fragment_root_view
    private const val MALL_FEED_ID = 0x7f091bad // id_feeds_list_view
    private const val STOCK_DOCK_HEIGHT_RES = 0x7f07017a // bottom_navigation_height
    private val bindings = WeakHashMap<View, WeakReference<Binding>>()

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val type = Class.forName("com.bilibili.lib.homepage.widget.TabHost", false, cl)
        val attached = type.getDeclaredMethod("onAttachedToWindow")
        val currentItem = type.getMethod("getCurrentItem").also { check(it.returnType == Integer.TYPE) }
        xp.hook(attached)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, SIG))
            .intercept { chain ->
                val result = chain.proceed()
                val host = chain.thisObject as? ViewGroup
                if (host != null && host.id == HOST_ID) runCatching {
                    val row = host.findViewById<ViewGroup>(ROW_ID) ?: return@runCatching
                    val divider = host.findViewById<View>(DIVIDER_ID) ?: return@runCatching
                    val custom = host.findViewById<View>(CUSTOM_BG_ID) ?: return@runCatching
                    check(row.parent === divider.parent)
                    if (bindings[host]?.get() == null) bindings[host] = WeakReference(Binding(host, row, divider, custom, { currentItem.invoke(host) as Int }))
                }.onFailure { Logger.w("roam", "native liquid dock bind failed: ${it.javaClass.simpleName}") }
                result
            }
        runCatching {
            val main = Class.forName("tv.danmaku.bili.MainActivityV2", false, cl)
            val dispatch = main.getMethod("dispatchTouchEvent", MotionEvent::class.java)
            xp.hook(dispatch).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE, "$SIG/drag"))
                .intercept { chain ->
                    val activity = chain.thisObject as? Activity
                    if (activity == null || !main.isInstance(activity)) return@intercept chain.proceed()
                    val host = activity.window?.peekDecorView()?.findViewById<View>(HOST_ID)
                    val binding = bindings[host]?.get() ?: return@intercept chain.proceed()
                    val event = chain.getArg(0) as? MotionEvent ?: return@intercept chain.proceed()
                    if (NativeMenuDialog.isShowing(activity)) {
                        binding.cancelHostGesture()
                        return@intercept chain.proceed()
                    }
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
    }

    private class RailLayout(private val host: ViewGroup, private val row: ViewGroup, private val rail: View) {
        private val holder = rail.layoutParams as FrameLayout.LayoutParams
        private val rowParams = row.layoutParams as LinearLayout.LayoutParams
        private val outer = host.layoutParams
        private val outerHeight = outer.height
        private val minimum = host.minimumHeight
        private val originalWidth = holder.width
        private val originalGravity = holder.gravity
        private val originalBottom = holder.bottomMargin
        private val originalRowHeight = rowParams.height
        private val measuredHeight = row.height

        fun apply(density: Float, dividerHeight: Int) {
            val desired = HostLiquidDockLayout.nativeRail(host.width, density, row.childCount, measuredHeight) ?: return
            val bottom = originalBottom + desired.lift
            val gravity = (originalGravity and Gravity.VERTICAL_GRAVITY_MASK).let {
                (if (it == 0) Gravity.BOTTOM else it) or Gravity.CENTER_HORIZONTAL
            }
            val requiredHeight = desired.height + dividerHeight + bottom + host.paddingTop + host.paddingBottom
            if (host.layoutParams === outer && outerHeight > 0 && outer.height != maxOf(outerHeight, requiredHeight)) {
                outer.height = maxOf(outerHeight, requiredHeight)
                host.layoutParams = outer
            } else if (outerHeight <= 0 && host.minimumHeight != maxOf(minimum, requiredHeight)) {
                host.minimumHeight = maxOf(minimum, requiredHeight)
            }
            if (rail.layoutParams === holder && (holder.width != desired.width || holder.bottomMargin != bottom || holder.gravity != gravity)) {
                holder.width = desired.width
                holder.bottomMargin = bottom
                holder.gravity = gravity
                rail.layoutParams = holder
            }
            if (row.layoutParams === rowParams && rowParams.height != desired.height) {
                rowParams.height = desired.height
                row.layoutParams = rowParams
            }
        }

        fun restore() {
            if (host.layoutParams === outer && outer.height != outerHeight) {
                outer.height = outerHeight
                host.layoutParams = outer
            }
            if (host.minimumHeight != minimum) host.minimumHeight = minimum
            if (rail.layoutParams === holder) {
                holder.width = originalWidth
                holder.gravity = originalGravity
                holder.bottomMargin = originalBottom
                rail.layoutParams = holder
            }
            if (row.layoutParams === rowParams) {
                rowParams.height = originalRowHeight
                row.layoutParams = rowParams
            }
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
        private val store = Prefs.checkedBackupStore()
        private val preference = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == Prefs.K_MASTER || key == Prefs.K_FEAT_ROAM || key == Prefs.K_ROAM_BOTTOM_LIQUID_DOCK || key == Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT) {
                refreshPreference()
            }
        }
        private val coords = IntArray(2)
        private val tabCoords = IntArray(2)
        private var observer: ViewTreeObserver? = null
        private var glassEnabled = false
        private var cleanBadges = false
        private val hiddenBadges = IdentityHashMap<View, Float>()
        private var material: NativeDockOptics? = null
        private var glass: Drawable? = null
        private var originalBg: Drawable? = null
        private var lens: Drawable? = null
        private var dividerAlpha: Float? = null
        private var lastPill: HostLiquidDockLayout.Indicator? = null
        private var lastRailOrigin: Int? = null
        private var railLayout: RailLayout? = null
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

        init {
            host.addOnAttachStateChangeListener(this)
            store.registerOnSharedPreferenceChangeListener(preference)
            refreshPreference()
        }

        private fun refreshPreference() {
            val roam = RoamFeature.enabled()
            glassEnabled = roam && Prefs.bool(Prefs.K_ROAM_BOTTOM_LIQUID_DOCK)
            cleanBadges = roam && Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
            if (!glassEnabled) restore()
            if (!cleanBadges) restoreBadges()
            if (glassEnabled || cleanBadges) {
                if (observer?.isAlive != true) {
                    observer = host.viewTreeObserver.also { it.addOnPreDrawListener(this) }
                }
                host.invalidate()
            } else {
                stopObserving()
            }
        }

        override fun onPreDraw(): Boolean {
            if (cleanBadges && host.isShown) updateBadges()
            if (!glassEnabled || custom.visibility == View.VISIBLE) {
                restore()
            } else if (host.isShown) {
                val holder = row.parent as? View
                if (holder != null && holder.layoutParams is FrameLayout.LayoutParams && row.layoutParams is LinearLayout.LayoutParams) {
                    val layout = railLayout ?: RailLayout(host, row, holder).also { railLayout = it }
                    layout.apply(row.resources.displayMetrics.density, divider.height)
                }
                updateMaterial()
                updateMallFeedEdge()
                quietPressFeedback()
                if (!row.isLayoutRequested && !host.isLayoutRequested && row.width > 0 && row.height > 0) updateSelection()
            }
            return true
        }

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
                val badge = row.getChildAt(i).findViewById<View>(NUMBER_BADGE_ID) ?: continue
                if (badge.javaClass.name != "com.bilibili.lib.homepage.widget.badge.NumberBadgeView" || badge.alpha == 0f) continue
                hiddenBadges[badge] = badge.alpha
                badge.alpha = 0f
            }
        }

        private fun restoreBadges() {
            for ((badge, alpha) in hiddenBadges) if (badge.alpha == 0f) badge.alpha = alpha
            hiddenBadges.clear()
        }

        private fun updateMallFeedEdge() {
            val feed = page?.findViewById<View>(MALL_ROOT_ID)?.takeIf { it.isShown }
                ?.findViewById<ViewGroup>(MALL_FEED_ID)?.takeIf { it.isShown }
            if (feed !== mallFeed) restoreMallFeedEdge()
            if (feed == null) return
            // HomeFragmentV3 reserves the former opaque 48dp dock with RecyclerView padding.
            // Keep the scroll clearance for the last item, but let cards draw through it.
            val stock = feed.resources.getDimensionPixelOffset(STOCK_DOCK_HEIGHT_RES)
            if (stock <= 0 || feed.paddingBottom != stock) {
                restoreMallFeedEdge()
                return
            }
            if (feed.clipToPadding) {
                if (mallFeed == null) {
                    mallClipToPadding = feed.clipToPadding
                    mallFeed = feed
                    Logger.i("roam", "bottom liquid dock mall feed: draw through stock padding=${feed.paddingBottom}px")
                }
                feed.clipToPadding = false
                sampling?.request()
            }
        }

        private fun restoreMallFeedEdge() {
            val feed = mallFeed ?: return
            mallFeed = null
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
            val ink = try {
                val image = Bitmap.createBitmap((row.width * scale).toInt().coerceAtLeast(1),
                    (row.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                val canvas = Canvas(image)
                canvas.scale(image.width.toFloat() / row.width, image.height.toFloat() / row.height)
                for (i in 0 until row.childCount) {
                    val tab = row.getChildAt(i)
                    if (tab.visibility != View.VISIBLE) continue
                    val save = canvas.save()
                    try { canvas.translate(tab.x, tab.y); tab.draw(canvas) } finally { canvas.restoreToCount(save) }
                }
                image
            } catch (_: RuntimeException) { null } catch (_: OutOfMemoryError) { null }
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

        private fun restore() {
            restoreMallFeedEdge()
            finishDrag()
            sampling?.close()
            sampling = null
            railLayout?.restore()
            railLayout = null
            for ((tab, saved) in foregrounds) if (tab.foreground === saved.quiet) tab.foreground = saved.original
            foregrounds.clear()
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
