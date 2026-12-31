package com.bilipnp.app.feature.entry

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.MenuContract
import com.bilipnp.app.core.util.Logger

/**
 * 宿主设置入口 · 「Preference 行点击接线」簇（2026-12-31 第七轮：从 1340 行的 HostSettingsEntry 搬出，748 行）。
 *
 * 职责：把宿主设置页的 Preference 行换成我们的点击路由 —— 调度（scheduleRowClickWiring）→ 去抖挂点击
 * （onModulePageResume + onRowClick / wireRowClicks / rewireOnce）→ child-attach 钩（attachChildAttachHook）
 * → 行 ↔ Preference 的对应（preferenceFromHolder / viewTexts / titleOf / findRecycler）→ 判定辅助
 * （isMarkedSubpage / argFeature / wantOpenMenu / load）。
 *
 * 共享状态与常量仍在 [HostSettingsEntry]（HOST_ROW_TAG / PREFERENCE_CLASS / attachedRewire / flatCache* /
 * wiredRvs / swapToMenu 等，已 internal）；入口 install 仍在 HostSettingsEntry。
 */
internal object HostSettingsWire {

    private fun scheduleRowClickWiring(fragment: Any, screen: Any?) {
        // ★ 2026-10-17 真机回归根因（"只有首次进菜单能点，之后全没反应"）：
        // 这里原来有一道 `if (!wiredInstances.add(fragment)) return` 的**一次性门闩**。
        // 宿主设置页复用的是**同一个 Fragment 实例**（返回根菜单 / 再进子页都不换对象），
        // 于是第二次调用被门闩挡住直接 return，新换入的 21 行**一个监听器都没挂** ——
        // 表现就是"首次进去能点、退出再进点什么都没反应"。
        //
        // 现在不再用实例做幂等：每次换菜单都重新挂。视图级标记 `child.getTag(HostSettingsEntry.HOST_ROW_TAG)`
        // ★ 2026-10-17 修正：那个标记**也不再用来跳过**（宿主 `onBindViewHolder` 会把 itemView 的
        // OnClickListener 覆盖回它自己的实现，标记却留在 View 上 ⇒ 跳过就等于永久失效）。
        // 幂等靠"每次整页重设一遍"实现，代价只是一次 rewire 扫描，可忽略。
        val handler = Handler(Looper.getMainLooper())
        var tries = 0
        val r = object : Runnable {
            override fun run() {
                val view = PrefKit.call(fragment, "getView") as? View
                if (view != null) {
                    wireRowClicks(view, screen, fragment)
                    return
                }
                if (++tries < 25) handler.postDelayed(this, 120)
            }
        }
        handler.postDelayed(r, 120)
    }

    /**
     * site5 的回调：模块页面回到前台时**重挂整页点击**。
     *
     * 只处理本模块的页面（自己换入的子页 = 带 `HostSettingsEntry.ARG_MODULE_SUBPAGE` 标记；根页 = 带
     * `EXTRA_OPEN_MENU`），其余宿主页面一律放过，绝不动宿主自己的行为。
     */
    internal fun onModulePageResume(fragment: Any) {
        val isRoot = fragment.javaClass.name == HostSettingsEntry.ROOT_FRAGMENT && wantOpenMenu(fragment)
        if (!isMarkedSubpage(fragment) && !isRoot) return
        // 顺手把持久宿主引用刷到当前在位实例上（页返回后旧实例可能已经不是"当前"了）。
        PrefKit.hostRef = fragment
        val screen = PrefKit.call(fragment, "getPreferenceScreen")
        Logger.i(
            "entry",
            "resume: module page ${fragment.javaClass.simpleName} — row-click re-wire scheduled " +
                "(screen=${screen?.javaClass?.simpleName ?: "<null>"})",
        )
        scheduleRowClickWiring(fragment, screen)
    }

    /**
     * 行点击的**实际处理**：模块自己决定这行干什么，不走宿主那套点击路由。
     *
     * 两种行：
     * 1. `bilipnp_nav_*` 导航行 —— 自己 `replace` 一个带 [HostSettingsEntry.ARG_FEATURE] 标记的
     *    [HostSettingsEntry.SUBPAGE_FRAGMENT]，换入对应子菜单。**不读 `pref.getFragment()`**（已被宿主污染）。
     * 2. 其它行（开关 / 循环选择 / 关于 …）—— 落回 `performClick()`，让它们自己的
     *    `OnPreferenceClickListener` 生效（这些行不依赖宿主的 fragment 路由，是安全的）。
     *
     * @return true = 已自行处理，调用方不要再走其它路径。
     */
    /**
 * 记录「这一行最后一次按下落在哪里」，供点击分发时判断「点的是开关还是行其它区域」。
     *
 * ## 演进（每版都是真机否掉后改的）
 *
 * | 版本 | 做法 | 结果 |
 * | --- | --- | --- |
 * | ① | 给行内 `CompoundButton` 挂 `OnClickListener` | 控件被 Decorator 重排 / RecyclerView 复用后监听丢失 ⇒ 失效 |
    * | ② | `itemView` 挂 `OnTouchListener`，DOWN 命中开关就返回 true 吃掉触摸 | **行的按压态/波纹没走完** ⇒ 点过之后整行变灰（-22） |
 * | ③ **当前** | `OnTouchListener` **只记录坐标、永远返回 false**；由 `OnClickListener` 决定「翻开关」还是「执行行动作」 | 宿主完整处理触摸（波纹/按压/click 都正常），状态只由开关决定 |
 *
 * 这样：
 * - 宿主正常得到 DOWN/UP/CANCEL ⇒ 按压态、水波纹、点击全按原生流程走（不会留下灰底）；
 * - 点击分发时用记下的坐标现算命中区（[tryToggleSwitch]），与视图重建/复用无关。
 */
private fun wireSwitchInside(row: android.view.View, pref: Any?, hasAction: Boolean) {
    if (pref == null) return
    // 不是两态开关的行没有 isChecked —— 不必记录（宁漏勿误杀）。
    PrefKit.call(pref, "isChecked") as? Boolean ?: return
    row.setOnTouchListener { v, ev ->
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            lastDownAt[v] = floatArrayOf(ev.rawX, ev.rawY)
        }
        // ★ 永远不消费：宿主自己处理按压/波纹/click（消费掉会留下灰底，见 KDoc 表格 ②）。
        false
    }
}

