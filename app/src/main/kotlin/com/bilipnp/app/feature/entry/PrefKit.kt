package com.bilipnp.app.feature.entry

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.ui.nativeui.NativeScreen
import com.bilipnp.app.ui.nativeui.UiNode
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.util.Logger
import java.lang.reflect.Proxy

/**
 * androidx.preference 的反射工具 —— 宿主内「哔哩NP」模块菜单专用。
 *
 * 为什么用反射而不是 `compileOnly` 依赖 androidx.preference：
 * 1. 菜单跑在**宿主进程**里，用的是宿主自带的 androidx.preference，版本未知；
 *    `compileOnly` 会假设 API 兼容，宿主版本一变就是 NoSuchMethodError。
 * 2. 模块 APK 自己也打包了 androidx UI 库，LSPosed 的模块 ClassLoader 可能让
 *    `androidx.*` 命中模块内副本，出现两份 androidx 混用。
 * 反射只依赖「类名 + 方法名 + **参数类型可赋值**」，对宿主版本差异最宽容。
 * （★ 曾经只按「方法名 + 参数个数」匹配，导致 `setTitle(String)` 命中 `setTitle(int)`
 *   后静默抛异常，标题全空 —— 详见下面 [call] 的注释，不要退回旧写法。）
 *
 * 7.4.0 实测在位（dex 类型表，`_scratch/biliNP_rev/dex740_types.txt`）：
 * Preference / PreferenceCategory / PreferenceGroup / PreferenceManager /
 * PreferenceScreen / SwitchPreferenceCompat / TwoStatePreference / ListPreference /
 * SeekBarPreference / PreferenceFragmentCompat 全部存在。
 * ★ `PreferenceDataStore` **不存在** —— 不要碰它。
 */
internal object PrefKit {

    private const val PKG = "androidx.preference."


    private val methodCache = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method>()

    /** [load] 的 `Class.forName` 缓存（换页时同一批类名被查几十次）。key 含 ClassLoader 身份。 */
    private val classCache = java.util.concurrent.ConcurrentHashMap<String, Class<*>>()

    /** [new] 的构造器缓存（同 [methodCache] 的理由：`c.constructors` 同样是复制数组）。 */
    private val ctorCache = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Constructor<*>>()

    /**
     * **最后一次已知的**宿主 Fragment 实例（换入菜单 / 每次 wire / 每次 resume 都会刷新，**不清空**）。
     *
     * nav 行点击时用它做**自主导航** —— 见 [navigate] 的注释：宿主 Fragment 若覆写
     * `onPreferenceTreeClick` 并恒返回 `true`，androidx 框架自己那条
     * 「读 `getFragment()` → 开新 Fragment」的路径就永远走不到，真机上表现为
     * 「菜单里每一行点下去都没反应」。
     *
     * ★★ 2026-10-17 真机根因（用户原话「首次点能进子页，后面点无反应」）：这里**原来是瞬时全局**
     * （`HostSettingsEntry.swapToMenu` 的 `finally` 立刻把它清成 null）。于是所有走**宿主点击路由**
     * 的行（`Preference.performClick()` → 我们挂在行上的 `OnPreferenceClickListener`）在回调里拿到的
     * `navHost` **必然是 null**，只能 `selfNav=false` 什么也不做 —— 真机日志里那 22 行
     * `nav click: key=bilipnp_nav_* … selfNav=false` 就是它。
     *
     * 现在改成**持久引用**：只在拿到新的宿主实例时刷新，永不清空。宿主实例已随返回销毁时，
     * [navigate] 会用「上次的容器 id + 容器里当前真正在位的 Fragment」兜底。
     */
    internal var hostRef: Any? = null

    /** [navigate] 成功导航后记录的容器 id：宿主 view 已随返回销毁时用它兜底。 */
    internal var lastContainerId: Int = 0

    /**
     * 从某个 Fragment 的 view 反推容器 id 并记住它（[HostSettingsEntry.wireRowClicks] 每次挂点击时调）。
     *
     * ★ 2026-10-17：这是"返回后再点还能导航"的**最可靠来源** —— 它取自 RecyclerView 所在
     * Fragment view 的父 ViewGroup，而那次 wire 一定发生在页面真的可见时。
     */
    internal fun rememberContainer(fromView: View): Int {
        val id = (fromView.parent as? ViewGroup)?.id ?: 0
        if (id != 0 && id != View.NO_ID) lastContainerId = id
        return lastContainerId
    }

    fun load(simple: String, cl: ClassLoader): Class<*>? {
        // ★ 2026-10-17 流畅度：`Class.forName` 也要缓存（换页建 20~50 行，同一批类名查几十次）。
        //   key 里带 ClassLoader 身份，避免宿主类与模块类的同名类互相串（见类头注释第 2 条）。
        val key = System.identityHashCode(cl).toString() + ':' + simple
        classCache[key]?.let { return it }
        return runCatching { Class.forName(PKG + simple, false, cl) }
            .getOrNull()
            ?.also { if (classCache.size > 256) classCache.clear(); classCache[key] = it }
    }

    /**
     * `(类名#方法名/实参类型…) -> Method` 的缓存查询（[methodCache] 的说明见字段注释）。
     *
     * 命中即直接 invoke；未命中才走 [resolve]，并把 `isAccessible = true` 与结果一起缓存
     * （反射调用的 `setAccessible` 只需做一次）。
     */
    private fun cachedMethod(cls: Class<*>, name: String, args: Array<out Any?>): java.lang.reflect.Method? {
        val key = cacheKey(cls, name, args)
        methodCache[key]?.let { return it }
        val m = resolve(cls, name, args) ?: return null
        m.isAccessible = true
        if (methodCache.size > 512) methodCache.clear()
        methodCache[key] = m
        return m
    }

    private fun cacheKey(cls: Class<*>, name: String, args: Array<out Any?>): String {
        val sb = StringBuilder(cls.name.length + name.length + 24)
        sb.append(cls.name).append('#').append(name)
        for (a in args) sb.append('/').append(a?.javaClass?.name ?: "*")
        return sb.toString()
    }

