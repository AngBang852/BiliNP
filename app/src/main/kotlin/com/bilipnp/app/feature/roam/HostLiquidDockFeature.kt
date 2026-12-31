package com.bilipnp.app.feature.roam

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.NativeDockOptics
import com.bilipnp.app.ui.nativeui.UiPrefs
import com.bilipnp.app.core.hook.IHookBridge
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
    /** 一次性诊断：主题应用后底栏不生效时，看 state / items 到底是哪一项不满足。 */
    private val dockProbe = java.util.concurrent.atomic.AtomicBoolean(false)
    private val rowProbe = java.util.concurrent.atomic.AtomicBoolean(false)
    private val bindProbe = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun enabled() = RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_BOTTOM_LIQUID_DOCK)

    internal fun install(xp: IHookBridge, cl: ClassLoader) {
        if (armed) return
        // ★★ 2026-12-31 审核修复（DUPLICATE hook id=roam.175）：本函数会被调两次 ——
        //   onPackageLoaded 的早装（此时 Prefs 还没 init，enabled() 恒为 false）与
        //   onHostReady（Prefs.init 之后）。旧实现在前者就把「开关关」的 MISSED 登记占住了
        //   同一个 hook id（roam.175.…），后者再登记 → DUPLICATE（且真正的 ARMED 记录写不进去）。
        //   修法：Prefs 未就绪时直接返回、不登记；下面的登记统一 update=true（同一 site 的状态可被改写）。
        if (Prefs.appContext == null) return
        // ★★ 2026-12-14 真机结论（这是本轮最贵的一课）：
        //   这个 feature 的钩子面**比它自己看起来大得多** ——
        //     ① `androidx.compose.foundation.BackgroundKt.background-bw27NRU$default`
        //        是 Compose 的**通用背景修饰符**，全 app 每个 Composable 背景每帧都会
        //        经过它；hook 上去之后每个调用点都要付一次隧道开销。
        //     ② `slp0.a` / `h0q0.a` 是宿主底栏的 Compose 组合入口，为了让 hook 收得到
        //        回调，这一段还调了 `xp.deoptimize(entry)` —— 代价是这两个方法
        //        **永久退出 AOT/JIT**，之后每次组合都走解释器（比编译后慢十几倍）。
        //   而 `install()` 原来只判 `armed`，**不看开关**：用户把「液态底栏」关掉，
        //   这两笔税照样在交。现在：开关关着 ⇒ 一个宿主方法都不碰。
        if (!enabled()) {
            HookRegistry.register(
                F, SITE, SIG, resolved = true, armed = false,
                reason = "liquid dock switch off — no host methods touched",
                update = true,
            )
            Logger.i("roam", "bottom liquid dock skipped (switch off)")
            return
        }
        val result = runCatching {
            fun type(name: String) = Class.forName(name, false, cl)
            val owner = type(OWNER)
            // 底栏 Compose 状态类被 R8 每版重排：9.21=emp0、9.25=qlr0、9.26=arr0（都带 e=选中/n=发布 两个 boolean 字段）。
            val tab = listOf("arr0", "qlr0", "emp0").firstNotNullOfOrNull { name ->
                runCatching { type(name) }.getOrNull()?.takeIf { c ->
                    runCatching { c.getField("e"); c.getField("n") }.isSuccess
                }
            } ?: error("bottom tab state class not found")
            val selected = tab.getField("e")
            val publish = tab.getField("n")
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
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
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
            //   根因：宿主有**两套** HomeBottomTabContainer ——
            //   默认 `slp0` 与主题 `h0q0`，各自行 lambda 是 `llp0` / `d0q0`。
            //   真机日志（06:06 启动）实证：钩行 lambda 的 `invoke` **一次都没触发**
            //   （没有 `dock row hook fired` 行）—— Compose 的 ComposableLambda 把调用路由到
            //   自己的桩，或 ART 已把 lambda 内联进外层静态方法。改为直接钩外层静态入口
            //   `slp0.a(...)` / `h0q0.a(...)`（各 10 个参数、void），第 2 参就是 tab 列表。
            for ((container, kind) in listOf("slp0" to "default", "h0q0" to "theme")) {
                val cls = runCatching { type(container) }.getOrNull() ?: continue
                val entry = cls.declaredMethods.firstOrNull {
                    java.lang.reflect.Modifier.isStatic(it.modifiers) && it.name == "a" &&
                        it.parameterCount == 10 && it.returnType == Void.TYPE
                } ?: continue
                // ★ 2026-12-14：留证据。这一行 deoptimize 是「底栏变卡」的可查痕迹：
                //   deopt 之后该入口永久退出 AOT/JIT，每次组合都解释执行。
                val deopt = runCatching { xp.deoptimize(entry) }.getOrDefault(false)
                Logger.i("roam", "dock deoptimize $container=$deopt host=$entry")
                hook(entry, "row:$container").intercept { chain ->
                    if (rowProbe.compareAndSet(false, true)) {
                        Logger.i(
                            "roam",
                            "dock row hook fired container=$container kind=$kind bound=${binding?.get() != null} armed=$armed",
                        )
                    }
                    val bound = (if (armed) binding?.get() else null) ?: return@intercept chain.proceed()
                    val wasActive = bound.optics != null
                    val active = runCatching {
                        // Read inside this composition so either switch edge invalidates its scope.
                        val st = stateGet.invoke(bound.state)
                        val rawItems = chain.getArg(1) as? List<*>
                        if (dockProbe.compareAndSet(false, true)) {
                            Logger.i(
                                "roam",
                                "dock probe: container=$container state=$st items=${rawItems?.size} " +
                                    "first=${rawItems?.firstOrNull()?.javaClass?.name} " +
                                    "tabType=${tab.name}",
                            )
                        }
                        if (st != true) return@runCatching false
                        // 不再因「themed && style 非空」退出：主题的 tab 子项（图标/文字）
                        // 继续由宿主渲染，液态底栏只接管背景层。
                        val items = rawItems ?: return@runCatching false
                        if (items.isEmpty() || items.any { !tab.isInstance(it) }) return@runCatching false
                        val index = items.indexOfFirst { !publish.getBoolean(it) && selected.getBoolean(it) }
                        bound.update(true, items.size, index, true)
                        // 主题容器（h0q0）自带 tail_bg 与主题图标，默认双背景分支走不到；
                        // 交给覆盖层画主题图标 + 文字，背景仍是液态材质。
                        if (kind == "theme") bound.bindOverlay(items.filterNotNull(), index)
                        true
                    }.getOrDefault(false)
                    if (!active && wasActive) bound.update(false)
                    // The host checks flags & 1 before rebuilding its background modifiers.
                    val forced = if (active != wasActive) {
                        chain.args.toTypedArray().apply {
                            val flags = this[9] as? Int
                            if (flags != null) this[9] = flags or 1
                        }
                    } else null
                    val saved = painting.get()
                    if (active) painting.set(PaintPass(bound)) else painting.remove()
                    try { if (forced == null) chain.proceed() else chain.proceed(forced) }
                    finally { if (saved == null) painting.remove() else painting.set(saved) }
                }
                Logger.i("roam", "bottom liquid dock row hook armed: $container")
            }
            hook(owner.methods.single { it.name == "setContent" && it.parameterCount == 1 }, "owner").intercept { chain ->
                val view = if (armed) chain.thisObject as? View else null
                if (bindProbe.compareAndSet(false, true)) {
                    Logger.i("roam", "dock bind probe: view=${view?.javaClass?.name} id=${view?.id} expect=$TAB_HOST_ID")
                }
                if (view != null && (view.id == TAB_HOST_ID || binding?.get()?.owner?.isAttachedToWindow != true)) runCatching {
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
            reason = result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "native dock material behind host tabs",
            update = true)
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
        /** 上一次把 MOVE 送给光学层的时间（16ms 节流，见 [touch]）。 */
        private var lastContactAt = 0L
        private var overlay: ThemeDockOverlay? = null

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
            if (!active) { overlay?.visibility = View.GONE; restore(); return }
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

        /** 在宿主底栏之上叠一层主题图标/文字（背景仍用本 feature 的液态材质）。 */
        fun bindOverlay(items: List<Any>, index: Int) {
            val existing = overlay
            if (existing != null) {
                existing.bind(owner, items, index)
                existing.visibility = View.VISIBLE
                return
            }
            // 行 lambda 在 Compose 组合/布局期间执行，直接 addView 会触发
            // 「requestLayout during layout」；挂到下一帧再建覆盖层。
            owner.post {
                if (overlay != null) return@post
                val created = ThemeDockOverlay.attach(owner) ?: return@post
                overlay = created
                created.bind(owner, items, index)
                created.visibility = View.VISIBLE
            }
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
                    // ★★ 2026-12-14 真机实测（本轮最贵的一条）：
                    //   `AndroidComposeView#dispatchTouchEvent` 这条钩子 32 次触摸花了
                    //   **1460ms（平均 45.6ms、峰值 1240ms）**，同期首页/我的页掉帧
                    //   46.55%、90th 百分位 350ms。手势每秒产生几十个 MOVE，每一次
                    //   都在重算光学参数并 `invalidate()` 整条底栏 —— 手指在屏上，
                    //   UI 线程就没有一帧是空的。
                    //   现在 MOVE 降到 16ms 一档（60fps 上限），视觉上完全一样。
                    if (event.eventTime - lastContactAt < 16L) return
                    lastContactAt = event.eventTime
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
            overlay?.visibility = View.GONE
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
            overlay?.let { (it.parent as? ViewGroup)?.removeView(it) }
            overlay = null
            restore()
            store.unregisterOnSharedPreferenceChangeListener(prefChange)
            owner.removeOnLayoutChangeListener(layout)
            owner.removeOnAttachStateChangeListener(this)
        }
    }
}
