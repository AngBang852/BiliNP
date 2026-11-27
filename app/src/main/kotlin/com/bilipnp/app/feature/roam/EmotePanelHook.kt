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
        if (!a && !b && !c) {
            Logger.w(TAG, "emote panel: nothing armed")
            return false
        }
        return true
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
        // ★ 先做便宜的 id 名判定，命中才记进 attached —— 否则每个带 id 的控件
        //   都会往弱引用集合里塞一次（synchronized），菜单打开时是几万次，白慢。
        if (!isEmoteButton(v)) return
        if (!attached.add(v)) return
        v.setOnLongClickListener {
            LocalEmotePanel.toggle(v)
            true
        }
        Logger.i(TAG, "emote panel: long-press armed(click) id=${idName(v)} (${v.javaClass.simpleName})")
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
                        LocalEmotePanel.toggle(v)
                        true
                    }
                    armedNow++
                    Logger.i(TAG, "emote panel: long-press armed on $tag id=$name (${v.javaClass.simpleName})")
                }
            }
            if (diagLogged.add(tag)) {
                Logger.i(TAG, "emote panel ids[$tag]=$seen")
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