    /**
     * 按「方法名 + 参数个数 + **参数类型可赋值**」找实例方法并调用。
     *
     * ★ 2026-10-13 真机根因修正（必须保留）：原实现只按「名字 + 参数个数」匹配，
     * 于是 `setTitle(String)` 会随机命中 `setTitle(CharSequence)` 或 `setTitle(int)`。
     * 命中 `setTitle(int)` 时 `invoke(target, "哔哩NP")` 抛 IllegalArgumentException，
     * 被下面的 `runCatching` **静默吞掉** —— 结果是：
     *   · 根入口 Preference 的标题为空 ⇒ 用户在设置里**看不到「哔哩NP」这一行**；
     *   · 模块菜单每一行的标题/副标题为空 ⇒ 用户看到「一些菜单文字都没了」。
     * 两个症状同源。因此必须做真正的重载解析，不能只数参数个数。
     */
    fun call(target: Any?, method: String, vararg args: Any?): Any? {
        if (target == null) return null
        return runCatching {
            // ★ 2026-10-17 流畅度：走 [cachedMethod]（原来每次都 `resolve` → `cls.methods` 复制数组）。
            val m = cachedMethod(target.javaClass, method, args) ?: return null
            m.invoke(target, *args)
        }.getOrNull()
    }

    /**
     * 与 [call] 同义，但**失败时打日志**（tag 由 [logTag] 指定）。
     *
     * ★ 2026-10-16 真机根因修正（必须保留）：[call] 的 `runCatching{}.getOrNull()` 把
     * 「方法不存在」「实参类型不匹配」「invoke 抛异常」三种失败**全部吞成 null**，
     * 调用方只能看到「没结果」，完全无法定位是哪一环断的。真机上 `wireRowClicks`
     * 报 `children=21 wired=0`（一行点击都没挂上），日志里却**没有一个字**说明原因，
     * 就是因为三处 `?: continue` 全走了这条静默路径。
     *
     * 排查点击链路这类「静默失联」问题必须用本方法：失败即打 tag 与完整异常原因。
     */
    fun callLogged(tag: String, target: Any?, method: String, vararg args: Any?): Any? {
        if (target == null) {
            Logger.w(tag, "callLogged($method): target is null")
            return null
        }
        val cls = target.javaClass
        return runCatching {
            // ★ 2026-10-17 流畅度：同样走缓存（这个函数在 rewire 里每 child 都会调）。
            val m = cachedMethod(cls, method, args) ?: run {
                Logger.w(tag, "callLogged: no method $method/${args.size} on ${cls.name}")
                return null
            }
            m.invoke(target, *args)
        }.getOrElse { t ->
            // 反射调用抛的是 InvocationTargetException，**真正的原因在 cause 里**：
            // 只打 `t.message` 会得到 `InvocationTargetException: null`（真机 switch 行
            // `performClick` 就是这么炸的），等于什么都没说。这里把 cause 链一起打出来。
            val cause = t.cause
            Logger.w(
                tag,
                "callLogged: $method on ${cls.name} threw ${t.javaClass.simpleName}: ${t.message}" +
                    (if (cause == null) {
                        ""
                    } else {
                        " ← cause ${cause.javaClass.name}: ${cause.message}" +
                            (cause.stackTrace.firstOrNull()?.let { " @${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})" } ?: "")
                    }),
            )
            null
        }
    }

    fun callStatic(cl: ClassLoader, simple: String, method: String, vararg args: Any?): Any? {
        val c = load(simple, cl) ?: return null
        return runCatching {
            val m = cachedMethod(c, method, args) ?: return null
            m.invoke(null, *args)
        }.getOrNull()
    }

    /** 重载解析：优先「每个实参都能赋值给形参」的候选，全不匹配才退回第一个同名候选。 */
    private fun resolve(cls: Class<*>, name: String, args: Array<out Any?>): java.lang.reflect.Method? {
        val cands = cls.methods.filter { it.name == name && it.parameterTypes.size == args.size }
        if (cands.isEmpty()) return null
        return cands.firstOrNull { m ->
            m.parameterTypes.indices.all { i ->
                val p = boxed(m.parameterTypes[i])
                val a = args[i]
                if (a == null) !m.parameterTypes[i].isPrimitive else p.isAssignableFrom(a.javaClass)
            }
        } ?: cands.first()
    }

