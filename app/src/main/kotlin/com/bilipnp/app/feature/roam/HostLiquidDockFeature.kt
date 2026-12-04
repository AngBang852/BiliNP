package com.bilipnp.app.feature.roam

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.NativeDockOptics
import com.bilipnp.app.ui.nativeui.UiPrefs
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method

/** 9.21: replace just the two default background layers of the host's bottom row, never its controls. */
internal object HostLiquidDockFeature {
    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 175
    private const val SIG = "roam.bottom.liquid_dock(9.21 HomeBottomTabContainer)"
    private const val OWNER = "tv.danmaku.bili.home.components.bottomtab.WindowAwareComposeView"
    private var armed = false
    private var binding: WeakReference<Binding>? = null
    private val painting = ThreadLocal<PaintPass?>()
    private var firstApply = true

    private fun enabled() = RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_BOTTOM_LIQUID_DOCK)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (armed) return
        val result = runCatching {
            fun type(name: String) = Class.forName(name, false, cl)
            val owner = type(OWNER)
            val row = type("llp0")
            val style = type("fzk").getField("f")
            val tabs = row.getField("a")
            val sizeClass = row.getField("b")
            val themed = row.getField("c")
            val styleField = row.getField("d")
            val tab = type("emp0")
            val selected = tab.getField("e")
            val publish = tab.getField("n")
            val normal = type("kntr.common.screen.adjust.KScreenAdjustUtilsKt").methods.single {
                it.name == "isNormal" && it.parameterTypes.contentEquals(arrayOf(sizeClass.type))
            }
            val bg = type("androidx.compose.foundation.BackgroundKt").declaredMethods.single {
                it.name == "background-bw27NRU\$default" && it.parameterCount == 5 && it.parameterTypes[1] == java.lang.Long.TYPE
            }
            val runtime = type("androidx.compose.runtime.SnapshotStateKt")
            val stateFactory = runtime.getMethod("mutableStateOf", Any::class.java, type("androidx.compose.runtime.SnapshotMutationPolicy"))
            val policy = runtime.getMethod("structuralEqualityPolicy").invoke(null)
            val state = type("androidx.compose.runtime.MutableState")
            val stateGet = state.getMethod("getValue")
            val stateSet = state.getMethod("setValue", Any::class.java)
            fun hook(method: Method, tag: String) = xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG/$tag"))

            hook(bg, "background").intercept { chain ->
                val pass = painting.get() ?: return@intercept chain.proceed()
                // The default branch emits just its fill and hairline before the tab children.
                if (pass.remaining == 0) return@intercept chain.proceed()
                if (pass.remaining-- == 2) {
                    val packed = chain.getArg(1) as Long
                    if ((packed and 0xFFFFFFFFL) == 0L) pass.target.optics?.hostTone((packed ushr 32).toInt())
                }
                val args = chain.args.toTypedArray()
                args[1] = 0L // Compose Color.Transparent in sRGB
                chain.proceed(args)
            }
            val renderRow = row.getDeclaredMethod("invoke", Any::class.java, Any::class.java, Any::class.java)
            // Keep the two background calls observable even if ART has already compiled this lambda.
            runCatching { xp.deoptimize(renderRow) }
            hook(renderRow, "row").intercept { chain ->
                val bound = (if (armed) binding?.get() else null) ?: return@intercept chain.proceed()
                val wasActive = bound.optics != null
                val active = runCatching {
                    val lambda = chain.thisObject ?: return@runCatching false
                    // Read inside this composition so either switch edge invalidates its scope.
                    if (stateGet.invoke(bound.state) != true) return@runCatching false
                    if (themed.getBoolean(lambda) && (style.get(styleField.get(lambda)) as? String).orEmpty().isNotEmpty()) {
                        return@runCatching false
                    }
                    val items = tabs.get(lambda) as? List<*> ?: return@runCatching false
                    if (items.isEmpty() || items.any { !tab.isInstance(it) }) return@runCatching false
                    val index = items.indexOfFirst { !publish.getBoolean(it) && selected.getBoolean(it) }
                    val compact = normal.invoke(null, sizeClass.get(lambda)) == true
                    bound.update(true, items.size, index, compact)
                    true
                }.getOrDefault(false)
                if (!active && wasActive) bound.update(false)
                // The host checks flags & 1 before rebuilding its background modifiers.
                // ★★ 2026-12-04 修（审核 P2）：`this[2] as Int` 是硬转换 —— 宿主某版把第 3 参
                //   改成 Integer / long / 枚举时会抛 ClassCastException，而本 intercept 跑在
                //   Compose 合成线程上，异常会直接打断底栏绘制。改成安全转换：拿不到 Int 就
                //   按「不改参数」走原路径（`forced` 保持 null）。
                val forced = if (active != wasActive) {
                    chain.args.toTypedArray().apply {
                        val flags = this[2] as? Int
                        if (flags != null) this[2] = flags or 1
                    }
                } else null
                val saved = painting.get()
                if (active) painting.set(PaintPass(bound)) else painting.remove()
                try { if (forced == null) chain.proceed() else chain.proceed(forced) }
                finally { if (saved == null) painting.remove() else painting.set(saved) }
            }
            hook(owner.methods.single { it.name == "setContent" && it.parameterCount == 1 }, "owner").intercept { chain ->
                val view = if (armed) chain.thisObject as? View else null
                if (view != null && view.id == TAB_HOST_ID) runCatching {
                    if (binding?.get()?.owner !== view) {
                        binding?.get()?.close()
                        val model = requireNotNull(stateFactory.invoke(null, enabled(), policy))
                        binding = WeakReference(Binding(view, model, stateSet))
                    }
                }.onFailure { Logger.w("roam", "bottom liquid dock bind failed: ${it.javaClass.simpleName}") }
                chain.proceed()
            }
            // Observe (never replace or consume) pointer dispatch on the exact tab composition.
            runCatching {
                val input = type("androidx.compose.ui.platform.AndroidComposeView")
                    .getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java)
                hook(input, "input").intercept { chain ->
                    val bound = if (armed) binding?.get() else null
                    if (bound != null && (chain.thisObject as? View)?.parent === bound.owner) runCatching {
                        bound.touch(chain.getArg(0) as MotionEvent)
                    }
                    chain.proceed()
                }
            }.onFailure { Logger.w("roam", "bottom liquid dock uses selection-only motion: ${it.javaClass.simpleName}") }
            armed = true
        }
        HookRegistry.register(F, SITE, SIG, resolved = result.isSuccess, armed = armed,
            reason = result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "native dock material behind host tabs")
        Logger.i("roam", "bottom liquid dock armed=$armed site=$SITE")
    }

    private const val TAB_HOST_ID = 0x7f0941ec
    private class PaintPass(val target: Binding, var remaining: Int = 2)

    private class Binding(val owner: View, val state: Any, private val stateSet: Method) : View.OnAttachStateChangeListener {
        private val store = Prefs.checkedBackupStore()
        private val prefChange = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == Prefs.K_ROAM_BOTTOM_LIQUID_DOCK || key == Prefs.K_MASTER || key == Prefs.K_FEAT_ROAM) refreshSwitch()
        }
        private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }
        private var lastPill: HostLiquidDockLayout.Indicator? = null
        private val origin = IntArray(2)
        private var lastOrigin: Int? = null
        private var count = 0
        private var index = -1
        private var compact = true
        private var original: Drawable? = null
        private var background: Drawable? = null
        var optics: NativeDockOptics? = null
            private set
        private var pointer = -1
        private var start = 0f
        private var last = 0f
        private var lastAt = 0L

        init {
            owner.addOnAttachStateChangeListener(this)
            owner.addOnLayoutChangeListener(layout)
            if (owner.isAttachedToWindow) onViewAttachedToWindow(owner)
        }

        private fun refreshSwitch() {
            runCatching { stateSet.invoke(state, enabled()) }
                .onFailure { Logger.w("roam", "bottom liquid dock switch failed: ${it.javaClass.simpleName}") }
        }

        fun update(active: Boolean, count: Int = 0, index: Int = -1, compact: Boolean = true) {
            if (!active) { restore(); return }
            this.count = count
            this.index = index
            this.compact = compact
            if (optics == null) {
                val material = NativeDockOptics(owner.context, owner)
                background = object : Drawable() {
                    override fun draw(canvas: Canvas) = material.drawMaterial(canvas)
                    override fun setAlpha(alpha: Int) = Unit
                    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
                    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
                }
                optics = material
                if (firstApply) {
                    firstApply = false
                    Logger.i("roam", "bottom liquid dock applied; native tabs preserved, entries=$count")
                }
            }
            if (owner.background !== background) {
                original = owner.background
                owner.background = background
            }
            position()
        }

        private fun position() {
            val material = optics ?: return
            if (!owner.isAttachedToWindow || owner.isLayoutRequested || owner.width <= 0 || owner.height <= 0) return
            owner.getLocationInWindow(origin)
            val former = lastOrigin
            val previous = if (former == null) lastPill else lastPill?.let {
                HostLiquidDockLayout.translateX(it, former, origin[0])
            }
            val box = HostLiquidDockLayout.indicator(owner.width, owner.height, owner.resources.displayMetrics.density,
                count, index, compact, owner.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            val placement = HostLiquidDockLayout.placement(previous, box, transient = index < 0,
                motion = UiPrefs.motionOn())
            if (former != null && placement != HostLiquidDockLayout.Placement.CLEAR) {
                material.rebaseHostX((former - origin[0]).toFloat())
            }
            lastPill = if (placement == HostLiquidDockLayout.Placement.KEEP) previous else box
            lastOrigin = origin[0]
            when (placement) {
                HostLiquidDockLayout.Placement.KEEP -> if (former != null && former != origin[0] && previous != null) {
                    material.place(previous.x, previous.y, previous.width, previous.height, animated = UiPrefs.motionOn())
                } else Unit
                HostLiquidDockLayout.Placement.CLEAR -> material.clearSelection()
                HostLiquidDockLayout.Placement.SNAP, HostLiquidDockLayout.Placement.ANIMATE -> box?.let {
                    material.place(it.x, it.y, it.width, it.height, placement == HostLiquidDockLayout.Placement.ANIMATE)
                }
            }
        }

        fun touch(event: MotionEvent) {
            val material = optics ?: return
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pointer = event.getPointerId(0); start = event.x; last = start; lastAt = event.eventTime
                    material.contact(event.x, event.y, 0f, 0f)
                    material.press(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val i = event.findPointerIndex(pointer)
                    if (i < 0) return
                    val x = event.getX(i)
                    val span = owner.width.coerceAtLeast(1)
                    val dt = (event.eventTime - lastAt).coerceAtLeast(1)
                    material.contact(x, event.getY(i), (x - start) / (span * .45f), (x - last) * 1000f / (dt * span * 2.4f))
                    last = x; lastAt = event.eventTime
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> if (pointer >= 0) {
                    pointer = -1
                    material.press(false)
                }
            }
        }

        private fun restore() {
            if (background != null && owner.background === background) owner.background = original
            optics?.release()
            background = null
            original = null
            optics = null
            lastPill = null
            lastOrigin = null
            pointer = -1
        }

        override fun onViewAttachedToWindow(v: View) {
            store.registerOnSharedPreferenceChangeListener(prefChange)
            refreshSwitch()
            position()
        }
        override fun onViewDetachedFromWindow(v: View) {
            store.unregisterOnSharedPreferenceChangeListener(prefChange)
            // Keep composition and drawable in sync across a temporary detach; stop frame callbacks.
            pointer = -1
            lastPill = null
            lastOrigin = null
            optics?.clearSelection()
        }
        fun close() {
            restore()
            store.unregisterOnSharedPreferenceChangeListener(prefChange)
            owner.removeOnLayoutChangeListener(layout)
            owner.removeOnAttachStateChangeListener(this)
        }
    }
}