/** 每行最后一次 DOWN 的屏幕坐标（key = 行的 itemView）。 */
private val lastDownAt =
    java.util.Collections.synchronizedMap(java.util.WeakHashMap<android.view.View, FloatArray>())

/**
 * 若这一行最后一次按下落在开关上 → 翻转开关并返回 true（调用方应停止后续处理）。
 *
 * 翻转走 `Preference.setChecked`（会触发我们注册的 OnPreferenceChangeListener → 写 Prefs），
 * 并同步控件显示。坐标取不到 / 不在开关上 = false（交给行动作）。
 */
private fun tryToggleSwitch(row: android.view.View, pref: Any?): Boolean {
    if (pref == null) return false
    val coords = lastDownAt.remove(row) ?: return false
    val btn = findCompoundButtonAt(row, coords[0], coords[1]) ?: return false
    val now = PrefKit.call(pref, "isChecked") as? Boolean ?: return false
    // ★★ 2026-12-04 修（审核 P1-57）：原来这里只做 `setChecked(next)` —— androidx 的
    //   `TwoStatePreference.setChecked()` **不会**回调 `OnPreferenceChangeListener`，
    //   而落盘正是靠那个监听器 ⇒ 用户**点开关控件本身**时，界面翻了但配置没写。
    //   （当前这条路径被原生菜单接管、实际不可达，但一旦回退到宿主 Preference 菜单就是 P0。）
    //   现在改为触发该行挂的 click 监听器 —— `PrefKit.switchRow` 里它做的就是
    //   「setChecked + applyState（落盘 + 摘要）」，与点行体完全同一条路径。
    val fired = runCatching { PrefKit.fireRowAction(pref) }.getOrDefault(false)
    if (!fired) {
        // 没有 click 监听器的老式行：退回手工翻转（只能改界面，落盘靠 change 监听器，
        // 这类行本来也不接 change，所以行为与改前一致）
        PrefKit.call(pref, "setChecked", !now)
    }
    runCatching { btn.isChecked = !now }
    Logger.i("entry", "switch toggled (hit switch): key=${PrefKit.call(pref, "getKey")} -> ${!now}")
    return true
}

/** 某行是不是「两态开关行」（有 isChecked 存取器）。 */
private fun isSwitchRow(pref: Any?): Boolean =
    pref != null && PrefKit.call(pref, "isChecked") is Boolean

/** 深度优先找行内第一个 `CompoundButton`（Switch / SwitchCompat / CheckBox 都算）。 */
private fun findCompoundButton(root: android.view.View): android.widget.CompoundButton? {
    if (root is android.widget.CompoundButton) return root
    if (root is android.view.ViewGroup) {
        for (i in 0 until root.childCount) {
            val hit = findCompoundButton(root.getChildAt(i))
            if (hit != null) return hit
        }
    }
    return null
}

/** 找屏幕坐标 (rawX, rawY) 落在哪个 `CompoundButton` 上；没有则 null。 */
private fun findCompoundButtonAt(
    root: android.view.View,
    rawX: Float,
    rawY: Float,
): android.widget.CompoundButton? {
    if (root is android.widget.CompoundButton && root.isShown) {
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val slop = SWITCH_HIT_SLOP
        if (rawX >= loc[0] - slop && rawX <= loc[0] + root.width + slop &&
            rawY >= loc[1] - slop && rawY <= loc[1] + root.height + slop
        ) {
            return root
        }
        return null
    }
    if (root is android.view.ViewGroup) {
        for (i in 0 until root.childCount) {
            val hit = findCompoundButtonAt(root.getChildAt(i), rawX, rawY)
            if (hit != null) return hit
        }
    }
    return null
}

/** 开关命中区外扩像素（手指按不准时留余量）。 */
private const val SWITCH_HIT_SLOP = 24