    /** 原始类型 → 包装类型；反射实参永远是装箱对象，必须比包装类型。 */
    private fun boxed(t: Class<*>): Class<*> = when (t) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        else -> t
    }

    /** 单参构造（androidx.preference 全部偏好类的构造签名都是 `(Context)`）。 */
    fun new(ctx: Context, cl: ClassLoader, simple: String): Any? {
        // ★ 2026-10-17 流畅度：构造器也缓存（换页要 new 出 20~50 行，每行都 `c.constructors` 复制数组）。
        val key = System.identityHashCode(cl).toString() + ':' + simple
        ctorCache[key]?.let { c -> return runCatching { c.newInstance(ctx) }.getOrNull() }
        val c = load(simple, cl) ?: return null
        return runCatching {
            val ctor = c.constructors.firstOrNull {
                it.parameterTypes.size == 1 && it.parameterTypes[0] == Context::class.java
            } ?: c.constructors.firstOrNull { it.parameterTypes.size == 1 } ?: return null
            ctor.isAccessible = true
            if (ctorCache.size > 256) ctorCache.clear()
            ctorCache[key] = ctor
            ctor.newInstance(ctx)
        }.getOrNull()
    }

    /**
     * 直接写 `Preference.mSummary` 字段，**绕开 `setSummary()` 触发的 notifyChanged()**。
     *
     * ★ 2026-10-23「上下滑动排序会变 / 同一行出现两次」的最终根因：
     * `MenuKit.alignToUpstream` 在整页已挂到屏幕上之后，对 43 行逐行 `setSummary(...)`；
     * androidx 的 `Preference.setSummary()` 每次都 `notifyChanged()` → adapter
     * `notifyItemChanged(i)`，43 行 = 43 次通知。RecyclerView 在滚动过程中反复重绑 child，
     * 复用错位累积，屏幕上的行就与偏好树的 position 对不上（真机 `rv children: pos=-1`）。
     *
     * 这里改成反射直接写字段：文案照样改，但不触发任何通知。取不到字段时退回 `setSummary`。
     */
    fun setSummaryQuiet(pref: Any?, text: String) {
        if (pref == null) return
        val ok = runCatching {
            var c: Class<*>? = pref.javaClass
            while (c != null) {
                val f = runCatching { c!!.getDeclaredField("mSummary") }.getOrNull()
                if (f != null) {
                    f.isAccessible = true
                    f.set(pref, text)
                    return@runCatching true
                }
                c = c.superclass
            }
            false
        }.getOrDefault(false)
        if (!ok) runCatching { call(pref, "setSummary", text) }
    }

    fun set(pref: Any?, method: String, value: Any?) {
        if (pref == null || value == null) return
        call(pref, method, value)
    }

    /**
     * 显式排序位。
     *
     * ★ 2026-10-16 真机反馈（用户 m01075-2）：根菜单里「解锁番剧限制 / 空降助手」跑到了列表**最下面**，
     * 而不是游X 原样的最上面。`Preference` 的 `order` 默认是 `DEFAULT_ORDER`，
     * `PreferenceGroup.findInsertIndex` 在同序时的插入位置由宿主版本决定，不能依赖。
     * 现在每个分组与组内每一行都显式给定递增的 order，插入位置与渲染顺序都可确定。
     */
    /**
     * 关掉某个 RecyclerView 的 ItemAnimator（设为 null）。
     *
     * ★ 2026-10-23「上下滑动排序会变」的根治手段之一：宿主设置页 adapter 开了
     * `setHasStableIds(true)`，列表默认带 DefaultItemAnimator；行 stable id 一旦与上一帧
     * 不完全一致（重填/换页/宿主重建），RecyclerView 会播「全部移动」动画，视觉上就是
     * 行顺序在跳、同一行出现两次。置 null 后只做即时重绘。
     *
     * 反射实现（编译期没有 androidx.recyclerview 依赖）。
     */
    /**
     * 让宿主的偏好列表**按 position 绑定、不复用旧 child、不播移动动画**。
     *
     * ★ 2026-10-23「上下滑动排序会变」的根治实现，三项缺一不可：
     * - `adapter.setHasStableIds(false)`：宿主原本开着 stable id（`Preference.getId()`），
     *   运行期 new 出来的行 id 与宿主预期不一致，滚动复用后 child 会挂到错的 position。
     * - `setItemAnimator(null)`：stable id 变化会触发「全部移动」动画，把错位放大成视觉跳动。
     * - `setItemViewCacheSize(0)`：不让旧 child 留在缓存里被复用。
     *
     * ★ 不要在这里调 `notifyDataSetChanged()`：布局间隙调用会把所有 child 的
     * adapter position 打成 NO_POSITION，下一帧错位更严重（真机实测踩到过）。
     */
    fun hardenPreferenceList(rv: Any?) {
        if (rv == null) return
        // ★ 2026-10-23 定案：**只关 ItemAnimator，其它一律不碰**。
        //
        //   排查记录（真机逐步验证）：
        //   - 不滚动、刚进页 → 无重复（`duplicates: none`）；
        //   - 滚动之后 → 同一行出现在两个 y 上（如 `移除所有内容` @645/@857）。
        //   ⇒ 重复来自 RecyclerView 的**动画中间态**：`MenuKit.alignToUpstream` 在整页挂载后
        //     逐行改摘要，androidx 每行 `notifyChanged()` → 43 个 change 动画排队播放；
        //     动画期间 child 处于「旧位置 + 新位置」两个副本状态，截屏正好抓到两层。
        //
        //   曾经同时试过 `setItemViewCacheSize(0)` 和 `setHasStableIds(false)`：**更糟** ——
        //   已 attached 的 adapter 改 stable-id 契约会让 id→position 映射与 ViewHolder 缓存失配，
        //   产生真正的「幽灵 child」。所以只保留这一项。
        runCatching { call(rv, "setItemAnimator", null) }
    }


    fun setOrder(pref: Any?, n: Int) {
        if (pref == null) return
        call(pref, "setOrder", n)
    }

    /** 分组子项数量；非 `PreferenceGroup` 时返回 0。 */
    fun childCount(node: Any?, cl: ClassLoader): Int {
        val g = load("PreferenceGroup", cl) ?: return 0
        if (node == null || !g.isInstance(node)) return 0
        return (call(node, "getPreferenceCount") as? Int) ?: 0
    }

    /** 分组子项；越界或非分组时返回 null。 */
    fun childAt(node: Any?, cl: ClassLoader, i: Int): Any? {
        val g = load("PreferenceGroup", cl) ?: return null
        if (node == null || !g.isInstance(node)) return null
        return call(node, "getPreference", i)
    }

    /**
     * 把一屏偏好**按 androidx 的渲染顺序**展平成一行一个元素的列表。
     *
     * ★ 2026-10-16 真机根因修正（必须保留）：[HostSettingsEntry.wireRowClicks] 原来想靠
     * `RecyclerView.getChildAdapterPosition(child)` + `adapter.getItem(pos)` 把 itemView
     * 反查回它绑定的 `Preference`。真机（B 站 7.4.0）实测**两条路都断**：
     * ```
     * W BiliNP : [entry] entry: callLogged: no method getItem/1 on androidx.preference.c
     * W BiliNP : [entry] entry: wire: getItem failed — missed=21 adapter=androidx.preference.c
     * I BiliNP : [entry] entry: wire: row clicks attached on RecyclerView children=21 wired=0
     * ```
     * `androidx.preference.c` 就是被 R8 混淆后的 `PreferenceGroupAdapter`，它上面的
     * `getItem(int)` 也被改名/内联掉了，按名字反射必然找不到；ViewHolder 那条路同样取不到。
     * 于是 21 行**一行点击都没挂上** —— 用户看到的就是「菜单出来了，但点哪一行都没反应」。
     *
     * 解法：不再问宿主 adapter 要 Preference，而是**自己按同一个顺序展开** `PreferenceScreen`。
     * 只依赖 `getPreferenceCount()` / `getPreference(int)` 两个 androidx 长期稳定的公开方法
     * （[childCount] / [childAt]），不碰任何混淆名，宿主升级也不会失效。
     *
     * ★★ 2026-10-17 真机实证修正（用户 m01131「菜单项和实际进的页面不符，好像都是往下移了一位」）：
     * 根 `PreferenceScreen` **自己不是 adapter 里的一行** —— 宿主的 `PreferenceGroupAdapter`
     * 只列出 screen 的**子项**（分组则仍是「自己先占一行、再递归它的子项」）。
     * 原来这里 `walk(screen)` 把 screen 也塞进 `flat[0]`，于是 `flat[pos]` 恒比真实行**早一位**，
     * 点 A 行执行 A 上一行的动作。真机取证（`rowview` 诊断：我们的下标 vs 屏幕上真正渲染的文字）：
     * ```
     * pos=0  pref=哔哩NP       view=[]        ← 真实是第一个分组行（高 56，无文本）
     * pos=5  pref=播放器       view=[首页]
     * pos=20 pref=重启         view=[关于]
     * ```
     * 这同时解释了更早的「点关于是重启？」（点渲染成"关于"的行 → `flat[20]` = 重启 → 真重启）。
     * 现在只从 screen 的子项开始展开，`adapterPosition == 下标` 对每一页都成立。
     */
    fun flatten(screen: Any?, cl: ClassLoader): List<Any> {
        if (screen == null) return emptyList()
        val out = ArrayList<Any>(32)
        fun walk(node: Any) {
            // 分组自身也是 adapter 里的一行（分组标题行），必须先入列再递归 —— 顺序错一位，
            // 整张表就全错行，点第一行会去点别的行。
            out.add(node)
            for (i in 0 until childCount(node, cl)) {
                childAt(node, cl, i)?.let { walk(it) }
            }
        }
        // ★ 不 `walk(screen)`：根 screen 没有自己的行（见上面的真机实证）。
        for (i in 0 until childCount(screen, cl)) {
            childAt(screen, cl, i)?.let { walk(it) }
        }
        return out
    }


    // ---- 监听器（宿主接口只能靠动态代理实现） ----------------------------------

    /**
     * 取宿主「偏好监听器」接口的**真实类** —— 严禁按上游名硬编码。
     *
     * ★★ 2026-10-17 真机根因（「菜单点击完全没反应」的最终根因，必须保留）：
     * 宿主 7.4.0 的 dex 里 `androidx.preference.Preference` 这个**类名被保留**，
     * 但它的**嵌套接口被 R8 改了名**。反编译硬证据
     * （`_scratch/jadx-click/sources/androidx/preference/Preference.java`）：
     *   · `:401/:940` `getOnPreferenceChangeListener()` / `setOnPreferenceChangeListener(Preference.c)`
     *     ⇒ `OnPreferenceChangeListener` → **`Preference$c`**
     *   · `:406/:944` `getOnPreferenceClickListener()` / `setOnPreferenceClickListener(Preference.d)`
     *     ⇒ `OnPreferenceClickListener` → **`Preference$d`**
     * 于是宿主里 `Class.forName("androidx.preference.Preference$OnPreferenceClickListener")`
     * 必然 ClassNotFoundException ⇒ 老实现（按上游名 `load`）返回 null，而所有调用点都是
     * 静默的 `?.let { call(...) }` ⇒ **每一行都没装上监听器** ⇒
     * `Preference.performClick()`（`Preference.java:1063`）走到 `mOnClickListener == null`
     * 的回退分支，又因 `mIntent == null` 什么也不做 ⇒ 用户看到「点下去连水花都没有」。
     * 真机取证：17229 行日志里 `todo row clicked`（该行 handler 必打）**一次都没有**，
     * 而 nav 行能点通 —— 因为 nav 行是 [HostSettingsEntry.selfNavigate] 自己导航，
     * 不走监听器。
     *
     * 现在改为**按方法签名取接口**：`setter` 的形参类型就是那个接口（形参类型跟接口名
     * 是否被混淆无关），对混淆与版本升级都稳。上游名只留作第二退路。
     */
    private fun listenerIface(
        cl: ClassLoader,
        ownerSimple: String,
        setter: String,
        upstreamSimple: String,
        methodName: String,
    ): Class<*>? {
        val owner = load(ownerSimple, cl)
        // ① 权威来源：`setter(接口)` 的形参类型
        val byParam = owner
            ?.methods
            ?.firstOrNull {
                it.name == setter && it.parameterTypes.size == 1 && it.parameterTypes[0].isInterface
            }
            ?.parameterTypes
            ?.get(0)
        if (byParam != null) {
            if (byParam.name != PKG + upstreamSimple) {
                Logger.i("entry", "listener iface: $setter -> ${byParam.name}（宿主已改名，按签名取到）")
            }
            return byParam
        }
        // ② 退路：上游名（未混淆的宿主/旧版本）
        load(upstreamSimple, cl)?.let { return it }
        // ③ 退路：扫 owner 的嵌套 interface，找声明了目标方法的那一个
        owner?.declaredClasses
            ?.firstOrNull { it.isInterface && it.methods.any { m -> m.name == methodName } }
            ?.let { return it }
        Logger.w(
            "entry",
            "listener iface NOT FOUND: $setter / $upstreamSimple / $methodName —— 该行会点不动",
        )
        return null
    }

    fun onChange(cl: ClassLoader, handler: (Any?) -> Boolean): Any? {
        val iface = listenerIface(
            cl,
            "Preference",
            "setOnPreferenceChangeListener",
            "Preference\$OnPreferenceChangeListener",
            "onPreferenceChange",
        ) ?: return null
        // ★★ 2026-10-17 真机根因 #2（开关行点击抛异常的那条）：宿主不只改了**接口名**，连
        // **方法名**一起改了。反编译硬证据 `_scratch/jadx-click/sources/androidx/preference/Preference.java`：
        //   · `:112-114` `public interface c { boolean a(Preference, Object); }`  ← change 接口
        //     ⇒ 方法名是 **`a`**，不是 `onPreferenceChange`
        //   · `:117-119` `public interface d { boolean onPreferenceClick(Preference); }` ← click 接口
        //     ⇒ 只有这一个侥幸保留了上游名
        // 老实现按 `name == "onPreferenceChange"` 派发 ⇒ 永远走 `else -> null` ⇒ 宿主
        // `TwoStatePreference` 拆箱 boolean 时抛 NPE（真机：
        // `listener callback threw: java.lang.NullPointerException: Expected to unbox a 'boolean'
        //  primitive type but was returned null @$Proxy71.a`）⇒ `SwitchPreferenceCompat.performClick()`
        // 整个抛 InvocationTargetException ⇒ 开关行点了没反应。
        // 修法：**按接口自己声明的方法名派发**（名字再改也跟得上），参数个数只作兜底。
        val method = ifaceMethod(iface)
        logIfaceOnce(iface, method, "onPreferenceChange")
        return proxy(iface, "BiliNPOnChange") { name, args ->
            if (name == method || (args?.size ?: 0) == 2) handler(args?.getOrNull(1)) else null
        }
    }

    fun onClick(cl: ClassLoader, handler: () -> Boolean): Any? {
        val iface = listenerIface(
            cl,
            "Preference",
            "setOnPreferenceClickListener",
            "Preference\$OnPreferenceClickListener",
            "onPreferenceClick",
        ) ?: return null
        val method = ifaceMethod(iface)
        logIfaceOnce(iface, method, "onPreferenceClick")
        return proxy(iface, "BiliNPOnClick") { name, args ->
            if (name == method || (args?.size ?: 0) == 1) handler() else null
        }
    }

    /** 接口→真名只打印一次：`onChange` 每个开关行都会调，逐行打会把日志刷爆（也拖慢主线程）。 */
    private val loggedIface = HashSet<String>()

    private fun logIfaceOnce(iface: Class<*>, method: String?, upstream: String) {
        val k = iface.name
        val first = synchronized(loggedIface) { loggedIface.add(k) }
        if (!first) return
        Logger.i(
            "entry",
            "listener method: ${iface.name} -> $method" +
                if (method != upstream) "（上游名 $upstream 已被 R8 改名）" else "",
        )
    }

    /**
     * 取接口里那个「真正干活」的方法名（跳过 Object 的三件套）。
     *
     * ★ 2026-10-17：宿主会连方法名一起混淆（`Preference$c.a`），所以**任何按上游方法名硬编码的
     * `if (name == "onXxx")` 派发都是隐患** —— 这里从接口自身取真名。
     */
    private fun ifaceMethod(iface: Class<*>): String? =
        iface.methods.firstOrNull { it.name != "toString" && it.name != "hashCode" && it.name != "equals" }?.name

    /**
     * 装监听器，**失败必须留痕**。
     *
     * 老代码所有安装点都写成 `?.let { call(pref, "setOnXxxListener", it) }`：`call` 的
     * `runCatching{}.getOrNull()` 把「没接口/方法不存在/invoke 抛异常」全吞成 null，
     * 上面那个 CNFE 就是这样潜伏的 —— 日志里一个字都没有，只看得到「点了没反应」。
     * 监听器为 null（接口没取到）时也在这里显式告警。
     */
    fun listen(pref: Any?, setter: String, listener: Any?) {
        if (pref == null) return
        if (listener == null) {
            Logger.w("entry", "listen: listener is null for $setter on ${pref.javaClass.name}")
            return
        }
        callLogged("entry", pref, setter, listener)
    }

    private fun proxy(
        iface: Class<*>,
        tag: String,
        body: (String, Array<Any?>?) -> Any?,
    ): Any? = runCatching {
        Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
            when (method.name) {
                "toString" -> tag
                "hashCode" -> System.identityHashCode(iface)
                "equals" -> false
                else -> {
                    val r = body(method.name, args)
                    // ★ 2026-10-17：宿主接口方法返回 `boolean`（基本类型）时**绝不能回 null** ——
                    //   调用方会立刻拆箱，真机就是这条：
                    //   `java.lang.NullPointerException: Expected to unbox a 'boolean' primitive type
                    //    but was returned null @$Proxy71.a`。
                    //   默认回 `false`（"别改状态" 语义上最安全）。
                    if (r == null && method.returnType == java.lang.Boolean.TYPE) false else r
                }
            }
        }
    }.getOrNull()

    // ---- 逐类行构建 ------------------------------------------------------------

    /**
     * 开关行。返回 null = 宿主没有 SwitchPreferenceCompat（调用方跳过并记诊断）。
     */
    /**
     * 「点行只执行它自己的监听器、不走 `performClick()`」的 key 集合。
     *
     * ★ 2026-10-20 真机根因（用户连报两次「开关打不开」）：日志里一行点击出现**两次**状态变化：
     * ```
     * entry: switch: roam.fix_region -> true     ← 我们挂在行上的点击监听器
     * entry: switch: roam.fix_region -> false    ← TwoStatePreference.performClick() 自己又取反一次
     * ```
     * 两次互相抵消 ⇒ 开关永远打不开。凡是「行上挂了点击监听器、自己处理状态」的开关行
     * （本函数建的所有 switch 行、以及 `MenuKit.switchRowAction` 的行）都必须登记进这里；
     * `HostSettingsEntry` 的行点击命中就直接调监听器，完全不进 `performClick()`。
     */
    internal val rowActionKeys: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal fun isRowActionOnly(key: String?): Boolean = key != null && key in rowActionKeys

    /** 直接触发该行挂的 `OnPreferenceClickListener`（不经过 performClick）。 */
    internal fun fireRowAction(pref: Any?): Boolean {
        val listener = call(pref, "getOnPreferenceClickListener") ?: return false
        call(listener, "onPreferenceClick", pref)
        return true
    }
    fun switchRow(
        ctx: Context,
        cl: ClassLoader,
        key: String,
        title: String,
        summary: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit,
    ): Any? {
        // ★ 2026-10-23 原生模式：不建宿主 Preference，产出声明式节点（见 NativeScreen）。
        if (NativeScreen.active()) {
            return UiNode.Switch(
                title = title,
                key = key,
                summary = summary,
                read = { Prefs.bool(key, checked) },
                write = onToggle,
            )
        }
        val pref = new(ctx, cl, "SwitchPreferenceCompat") ?: return null
        set(pref, "setKey", key)
        set(pref, "setTitle", title)
        // 摘要为空时**不追加**「（已开启）/（已关闭）」小字：用户 m01075-1 要求
        // 「入口和主菜单和参考实现要一样不需要说明小字」，参考实现 的开关本身没有状态小字。
        fun summaryText(on: Boolean): String =
            if (summary.isBlank()) "" else if (on) "$summary（已开启）" else "$summary（已关闭）"
        set(pref, "setSummary", summaryText(checked))
        set(pref, "setPersistent", false)
        call(pref, "setChecked", checked)
        // ★ 2026-10-17：**点行体（不是点开关控件）也必须能切**。
        // `TwoStatePreference` 的 change 监听器只有开关控件自己的 `onCheckedChanged` 会调；
        // `Preference.performClick()` 根本不碰 change 监听器，而宿主 7.4.0 的
        // `onPreferenceTreeClick` 恒返回 true 会吞掉点击 ⇒ 只挂 change 监听器的开关行，
        // 点行体永远死（真机日志里 switch 行只留 `-> performClick ok=null` 一行）。
        //
        // ★★ 重入闸（`applying`）——必须留：`setChecked()` 会同步回调 `onCheckedChanged`
        // ⇒ change 监听器 ⇒ 再 `onToggle`；若不加闸，一次点击会**落盘两次**（先由控件回调解一次、
        // 再由下面的 `apply(next)` 解一次），真机表现为状态忽正忽反，
        // 而 `performClick` 那条链还会抛 `InvocationTargetException`（嵌套回调打爆栈）。
        // 规则：由外层 `apply(next)` 统一做一次副作用；闸门期间 change 回调只放行不落盘。
        rowActionKeys.add(key)
        var applying = false
        fun applyState(on: Boolean) {
            call(pref, "setSummary", summaryText(on))
            // ★ 2026-10-17：开关行"真的生效了没有"的唯一判据 ——
            // 原来只打 `-> performClick ok=null`（void 方法必然 null），
            // switch 行到底有没有翻、onToggle 有没有被调，日志里看不见。
            Logger.i("entry", "switch: $key -> $on")
            onToggle(on)
        }
        val change = onChange(cl) { v ->
            val b = v as? Boolean
            if (b != null && !applying) applyState(b)
            true
        }
        listen(pref, "setOnPreferenceChangeListener", change)
        listen(
            pref,
            "setOnPreferenceClickListener",
            onClick(cl) {
                val now = (call(pref, "isChecked") as? Boolean) ?: false
                val next = !now
                applying = true
                try {
                    call(pref, "setChecked", next)
                } finally {
                    applying = false
                }
                applyState(next)
                true
            },
        )
        return pref
    }


    /**
     * 导航行：点击进入宿主设置子页，由 [HostSettingsEntry] 把该子页换成模块子菜单。
     *
     * 用户定案（2026-10-13）：模块菜单必须**两级** —— 主项目列表点进去才是各子功能开关，
     * 而不是把所有开关平铺成一长条。
     *
     * 用显式 `setFragment(<类名>)` + extras 传目标 feature（无隐式 action，防钓鱼；安全评审 A3）。
     * extras 会被宿主复制进目标 Fragment 的 arguments，[HostSettingsEntry] 据此判断要渲染哪一页。
     *
     * @return null = 宿主缺 Preference 类或 `getExtras` 不可用（调用方跳过并记诊断）。
     */
    fun navRow(
        ctx: Context,
        cl: ClassLoader,
        key: String,
        title: String,
        summary: String,
        targetFragment: String,
        extras: Map<String, Any>,
    ): Any? {
        val pref = new(ctx, cl, "Preference") ?: return null
        set(pref, "setKey", key)
        set(pref, "setTitle", title)
        set(pref, "setSummary", summary)
        set(pref, "setPersistent", false)
        set(pref, "setFragment", targetFragment)
        val b = call(pref, "getExtras") as? Bundle
        if (b == null) {
            Logger.w("entry", "navRow: getExtras unavailable; row $key cannot carry args")
            return null
        }
        for ((k, v) in extras) {
            when (v) {
                is Boolean -> b.putBoolean(k, v)
                is String -> b.putString(k, v)
                is Int -> b.putInt(k, v)
                else -> Logger.w("entry", "navRow: unsupported extra type for $k")
            }
        }
        // 自主导航优先（详见 [navigate]）：返回 true 时 androidx 框架不再走它自己的 setFragment
        // 路径；拿不到宿主视角（没 fragment / 没容器 / 没 FragmentManager）时返回 false 回退。
        val click = onClick(cl) {
            // ★ 2026-10-17：host 取不到就退回 **Preference 自己的 Context**（设置页里就是那个
            //   Activity）—— 它一定还活着，[navigate] 会从这里拿到 FragmentManager。
            //   真机现象：返回菜单后再点，日志只有 `nav click: … selfNav=false` 而无任何原因 ⇒
            //   现在把 host 是谁、以及 navigate 的失败原因全部打进日志。
            val host = hostRef ?: call(pref, "getContext")
            val self = host != null && navigate(host, targetFragment, extras)
            Logger.i(
                "entry",
                "nav click: key=$key page=${extras[HostSettingsEntry.ARG_FEATURE]} selfNav=$self" +
                    " host=${host?.javaClass?.simpleName ?: "<null>"}",
            )
            self
        }
        listen(pref, "setOnPreferenceClickListener", click)
        return pref
    }

    /**
     * 自己把目标子页 Fragment 换进宿主容器的槽位 —— 等价于
     * `PreferenceFragmentCompat.startPreferenceFragment(preference, true)`，
     * 但**完全不经过宿主的 `onPreferenceTreeClick`**。
     *
     * 为什么必须自己来（2026-10-16 真机根因）：B 站 7.4.0 的设置页 Fragment 覆写了
     * `onPreferenceTreeClick` 做埋点并恒返回 `true`，androidx 框架那条
     * 「`getFragment()` 非空就开新 Fragment」的分支因此永远不执行。入口行（挂在**根**
     * Fragment 上）能点通，我们自己插进子页 Fragment 的那些 nav 行则全部点不动。
     *
     * 全程反射：宿主与模块各自打包了一份 androidx.fragment，编译期类型不能混用。
     * 容器 id 取当前 Fragment 的 view 的父 ViewGroup（就是 `mPrefFragmentContainerViewId`）。
     *
     * ★ 2026-10-17 加固（宿主实例已随返回销毁时也要能导航）：
     * 1. 容器 id 优先取 `host.getView()` 的父容器；宿主 view 已销毁（返回后再点、或 hostRef 是
     *    上一次的实例）时退回 [lastContainerId]；
     * 2. 事务发起者优先用**容器里真正在位的那个 Fragment**（`findFragmentById(containerId)`）——
     *    它一定是用户当前看到的页，比拿一个可能已被 detach 的 hostRef 更准。
     *
     * @return true = 已自行导航；false = 任一环节拿不到，调用方回退到框架的 `setFragment`。
     */
    /**
     * 整页滑入：由模块自己演，不透明、零资源 id、零宿主依赖。
     *
     * ★★ 2026-10-17（真机反馈「字重叠」后的最终形态）：动画**必须只作用在新页自己的 view** 上
     * （[fragment] 是我们刚 new 出来的实例，`getView()` 拿到的必然是它，不会误伤旧页），
     * 而且必须等 `executePendingTransactions()` 之后 —— 那时旧页已经从容器里移除，不存在两页共存。
     *
     * 为什么不用 `setCustomAnimations` / `android.R.anim.*`：
     * 1. 它只吃**资源 id**，而动画由**宿主的 Resources** 解析，模块自己的 anim 资源在宿主进程里
     *    解析不到（这是要求"不复用宿主素材、以后适配其它版本"的直接约束）；
     * 2. framework 的 fade 是交叉淡化 ⇒ 新旧两页同时可见 ⇒ "字重叠"；
     * 3. framework 只有 `slide_in_left`/`slide_out_right`（方向感不对），没有右侧推入。
     * `ViewPropertyAnimator` 不碰 Resources，任何宿主版本都一样。
     */
    private fun slideIn(fragment: Any?, host: Any, containerId: Int) {
        runCatching {
            val v = call(fragment, "getView") as? View ?: return
            val act = activityOf(host) as? android.app.Activity
            val width = v.width.takeIf { it > 0 }
                ?: (act?.findViewById<View>(containerId)?.width ?: 0).takeIf { it > 0 }
                ?: 1080
            v.translationX = width * 0.25f
            v.animate()
                .translationX(0f)
                .setDuration(220L)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
            Logger.i("entry", "slide-in: width=$width from=${(width * 0.25f).toInt()}px 220ms")
        }.onFailure { Logger.w("entry", "slide-in skipped: ${it.javaClass.simpleName}") }
    }

    /**
     * 从「宿主 Fragment / Preference 的 Context / 任何 ContextWrapper」里找出它背后的 Activity。
     *
     * ★ 2026-10-17：这是 `selfNav=false` 的**最后一道保险** —— 即使持久 `hostRef` 拿到的实例已经
     * detach（`getView()`/`getParentFragmentManager()` 全 null），只要还能碰到 Activity，
     * 就一定能拿到 FragmentManager 并 `replace`。
     */
    private fun activityOf(x: Any?): Any? {
        if (x == null) return null
        if (x is android.app.Activity) return x
        call(x, "getActivity")?.let { if (it is android.app.Activity) return it }
        // Preference 的 `getContext()` 在设置页里就是那个 Activity（或它的 ContextWrapper）
        if (x is android.content.Context) return x
        return null
    }

    internal fun navigate(host: Any, targetFragment: String, extras: Map<String, Any>?): Boolean =
        runCatching {
            // ★ 2026-10-17：**每个失败分支都必须留痕**。原来 5 个 `return@runCatching false`
            //   一个日志都不打 ⇒ 真机上 "`selfNav=false` 但看不见原因" 完全无法排查。
            fun bail(why: String): Boolean {
                Logger.w("entry", "navigate bail: $why")
                return false
            }
            val view = call(host, "getView") as? View
            val fromView = ((view?.parent as? ViewGroup)?.id ?: 0).takeIf { it != 0 && it != View.NO_ID }
            val containerId = fromView ?: lastContainerId
            if (containerId == 0) {
                return@runCatching bail("no container id (view=${view != null} last=$lastContainerId host=${host.javaClass.simpleName})")
            }
            // androidx.fragment 1.2.0+ 是 getParentFragmentManager()，1.1.0 是 getFragmentManager()
            var fm = call(host, "getParentFragmentManager") ?: call(host, "getFragmentManager")
            // 兜底：host 可能是个已经 detach 的 Fragment，或干脆是 Preference 的 Context（Activity）。
            if (fm == null) {
                val act = activityOf(host)
                if (act != null) fm = call(act, "getSupportFragmentManager") ?: call(act, "getFragmentManager")
            }
            // 容器里当前在位的 Fragment 才是"用户正看的这一页"：用它发起事务，
            // 保证 hostRef 过期（返回后实例被替换/销毁）时导航依然打到当前页面上。
            val live = if (fm != null) call(fm, "findFragmentById", containerId) else null
            if (live != null && live !== host) {
                fm = call(live, "getParentFragmentManager") ?: call(live, "getFragmentManager") ?: fm
            }
            if (fm == null) {
                return@runCatching bail("no FragmentManager (container=$containerId host=${host.javaClass.simpleName})")
            }
            val cls = runCatching {
                Class.forName(targetFragment, false, host.javaClass.classLoader)
            }.getOrNull() ?: return@runCatching bail("class not found: $targetFragment")
            val ctor = runCatching { cls.getDeclaredConstructor() }.getOrNull()
                ?: return@runCatching bail("no no-arg ctor: $targetFragment")
            ctor.isAccessible = true
            val fragment = ctor.newInstance()
            val args = Bundle()
            for ((k, v) in extras.orEmpty()) {
                when (v) {
                    is Boolean -> args.putBoolean(k, v)
                    is String -> args.putString(k, v)
                    is Int -> args.putInt(k, v)
                    else -> Logger.w("entry", "navigate: unsupported extra type for $k")
                }
            }
            call(fragment, "setArguments", args)
            val tx = call(fm, "beginTransaction")
                ?: return@runCatching bail("no beginTransaction on ${fm.javaClass.name}")
            // ★★ 2026-10-17 真机反馈修正（「卡的那几个页面字都重叠了」）：
            // **不要** `setCustomAnimations`。框架的进入/退出动画是**交叉淡入淡出**，旧的整页视图
            // 要等动画结束才被移除 ⇒ 那 220ms 里新旧两页**同时半透明地叠在一起**，看起来就是
            // 「字都重叠了」；慢的页面（几十行偏好）渲染吃紧时这个窗口更明显。
            // 这里改成：事务立刻执行（旧页马上销毁，不存在两页共存），然后由模块自己做**不透明**
            // 的整页滑入 —— 既没有叠影，又是原生"从右推入"的手感。
            call(tx, "replace", containerId, fragment)
            call(tx, "addToBackStack", null)
            call(tx, "commit")
            // 立即执行 pending 事务。`commitNow` 不能与 `addToBackStack` 同用（会抛
            // IllegalStateException），`executePendingTransactions` 可以，且同样在当前帧内完成。
            call(fm, "executePendingTransactions")
            slideIn(fragment, host, containerId)
            lastContainerId = containerId
            Logger.i(
                "entry",
                "nav self-transaction: container=$containerId fragment=$targetFragment" +
                    " via=${if (view != null) "hostView" else "lastContainer"}" +
                    " owner=${if (live != null && live !== host) live.javaClass.simpleName else host.javaClass.simpleName}",
            )
            true
        }.getOrElse {
            Logger.w("entry", "navigate failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }

    /**
     * 点击循环选择行（替代 ListPreference）。
     *
     * ★ 2026-10-13 真机反馈：空降助手里用 [listRow]（ListPreference）一点击就崩溃。
     * androidx.preference 的 ListPreference 点击要弹 [androidx.preference.ListPreferenceDialogFragmentCompat]，
     * 这条链在宿主的设置 Fragment 里不可靠（宿主版本/主题/FragmentManager 差异都可能炸）。
     * 改成「点一下换下一个值」的普通 Preference：不建对话框、不依赖宿主任何 Dialog 基建，最稳。
     */
    fun cycleRow(
        ctx: Context,
        cl: ClassLoader,
        key: String,
        title: String,
        labels: Array<CharSequence>,
        values: Array<CharSequence>,
        current: String,
        onPick: (String) -> Unit,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Cycle(
                title = title,
                key = key,
                labels = labels.map { it.toString() },
                values = values.map { it.toString() },
                read = { current },
                write = onPick,
            )
        }
        val pref = new(ctx, cl, "Preference") ?: return null
        set(pref, "setKey", key)
        set(pref, "setTitle", title)
        set(pref, "setPersistent", false)
        fun labelOf(v: String): String {
            val i = values.indexOfFirst { it.toString() == v }
            return if (i in labels.indices) labels[i].toString() else v
        }
        var idx = values.indexOfFirst { it.toString() == current }
        call(pref, "setSummary", labelOf(current))
        val click = onClick(cl) {
            idx = (idx + 1).mod(values.size)
            val next = values[idx].toString()
            // ★ 2026-10-17：循环选择行"到底轮到哪个值"必须留痕（原来只留 `-> performClick ok=null`，
            // 看不出有没有生效、生效成什么）。
            Logger.i("entry", "cycle: $key -> $next")
            onPick(next)
            call(pref, "setSummary", labelOf(next))
            true
        }
        listen(pref, "setOnPreferenceClickListener", click)
        return pref
    }

    /** 纯展示行（不可点、不持久化）。 */
    fun infoRow(
        ctx: Context,
        cl: ClassLoader,
        title: String,
        summary: String,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Info(title = title, key = "info:$title", summary = summary)
        }
        val pref = new(ctx, cl, "Preference") ?: return null
        set(pref, "setTitle", title)
        set(pref, "setSummary", summary)
        set(pref, "setPersistent", false)
        call(pref, "setSelectable", false)
        return pref
    }

    /** 点击弹框的展示行（用于放长文本，避免 summary 被截断）。 */
    fun infoRowClickable(
        ctx: Context,
        cl: ClassLoader,
        title: String,
        summary: String,
        onClickRow: () -> Unit,
    ): Any? {
        if (NativeScreen.active()) {
            return UiNode.Action(
                title = title,
                key = "action:$title",
                summary = summary,
                run = onClickRow,
            )
        }
        val pref = infoRow(ctx, cl, title, summary) ?: return null
        call(pref, "setSelectable", true)
        listen(
            pref,
            "setOnPreferenceClickListener",
            onClick(cl) {
                // 弹框类行（`TextListAction` / `SubtitleStyleAction` / `BottomBarAction`）在真机上
                // 曾表现为「点了没反应」，而 `performClick()` 返回 void、看不出回调有没有跑
                // ⇒ 进入动作前先留痕（配合 HostSettingsEntry 的 `clickL=` 一起判读）。
                Logger.i("entry", "info row clicked: $title")
                onClickRow()
                true
            },
        )
        return pref
    }

    fun category(ctx: Context, cl: ClassLoader, title: String): Any? {
        val c = new(ctx, cl, "PreferenceCategory") ?: return null
        set(c, "setTitle", title)
        return c
    }

    private fun labelOf(
        entries: Array<CharSequence>,
        values: Array<CharSequence>,
        value: String,
    ): String {
        val i = values.indexOfFirst { it.toString() == value }
        return if (i in entries.indices) entries[i].toString() else value
    }
}
