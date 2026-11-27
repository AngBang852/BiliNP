package com.bilipnp.app.ui.nativeui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import com.bilipnp.app.BuildConfig
import kotlin.math.roundToInt

/**
 * Owns a dedicated content FrameLayout, NOT the surrounding dock or window actions. UI thread only.
 * Navigation and page construction stay with the caller. None of the page trees is copied, drawn
 * into a buffer, assigned a hardware layer or given partial alpha. The only blend is a flat colour.
 */
internal class NativePageMotion(val parent: FrameLayout) {
    enum class Kind { TAB, PUSH, POP, NONE }

    var currentView: View? = null
        private set

    private var transition: Running? = null
    private var disposed = false
    private var serial = 0
    private val easing = PathInterpolator(.25f, .08f, .18f, 1f)
    // Native monotone settle, not a port of the MIUIX spring solver.
    private val coveredSlideEasing = PathInterpolator(.17f, .72f, .24f, 1f)
    private fun profile(kind: Kind, style: String) = when {
        kind == Kind.TAB -> "PAGER"
        style.equals("MIUIX", ignoreCase = true) -> "MIUIX"
        else -> "AOSP"
    }
    private val accessibility = parent.context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) { settle("detached") }
    }

    init { parent.addOnAttachStateChangeListener(attachment) }

    /** TAB gets its sign from the tab order; PUSH/POP are opposites, including in an RTL layout. */
    @JvmOverloads
    fun swap(next: View, kind: Kind, forward: Boolean, enabled: Boolean, style: String = "AOSP") {
        if (disposed) return
        // A page is often built during the first layout pass. Animating then would be reported as
        // unlaid and collapsed to an instant switch; retry once the pager has real dimensions.
        if (kind != Kind.NONE && (parent.width <= 0 || parent.height <= 0 || !parent.isAttachedToWindow)) {
            parent.post { if (!disposed && next.parent == null) swap(next, kind, forward, enabled, style) }
            return
        }
        val old = currentView ?: parent.getChildAt(0)
        // NONE (settings refresh) also settles a running transition, never replays the route.
        settle("interrupted")
        if (old === next && next.parent === parent) {
            currentView = next
            return
        }
        require(next.parent == null || next.parent === parent) { "Page belongs to another container" }
        val direction = when (kind) { Kind.POP -> false; Kind.PUSH -> true; else -> forward }
        val width = (parent.width - parent.paddingLeft - parent.paddingRight).coerceAtLeast(0)
        val reason = when {
            old == null || kind == Kind.NONE -> "none"
            !enabled || !UiPrefs.motionOn() || !ValueAnimator.areAnimatorsEnabled() -> "reduced"
            accessibility?.isTouchExplorationEnabled == true -> "accessibility"
            !parent.isAttachedToWindow || !parent.isShown || width == 0 -> "unlaid"
            else -> null
        }
        if (reason != null || old == null) {
            for (i in parent.childCount - 1 downTo 0) if (parent.getChildAt(i) !== next) parent.removeViewAt(i)
            if (next.parent == null) parent.addView(next, FrameLayout.LayoutParams(-1, -1))
            currentView = next
            if (kind != Kind.NONE && old != null) log(kind, direction, ++serial, "instant", "completed=1 reason=$reason style=${profile(kind, style)}")
            return
        }

        // Retain only the page that is leaving, even if a cached destination is being reused.
        for (i in parent.childCount - 1 downTo 0) if (parent.getChildAt(i) !== old) parent.removeViewAt(i)
        val isPop = kind == Kind.POP
        val veil = PanelFade(parent.context, UiTheme.sheet(parent.context))
        // During POP the old page stays *above* its predecessor as it departs, like a closing sheet.
        if (isPop) parent.addView(next, 0, FrameLayout.LayoutParams(-1, -1)) else parent.addView(next, FrameLayout.LayoutParams(-1, -1))
        // Lay the destination out before the first animation frame. Otherwise the first 1–2 frames
        // show an unmeasured page, which reads as a stutter even when the animator itself is smooth.
        if (next.width <= 0 || next.height <= 0) {
            val w = (width).coerceAtLeast(1)
            val h = (parent.height - parent.paddingTop - parent.paddingBottom).coerceAtLeast(1)
            next.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
            )
            next.layout(0, 0, w, h)
        }
        currentView = next
        parent.addView(veil, FrameLayout.LayoutParams(-1, -1))

        val rtl = parent.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val sign = if (direction != rtl) 1f else -1f
        val profile = profile(kind, style)
        val miuix = profile == "MIUIX"
        val travel = if (kind == Kind.TAB || miuix) width.toFloat() else minOf(UiTheme.dp(parent.context, 32f), width * .12f)
        val parallax = if (miuix) .25f else .48f
        val animator = ValueAnimator.ofFloat(0f, 1f)
        val crossfade = kind == Kind.PUSH || kind == Kind.POP
        val state = Running(++serial, kind, direction, old, next, veil, animator, profile)
        transition = state
        if (crossfade) next.alpha = 0f
        old.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        if (old is ViewGroup) old.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        old.isFocusable = false
        if (old.hasFocus()) old.clearFocus()

        fun frame(t: Float) {
            val remaining = 1f - t
            // Pager neighbors move equally. In MIUIX the top travels a full width while the covered page
            // moves a quarter width. AOSP instead uses a short drift and makes the moving top fade.
            val inTravel = if (isPop) travel * parallax else travel
            val outTravel = if (kind == Kind.PUSH) travel * parallax else travel
            next.translationX = state.nextX + sign * inTravel * remaining
            old.translationX = state.oldX - sign * outTravel * t
            if (crossfade) {
                next.alpha = t
                old.alpha = 1f - t
            }
            val sheet = if (isPop) old else next
            val left = sheet.left + sheet.translationX - veil.left
            val right = left + (if (sheet.width > 0) sheet.width else width)
            if (miuix) {
                // Only the exposed part of the *underlying* page receives the gentle shade.
                val coversFromRight = sign * (if (isPop) -1 else 1) > 0
                val shade = .1f * (if (isPop) remaining else t)
                if (coversFromRight) veil.position(0f, left, shade) else veil.position(right, width.toFloat(), shade)
            } else {
                val shade = when (kind) {
                    Kind.TAB -> 0f // Real WeKit tabs slide horizontally; only tab icons have a crossfade.
                    // Subpages use a light crossfade plus a very short drift; a full-page dark veil
                    // was the main source of the heavy, interrupted back animation.
                    Kind.PUSH, Kind.POP -> 0f
                    Kind.NONE -> 0f
                }
                veil.position(left, right, shade)
            }
        }
        frame(0f)
        animator.duration = when { kind == Kind.TAB -> 260L; miuix -> 360L; crossfade -> 220L; else -> 285L }
        animator.interpolator = if (miuix) coveredSlideEasing else easing
        animator.addUpdateListener { if (transition === state) frame(it.animatedValue as Float) }
        animator.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) { if (transition === state) settle("end") }
        })
        log(kind, direction, state.id, "start", "completed=0 style=$profile")
        animator.start()
    }

    /** Removes the body and all outstanding callbacks. Cached pages can be attached to a new host. */
    fun clear() {
        if (disposed) return
        disposed = true
        parent.removeOnAttachStateChangeListener(attachment)
        settle("cleared"); parent.removeAllViews(); currentView = null
    }

    private fun settle(reason: String) {
        val s = transition ?: return
        transition = null // invalidate the ownership token before cancelling an animator or detaching a view
        s.animator.removeAllUpdateListeners(); s.animator.removeAllListeners()
        if (s.animator.isStarted) s.animator.cancel()
        s.next.translationX = s.nextX; s.old.translationX = s.oldX
        s.next.alpha = s.nextAlpha; s.old.alpha = s.oldAlpha
        if (s.veil.parent === parent) parent.removeView(s.veil)
        if (s.old.parent === parent) parent.removeView(s.old)
        s.old.importantForAccessibility = s.accessibility
        s.old.setFocusable(s.focusableMode)
        if (s.old is ViewGroup && s.childFocus != null) s.old.descendantFocusability = s.childFocus
        log(s.kind, s.forward, s.id, "finish", "completed=${if (reason == "end") 1 else 0} reason=$reason style=${s.profile}")
    }

    /** No text, route keys, preferences, coordinates or captured images. One entry per state, never per frame. */
    private fun log(kind: Kind, forward: Boolean, id: Int, phase: String, result: String) {
        if (BuildConfig.DEBUG) Log.i("BiliNP-NativeUI", "native transition kind=${kind.name} direction=${if (forward) "forward" else "backward"} id=$id phase=$phase $result")
    }

    private class Running(val id: Int, val kind: Kind, val forward: Boolean, val old: View, val next: View,
                          val veil: PanelFade, val animator: ValueAnimator, val profile: String) {
        val oldX = old.translationX
        val nextX = next.translationX
        val oldAlpha = old.alpha
        val nextAlpha = next.alpha
        val accessibility = old.importantForAccessibility
        val focusableMode = old.focusable
        val childFocus = (old as? ViewGroup)?.descendantFocusability
    }

    /** A single rectangle painted directly onto the destination; consumes stray taps while pages move. */
    private class PanelFade(ctx: Context, surface: Int) : View(ctx) {
        private val wash = Paint().apply { color = surface }
        private var l = 0f; private var r = 0f
        init {
            isClickable = true; isFocusable = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setWillNotDraw(false)
        }
        fun position(left: Float, right: Float, opacity: Float) {
            l = left; r = right; wash.alpha = (255 * opacity.coerceIn(0f, 1f)).roundToInt()
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            if (wash.alpha != 0 && r > l) canvas.drawRect(l, 0f, r, height.toFloat(), wash)
        }
        override fun onTouchEvent(event: MotionEvent): Boolean = true
    }
}