private fun selfNavigate(pref: Any, host: Any? = null): Boolean {
        val key = PrefKit.call(pref, "getKey") as? String
        val title = (PrefKit.call(pref, "getTitle") as? CharSequence)?.toString()
        // host 优先用调用方直接传进来的宿主 Fragment 实例。
        // ⚠ 真机坑（2026-10-16，第三版补丁失败原因）：`PrefKit.navHost` 那时是**瞬时全局**
        // —— `HostSettingsEntry.swapToMenu` 填完立刻清成 null，点击时**必然是 null**，于是每次都掉进下面的
        // 回退分支，日志里全是 `-> performClick`。现在那个字段已改成**持久引用**
        // （`PrefKit.hostRef`，换菜单 / 每次 wire / 每次 resume 都刷新、永不清空），
        // 两条路（本函数的 child 回调、`PrefKit.navRow` 自己的监听器）都能拿到活的宿主。
        // 三级兜底（★ 2026-10-17 真机「返回后再点全静默」的正面修法）：
        //   ① 调用方传进来的宿主 Fragment（wire 时抓到的，最忠实）；
        //   ② `PrefKit.hostRef`（持久引用，换菜单 / wire / resume 都会刷新）；
        //   ③ **Preference 自己的 `getContext()`** —— 设置页里它就是那个 Activity，
        //      即使前两者都拿不到（实例 detach / 进程内引用过期），也一定能拿到 FragmentManager。
        val navHostRef = host ?: PrefKit.hostRef ?: PrefKit.call(pref, "getContext")
        if (key == null || !key.startsWith("bilipnp_nav") || navHostRef == null) {
            // 非导航行：交回它自己的监听器。
            // ★ 2026-10-17 诊断补强：`performClick()` 返回 void，`ok=null` 只说明「函数被调到了」，
            //   说明不了「我们的回调跑没跑」。行上到底有没有我们挂的点击监听器必须单独探一次：
            //   `clickL=false` ⇒ 这一行必然点不动，病灶在**安装点**（`listen()` 没挂上）而不是点击分发。
            val hasL = PrefKit.call(pref, "getOnPreferenceClickListener") != null
            val ok = PrefKit.callLogged("entry", pref, "performClick")
            Logger.i("entry", "wire: click key=$key title=$title clickL=$hasL -> performClick ok=$ok")
            return false
        }
        // 导航行：从 nav 行的 extras 里读模块自己的 feature 标记（宿主只覆盖 fragment，
        // extras 是模块 `navRow` 自己写进去的，仍然可信）。
        val extras = PrefKit.call(pref, "getExtras") as? Bundle
        val feature = extras?.getString(HostSettingsEntry.ARG_FEATURE)
        val map = LinkedHashMap<String, Any>()
        map[HostSettingsEntry.ARG_MODULE_SUBPAGE] = true
        if (feature != null) map[HostSettingsEntry.ARG_FEATURE] = feature
        val ok = PrefKit.navigate(navHostRef, HostSettingsEntry.SUBPAGE_FRAGMENT, map)
        Logger.i(
            "entry",
            "wire: nav self click key=$key title=$title feature=${feature ?: "<null>"} ok=$ok",
        )
        return ok
    }

    /**
     * 用**动态代理**给 RecyclerView 挂 `OnChildAttachStateChangeListener`。
     *
     * 为什么不用 lambda / 匿名类：编译期没有 `androidx.recyclerview` 依赖，
     * `RecyclerView.OnChildAttachStateChangeListener` 类型在源码里不可见。
     * 动态代理按**运行期取到的接口类型**建（`addOnChildAttachStateChangeListener` 的形参），
     * 因此不怕 R8 改这个接口名 —— 改名只会出现在日志里的 `iface=` 上。
     *
     * 回调语义：
     * - attach：有 child 挂上来 = 某一行刚被绑好 → `rewire()` 立刻接管它的点击；
     * - detach：回收 = 标记随 View 复用一起失效 → 清掉标记，下次 attach 时能重新挂。
     */
    private fun attachChildAttachHook(rv: View) {
        runCatching {
            // ★ 2026-10-17：接口**按方法签名取**（`addOnChildAttachStateChangeListener(接口)`
            // 形参类型），不再硬编码名字 —— 宿主把 `Preference$OnPreferenceClickListener`
            // 改名导致整张菜单点不动那次已经证明：本宿主上这类嵌套名字不可信
            // （同类修正见 `PrefKit.listenerIface`）。名字只用于日志。
            val add = rv.javaClass.methods.firstOrNull {
                it.name == "addOnChildAttachStateChangeListener" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0].isInterface
            } ?: error("addOnChildAttachStateChangeListener not found on ${rv.javaClass.name}")
            val iface = add.parameterTypes[0]
            val proxy = java.lang.reflect.Proxy.newProxyInstance(
                rv.javaClass.classLoader,
                arrayOf(iface),
            ) { _, method, args ->
                when (method.name) {
                    "onChildViewAttachedToWindow" -> {
                        // ★ 2026-10-17：这里原来有一行 `wire: child attached -> rewire`。
                        //   一屏 20 行、滚动/返回重建时几十次回调 ⇒ 几十行同步写盘 + 全表重挂，
                        //   正是"流畅度不太行"的主因之一。去抖（见 requestRewire）后不再逐次打日志。
                        rewireOnce(rv)
                    }
                    "onChildViewDetachedFromWindow" -> {
                        // ★ 回收 = 这一行即将被绑定到别的 Preference 上 ⇒ 清掉标记，
                        //   下次 attach 时会走完整路径重新解析（tag 现在是 Preference 对象本身）。
                        (args?.firstOrNull() as? View)?.let { v ->
                            if (v.getTag(HostSettingsEntry.HOST_ROW_TAG) != null) v.setTag(HostSettingsEntry.HOST_ROW_TAG, null)
                        }
                    }
                }
                null
            }
            add.invoke(rv, proxy)
            Logger.i(
                "entry",
                "wire: child-attach hook armed on ${rv.javaClass.name} iface=${iface.name}",
            )
        }.getOrElse {
            Logger.w(
                "entry",
                "wire: child-attach hook failed — ${it.javaClass.simpleName}: ${it.message}",
            )
        }
    }

    /**
     * [wireRowClicks] 的**幂等外壳**：child-attach 回调统一走这里。
     *
     * 每个 RecyclerView 对应一个**活到最后的 rewire 闭包**（每次 `wireRowClicks` 都刷新它，
     * 保证用的是最新的 `flat` 表）。attach 代理只挂一次，但回调永远打到最新闭包上。
     */
    private fun rewireOnce(rv: View) {
        HostSettingsEntry.attachedRewire[rv]?.invoke()
    }

    /**
     * 在该视图树里找到 RecyclerView，给它的每个已绑定子项挂上 `performClick()`。
     */
    private fun wireRowClicks(root: View, screen: Any?, hostFragment: Any? = null) {
        val rv = findRecycler(root)
        if (rv == null) {
            Logger.w(
                "entry",
                "wire: no RecyclerView under fragment view; viewRoot=${root.javaClass.name} " +
                    "children=${(root as? ViewGroup)?.childCount ?: -1}",
            )
            return
        }
        // ★ 2026-10-23 根治「上下滑动排序会变 / 同一行出现两次」：
        //   宿主 PreferenceGroupAdapter 开了 setHasStableIds(true) 且列表默认带 ItemAnimator。
        //   只要行的 stable id 与上一帧不完全一致（我们重填/换页/宿主重建都会导致），
        //   RecyclerView 就把整屏当成「全部移动」，逐行播位移动画 —— 用户看到的就是顺序在跳。
        //   这里把该列表的 ItemAnimator 置 null（只影响这个设置列表，不动其它页面）。
        // ★ 2026-10-23 根治「上下滑动排序会变 / 同一行出现两次」：
        //
        //   真机证据链：
        //   ① 偏好树完全正确 —— `orders:` dump 43 项、key 唯一、order 单调；
        //      `rv probe: count=1 items=43 children=13` ⇒ 只有一个列表、没有重复的树。
        //   ② 但滚动之后屏幕上的行内容与树里的 position 对不上（`rv children:` 探针
        //      显示每条 `pos=-1` 时屏幕就已经错位）。
        //   ⇒ 问题出在 RecyclerView 的 **child 复用绑定**：宿主 `PreferenceGroupAdapter`
        //     开了 `setHasStableIds(true)`，用 `Preference.getId()` 当 item id；我们这批行
        //     是运行期 new 出来的，id 与宿主预期不一致，滚动复用后 child 就挂到了错的 position。
        //
        //   三项一起做（缺一不可）：
        //   a. 关掉 adapter 的 stable-id 契约 → 改为按 position 绑定；
        //   b. 关掉 ItemAnimator → 不做「移动」动画（动画会按 id 播，进一步放大错位）；
        //   c. 清空 ViewHolder 缓存 → 不让旧 child 参与复用。
        //   ★ 不能在这里调 `notifyDataSetChanged()`：在布局间隙调用会把所有 child 的
        //     adapter position 打成 NO_POSITION，下一帧错位更严重（上一轮实测踩到）。
        runCatching { PrefKit.hardenPreferenceList(rv) }
        // ★ 2026-10-23 复盘：**不要**在这里动 adapter 的 stable-id 契约，也不要
        //   `notifyDataSetChanged()`。
        //   真机探针（`rv children:` 每条 `pos=-1`）证明：在滚动/布局间隙调用
        //   `notifyDataSetChanged()` 会让 RecyclerView 把所有 child 的 adapter position
        //   置为 NO_POSITION，下一帧按错位的 position 重新绑定 ⇒ 屏幕上顺序乱跳、
        //   同一行出现两次。stable id 本身是稳定的（每行 id 由 [MenuKit.stampUniqueId]
        //   按内容确定性派生），不需要也不应该被关掉。

        val group = rv as? ViewGroup ?: return
        val cl = screen?.javaClass?.classLoader ?: root.javaClass.classLoader
        // androidx 的渲染顺序（含分组标题行）；adapter position 就是它的下标。
        // ★ 2026-10-17 流畅度：同一屏的展平结果**缓存**（见 [HostSettingsEntry.flatCacheScreen]）——
        //   `wireRowClicks` 一次进页会被调好几次，每次都重走一遍全树反射很卡。
        val flat = if (screen != null && screen === HostSettingsEntry.flatCacheScreen && HostSettingsEntry.flatCache.isNotEmpty()) {
            HostSettingsEntry.flatCache
        } else {
            PrefKit.flatten(screen, cl).also {
                if (screen != null) {
                    HostSettingsEntry.flatCacheScreen = screen
                    HostSettingsEntry.flatCache = it
                }
            }
        }
        Logger.i(
            "entry",
            "wire: flat prefs=${flat.size} screen=${screen?.javaClass?.name ?: "<null>"}",
        )
        // ★ 2026-10-17：每次挂点击都顺手记住**容器 id**（Fragment view 的父 ViewGroup 就是宿主
        // 放子页的槽位）。返回后再点时宿主 Fragment 的 `getView()` 可能已经 detach、拿不到 parent，
        // 有这条记录 `PrefKit.navigate` 就能继续靠 `findFragmentById` 发起事务。
        val containerId = PrefKit.rememberContainer(root)
        Logger.i("entry", "wire: container id=$containerId (from ${root.javaClass.simpleName}.parent)")
        // ★ 2026-10-17：每次挂点击都把 hostRef 刷成**当前**宿主 Fragment。
        // 这是 `PrefKit.navRow` 自己那条监听器（宿主 performClick 路由）唯一的导航依据。
        if (hostFragment != null) PrefKit.hostRef = hostFragment
        // ★ 2026-10-17 流畅度：同一屏（同 rv + 同页面）只做第一次全表首挂。
        //   后续的重绑全交给 child-attach 去抖钩子与布局回调，避免每进一页整表挂 3 遍。
        // ★ 2026-10-23 诊断：滚动后是否出现**第二个 RecyclerView**（重复行的唯一可能来源）。
        runCatching {
            val all = ArrayList<View>()
            fun collect(v: View) {
                if (v.javaClass.name.endsWith("RecyclerView")) all.add(v)
                if (v is ViewGroup) for (k in 0 until v.childCount) collect(v.getChildAt(k))
            }
            val rootView = root.rootView ?: root
            collect(rootView)
            val sb = StringBuilder("rv-all: count=").append(all.size)
            for ((i, one) in all.withIndex()) {
                val ad = PrefKit.call(one, "getAdapter")
                val items = (PrefKit.call(ad, "getItemCount") as? Int) ?: -1
                val kids = (one as? ViewGroup)?.childCount ?: -1
                val loc = IntArray(2).also { one.getLocationOnScreen(it) }
                sb.append("\n  #").append(i)
                    .append(" items=").append(items)
                    .append(" children=").append(kids)
                    .append(" y=").append(loc[1])
                    .append(" h=").append(one.height)
                    .append(" vis=").append(one.visibility)
                    .append(" adapter=").append(ad?.javaClass?.simpleName)
            }
            Logger.i("entry", sb.toString())
        }
        if (HostSettingsEntry.wiredRvs[rv] === hostFragment && hostFragment != null) {
            Logger.i("entry", "wire: same rv already wired for this page; skip full pass")
            return
        }
        HostSettingsEntry.wiredRvs[rv] = hostFragment
        var wired = 0
        // 每行只挂一次；RecyclerView 复用视图，同一 child 会被反复 rewire。
        val hooked = java.util.WeakHashMap<View, Any>()
        // 反射失败只报一次，避免布局回调刷屏（每次滚动都会触发 onLayoutChange）。
        val reported = HashSet<String>()
        // 每行坐标只报一次（按 key 去重，rewire 会被布局回调调很多次）。
        val loggedRects = HashSet<String>()

        // ★ 2026-10-17 流畅度修复：**rewire 去抖**。
        // 一次进页/返回/滚屏，RecyclerView 会连发几十个 `onChildViewAttachedToWindow` 与
        // `onLayoutChange`，原来每个都**立刻**跑一遍整表重挂（每行 `getChildAdapterPosition` +
        // `getChildViewHolder` + 扫字段 + 若干日志）⇒ 主线程被反射和 I/O 占满，
        // 用户看到的就是"反应流畅度不太行、页面切换没有动画"（动画帧都被吃掉了）。
        // 现在 60ms 内的连续请求只执行最后一个（人眼无感，开销从 N 次降到 1 次）。
        // ⚠ `requestRewire` 必须定义在 `rewire()` **之后**（Kotlin 局部函数不能前向引用）。
        val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var rewireQueued: Runnable? = null
        // holder 交叉校验（`getChildViewHolder` + 扫字段）只做**首轮**：它纯属诊断，
        // 却在每次 rewire 里对每行都跑一遍反射，是卡顿的另一个来源。
        var crossChecked = false

        fun note(step: String, detail: String) {
            if (reported.add(step)) Logger.w("entry", "wire: $step failed — $detail")
        }

        var firstPass = true
        fun rewire() {
            // ★ 2026-10-17 流畅度：把重挂本身计时。
            //   滚屏时 child attach 连续触发，这个函数在主线程上一秒可能跑十几次 ——
            //   以前每行要 `getChildAdapterPosition` + `getKey` 两三次反射（每次都复制
            //   `Class.getMethods()` 的 200+ 元素数组），一次 pass 就是几百次数组复制。
            //   现在：tag 命中的行直接复用（见循环内的快路径），只在真的换绑过时才解析。
            //   只在 >= 4ms 时留痕，避免刷屏。
            val tRewire = android.os.SystemClock.elapsedRealtime()
            var reused = 0
            // ① 拿 adapter（仅用于打诊断日志确认身份；不再从它取 Preference）
            //    ★ 2026-10-17 流畅度：**只在首轮取**。原来每次 rewire 都反射一次 getAdapter，
            //    而 child attach 在滚屏时会连续触发去抖 rewire，纯属浪费。
            val adapter = if (firstPass) PrefKit.callLogged("entry", rv, "getAdapter") else null
            if (firstPass && adapter == null) {
                note("getAdapter", "rv=${rv.javaClass.name} childCount=${group.childCount}")
            }
            // ★ 2026-10-20 真机崩溃根因：
            // ```
            // IllegalStateException: Two different ViewHolders have the same stable ID
            //   ViewHolder 1: position=2 id=0 / ViewHolder 2: position=8 id=0
            // ```
            // 宿主的 adapter 开了 `hasStableIds`，而模块建的行没有 `android:id`（getId() 恒 0）⇒ 撞 id 就崩。
            // `Preference#setId` 在新版 androidx 才有、且宿主这份不一定有；**直接关掉适配器的稳定 ID**
            // 是最稳的止血：RecyclerView 不再要求 id 唯一，动画/换页都不会因此抛异常。
            if (adapter != null) {
                runCatching { PrefKit.call(adapter, "setHasStableIds", false) }
                    .onFailure { Logger.w("entry", "setHasStableIds(false) failed: ${it.javaClass.simpleName}") }
            }
            // 第二道保险：直接关掉条目动画。上面那次崩溃发生在
            // `handleMissingPreInfoForChangeError` —— 那是**动画**路径上的错误处理；
            // 没有动画就没有 change 匹配，也就没有这条崩溃路径。菜单少一点动效，换取不崩。
            runCatching { PrefKit.call(rv, "setItemAnimator", null) }
                .onFailure { Logger.w("entry", "setItemAnimator(null) failed: ${it.javaClass.simpleName}") }
            // ② 逐子项：pos 只当**下标**用，Preference 从自己展平的列表里取。
            //    ★ 2026-10-16 真机根因：原来走 `adapter.getItem(pos)`，真机上该混淆类
            //    （androidx.preference.c）没有可反射到的 getItem(int)，`missed=21`、`wired=0`，
            //    即菜单全渲染出来却一行都点不动。改为按下标查 flat。
            var missPos = 0
            var missFlat = 0
            var byHolder = 0
            for (i in 0 until group.childCount) {
                val child = group.getChildAt(i) ?: continue
                // ★ 2026-10-17 真机根因（"返回后点什么都没反应"）：原来这里有一句
                //   `if (child.getTag(HostSettingsEntry.HOST_ROW_TAG) === HOOKED) continue`。
                //   宿主在 `onBindViewHolder` 里会把 itemView 的 OnClickListener **覆盖回它自己的**
                //   实现，而我们的标记留在 View 上 ⇒ "已挂过"的行其实又变回点不动，
                //   而且因为带着标记**永远被跳过**、再也补不上 —— 返回 / 滚动重绑后整页静默。
                //   现在每次都重设一遍（幂等；21 行的开销可忽略），标记只用于计数与复用诊断。
                //
                // ★ 2026-10-17 流畅度：
                //   重挂的**唯一**目的就是重设 itemView 的 OnClickListener。没有换绑过的行
                //   （tag 里存的还是上次那个 Preference）不必再走
                //   `getChildAdapterPosition` + `getKey` + 屏幕坐标日志那一串反射 —— 直接复用 tag。
                //   滚屏时这个分支就是绝大多数，主线程开销从「每行 3 次反射」降到「一次 tag 读」。
                val tagged = child.getTag(HostSettingsEntry.HOST_ROW_TAG)
                if (tagged != null && hooked[child] === tagged) {
                    child.isClickable = true
                    // 快路径同样要避开 `performClick()`（它会顺手取反开关）：
                    // 「点行只执行动作」的行在这里直接调监听器。
                    val fastKey = PrefKit.call(tagged, "getKey") as? String
                    child.setOnClickListener {
                        // ★ 2026-10-22：先判「这次点击是不是落在开关上」——
                        //   是 ⇒ 只翻开关（不弹窗、不导航）；不是 ⇒ 才走行动作。
                        if (tryToggleSwitch(child, tagged)) return@setOnClickListener
                        if (PrefKit.isRowActionOnly(fastKey)) {
                            PrefKit.fireRowAction(tagged)
                            return@setOnClickListener
                        }
                        // 普通开关行：非开关区域什么都不做（只能点开关才改变状态）。
                        if (isSwitchRow(tagged)) return@setOnClickListener
                        selfNavigate(tagged, hostFragment)
                    }
                    // 快路径也要给行内开关单独接点击（否则复用后又变成「点开关也弹窗」）。
                    // ★ 所有带开关的行都接（不只是弹窗行）：非开关区域不再改变状态。
                    wireSwitchInside(child, tagged, fastKey != null && PrefKit.isRowActionOnly(fastKey))
                    wired++
                    reused++
                    continue
                }

                var preference: Any? = null
                var how = "none"
                var pos = -1

                val posRaw = PrefKit.callLogged("entry", rv, "getChildAdapterPosition", child)
                if (posRaw is Number) pos = posRaw.toInt()
                if (pos < 0) missPos++

                if (pos in flat.indices) {
                    preference = flat[pos]
                    how = "flat"
                } else if (pos >= 0) {
                    missFlat++
                }

                // 交叉校验 + **宿主权威来源**：ViewHolder 里若也能取到 Preference，以它为准。
                // ★ 2026-10-17：
                //   行的渲染顺序由宿主适配器决定（分组/隐藏/排序、版本差异都可能让它与我们的
                //   `flatten` 深度优先顺序错位一格），只靠 `flat[pos]` 一旦错位就会
                //   **点 A 行执行 B 行的动作**。ViewHolder 里存的是宿主自己绑定的那一个
                //   Preference，天然免疫错位；`flat[pos]` 降级为找不到时的兜底。
                if (preference != null) {
                    val holder = if (crossChecked) {
                        PrefKit.call(rv, "getChildViewHolder", child)
                    } else {
                        PrefKit.callLogged("entry", rv, "getChildViewHolder", child)
                    }
                    val fromHolder = if (holder != null) preferenceFromHolder(holder) else null
                    if (fromHolder != null) {
                        byHolder++
                        if (fromHolder !== preference) {
                            note(
                                "mismatch@$pos",
                                "wire: MISMATCH pos=$pos flat='${titleOf(preference)}'" +
                                    " holder='${titleOf(fromHolder)}' —— 已改用 holder",
                            )
                        }
                        preference = fromHolder
                        how = "holder"
                    }
                }

                if (preference == null) continue

                val pref = preference
                // 屏幕坐标：没有 uiautomator（本机 `uiautomator dump` 直接 Killed）时，
                // 这是唯一能拿到「某一行在屏幕上的确切位置」的办法 —— 有了它就能
                // `adb shell input tap X Y` 精确驱动真机点击，不再靠用户手点。
                val k = PrefKit.call(pref, "getKey") as? String
                // ★ 2026-10-19：三行「开关 + 上下限输入框」在这里就地改造视图
                // （时长 / 播放量 / 评论数；输入框和开关同一行、点一下就弹输入法）。
                if (k != null) {
                    runCatching { RangeRowDecorator.attach(child.context, child, k) }
                        .onFailure { Logger.w("entry", "range decorate: ${it.javaClass.simpleName}") }
                }
                if (loggedRects.add(k ?: "#$pos")) {
                    val loc = IntArray(2)
                    child.getLocationOnScreen(loc)
                    Logger.i(
                        "entry",
                        "wire: rect key=${k ?: "<null>"} pos=$pos src=$how xy=${loc[0]},${loc[1]} " +
                            "wh=${child.width}x${child.height}",
                    )
                }
                child.setTag(HostSettingsEntry.HOST_ROW_TAG, pref)
                child.isClickable = true
                // ★ 2026-10-17：
                //   光知道"我们以为这行是谁"没有用 —— 必须同时记录**这一行屏幕上真正渲染出来的文字**
                //   （直接读 child 里所有 TextView 的 text），才能判定 `flat[pos]` 有没有错位。
                //   每页只打一次（`!crossChecked`）：一屏 20 来行，开销可忽略。
                if (!crossChecked) {
                    Logger.i(
                        "entry",
                        "rowview pos=$pos pref='${titleOf(pref)}' view=[${viewTexts(child).joinToString(" | ")}]",
                    )
                }
                child.setOnClickListener {
                    // ★ 2026-10-22：先判「这次点击是不是落在开关上」（坐标在 DOWN 时记下）。
                    if (tryToggleSwitch(child, pref)) return@setOnClickListener
                    //   这类行的点击**只能执行动作**（弹窗），不能进 `performClick()`（它会顺手取反开关）。
                    if (PrefKit.isRowActionOnly(k)) {
                        PrefKit.fireRowAction(pref)
                        return@setOnClickListener
                    }
                    // 普通开关行：非开关区域什么都不做（只能点开关才改变状态）。
                    if (isSwitchRow(pref)) return@setOnClickListener
                    // ★ 2026-10-16 真机根因（第三段，最终）：**不能靠 `performClick()`**。
                    // 真机取证（pos=5，`bilipnp_nav_player` 那行）：
                    // ```
                    // wire: click pos=5 cls=androidx.preference.Preference key=bilipnp_nav_player
                    //   selectable=true enabled=true hasFragment=com.bilibili.app.preferences.fragment.PlaySettingPrefFragment
                    // wire: row clicked via flat pos=5 ok=null
                    // ```
                    // 宿主把模块 nav 行的 `getFragment()` **覆盖成了它自己的** `PlaySettingPrefFragment`，
                    // 于是 `performClick()` 里 androidx 那条「getFragment() 非空 → 开新 Fragment」的路径
                    // 去开宿主自己的页；而且这条链在宿主 `onPreferenceTreeClick` 恒返回 true 的干扰下
                    // **连我们挂在 nav 行上的 `OnPreferenceClickListener` 都走不到** —— 日志里
                    // 一次 `nav click:` 都没有，用户看到的就是「点哪一行都没反应」。
                    //
                    // 解法：模块**自己导航**，绕开宿主那套被污染的 setFragment。
                    // 这正是 [PrefKit.navigate] 存在的意义（等价于
                    // `PreferenceFragmentCompat.startPreferenceFragment`，但不经过 `onPreferenceTreeClick`）。
                    selfNavigate(pref, hostFragment)
                }
                // ★ 2026-10-22 「加的开关点了弹窗弹出来了，开关没反应，要把两个分开，
                //   点开关就不要弹窗」。宿主的开关控件自己**不消费点击**（点击冒泡到 itemView），
                //   而我们把 itemView 换成了「只弹窗」，于是点开关也弹窗、开关纹丝不动。
                //   这里把行内 `CompoundButton` 单独接出来：自己消费点击并直接翻转 Preference。
                wireSwitchInside(child, pref, PrefKit.isRowActionOnly(k))
                hooked[child] = pref
                wired++
            }
            crossChecked = true
            firstPass = false
            val rewireMs = android.os.SystemClock.elapsedRealtime() - tRewire
            if (rewireMs >= 4) {
                Logger.i(
                    "entry",
                    "perf: rewire ${rewireMs}ms children=${group.childCount} wired=$wired reused=$reused",
                )
            }
            if (missPos > 0) note("getChildAdapterPosition", "missed=$missPos childCount=${group.childCount}")
            if (missFlat > 0) note("flat", "OOR=$missFlat childCount=${group.childCount} flat=${flat.size}")
            if (wired == 0) {
                note(
                    "wired0",
                    "adapter=${adapter?.javaClass?.name} flat=${flat.size} " +
                        "childCount=${group.childCount} rv=${rv.javaClass.name}",
                )
            }
        }
        // 60ms 去抖后的重挂入口（定义在 `rewire()` 之后，局部函数不能前向引用）。
        fun requestRewire() {
            if (rewireQueued != null) return
            val r = Runnable {
                rewireQueued = null
                rewire()
            }
            rewireQueued = r
            uiHandler.postDelayed(r, 60L)
        }
        // RecyclerView 复用行视图，滚一次就换一批 —— 每次布局都重挂，保证任何时候点得动。
        // ★ 2026-10-17：走 `requestRewire`（60ms 去抖），不再每次布局回调都立刻全表重挂。
        rv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> requestRewire() }
        // ★ 2026-10-17 真机回归根因（"返回后点什么都没反应"）：
        // 宿主（7.4.0）的 preference 列表用的是自定义 `ForegroundConstraintLayout` item，
        // 点击不走 androidx 的 `onPreferenceTreeClick`，而是在 `onBindViewHolder` 里给
        // itemView 自己设 `OnClickListener`。返回 / 滚动导致重绑时，**我们的监听器会被它覆盖掉**，
        // 旧 View 上的 `HostSettingsEntry.HOST_ROW_TAG` 标记也随回收一起失效 —— 表现就是"首次进得去、返回后全静默"。
        //
        // 所以不能只在换菜单那一刻挂一次：每次有新 child 挂到 RecyclerView 上都要重挂。
        // `addOnChildAttachStateChangeListener` 在**每次** child attach（含复用后重新 attach、
        // 返回后重建的首屏）都会回调，比 `onLayoutChange` 更贴近"行刚被绑好"这个时刻。
        //
        // ⚠ 编译期没有 androidx.recyclerview 依赖（`RecyclerView` 类型不可见，
        // `findRecycler` 也是按类名字符串匹配的），所以这里用**动态代理**挂匿名监听器，
        // 避免引入新依赖、也避免被 R8 混淆影响。
        // 闭包先注册：child-attach 代理回调时永远打到**最新**的 rewire 上。
        HostSettingsEntry.attachedRewire[rv] = { requestRewire() }
        attachChildAttachHook(rv)
        rewire()
        // ★ 2026-10-17：**监听器在位统计**（同类问题不允许再隐形）。
        // 宿主 7.4.0 把 `androidx.preference.Preference` 的嵌套接口用 R8 改了名
        // （`OnPreferenceClickListener` → `Preference$d`、`OnPreferenceChangeListener` → `Preference$c`，
        // 证据 `_scratch/jadx-click/sources/androidx/preference/Preference.java:401/406/940/944`），
        // 那一轮的日志里**一个字都没有**，只能靠「点了没反应」倒推了好几天。
        // 现在每次挂完点击就把「到底有多少行真的带上了监听器」打出来，一眼可判。
        var clickL = 0
        var changeL = 0
        var selectable = 0
        for (p in flat) {
            if (PrefKit.call(p, "getOnPreferenceClickListener") != null) clickL++
            if (PrefKit.call(p, "getOnPreferenceChangeListener") != null) changeL++
            if ((PrefKit.call(p, "isSelectable") as? Boolean) == true) selectable++
        }
        Logger.i(
            "entry",
            "wire: row clicks attached on ${rv.javaClass.simpleName} children=${group.childCount} " +
                "wired=$wired hookedTotal=${hooked.size} " +
                "clickListeners=$clickL changeListeners=$changeL selectable=$selectable flat=${flat.size}",
        )
    }

    /**
     * 从 RecyclerView.ViewHolder 里取出它绑定的 Preference。
     *
     * androidx 的 `PreferenceViewHolder` 系宿主实现里，`Preference` 实例是 ViewHolder 的字段，
     * 直接反射扫一遍字段比 `adapter.getItem(position)` 可靠 —— 后者依赖宿主 adapter 的类型，
     * 而宿主的 preference 列表用的是自定义 `ForegroundConstraintLayout` item 布局，
     * adapter 未必继承 androidx 的 `PreferenceGroupAdapter`（真机 `wired=0` 的成因之一）。
     */
    private fun preferenceFromHolder(holder: Any): Any? {
        val prefCls = HostSettingsEntry.PREFERENCE_CLASS ?: return null
        var cls: Class<*>? = holder.javaClass
        while (cls != null && cls != Any::class.java) {
            val cur: Class<*> = cls
            runCatching {
                for (f in cur.declaredFields) {
                    if (!prefCls.isAssignableFrom(f.type)) continue
                    f.isAccessible = true
                    val v = f.get(holder)
                    if (v != null) return v
                }
            }
            // 也试 getter：getPreference() / getItem()
            for (name in arrayOf("getPreference", "getItem")) {
                val v = PrefKit.call(holder, name)
                if (v != null && prefCls.isInstance(v)) return v
            }
            cls = cur.superclass
        }
        return null
    }

    /** 诊断用：这一行**屏幕上真正渲染的文字**（递归收集 child 内所有非空 TextView 文本）。 */
    private fun viewTexts(v: View): List<String> {
        val out = ArrayList<String>()
        fun walk(x: View) {
            if (x is android.widget.TextView) {
                val t = x.text?.toString()
                if (!t.isNullOrBlank()) out.add(t)
            }
            if (x is ViewGroup) {
                for (i in 0 until x.childCount) walk(x.getChildAt(i))
            }
        }
        walk(v)
        return out
    }

    /** 诊断用：拿一行/一个 Preference 的标题文案（拿不到就给类名简称）。 */
    private fun titleOf(p: Any?): String {
        if (p == null) return "<null>"
        val t = PrefKit.call(p, "getTitle") as? CharSequence
        return t?.toString() ?: "<${p.javaClass.simpleName}>"
    }

    private fun findRecycler(v: View): View? {
        if (v.javaClass.name.endsWith("RecyclerView")) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findRecycler(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    // ---- 判定 ------------------------------------------------------------------

    internal fun isMarkedSubpage(fragment: Any): Boolean {
        val args = PrefKit.call(fragment, "getArguments") as? Bundle ?: return false
        return args.getBoolean(HostSettingsEntry.ARG_MODULE_SUBPAGE, false)
    }

    /** 子页要渲染的功能 id；缺省 = 模块主菜单总览。 */
    internal fun argFeature(fragment: Any): String? =
        (PrefKit.call(fragment, "getArguments") as? Bundle)?.getString(HostSettingsEntry.ARG_FEATURE)

    /** 模块 App 点「打开模块菜单」→ 宿主设置 Activity 的 Intent 带 [MenuContract.EXTRA_OPEN_MENU]。 */
    internal fun wantOpenMenu(fragment: Any): Boolean {
        val activity = PrefKit.call(fragment, "getActivity") ?: return false
        val intent = PrefKit.call(activity, "getIntent") ?: return false
        return (PrefKit.call(intent, "getBooleanExtra", MenuContract.EXTRA_OPEN_MENU, false) as? Boolean)
            ?: false
    }

    internal fun load(name: String, cl: ClassLoader): Class<*>? =
        runCatching { Class.forName(name, false, cl) }.getOrNull()
}
