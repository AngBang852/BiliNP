package com.bilipnp.app.feature.roam

import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **长按官方表情按钮 → 弹出本地表情面板**（2026-11-11 用户：
 * 「本地表情入口改成长按官方的表情按钮弹出悬浮面板（输入框旁边和里边，
 *   就评论区和私信两个地方用得到）」）。
 *
 * ## 挂了哪两处（APK 只读查证，7.4.0）
 *
 * | 场景 | 类 | 实测 id |
 * |---|---|---|
 * | 评论区 | `com.bilibili.app.comm.comment2.input.view.CommentInputBar` | 见第一次 `ids[comment]` 日志 |
 * | 私信 | `com.bilibili.bplus.im.conversation.widget.IMInputView` | `emoji_icon`（已挂上） |
 *
 * ## 为什么要「多次遍历 + 全类型匹配」
 *
 * ★ 2026-11-11 用户：「评论区的表情图标长按没反应」——第一次实现只在构造完成后的
 * `post{}` 里遍历**一次**，而评论输入栏的按钮是**后加**的（有的版本走
 * `onViewCreate` 里的二次 inflate），那一次遍历看不到它，长按自然没反应。
 *
 * 现在：构造完成后按 [RETRY_DELAYS_MS] 多次遍历（0/200/500/1000/1800ms），
 * 并且不再限定 `ImageView` —— 任何 View 只要资源 id 命中关键词就挂长按
 * （有的版本表情入口是 `FrameLayout`/`TextView`）。
 */
internal object EmotePanelHook {

    private const val TAG = "roam"
    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 142

    private const val COMMENT_INPUT_BAR =
        "com.bilibili.app.comm.comment2.input.view.CommentInputBar"
    private const val IM_INPUT_VIEW =
        "com.bilibili.bplus.im.conversation.widget.IMInputView"

    /** 资源 id 名字里命中任一关键词，就认为它是「表情按钮」。 */
    private val ID_KEYWORDS = arrayOf(
        "btn_emoji", "iv_emoji", "emoji", "emoticon", "emotion", "expression", "face",
    )

    /** 构造完成后的重扫时刻（部分入口是后加的）。 */
    private val RETRY_DELAYS_MS = longArrayOf(0L, 200L, 500L, 1000L, 1800L)

    /** 全局布局监听最多扫多少轮（之后摘掉，避免常驻）。 */
    private const val MAX_LAYOUT_PASSES = 40

