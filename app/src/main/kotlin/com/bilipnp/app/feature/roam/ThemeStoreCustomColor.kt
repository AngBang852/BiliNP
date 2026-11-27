package com.bilipnp.app.feature.roam

import android.app.Activity
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **在 B站 官方「主题颜色」页末尾补一项「自定义颜色」**（2026-11-09）。
 *
 * 三条用户要求逐条落实：
 * 1. 「模块只需要一个开关」→ 模块菜单只有一行开关，颜色入口放在**官方那一页**；
 * 2. 「大小不一样，没有挨着」→ 用**适配器尾巴**把它变成列表最后一项（跟上面几行紧挨着），
 *    尺寸与官方行一致：25dp 方块 / 2dp 圆角 / 16sp 标题 / 左右 20dp / 行高约 55dp；
 * 3. 「点击要能勾选启用」→ 选完色后右侧出现粉色 ✓，与「单列 / 主题黑」那种勾选一致；
 *    再点一次可以取消启用（勾消失，回落到主题原色）。
 *
 * 点这一行打开的是 **HSV 色轮**（用户：「只需要色轮」）。
 */
internal object ThemeStoreCustomColor {

    private const val TAG = "roam"
    private const val F = "roam.theme_store_color"
    private const val SITE = 153
    private const val SIG = "roam.theme_store_color(ThemeStoreActivity#onCreate)"
    private const val ACT = "tv.danmaku.bili.ui.theme.ThemeStoreActivity"