    /** 已经挂过的 View（identity），避免重复设置。 */
    private val attached = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>()),
    )

    private val diagLogged = java.util.Collections.synchronizedSet(HashSet<String>())

    internal fun install(xp: XposedInterface, cl: ClassLoader): Boolean {
        val a = hookCtor(xp, cl, COMMENT_INPUT_BAR, "comment")
        val b = hookCtor(xp, cl, IM_INPUT_VIEW, "im")
        // ★ 2026-11-12：上面两条依赖「构造完成后遍历视图树」，评论区的表情图标两次都没挂上。
        //   改成**在设置点击监听的那一刻**就抓：hook `View#setOnClickListener`，
        //   只要这个 View 的资源 id 命中关键词就把长按挂上去 —— 与哪个输入栏类无关，
        //   也不受「控件什么时候被加进来」影响。
        val c = hookClickListener(xp, cl)
        // ★★ 2026-12-08：真机实证 `hookCtor` 的 `thisObject` 在构造期拿不到实例
        //   （`emote_ids.txt` 里没有一条 `walk[...]`）⇒ 视图树遍历从未执行。
        //   改从 `View#onAttachedToWindow` 抓：输入栏挂到窗口时 `this` 已是完整 View，
        //   只对 `CommentInputBar` / `IMInputView` 两个类名触发，开销可忽略。
        val d = hookAttached(xp, cl)
        // ★★ 2026-12-08 兜底：9.21 的表情按钮可能是 Compose 组件（没有 View id），
        //   上面三条都挂不到。这里在输入栏的触摸分发上做长按检测：
        //   长按输入栏右侧（表情按钮所在区域）→ 弹本地表情面板。
        val e = hookTouch(xp, cl)
        // ★★ 2026-12-08：`View#onAttachedToWindow` 在真机上没触发（系统类方法被内联），
        //   改用两个输入栏**自己重写过的** `onVisibilityChanged` —— 显示时遍历子树。
        val f = hookVisibility(xp, cl, COMMENT_INPUT_BAR, "comment")
        val g = hookVisibility(xp, cl, IM_INPUT_VIEW, "im")
        // ★★ 2026-12-08 最终兜底：上面所有「实例生命周期」钩子真机都没触发
        //   （构造器在 XML inflate 时就跑完了，`onVisibilityChanged` 一直可见没变化）。
        //   `dispatchDraw` 每次绘制必走、`this` 一定是完整实例 —— 用它抓一次就够。
        val h = hookDraw(xp, cl, COMMENT_INPUT_BAR, "comment")
        val i = hookDraw(xp, cl, IM_INPUT_VIEW, "im")
        // ★★★ 2026-12-08 **9.21 评论区是 Compose，上面所有 View 钩子全部零命中**。
        //   最后一条路：hook Compose 根 View 的触摸分发，按屏幕坐标做长按判定
        //   （输入栏右侧 = 表情按钮区域）。这是唯一在真机上真正能触发的入口。
        val j = hookComposeTouch(xp, cl)
        // ★ 2026-12-09 探针已下线：`EditText` 构造器 hook 实测**零记录**
        //   ⇒ 9.21 私信输入栏是纯 Compose（`BasicTextField`），没有 View 层输入框可挂。
        //   保留结论，代码删掉（它会影响全 App 所有 EditText 的构造性能）。

        if (!a && !b && !c && !d && !e && !f && !g && !h && !i && !j) {
            Logger.w(TAG, "emote panel: nothing armed")
            return false
        }
        return true
    }

    /**
     * hook `AndroidComposeView#dispatchTouchEvent`，按坐标做长按判定。
     *
     * 判据：长按 ≥480ms，且落点在**屏幕右下角**（`y > 90%`、`x > 82%`）——
     * 正是评论 / 私信输入栏右侧那个表情按钮的位置。
     * 短按（<480ms）不触发，官方点击行为照旧。
     */
    private fun hookComposeTouch(xp: XposedInterface, cl: ClassLoader): Boolean {
        val cls = runCatching {
            Class.forName("androidx.compose.ui.platform.AndroidComposeView", false, cl)
        }.getOrNull() ?: return false
        val m = runCatching {
            cls.getMethod("dispatchTouchEvent", android.view.MotionEvent::class.java)
        }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "compose.dispatchTouch"))
                .intercept { chain ->
                    runCatching {
                        val ev = chain.getArg(0) as? android.view.MotionEvent
                            ?: return@runCatching
                        val v = chain.thisObject as? View ?: return@runCatching
                        val dm = v.resources.displayMetrics
                        val w = dm.widthPixels
                        val h = dm.heightPixels
                        when (ev.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> {
                                if (ev.rawY > h * 0.90f && ev.rawX > w * 0.82f) {
                                    downX = ev.rawX
                                    downY = ev.rawY
                                    downAt = System.currentTimeMillis()
                                    downFired = false
                                    val anchor = v
                                    v.postDelayed({
                                        if (!downFired &&
                                            System.currentTimeMillis() - downAt >= 480
                                        ) {
                                            downFired = true
                                            probe(
                                                "emote_ids.txt",
                                                "compose long-press x=" + downX.toInt() +
                                                    " y=" + downY.toInt(),
                                            )
                                            if (enabled(anchor)) LocalEmotePanel.toggle(anchor)
                                        }
                                    }, 520)
                                }
                            }
                            android.view.MotionEvent.ACTION_UP,
                            android.view.MotionEvent.ACTION_CANCEL,
                            -> downFired = true
                        }
                    }
                    chain.proceed()
                }
            Logger.i(TAG, "emote panel: hooked AndroidComposeView.dispatchTouchEvent")
            true
        }.getOrElse {
            Logger.w(TAG, "emote panel: compose touch hook failed ${it.javaClass.simpleName}")
            false
        }
    }

    /** 已经通过 dispatchDraw 抓过的类（避免每次绘制都遍历）。 */
    private val drawGrabbed = java.util.Collections.synchronizedSet(HashSet<String>())

    /**
     * hook `CommentInputBar#dispatchDraw(Canvas)` / `IMInputView#dispatchDraw(Canvas)`。
     *
     * 每次绘制子树都会调用，`this` 一定是完整 View；只抓第一次，之后直接放行。
     */
    private fun hookDraw(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        tag: String,
    ): Boolean {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return false
        val m = runCatching {
            cls.getMethod("dispatchDraw", android.graphics.Canvas::class.java)
        }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$tag.draw"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    if (drawGrabbed.add(tag)) {
                        runCatching {
                            val v = chain.thisObject as? View ?: return@runCatching
                            probe("emote_ids.txt", "draw[$tag] w=" + v.width + " h=" + v.height)
                            attachAll(v, tag)
                        }
                    }
                    ret
                }
            Logger.i(TAG, "emote panel: hooked $className#dispatchDraw")
            true
        }.getOrElse {
            Logger.w(TAG, "emote panel: draw hook failed $className ${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * hook `CommentInputBar#onVisibilityChanged` / `IMInputView#onVisibilityChanged`。
     *
     * 这两个类**自己重写了**该方法（反编译实证），显示时 `this` 已是完整 View，
     * 可以安全遍历子树。比 `View#onAttachedToWindow` 可靠（后者真机零触发）。
     */
    private fun hookVisibility(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        tag: String,
    ): Boolean {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return false
        val m = runCatching {
            cls.getDeclaredMethod(
                "onVisibilityChanged",
                View::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$tag.visibility"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    runCatching {
                        val v = chain.thisObject as? View ?: return@runCatching
                        if (v.visibility == View.VISIBLE) {
                            probe("emote_ids.txt", "visible[$tag] w=" + v.width + " h=" + v.height)
                            attachAll(v, tag)
                        }
                    }
                    ret
                }
            Logger.i(TAG, "emote panel: hooked $className#onVisibilityChanged")
            true
        }.getOrElse {
            Logger.w(TAG, "emote panel: visibility hook failed $className ${it.javaClass.simpleName}")
            false
        }
    }

    @Volatile
    private var downX = 0f

    @Volatile
    private var downY = 0f

    @Volatile
    private var downAt = 0L

    @Volatile
    private var downFired = false

    /**
     * 兜底：hook `ViewGroup#dispatchTouchEvent`，只对两个输入栏类生效。
     *
     * 长按（≥480ms 无抬起）且落点在输入栏**右侧 22%**（表情按钮区域）→ 弹面板。
     * 左侧/中间的长按不受影响（文本选择等宿主行为照旧）。
     */
    private fun hookTouch(xp: XposedInterface, cl: ClassLoader): Boolean {
        val vgCls = runCatching {
            Class.forName("android.view.ViewGroup", false, cl)
        }.getOrNull() ?: return false
        val m = runCatching {
            vgCls.getDeclaredMethod("dispatchTouchEvent", android.view.MotionEvent::class.java)
        }.getOrNull() ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "viewgroup.dispatchTouch"))
                .intercept { chain ->
                    runCatching {
                        val vg = chain.thisObject as? ViewGroup ?: return@runCatching
                        val cn = vg.javaClass.name
                        if (cn != COMMENT_INPUT_BAR && cn != IM_INPUT_VIEW) return@runCatching
                        val ev = chain.getArg(0) as? android.view.MotionEvent
                            ?: return@runCatching
                        when (ev.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN -> {
                                downX = ev.x
                                downY = ev.y
                                downAt = System.currentTimeMillis()
                                downFired = false
                                val anchor = vg
                                vg.postDelayed({
                                    if (!downFired &&
                                        System.currentTimeMillis() - downAt >= 480
                                    ) {
                                        val w = anchor.width
                                        if (w > 0 && downX > w * 0.78f) {
                                            downFired = true
                                            probe("emote_ids.txt", "touch long-press x=" + downX.toInt() + " w=" + w)
                                            if (enabled(anchor)) LocalEmotePanel.toggle(anchor)
                                        }
                                    }
                                }, 520)
                            }
                            android.view.MotionEvent.ACTION_UP,
                            android.view.MotionEvent.ACTION_CANCEL,
                            -> downFired = true
                        }
                    }
                    chain.proceed()
                }
            Logger.i(TAG, "emote panel: hooked ViewGroup.dispatchTouchEvent")
            true
        }.getOrElse {
            Logger.w(TAG, "emote panel: touch hook failed ${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * hook `android.view.View#onAttachedToWindow`。
     *
     * 只在 `this` 是 `CommentInputBar` / `IMInputView` 时遍历子树挂长按。
     * 这是 2026-12-08 补的路径：构造器 hook 拿不到实例，`attachAll` 从来没跑过。
     */
    private fun hookAttached(xp: XposedInterface, cl: ClassLoader): Boolean {
        val viewCls = runCatching { Class.forName("android.view.View", false, cl) }.getOrNull()
            ?: return false
        val m = runCatching { viewCls.getDeclaredMethod("onAttachedToWindow") }.getOrNull()
            ?: return false
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "view.onAttachedToWindow"))
                .intercept { chain ->
                    val ret = chain.proceed()
                    runCatching {
                        val v = chain.thisObject as? View ?: return@runCatching
                        val cn = v.javaClass.name
                        if (cn == COMMENT_INPUT_BAR) {
                            probe("emote_ids.txt", "attached comment w=" + v.width + " h=" + v.height)
                            attachAll(v, "comment")
                        } else if (cn == IM_INPUT_VIEW) {
                            probe("emote_ids.txt", "attached im w=" + v.width + " h=" + v.height)
                            attachAll(v, "im")
                        }
                    }
                    ret
                }
            Logger.i(TAG, "emote panel: hooked View.onAttachedToWindow")
            true
        }.getOrElse {
            Logger.w(TAG, "emote panel: attached hook failed ${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * hook `android.view.View#setOnClickListener`。
     *
     * 每个 View 设点击监听都会走这里。开头先用 `id == NO_ID` 快速筛掉绝大多数，
     * 再看资源名 —— 命中关键词就把这个 View 的长按挂上（不改它原来的点击行为）。
     */
    private fun hookClickListener(xp: XposedInterface, cl: ClassLoader): Boolean {
        val viewCls = runCatching { Class.forName("android.view.View", false, cl) }.getOrNull()
            ?: return false
        val method = runCatching {
            viewCls.getMethod("setOnClickListener", Class.forName("android.view.View\$OnClickListener"))
        }.getOrNull() ?: return false
        return runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "view.setOnClickListener"))
                .intercept { chain ->
                    val v = chain.thisObject as? View
                    if (v != null) runCatching { armIfEmote(v) }
                    chain.proceed()
                }
            Logger.i(TAG, "emote panel: hooked View.setOnClickListener")
            true
        }.getOrElse {
            Logger.w(TAG, "emote panel: click hook failed ${it.javaClass.simpleName}")
            false
        }
    }

    /** 命中就挂长按（幂等：同一个 View 只挂一次）。 */
    private fun armIfEmote(v: View) {
        if (v.id == View.NO_ID) return
        // ★ 2026-12-08 诊断：记录所有带 id 的控件（限流），确认 9.21 的表情按钮叫什么。
        val nm = idName(v)
        if (nm != null && idProbe.incrementAndGet() <= 400) {
            probe("emote_ids.txt", "click id=" + nm + " cls=" + v.javaClass.simpleName)
        }
        // ★ 先做便宜的 id 名判定，命中才记进 attached —— 否则每个带 id 的控件
        //   都会往弱引用集合里塞一次（synchronized），菜单打开时是几万次，白慢。
        if (!isEmoteButton(v)) return
        if (!attached.add(v)) return
        v.setOnLongClickListener {
            if (!enabled(v)) return@setOnLongClickListener true
            LocalEmotePanel.toggle(v)
            true
        }
        probe("emote_ids.txt", "ARMED id=" + idName(v) + " cls=" + v.javaClass.simpleName)
        Logger.i(TAG, "emote panel: long-press armed(click) id=${idName(v)} (${v.javaClass.simpleName})")
    }

    private val idProbe = java.util.concurrent.atomic.AtomicInteger(0)

    /** 诊断落盘（日志通道常被脱敏/去重，排查写文件）。 */
    private fun probe(name: String, line: String) {
        runCatching {
            val d = com.bilipnp.app.core.config.Prefs.appContext
                ?.getExternalFilesDir("probe") ?: return@runCatching
            java.io.File(d, name).appendText(line + "\n")
        }
    }

    /**
     * 「启用表情」开关（`roam.on.emoji`）——关着时长按不弹面板。
     *
     * ★ 2026-12-08 用户：「在当前版本实现启用表情后的私信界面、评论界面
     *   长按表情按钮弹出表情列表界面」——开关是功能的唯一门控，
     *   之前长按无条件弹面板，等于开关没作用。
     */
    private fun enabled(v: View): Boolean {
        val on = runCatching {
            com.bilipnp.app.core.config.Prefs.bool("roam.on.emoji")
        }.getOrDefault(false)
        if (!on) {
            runCatching {
                android.widget.Toast.makeText(
                    v.context,
                    "请先在「我的主题 → 表情」里启用表情",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            }
        }
        return on
    }

    private fun hookCtor(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        tag: String,
    ): Boolean {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: run {
            Logger.i(TAG, "emote panel: $className not present")
            return false
        }
        var armed = 0
        for (ctor in cls.declaredConstructors) {
            if (ctor.parameterTypes.firstOrNull()?.name != "android.content.Context") continue
            runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$tag.ctor.${ctor.parameterCount}"))
                    .intercept { chain ->
                        val result = chain.proceed()
                        runCatching {
                            // ★ 2026-12-08 诊断：确认构造器 hook 里 thisObject 是否可用。
                            probe(
                                "emote_ids.txt",
                                "ctor[$tag] this=" + (chain.thisObject?.javaClass?.name ?: "null"),
                            )
                            val view = chain.thisObject as? View ?: return@runCatching
                            val handler = Handler(Looper.getMainLooper())
                            for (delay in RETRY_DELAYS_MS) {
                                handler.postDelayed({ attachAll(view, tag) }, delay)
                            }
                            // ★ 2026-11-12 用户：「评论区的表情图标长按没反应」——
                            //   定时重扫还是可能撞不到（按钮是**点击输入框之后**才 inflate 的）。
                            //   这里再挂一个全局布局监听：每次 layout 都扫一遍，
                            //   有新增就挂上；扫够 [MAX_LAYOUT_PASSES] 次或已挂到目标就摘掉监听。
                            handler.post {
                                runCatching {
                                    val observer = view.viewTreeObserver
                                    val listener = object :
                                        android.view.ViewTreeObserver.OnGlobalLayoutListener {
                                        private var passes = 0
                                        override fun onGlobalLayout() {
                                            passes++
                                            val armed = attachAll(view, tag)
                                            if (armed || passes >= MAX_LAYOUT_PASSES) {
                                                runCatching {
                                                    if (observer.isAlive) {
                                                        observer.removeOnGlobalLayoutListener(this)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (observer.isAlive) observer.addOnGlobalLayoutListener(listener)
                                }
                            }
                        }
                        result
                    }
                armed++
            }
        }
        Logger.i(TAG, "emote panel: hooked $className ctors=$armed")
        return armed > 0
    }

    /** 遍历 [root] 的子树，给所有「看起来是表情按钮」的 View 挂上长按。 */
    private fun attachAll(root: View, tag: String): Boolean {
        if (tag == "im") EmoteSender.lastImInput = root
        var armedNow = 0
        runCatching {
            val seen = StringBuilder()
            walk(root) { v ->
                val name = idName(v)
                if (name != null && seen.length < 700) seen.append(name).append(',')
                if (name != null && attached.add(v) && isEmoteButton(v)) {
                    v.setOnLongClickListener {
                        if (!enabled(v)) return@setOnLongClickListener true
                        LocalEmotePanel.toggle(v)
                        true
                    }
                    armedNow++
                    Logger.i(TAG, "emote panel: long-press armed on $tag id=$name (${v.javaClass.simpleName})")
                }
            }
            if (diagLogged.add(tag)) {
                Logger.i(TAG, "emote panel ids[$tag]=$seen")
                probe("emote_ids.txt", "walk[$tag]=" + seen)
            }
            if (armedNow > 0) Logger.i(TAG, "emote panel: $tag armed +$armedNow this pass")
        }.onFailure { Logger.w(TAG, "emote panel walk failed: ${it.javaClass.simpleName}") }
        return armedNow > 0
    }

    /** id 名字命中关键词，或者上溯三层容器的 id 命中。 */
    private fun isEmoteButton(v: View): Boolean {
        val name = idName(v)
        if (name != null && ID_KEYWORDS.any { name.contains(it, true) }) return true
        var parent = v.parent
        var depth = 0
        while (parent is View && depth < 3) {
            val pn = idName(parent)
            if (pn != null && ID_KEYWORDS.any { pn.contains(it, true) }) return true
            parent = parent.parent
            depth++
        }
        return false
    }

    private fun idName(v: View): String? {
        val id = v.id
        if (id == View.NO_ID) return null
        // 2026-11-12：`setOnClickListener` 是全局 hook，资源名查询要缓存，
        // 否则菜单里几万个控件每次都走一次 Resources 查找，白拖慢。
        ID_NAMES[id]?.let { return it.ifEmpty { null } }
        val name = runCatching { v.resources.getResourceEntryName(id) }.getOrNull()
        ID_NAMES[id] = name ?: ""
        return name
    }

    /** 资源 id → 名字（空串表示查不到）。 */
    private val ID_NAMES = java.util.concurrent.ConcurrentHashMap<Int, String>()

    private fun walk(view: View, onEach: (View) -> Unit) {
        onEach(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) walk(view.getChildAt(i), onEach)
        }
    }
}