    /** 我们自己插进宿主 item 的 view 的 tag（复用时靠它清掉）。 */
    private const val EXTRA_TAG = "bilinp-extra"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(ACT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $ACT")
            Logger.w(TAG, "theme_store_color: class missing")
            return
        }
        val m = runCatching {
            cls.getDeclaredMethod("onCreate", android.os.Bundle::class.java)
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "method not found: onCreate")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching { injectRow(chain.thisObject) }
                    out
                }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            if (ok) "armed on $ACT#onCreate" else "hook() failed",
        )
        hookSetAdapter(xp, cl)
        xpRef = xp
        Logger.i(TAG, "theme_store_color: armed=" + ok)
    }

    /** 从任意 Context 上溯拿到 Activity（RecyclerView 的 context 常是 ContextThemeWrapper）。 */
    private fun unwrapActivity(ctx: android.content.Context?): Activity? {
        var c = ctx
        while (c is android.content.ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return c as? Activity
    }

    /** 防止在 setAdapter 的钩子里再 setAdapter 造成递归。 */
    @Volatile private var wrapping = false

    /**
     * 钩 `RecyclerView#setAdapter`（2026-11-09 实证：这一页的列表是 RecyclerView，
     * 但 onCreate 阶段 `adapter` 还是 null，所以按容器找永远落空）。
     *
     * 宿主一设适配器，我们立刻包一层尾巴 —— 位置就是列表最后一项之后，天然「挨着」。
     */
    private fun hookSetAdapter(xp: XposedInterface, cl: ClassLoader) {
        val rvCls = runCatching {
            Class.forName("androidx.recyclerview.widget.RecyclerView", false, cl)
        }.getOrNull() ?: return
        val adapterCls = runCatching {
            Class.forName("androidx.recyclerview.widget.RecyclerView\$Adapter", false, cl)
        }.getOrNull() ?: return
        val m = runCatching { rvCls.getMethod("setAdapter", adapterCls) }.getOrNull() ?: return
        runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE + 1, "RecyclerView#setAdapter"))
                .intercept { chain ->
                    val out = chain.proceed()
                    runCatching {
                        if (!wrapping) {
                            val rv = chain.thisObject as? RecyclerView ?: return@runCatching
                            val act = unwrapActivity(rv.context)
                            if (act != null) {
                                if (act.javaClass.name == ACT) {
                                    wrapLater(rv, act)
                                } else {
                                    Logger.i(
                                        TAG,
                                        "theme_store_color: skip rv in " + act.javaClass.simpleName,
                                    )
                                }
                            }
                        }
                    }
                    out
                }
        }.onSuccess {
            Logger.i(TAG, "theme_store_color: setAdapter hooked")
        }
    }

    private fun wrapLater(rv: RecyclerView, act: Activity, tries: Int = 0) {
        rv.post {
            val inner = rv.adapter
            if (inner == null) {
                if (tries < 12) rv.postDelayed({ wrapLater(rv, act, tries + 1) }, 200)
                else Logger.w(TAG, "theme_store_color: adapter still null after retries")
                return@post
            }
            if (inner is FooterAdapter) return@post
            try {
                wrapping = true
                rv.adapter = FooterAdapter(inner) { buildRow(act) }
                wrapping = false
                Logger.i(TAG, "theme_store_color: footer appended (try=" + tries + ")")
            } catch (t: Throwable) {
                wrapping = false
                Logger.w(
                    TAG,
                    "theme_store_color: wrap failed " + t.javaClass.simpleName + " try=" + tries,
                )
                if (tries < 12) rv.postDelayed({ wrapLater(rv, act, tries + 1) }, 250)
            }
        }
    }

    // ---- 注入 -------------------------------------------------------------

    /**
     * 从外部（如 `ThemeStoreGuard` 的 onResume）触发一次注入。
     *
     * 2026-11-09 实证：onCreate 阶段列表 adapter 还是 null，包不上；
     * 页面 `onResume` 时列表已经建好，此时注入最稳。
     */
    fun injectNow(activity: Any?) {
        val act = activity as? Activity ?: return
        runCatching { tryInject(act, act.window?.decorView as? ViewGroup ?: return, 1) }
    }

    private fun injectRow(activity: Any?) {
        val act = activity as? Activity ?: return
        val root = act.window?.decorView as? ViewGroup ?: return
        // ★ 2026-11-09：onCreate 之后视图还没 inflate 完，立即找容器必然落空（日志一直是 fallback）。
        //   改成「post 一次 + 1.2 秒后重试一次」，第二次布局稳定后再找。
        root.post { tryInject(act, root, 0) }
    }

    private fun tryInject(act: Activity, root: ViewGroup, attempt: Int) {
        runCatching {
            val content = act.findViewById<ViewGroup>(android.R.id.content) ?: root
            if (content.findViewWithTag<View>("bilinp-custom-color") != null) return

            val rv = findRecycler(content)
            if (rv != null) {
                // ★ 2026-11-09：宿主用的是它自己 APK 里的 RecyclerView，
                //   与我们模块里的 androidx 类不是同一个 ClassLoader，`is RecyclerView` 判定失败、
                // ★ 2026-11-09：先按「真列表项」处理（钩宿主 adapter，滚动/连块/高度全部继承宿主）。
                //   钩不上才退回覆盖式跟随行。
                val xp = xpRef
                if (xp != null) {
                    runCatching { attachAsListItem(xp, act, rv) }
                    if (hookedAdapter != null) {
                        Logger.i(TAG, "theme_store_color: as list item")
                        return
                    }
                }
                attachFollowRow(act, rv, content)
                return
            }

            val column = findScrollColumn(content)
            if (column != null) {
                column.addView(
                    buildRow(act),
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                Logger.i(TAG, "theme_store_color: appended to scroll column")
                return
            }

            if (attempt == 0) {
                // 还没布局好，1.2 秒后再来一次
                root.postDelayed({ tryInject(act, root, 1) }, 1200)
                return
            }

            // 两次都没找到容器：贴底 + 打视图树（只打一次）
            val row = buildRow(act)
            if (content is FrameLayout) {
                content.addView(
                    row,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { gravity = Gravity.BOTTOM },
                )
            } else {
                content.addView(row, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
            }
            Logger.i(TAG, "theme_store_color: row injected (fallback)")
            dumpTree(content, 0, 0)
        }.onFailure {
            Logger.w(TAG, "theme_store_color: inject failed " + it.javaClass.simpleName)
        }
    }

    /**
     * 把视图树打进日志（诊断用）。
     *
     * 只打前 60 个节点、缩进表示层级，含类名与宽高 —— 足够看出这一页到底
     * 是 ScrollView / RecyclerView / 自绘容器中的哪一种。
     */
    private fun dumpTree(v: View, depth: Int, counter: Int): Int {
        var n = counter
        if (n > 60 || depth > 12) return n
        val indent = "  ".repeat(depth)
        Logger.i(
            TAG,
            "tree$indent" + v.javaClass.name + " " + v.width + "x" + v.height,
        )
        n++
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                n = dumpTree(v.getChildAt(i), depth + 1, n)
                if (n > 60) break
            }
        }
        return n
    }

    /**
     * 找列表：**按类名**判断，不用 `is RecyclerView`。
     *
     * 宿主的 RecyclerView 来自它自己的 APK（另一个 ClassLoader），
     * 用模块里的 androidx 类型做 instanceof 永远 false —— 这正是前几版一直掉兜底的原因。
     */
    private fun findRecycler(v: View): ViewGroup? {
        if (v is ViewGroup && v.javaClass.name.endsWith("RecyclerView")) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findRecycler(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    /**
     * 把「自定义颜色」行贴在列表最后一个可见项之后（2026-11-09）。
     *
     * 包不了宿主的 adapter（不同类型 + 不同 ClassLoader），改用**跟随定位**：
     * 行放进列表的父容器，每帧按最后一项的底边算 Y —— 视觉上就是紧跟列表末尾，且跟着滚动。
     */
    private fun attachFollowRow(act: Activity, rv: ViewGroup, content: ViewGroup) {
        val parent = rv.parent as? ViewGroup ?: content
        val box = buildRow(act)
        val lp: ViewGroup.LayoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        parent.addView(box, lp)
        // ★ 2026-11-09：底色必须**无条件**设置 —— 之前写在 `if (child != null)` 里面，
        //   而 onResume 时列表子项还没绑定，child 为 null，底色就没设上，行看着仍是纯黑。
        runCatching {
            val night = (act.resources.configuration.uiMode and 0x30) == 0x20
            box.setBackgroundColor(if (night) 0xFF1E1E1E.toInt() else 0xFFFFFFFF.toInt())
        }
        // 左右内缩尽量沿用列表项边距（拿不到就通栏）
        runCatching {
            var lastChild: View? = null
            for (i in 0 until rv.childCount) lastChild = rv.getChildAt(i)
            (lastChild?.layoutParams as? ViewGroup.MarginLayoutParams)?.let { m ->
                val flp = box.layoutParams as? FrameLayout.LayoutParams
                if (flp != null) {
                    flp.leftMargin = m.leftMargin
                    flp.rightMargin = m.rightMargin
                    box.layoutParams = flp
                }
            }
        }
        // ★ 2026-11-09 关键修正：原来这里设的是 GONE —— GONE 的 View **不参与测量**，
        //   高度永远是 0，于是 preDraw 里判定 h<=0 一直隐藏，表现就是「没有了」。
        //   改成 INVISIBLE：仍然测量，拿到高度后再摆位置并显示。
        box.visibility = View.INVISIBLE

        // ★ 2026-11-09：给列表底部留出「行高」的空白 —— 否则最后一项到底时
        //   行没有落点（之前一直 GONE，用户看到的是「没有了」）。
        val dm = act.resources.displayMetrics
        val rowH = (52 * dm.density).toInt()
        runCatching {
            rv.setPadding(rv.paddingLeft, rv.paddingTop, rv.paddingRight, rv.paddingBottom + rowH)
            rv.clipToPadding = false
        }

        rv.viewTreeObserver.addOnPreDrawListener(
            object : android.view.ViewTreeObserver.OnPreDrawListener {
                private var loggedOnce = false
                private var templated = false

                override fun onPreDraw(): Boolean {
                    runCatching {
                        val h = if (box.height > 0) box.height else box.measuredHeight
                        if (h <= 0 || rv.height <= 0) return true
                        // ★ 2026-11-09：一帧到位——用宿主真实行当模板，把尺寸/字号/间距照抄过来，
                        //   保证「看起来完全一样」，不靠我们猜 dp。
                        if (!templated) {
                            val last = lastChildOf(rv)
                            if (last != null && last.height > 0) {
                                templated = applyTemplate(box, last)
                            }
                        }
                        // 钉在「最后一个可见 item 的底边」下方 —— 这才是「挨着」。
                        // （GONE 不测量导致 h 永远 0 的老 bug 已改成 INVISIBLE，现在 h 有效。）
                        var lastBottom = -1
                        for (i in 0 until rv.childCount) {
                            val c = rv.getChildAt(i)
                            if (c.bottom > lastBottom) lastBottom = c.bottom
                        }
                        val hh = if (box.height > 0) box.height else box.measuredHeight
                        val anchor = if (lastBottom > 0) rv.top + lastBottom else rv.top + rv.height - hh
                        val targetTop = minOf(anchor, rv.top + rv.height - hh)
                        box.visibility = View.VISIBLE
                        box.translationY = (targetTop - box.top).toFloat()
                        if (!loggedOnce) {
                            loggedOnce = true
                            Logger.i(
                                TAG,
                                "follow row placed: last=" + lastBottom + " h=" + hh +
                                    " y=" + targetTop + " templated=" + templated,
                            )
                        }
                    }
                    return true
                }
            },
        )
        Logger.i(TAG, "theme_store_color: follow row attached")
    }

    /** 列表里底边最大的那个子 View（= 最后一行）。 */
    private fun lastChildOf(rv: ViewGroup): View? {
        var last: View? = null
        var max = -1
        for (i in 0 until rv.childCount) {
            val c = rv.getChildAt(i)
            if (c.bottom > max) {
                max = c.bottom
                last = c
            }
        }
        return last
    }

    /** 已记住的 xp 实例（供 tryInject 里的 adapter 钩子使用）。 */
    @Volatile private var xpRef: XposedInterface? = null

    /**
     * 诊断：把 adapter 数据列表第一个元素的字段打出来（2026-11-09）。
     *
     * 目的：伪造「自定义颜色」这一项时，需要知道 BiliSkin 里颜色存在哪、叫什么。
     */
    private fun dumpFirstItem(adapter: Any) {
        var c: Class<*>? = adapter.javaClass
        var depth = 0
        while (c != null && c != Any::class.java && depth < 4) {
            for (f in c.declaredFields) {
                if (!java.util.List::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val list = runCatching { f.get(adapter) as? List<*> }.getOrNull() ?: continue
                val first = list.firstOrNull() ?: continue
                Logger.i(TAG, "theme_store_color: list size=" + list.size + " itemType=" + first.javaClass.name)
                // 逐段 dump：每段有 title(b) + 子列表(c)
                for ((si, sec) in list.withIndex()) {
                    if (sec == null) continue
                    val title = runCatching {
                        sec.javaClass.getDeclaredField("b").apply { isAccessible = true }.get(sec)
                    }.getOrNull()
                    val children = runCatching {
                        sec.javaClass.getDeclaredField("c").apply { isAccessible = true }.get(sec)
                    }.getOrNull() as? List<*>
                    Logger.i(
                        TAG,
                        "theme_store_color: section[" + si + "] type=" + sec.javaClass.simpleName +
                            " title=" + title + " children=" + (children?.size ?: -1),
                    )
                    val child = children?.firstOrNull() ?: continue
                    Logger.i(TAG, "theme_store_color:   childType=" + child.javaClass.name)
                    var cc: Class<*>? = child.javaClass
                    var d3 = 0
                    while (cc != null && cc != Any::class.java && d3 < 3) {
                        for (ff in cc.declaredFields) {
                            ff.isAccessible = true
                            val v = runCatching { ff.get(child) }.getOrNull()
                            Logger.i(
                                TAG,
                                "theme_store_color:   child." + ff.name + " : " +
                                    ff.type.simpleName + " = " + (v?.toString()?.take(40) ?: "null"),
                            )
                        }
                        cc = cc.superclass
                        d3++
                    }
                    return
                }
                var ic: Class<*>? = first.javaClass
                var d2 = 0
                while (ic != null && ic != Any::class.java && d2 < 3) {
                    for (ff in ic.declaredFields) {
                        ff.isAccessible = true
                        val v = runCatching { ff.get(first) }.getOrNull()
                        Logger.i(
                            TAG,
                            "theme_store_color:   item." + ff.name + " : " + ff.type.simpleName +
                                " = " + (v?.toString()?.take(60) ?: "null"),
                        )
                    }
                    ic = ic.superclass
                    d2++
                }
                return
            }
            c = c.superclass
            depth++
        }
        Logger.i(TAG, "theme_store_color: no list field found on adapter")
    }

    /**
     * 诊断 v2（2026-11-09）：把分段列表**完整**打出来 —— 每段的类名、全部字段值、
     * 以及子列表第一个元素的类名与字段。目标：找到「主题颜色」那一段与它的色项类型。
     */
    private fun probeSections(adapter: Any) {
        var c: Class<*>? = adapter.javaClass
        var depth = 0
        while (c != null && c != Any::class.java && depth < 5) {
            for (f in c.declaredFields) {
                if (!java.util.List::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                val list = runCatching { f.get(adapter) as? List<*> }.getOrNull() ?: continue
                Logger.i(TAG, "probe: list=" + f.name + " size=" + list.size)
                for ((i, sec) in list.withIndex()) {
                    if (sec == null) continue
                    Logger.i(TAG, "probe: [" + i + "] " + sec.javaClass.name)
                    dumpFields(sec, "probe:    ", 2)
                    val kids = firstListField(sec)
                    if (kids != null) {
                        Logger.i(TAG, "probe:    kids=" + kids.size)
                        val kid = kids.firstOrNull()
                        if (kid != null) {
                            Logger.i(TAG, "probe:      kidType=" + kid.javaClass.name)
                            dumpFields(kid, "probe:        ", 2)
                        }
                    }
                }
                return
            }
            c = c.superclass
            depth++
        }
        Logger.i(TAG, "probe: no list field")
    }

    /** 打印对象的字段（含父类），值截断。 */
    private fun dumpFields(obj: Any, prefix: String, levels: Int) {
        var c: Class<*>? = obj.javaClass
        var d = 0
        while (c != null && c != Any::class.java && d < levels) {
            for (ff in c.declaredFields) {
                ff.isAccessible = true
                val v = runCatching { ff.get(obj) }.getOrNull()
                Logger.i(TAG, prefix + ff.name + " : " + ff.type.simpleName + " = " + (v?.toString()?.take(48) ?: "null"))
            }
            c = c.superclass
            d++
        }
    }

    /** 取对象里第一个 List 字段。 */
    private fun firstListField(obj: Any): List<*>? {
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            for (ff in c.declaredFields) {
                if (!java.util.List::class.java.isAssignableFrom(ff.type)) continue
                ff.isAccessible = true
                runCatching { ff.get(obj) as? List<*> }.getOrNull()?.let { return it }
            }
            c = c.superclass
        }
        return null
    }

    /** 我们的行要插在「少女粉」之前的下标（-1 = 还没算出来）。 */
    @Volatile private var pinkPos = -1

    /** 少女粉那一行的 view type（我们的行复用同一个布局）。 */
    @Volatile private var anchorType = 0

    /** 反射调用宿主原方法时的重入闸门。 */
    private val bypass = ThreadLocal<Boolean>()

    /** 顶层数据列表（adapter 的某个父类里那个 List 字段）。 */
    private fun topLevelList(adapter: Any): List<*>? {
        var c: Class<*>? = adapter.javaClass
        var d = 0
        while (c != null && c != Any::class.java && d < 5) {
            for (f in c.declaredFields) {
                if (!java.util.List::class.java.isAssignableFrom(f.type)) continue
                f.isAccessible = true
                runCatching { f.get(adapter) as? List<*> }.getOrNull()?.let { return it }
            }
            c = c.superclass
            d++
        }
        return null
    }

    private fun strField(obj: Any, name: String): String? = runCatching {
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj) as? String
    }.getOrNull()

    private fun intField(obj: Any, name: String): Int = runCatching {
        obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj) as? Int ?: -1
    }.getOrDefault(-1)

    /**
     * 算出「少女粉」在当前列表里的**展开下标**（2026-11-10）。
     *
     * 数据结构是分段：每段 = 1 个分组头 + N 个子项。少女粉是 mId==2 的那个子项。
     */
    private fun computePinkPos(adapter: Any): Int {
        val list = topLevelList(adapter)
        if (list == null) {
            Logger.i(TAG, "theme_store_color: pinkPos: no top list")
            return -1
        }
        Logger.i(TAG, "theme_store_color: pinkPos: sections=" + list.size)
        var pos = 0
        for (sec in list) {
            if (sec == null) continue
            val title = strField(sec, "b")
            val kids = firstListField(sec) ?: emptyList<Any?>()
            Logger.i(
                TAG,
                "theme_store_color: pinkPos sec type=" + sec.javaClass.simpleName +
                    " title=" + title + " kids=" + kids.size,
            )
            if (title == "主题颜色") {
                for ((i, k) in kids.withIndex()) {
                    if (k != null && intField(k, "mId") == 2) {
                        Logger.i(TAG, "theme_store_color: pinkPos=" + (pos + 1 + i))
                        return pos + 1 + i
                    }
                }
            }
            pos += 1 + kids.size
        }
        return -1
    }

    /** 以「真实下标」调用宿主自己的 getItemViewType（用 bypass 防止重入我们的钩子）。 */
    private fun hostType(adapter: Any, found: Map<String, java.lang.reflect.Method>, idx: Int): Int {
        val m = found.entries.firstOrNull { it.key.startsWith("getItemViewType/") }?.value ?: return 0
        bypass.set(true)
        return runCatching { m.invoke(adapter, idx) as Int }.getOrDefault(0).also { bypass.set(false) }
    }

    /** 以「真实下标」调用宿主自己的 onBindViewHolder。 */
    private fun hostBind(
        adapter: Any,
        found: Map<String, java.lang.reflect.Method>,
        key: String,
        holder: Any?,
        idx: Int,
    ): Any? {
        val m = found[key] ?: return null
        bypass.set(true)
        return runCatching {
            if (m.parameterCount == 3) m.invoke(adapter, holder, idx, emptyList<Any>())
            else m.invoke(adapter, holder, idx)
        }.also { bypass.set(false) }
    }

    /**
     * 把「自定义颜色」变成**真正的列表项**（2026-11-09 最终方案）。
     *
     * 用户三条要求：跟官方一样、能跟着滚动、跟其它项连成一块。
     * 之前的「覆盖式跟随行」做不到滚动和连块 —— 因为宿主 RecyclerView 来自它自己的
     * ClassLoader，我们的 Adapter 类型塞不进去。
     *
     * 现在换思路：**钩宿主 adapter 自己的方法**（同一个对象、同一个类，不需要类型兼容）：
     * - `getItemCount()` 返回 +1
     * - `getItemViewType(pos)` 最后一项复用上一个 item 的 type（拿现成布局）
     * - `onBindViewHolder(holder, pos)` 最后一项不原样绑定，而是把标题改成「自定义颜色」、
     *   色块改成当前颜色、并挂上点击打开色轮
     *
     * 这样它就是真的 item：滚动、高度、分隔线、卡片底色全部沿用宿主自己那套。
     */
    private fun attachAsListItem(xp: XposedInterface, act: Activity, rv: ViewGroup) {
        val adapter = runCatching {
            rv.javaClass.getMethod("getAdapter").invoke(rv)
        }.getOrNull() ?: return
        if (adapter === hookedAdapter) return

        // 收集方法（沿父类往上找，取最先声明的那份）
        val wanted = listOf("getItemCount", "getItemViewType", "onBindViewHolder")
        val found = LinkedHashMap<String, java.lang.reflect.Method>()
        var c: Class<*>? = adapter.javaClass
        while (c != null && c != Any::class.java) {
            for (m in c.declaredMethods) {
                if (m.name !in wanted) continue
                val key = m.name + "/" + m.parameterTypes.joinToString(",") { it.name }
                if (key !in found) found[key] = m
            }
            c = c.superclass
        }

        var armedCount = 0
        for ((key, m) in found) {
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE + 2, key))
                    .intercept { chain ->
                        val self = chain.thisObject
                        if (self !== adapter) return@intercept chain.proceed()
                        if (bypass.get() == true) return@intercept chain.proceed()

                        when {
                            key.startsWith("getItemCount/") -> {
                                val n = chain.proceed() as? Int ?: 0
                                realCount = n
                                if (pinkPos < 0) pinkPos = computePinkPos(adapter)
                                Logger.i(
                                    TAG,
                                    "theme_store_color: count=" + n + " -> " + (n + 1),
                                )
                                n + 1
                            }

                            key.startsWith("getItemViewType/") -> {
                                val pos = (chain.getArg(0) as? Int) ?: 0
                                if (pos >= realCount) {
                                    lastTypeCache
                                } else {
                                    val t = chain.proceed() as? Int ?: 0
                                    lastTypeCache = t
                                    t
                                }
                            }

                            key.startsWith("onBindViewHolder/") -> {
                                val anyHolder = chain.getArg(0)
                                val pos = (chain.getArg(1) as? Int) ?: -1
                                if (pos >= realCount) {
                                    runCatching { decorateItem(anyHolder, act) }
                                    null
                                } else {
                                    if (!insertedOnce) {
                                        insertedOnce = insertPinkEntry(adapter)
                                    }
                                    // 我们这一行把图藏了；复用到别的行时要把图放回来
                                    runCatching { showImagesOf(anyHolder) }
                                    // 2026-11-10：在「少女粉」那一行上挂长按 → 直接改色
                                    if (pos == pinkPos) {
                                        runCatching { attachPinkLongPress(anyHolder, act) }
                                    }
                                    chain.proceed()
                                }
                            }

                            else -> chain.proceed()
                        }
                    }
            }.isSuccess
            if (ok) armedCount++
        }
        hookedAdapter = adapter
        hookBindViewHolder(xp, act, rv, adapter)
        Logger.i(TAG, "theme_store_color: adapter hooked ($armedCount/${found.size}) keys=" + found.keys)

        // 2026-11-09：进入页面 1.5 秒后（数据已加载）自动 dump 一次分段结构
        runCatching {
            rv.postDelayed({
                runCatching { probeSections(adapter) }
            }, 1500)
        }

        // 2026-11-09 已确认（供下一步「伪造 BiliSkin」用）：
        //   adapter 的第二个父类 `b` 里 —— `a: java.util.List` 存数据、`b: SparseArrayCompat` 存 type 映射。
        //   要伪造一个「自定义颜色」skin，就往 `a` 尾部塞一个改了颜色的 BiliSkin 副本，
        //   并在 `b` 里登记它的 type。本次不动，避免再次弄坏调色板。
    }

    /**
     * 钩 `RecyclerView#bindViewHolder(holder, position)` —— 绑定必经之路。
     *
     * 2026-11-09 实测：只钩 adapter 的 `onBindViewHolder` 有时打不中（宿主走了带 payload 的重载），
     * 结果我们的项显示的是上一个 item 的残留文字（「已退订，将于%s到期」）。
     * 这一层是唯一入口，钩住它就一定能改写内容。
     */
    private fun hookBindViewHolder(
        xp: XposedInterface,
        act: Activity,
        rv: ViewGroup,
        adapter: Any,
    ) {
        val m = runCatching {
            rv.javaClass.methods.firstOrNull {
                it.name == "bindViewHolder" && it.parameterCount == 2 &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
        if (m == null) {
            Logger.w(TAG, "theme_store_color: bindViewHolder not found")
            return
        }
        runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE + 3, "bindViewHolder"))
                .intercept { chain ->
                    val target = chain.thisObject
                    val pos = (chain.getArg(1) as? Int) ?: -1
                    val sameAdapter = runCatching {
                        target.javaClass.getMethod("getAdapter").invoke(target) === adapter
                    }.getOrDefault(false)
                    if (sameAdapter && pos >= realCount) {
                        runCatching { decorateItem(chain.getArg(0), act) }
                        null
                    } else {
                        chain.proceed()
                    }
                }
        }.onSuccess { Logger.i(TAG, "theme_store_color: bindViewHolder hooked") }
            .onFailure { Logger.w(TAG, "theme_store_color: bindViewHolder hook failed") }
    }

    /** 上一个 item 的 view type（我们的项复用它，从而拿到宿主现成的行布局）。 */
    @Volatile private var lastTypeCache = 0

    /** 只 dump 一次。 */
    @Volatile private var dumpedOnce = false

    /** 数据层插入只做一次。 */
    @Volatile private var insertedOnce = false

    /** 宿主 adapter 的真实 item 数（由 getItemCount 钩子回填）。 */
    @Volatile private var realCount = 0

    /** 已经被我们包装过的 adapter（避免重复钩）。 */
    @Volatile private var hookedAdapter: Any? = null

    /**
     * 给色块上色。
     *
     * ★ 2026-11-09：不能用 `setColorFilter` —— 宿主的色块 drawable 是共享实例，
     *   挂一次 filter 会让**所有**行的色块一起变色（用户实测就是这个现象）。
     *   这里改成给这一张 View 换一个新背景，互不影响。
     */
    private fun paintSwatch(iv: android.widget.ImageView, color: Int, act: Activity) {
        val d = act.resources.displayMetrics.density
        iv.clearColorFilter()
        iv.colorFilter = null
        iv.setImageDrawable(null)
        iv.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = 2f * d
            setColor(color)
        }
    }

    /** 自定义色启用时隐藏宿主行的勾选，避免与我们的 ✓ 同时出现。 */
    private fun hideHostCheckIfCustom(holderAny: Any?) {
        if (!Prefs.bool(Prefs.K_ROAM_CUSTOM_THEME_ENABLED)) return
        val v = itemViewOf(holderAny) ?: return
        val imgs = ArrayList<android.widget.ImageView>()
        collectImages(v, imgs)
        if (imgs.size > 1) imgs[1].visibility = View.INVISIBLE
    }

    /** 清掉某一项里图片上的 colorFilter（避免我们上的色传染给其它行）。 */
    private fun clearFilters(holderAny: Any?) {
        val v = itemViewOf(holderAny) ?: return
        val imgs = ArrayList<android.widget.ImageView>()
        collectImages(v, imgs)
        imgs.forEach {
            it.colorFilter = null
            it.alpha = 1f
        }
    }

    /**
     * 往我们这一行插自己的色块 + ✓（tag = [EXTRA_TAG]）。
     *
     * 为什么不改宿主那张图：宿主所有行的色块用的是**同一个 Drawable 实例**，
     * `setColorFilter` / `setImageDrawable(null)` 会连累整张列表
     * （现象：所有色块变同色、部分行色块消失）。
     */
    private fun addOwnSwatchAndCheck(itemView: View, act: Activity) {
        clearExtras(itemView)
        val row = findRowContainer(itemView) ?: return
        val dm = act.resources.displayMetrics
        fun dp(v: Int) = (v * dm.density).toInt()

        val current = Prefs.string(Prefs.K_ROAM_CUSTOM_THEME)
        val color = runCatching { Color.parseColor(current) }.getOrDefault(0xFFFB7299.toInt())

        // 自己的色块（插在最前面）
        val swatch = View(act).apply {
            tag = EXTRA_TAG
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 2f * dm.density
                setColor(color)
            }
        }
        row.addView(swatch, 0, ViewGroup.LayoutParams(dp(16), dp(16)).also {
            if (it is ViewGroup.MarginLayoutParams) it.marginEnd = dp(20)
        })

        // 自己的 ✓（加在最后）
        val check = TextView(act).apply {
            tag = EXTRA_TAG
            text = "✓"
            textSize = 16f
            setTextColor(0xFFFB7299.toInt())
            visibility =
                if (Prefs.bool(Prefs.K_ROAM_CUSTOM_THEME_ENABLED) && current.isNotEmpty()) {
                    View.VISIBLE
                } else {
                    View.INVISIBLE
                }
        }
        row.addView(check, ViewGroup.LayoutParams(dp(22), dp(22)))
    }

    /** 清掉上一轮插进去的自定义 view（防止复用污染到别的行）。 */
    private fun clearExtras(v: View) {
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                val c = v.getChildAt(i)
                if (c.tag == EXTRA_TAG) v.removeViewAt(i) else clearExtras(c)
            }
        }
    }

    /** 找到「色块 + 标题」所在的那个横向容器。 */
    private fun findRowContainer(v: View): ViewGroup? {
        if (v is ViewGroup) {
            var hasImg = false
            var hasText = false
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.javaClass.name.contains("ImageView")) hasImg = true
                if (c.javaClass.name.contains("TextView")) hasText = true
            }
            if (hasImg && hasText) return v
            for (i in 0 until v.childCount) {
                findRowContainer(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** 把某一项里的图片重新显示（复用到普通行时用）。 */
    private fun showImagesOf(holderAny: Any?) {
        val v = itemViewOf(holderAny) ?: return
        val imgs = ArrayList<android.widget.ImageView>()
        collectImages(v, imgs)
        imgs.forEach { it.visibility = View.VISIBLE }
    }

    /** 打开色轮（带「恢复默认」）。行标题与少女粉行共用这一套。 */
    private fun openWheel(act: Activity, title: TextView?) {
        val now = Prefs.string(Prefs.K_ROAM_CUSTOM_THEME)
        com.bilipnp.app.ui.nativeui.ColorWheelDialog.show(
            act,
            now.ifBlank { "#FFFF6699" },
            "修改少女粉颜色",
            onReset = { resetToDefaultPink(title) },
        ) { picked ->
            Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, picked)
            Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, true)
            title?.text = "修改少女粉颜色  ✓"
            refreshAdapter()
            Logger.i(TAG, "theme_store_color: picked from button (+notify)")
        }
    }

    /**
     * 在「少女粉」那一行挂长按 → 打开色轮（2026-11-10）。
     *
     * 只加监听器，不动布局/图片，所以不会连累其它行。
     */
    private fun attachPinkLongPress(holderAny: Any?, act: Activity) {
        val v = itemViewOf(holderAny) ?: return
        v.setOnLongClickListener {
            val now = Prefs.string(Prefs.K_ROAM_CUSTOM_THEME)
            com.bilipnp.app.ui.nativeui.ColorWheelDialog.show(
                act,
                now.ifBlank { "#FFFF6699" },
                "修改少女粉颜色",
                onReset = { resetToDefaultPink(null) },
            ) { picked ->
                Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, picked)
                Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, true)
                refreshAdapter()
                Logger.i(TAG, "theme_store_color: pick from pink row (+notify)")
            }
            true
        }
    }

    /**
     * 在数据层把「修改少女粉颜色」这一项插入到**少女粉上面**（2026-11-10）。
     *
     * 不走下发位置重排（那会崩），而是复制一条少女粉的 BiliSkin、改名后插到它前面，
     * 让宿主自己按它的规则渲染 —— 位置天然在少女粉之上，样式也完全一致。
     */
    private fun insertPinkEntry(adapter: Any): Boolean {
        val list = topLevelList(adapter) ?: return false
        var base = 0
        for (sec in list) {
            if (sec == null) continue
            val title = strField(sec, "b")
            @Suppress("UNCHECKED_CAST")
            val kids = firstListField(sec) as? MutableList<Any?>
            if (kids == null) {
                base += 1
                continue
            }
            if (title == "主题颜色") {
                if (kids.any { it != null && strField(it, "mName") == "修改少女粉颜色" }) return false
                val idx = kids.indexOfFirst { it != null && intField(it, "mId") == 2 }
                if (idx < 0) return false
                val src = kids[idx] ?: return false
                val copy = runCatching {
                    src.javaClass.getDeclaredConstructor().apply { isAccessible = true }
                        .newInstance()
                }.getOrNull() ?: return false
                // 逐字段复制
                var c: Class<*>? = src.javaClass
                while (c != null && c != Any::class.java) {
                    for (f in c.declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                        f.isAccessible = true
                        runCatching { f.set(copy, f.get(src)) }
                    }
                    c = c.superclass
                }
                runCatching {
                    src.javaClass.getDeclaredField("mName").apply { isAccessible = true }
                        .set(copy, "修改少女粉颜色")
                }
                kids.add(idx, copy)
                // 通知刷新（宿主的下标是「段头 + 子项」展平后的位置）
                val pos = base + 1 + idx
                runCatching {
                    var ac: Class<*>? = adapter.javaClass
                    while (ac != null) {
                        val m = ac.declaredMethods.firstOrNull {
                            it.name == "notifyItemInserted" && it.parameterCount == 1
                        }
                        if (m != null) {
                            bypass.set(true)
                            m.invoke(adapter, pos)
                            bypass.set(false)
                            break
                        }
                        ac = ac.superclass
                    }
                }
                Logger.i(TAG, "theme_store_color: inserted pink entry at kids[" + idx + "] pos=" + pos)
                return true
            }
            base += 1 + kids.size
        }
        return false
    }

    /** 恢复默认少女粉：清掉自定义色 + 关开关，并**立刻刷新列表**（不用重进页面）。 */
    private fun resetToDefaultPink(title: TextView?) {
        Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, "")
        Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, false)
        title?.text = "修改少女粉颜色"
        refreshAdapter()
        Logger.i(TAG, "theme_store_color: reset to default pink (+notify)")
    }

    /** 让宿主列表重新绑定，颜色立刻回到默认。 */
    private fun refreshAdapter() {
        val a = hookedAdapter ?: return
        runCatching {
            val m = a.javaClass.methods.firstOrNull {
                it.name == "notifyDataSetChanged" && it.parameterCount == 0
            } ?: return
            bypass.set(true)
            m.invoke(a)
            bypass.set(false)
        }.onFailure { bypass.set(false) }
    }

    /** 把宿主现成的 item 改成「修改少女粉颜色」那一行。 */
    private fun decorateItem(holderAny: Any?, act: Activity) {
        val itemView = itemViewOf(holderAny) ?: return

        // 1) 所有文字：第一个当标题，其余（副标题「5硬币/月」「已退订…」）清掉
        val texts = ArrayList<TextView>()
        collectTexts(itemView, texts)
        val title = texts.firstOrNull()
        title?.text = "修改少女粉颜色"
        for (i in 1 until texts.size) {
            texts[i].text = ""
            texts[i].visibility = View.GONE
        }

        // 2) 按钮 / 色块：**都不要**（用户要求这行只有文字）
        val buttons0 = ArrayList<View>()
        collectByClass(itemView, "Button", buttons0)
        buttons0.forEach { it.visibility = View.GONE }
        val imgs0 = ArrayList<android.widget.ImageView>()
        collectImages(itemView, imgs0)
        imgs0.forEach { it.visibility = View.GONE }

        // 3) 勾选：只藏「这一行」的勾选图标（visibility，不动共享 drawable），
        //    避免和宿主真正选中的那一行同时出现两个 ✓。色块保持宿主原样不动。
        val imgs = ArrayList<android.widget.ImageView>()
        collectImages(itemView, imgs)
        if (imgs.size > 1) imgs[1].visibility = View.INVISIBLE

        // 长按 = 恢复少女粉默认颜色
        itemView.setOnLongClickListener {
            Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, "")
            Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, false)
            title?.text = "修改少女粉颜色"
            Logger.i(TAG, "theme_store_color: reset to default pink")
            true
        }

        itemView.setOnClickListener {
            val now = Prefs.string(Prefs.K_ROAM_CUSTOM_THEME)
            com.bilipnp.app.ui.nativeui.ColorWheelDialog
                .show(act, now.ifBlank { "#FF6699" }, "修改少女粉颜色", onReset = { resetToDefaultPink(title) }) { picked ->
                    Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, picked)
                    Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, true)
                    title?.text = "修改少女粉颜色"
                    Logger.i(TAG, "theme_store_color: item picked -> " + picked)
                    // ★ 关键：让列表重新绑定，少女粉那块颜色当场就换
                    refreshAdapter()
                }
        }
        Logger.i(TAG, "theme_store_color: item decorated (texts=" + texts.size + ")")
    }

    /**
     * 取 ViewHolder 的 itemView。
     *
     * 2026-11-09 踩坑：`RecyclerView$ViewHolder` 里 `itemView` 是**字段**，没有 `getItemView()` 方法，
     * 之前按方法取 → 一直返回 null，整行装饰被静默跳过（表现就是那行显示别的 item 的残留文字）。
     */
    private fun itemViewOf(holderAny: Any?): View? {
        if (holderAny == null) return null
        runCatching {
            holderAny.javaClass.getMethod("getItemView").invoke(holderAny) as? View
        }.getOrNull()?.let { return it }
        var c: Class<*>? = holderAny.javaClass
        while (c != null) {
            val f = runCatching { c.getDeclaredField("itemView") }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return runCatching { f.get(holderAny) as? View }.getOrNull()
            }
            c = c.superclass
        }
        return null
    }

    private fun collectTexts(v: View, out: MutableList<TextView>) {
        val cn = v.javaClass.name
        if (cn.contains("TextView") && v is TextView) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectTexts(v.getChildAt(i), out)
        }
    }

    /** 按类名关键字收集（宿主的控件类名带前缀，不能靠 instanceof）。 */
    private fun collectByClass(v: View, keyword: String, out: MutableList<View>) {
        if (v.javaClass.name.contains(keyword)) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectByClass(v.getChildAt(i), keyword, out)
        }
    }

    /** 找到行内容的根（宿主的 item 里通常包了一层）。 */
    private fun findRowRoot(v: View): View? {
        var cur: View = v
        repeat(3) {
            if (cur is ViewGroup && cur.childCount == 1) {
                cur = cur.getChildAt(0)
            }
        }
        return cur
    }

    private fun collectImages(v: View, out: MutableList<android.widget.ImageView>) {
        val cn = v.javaClass.name
        if (cn.contains("ImageView") && v is android.widget.ImageView) out.add(v)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectImages(v.getChildAt(i), out)
        }
    }

    /**
     * 把宿主真实行的尺寸/字号/间距抄到我们的行上（2026-11-09）。
     *
     * 用户要求「跟其它颜色选项一模一样」，靠猜 dp 永远差一点；
     * 这里直接读宿主那一行的：行高、内边距、色块尺寸与左间距、标题字号与颜色。
     */
    private fun applyTemplate(box: View, template: View): Boolean {
        return runCatching {
            val boxGroup = box as? ViewGroup ?: return false
            val row = boxGroup.getChildAt(1) as? LinearLayout ?: return false
            val swatch = row.getChildAt(0) as? View ?: return false
            val label = row.getChildAt(1) as? TextView ?: return false

            // 行高
            box.layoutParams = (box.layoutParams ?: ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, template.height,
            )).apply { height = template.height }
            // 内边距
            row.setPadding(
                template.paddingLeft, template.paddingTop,
                template.paddingRight, template.paddingBottom,
            )

            // 模板里的子 View：图片（色块）、文字（标题）
            val tplSwatch = findChild(template, android.widget.ImageView::class.java)
            val tplText = findChild(template, TextView::class.java)

            if (tplSwatch != null && tplSwatch.width > 0) {
                swatch.layoutParams = LinearLayout.LayoutParams(
                    tplSwatch.width, tplSwatch.height,
                ).apply {
                    leftMargin = tplSwatch.left
                    marginEnd = ((tplText?.left ?: 0) - tplSwatch.right).coerceAtLeast(0)
                }
            }
            if (tplText != null) {
                label.setTextSize(
                    android.util.TypedValue.COMPLEX_UNIT_PX, tplText.textSize,
                )
                label.setTextColor(tplText.currentTextColor)
                label.typeface = tplText.typeface
            }
            box.requestLayout()
            Logger.i(
                TAG,
                "template applied: h=" + template.height + " pad=" + template.paddingLeft +
                    " swatch=" + (tplSwatch?.width ?: -1) + " textPx=" + (tplText?.textSize ?: -1f),
            )
            true
        }.getOrDefault(false)
    }

    /** 深度优先找第一个指定类型的子 View。 */
    private fun <T : View> findChild(root: View, cls: Class<T>): T? {
        if (cls.isInstance(root)) return cls.cast(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findChild(root.getChildAt(i), cls)?.let { return it }
            }
        }
        return null
    }

    /**
     * 找「滚动容器里的纵向 LinearLayout」（这一页实际是 ScrollView + LinearLayout）。
     *
     * 返回那个 LinearLayout，之后把我们的行 append 到它尾部 —— 位置就是最后一行之后，
     * 并且跟着页面一起滚动。
     */
    private fun findScrollColumn(v: View): LinearLayout? {
        val cn = v.javaClass.name
        if (cn.contains("ScrollView") && v is ViewGroup) {
            // ScrollView 只有一个直接子 View，通常是 LinearLayout
            for (i in 0 until v.childCount) {
                val child = v.getChildAt(i)
                if (child is LinearLayout) {
                    if (child.orientation == LinearLayout.VERTICAL) return child
                } else if (child is ViewGroup) {
                    findScrollColumn(child)?.let { return it }
                }
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findScrollColumn(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // ---- 行视图（与官方主题色行同尺寸）--------------------------------------

    private fun buildRow(act: Activity): View {
        val dm = act.resources.displayMetrics
        fun dp(v: Int) = (v * dm.density).toInt()

        // 尺寸全部取自宿主真实视图树（dumpsys 实测）：
        //   每一行 175px 高（=50dp）、左侧色块 56px（=16dp）、标题文字约 15sp、右侧勾 77px（=22dp）
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            tag = "bilinp-custom-color"
        }
        val divider = View(act).apply { setBackgroundColor(0x1FFFFFFF) }
        box.addView(divider, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1) / 2),
        ).apply { leftMargin = dp(20) })

        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
        }
        box.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(50),
        ))

        val current = Prefs.string(Prefs.K_ROAM_CUSTOM_THEME)
        val enabled = Prefs.bool(Prefs.K_ROAM_CUSTOM_THEME_ENABLED) && current.isNotEmpty()

        val swatch = View(act).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(2).toFloat()
                setColor(runCatching { Color.parseColor(current) }.getOrDefault(0xFFFB7299.toInt()))
            }
        }
        row.addView(swatch, LinearLayout.LayoutParams(dp(16), dp(16)).apply {
            marginEnd = dp(20)
        })

        val label = TextView(act).apply {
            text = "自定义颜色"
            // 与宿主主题色行的标题一致（实测字高与「罗兰紫」对齐）
            textSize = 16f
            setTextColor(0xFFDDDDDD.toInt())
        }
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val check = TextView(act).apply {
            text = "✓"
            textSize = 16f
            setTextColor(0xFFFB7299.toInt())
            visibility = if (enabled) View.VISIBLE else View.INVISIBLE
        }
        row.addView(check, LinearLayout.LayoutParams(dp(22), dp(22)))

        row.setOnClickListener {
            val now = Prefs.string(Prefs.K_ROAM_CUSTOM_THEME)
            com.bilipnp.app.ui.nativeui.ColorWheelDialog.show(
                act,
                now.ifBlank { "#FFFB7299" },
                "自定义颜色",
            ) { picked ->
                Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME, picked)
                Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, true)
                runCatching {
                    (swatch.background as? android.graphics.drawable.GradientDrawable)
                        ?.setColor(Color.parseColor(picked))
                }
                check.visibility = View.VISIBLE
                Logger.i(TAG, "theme_store_color: picked + enabled")
            }
        }
        // 长按 = 取消启用（勾消失，回落到主题原色）
        row.setOnLongClickListener {
            Prefs.putLocal(Prefs.K_ROAM_CUSTOM_THEME_ENABLED, false)
            check.visibility = View.INVISIBLE
            Logger.i(TAG, "theme_store_color: disabled")
            true
        }
        return box
    }

    // ---- 适配器尾巴 -------------------------------------------------------

    /**
     * 包一层适配器，在末尾多报一个 item —— 位置天然在列表最后一项之后，
     * 因此「挨着」且会跟着列表一起滚动。
     */
    private class FooterAdapter(
        private val inner: RecyclerView.Adapter<RecyclerView.ViewHolder>,
        private val factory: () -> View,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = inner.itemCount + 1

        override fun getItemViewType(position: Int): Int =
            if (position == inner.itemCount) Int.MIN_VALUE else inner.getItemViewType(position)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == Int.MIN_VALUE) {
                val box = FrameLayout(parent.context)
                box.addView(factory(), FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                return object : RecyclerView.ViewHolder(box) {}
            }
            @Suppress("UNCHECKED_CAST")
            return (inner as RecyclerView.Adapter<RecyclerView.ViewHolder>)
                .onCreateViewHolder(parent, viewType)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (position == inner.itemCount) return
            @Suppress("UNCHECKED_CAST")
            (inner as RecyclerView.Adapter<RecyclerView.ViewHolder>)
                .onBindViewHolder(holder, position)
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (position == inner.itemCount) return
            @Suppress("UNCHECKED_CAST")
            (inner as RecyclerView.Adapter<RecyclerView.ViewHolder>)
                .onBindViewHolder(holder, position, payloads)
        }
    }
}
