package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.DebugMode
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Field

/**
 * 底栏「隐藏关注直播头像」+「净化红点」的 9.21 装钩层（site173）。
 *
 * 9.21 的底栏是 Compose `HomeBottomTabContainer`，不再读旧的
 * `MainResourceManager$Tab.redDot`；角标与头像都通过
 * `HomeFrameViewModel.z1(UpdateBottomTabBadgeAction)` 派发：
 * action（默认包 `q8w2`）第 2 参 `ldd` = **数字红点 badge**；
 * action 第 3 参 `tlp0` = **正在直播 UP 的头像 cover**。
 *
 * ## 2026-12-05 修复
 *
 * 原来只钩 `z1(kce)` 并按**字段名** `"badge"` 去剥 —— 但 `q8w2` 的真实字段名是
 * **`a`(key) / `b`(badge) / `c`(cover)**（9.21.0 classes30 反编译：
 * `public final ldd b; public final tlp0 c;`），`"badge"`/`"cover"` 只出现在 `toString()` 的
 * 文案里。于是 `getDeclaredField("badge")` 恒为 null，红点从没被剥掉；日志里
 * `bottom_clean armed=true` 之后再无 `stripped` 一行，就是这条静默失效的证据。
 *
 * 现在改成**按类型剥**（不认字段名，R8 改名字也不影响）：
 * 字段类型是 `ldd`（BadgeData）⇒ 是红点；
 * 字段类型是 `tlp0`（HomeBottomTabCoverState）⇒ 是头像 cover。
 *
 * 同时保留两条钩点：
 * 1. **`q8w2` 的 3 参构造器**（首选）：action 刚构造出来、还没投递，直接换参数最干净；
 * 2. **`HomeFrameViewModel.z1(kce)`**（兜底）：构造器内联或被别处复用时仍能剥。
 *
 * 旧宿主仍走 TabResponse / MainResourceManager$Tab.redDot 兜底（见
 * [BottomBarFeature] / [JsonHookFeature]）。
 */
internal object BottomTabLiveAvatarFeature {

    internal const val SITE = 173
    internal const val SIG = "roam.bottom.badge_cover_strip(9.21 UpdateBottomTabBadgeAction)"

    /**
     * 9.24 的 action 类（默认包，真机 dex 实测）：`r6z2`（实现 `sle`），
     * 字段 `a`=key、`b`=hnd(BadgeData)、`c`=blq0(CoverState)，构造器
     * `(String, hnd, blq0)`。9.21 的对应物是 `q8w2`/`ldd`/`tlp0`。
     */
    internal const val ACTION_CLASS = "r6z2"
    internal const val COVER_CLASS = "blq0"
    internal const val BADGE_CLASS = "hnd"
    internal const val VIEW_MODEL_CLASS = "tv.danmaku.bili.khome.vm.HomeFrameViewModel"
    internal const val VIEW_MODEL_DISPATCH = "F1"

    /**
     * 9.25 的 action 类（9.24 的 r6z2/hnd/blq0 短名在 9.25 被 R8 复用到别的类）：
     * `ty03`（实现 `gbf`，HomeFrameViewModel#F1 的入参接口），字段 `a`=String、`b`=ube(BadgeData)、
     * `c`=flr0(CoverState)，构造器 `(String, ube, flr0)`；ube/flr0 的方法表与 9.24 的 hnd/blq0 逐项一致。
     */
    internal const val ACTION_925 = "ty03"
    internal const val BADGE_925 = "ube"
    internal const val COVER_925 = "flr0"

    /**
     * 9.26 的 action 类（9.25 的 ty03/ube/flr0 短名在 9.26 被 R8 复用到别的类）：
     * `ok13`（实现 `edf`，HomeFrameViewModel#F1 的入参接口），字段 `a`=String、`b`=yde(BadgeData)、
     * `c`=nqr0(CoverState)，构造器 `(String, yde, nqr0)`；yde/nqr0 的方法表与 9.25 的 ube/flr0 逐项一致。
     */
    internal const val ACTION_926 = "ok13"
    internal const val BADGE_926 = "yde"
    internal const val COVER_926 = "nqr0"

    /** 9.21 回退候选。 */
    private const val LEGACY_ACTION = "q8w2"
    private const val LEGACY_COVER = "tlp0"
    private const val LEGACY_BADGE = "ldd"
    private const val LEGACY_DISPATCH = "z1"

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)

    /** 纯判定：开关开且对应参数非空才需要剥掉。 */
    internal fun shouldStrip(enabled: Boolean, cover: Any?): Boolean = enabled && cover != null

    /** 只装一次（早装 + 之后任何兜底入口都调这里，重复调用直接返回）。 */
    private val guard = java.util.concurrent.atomic.AtomicBoolean(false)
    private val dbgCtor = java.util.concurrent.atomic.AtomicInteger(0)
    private val dbgDispatch = java.util.concurrent.atomic.AtomicInteger(0)

    internal fun install(xp: IHookBridge, cl: ClassLoader) {
        if (!guard.compareAndSet(false, true)) return
        // ★ 2026-12-05：不在装钩阶段按开关早退。
        //   早装发生在 `onPackageLoaded`（Prefs 还没 init），读开关只会拿到默认 false；
        //   而且开关是运行时可切换的，装钩阶段就该无条件挂上，由拦截器逐次现查。
        val ctorArmed = installActionCtor(xp, cl)
        val dispatchArmed = installDispatch(xp, cl)
        // ★ 9.24：底栏在某些状态下由 Compose/其它容器承载角标，`TabHost` 子树里扫不到。
        //   直接从 `NumberBadgeView` 自身入手：只要它的祖先里有 `bottom_navigation`，就按开关隐藏。
        val badgeArmed = installBadgeViewHook(xp, cl)
        //   真机 `mine_tree` 实证：9.21 的底栏是 **View 版 TabHost**
        //   （`TabHost#bottom_navigation` → `tab_icon_cover` / `bili_badge_view`），
        //   不读上面那个 Compose `q8w2` action ⇒ 那两条钩子在本机永远不命中。
        //   这里补一条 View 层剥离：挂 `TabHost#onAttachedToWindow`，之后每次全局布局
        //   都把这两个子 View 置 GONE（开关逐次现查）。
        val viewArmed = installViewStrip(xp, cl)
        val armed = ctorArmed || dispatchArmed || viewArmed || badgeArmed
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = when {
                ctorArmed && dispatchArmed -> "strip badge/cover on $ACTION_CLASS.<init> + $VIEW_MODEL_CLASS#$VIEW_MODEL_DISPATCH"
                ctorArmed -> "strip badge/cover on $ACTION_CLASS.<init>"
                dispatchArmed -> "strip badge/cover on $VIEW_MODEL_CLASS#$VIEW_MODEL_DISPATCH"
                viewArmed -> "strip tab_icon_cover / bili_badge_view on TabHost (view layer)"
                else -> "$ACTION_CLASS.<init> / $VIEW_MODEL_CLASS#$VIEW_MODEL_DISPATCH not found"
            },
        )
        Logger.i("roam", "bottom_clean armed=$armed ctor=$ctorArmed dispatch=$dispatchArmed view=$viewArmed site=$SITE")
    }

    // View 层剥离（9.21 底栏是 TabHost，不是 Compose） --------------------------

    /** 宿主底栏容器（真机 `mine_tree`：`TabHost#bottom_navigation`）。 */
    private const val TAB_HOST_CLASS = "com.bilibili.lib.homepage.widget.TabHost"

    /** 直播 UP 头像 / 数字红点 的资源名（按名字查，规避 R8 改 id 与版本差异）。 */
    private const val ID_COVER = "tab_icon_cover"
    private const val ID_BADGE = "bili_badge_view"

    /** 已经挂过全局布局监听的宿主（Weak，不会泄漏 Activity）。 */
    private val watched = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<android.view.View, Boolean>(),
    )

    /** 资源 id → 名字缓存（getResourceEntryName 每次都查表，别在布局回调里反复调）。 */
    private val idNames = java.util.concurrent.ConcurrentHashMap<Int, String>()

    @Volatile
    private var lastStrip = 0L

    private fun installViewStrip(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName(TAB_HOST_CLASS, false, cl)
        val m = cls.getDeclaredMethod("onAttachedToWindow")
        xp.hook(m)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, "bottom_clean#view"))
            .intercept { chain ->
                val ret = chain.proceed()
                val host = chain.thisObject as? android.view.View
                if (host != null) runCatching { watch(host) }
                ret
            }
        true
    }.getOrElse {
        Logger.w("roam", "bottom_clean view hook failed: ${it.javaClass.simpleName}")
        false
    }

    /**
     * 9.24 底栏角标兜底：钩 `NumberBadgeView#onAttachedToWindow`，
     * 只有祖先链里出现 `bottom_navigation` 时才处理（不影响页面内的其它数字角标）。
     */
    private fun installBadgeViewHook(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName("com.bilibili.lib.homepage.widget.badge.NumberBadgeView", false, cl)
        val m = cls.getDeclaredMethod("onAttachedToWindow")
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, "bottom_clean#badgeView"))
            .intercept { chain ->
                val ret = chain.proceed()
                runCatching {
                    val v = chain.thisObject as? android.view.View ?: return@runCatching
                    if (!Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)) return@runCatching
                    var p: android.view.ViewParent? = v.parent
                    var depth = 0
                    while (p != null && depth < 12) {
                        val pv = p as? android.view.View
                        if (pv != null) {
                            val name = runCatching {
                                if (pv.id == android.view.View.NO_ID) "" else
                                    pv.resources.getResourceEntryName(pv.id)
                            }.getOrDefault("")
                            if (name == "bottom_navigation") {
                                if (v.visibility != android.view.View.GONE) {
                                    v.visibility = android.view.View.GONE
                                    // 2026-12-22：原来直接 Log.e("BiliNP-DIAG")，绕过 Logger 的
                                    // 脱敏与 DebugMode 总闸；改成受控 DEBUG 日志。
                                    Logger.d("roam", "bottom badge view hidden cls=" + v.javaClass.simpleName)
                                }
                                break
                            }
                        }
                        p = p.parent
                        depth++
                    }
                }
                ret
            }
        true
    }.getOrElse {
        Logger.d("roam", "bottom_clean badgeView hook: ${it.javaClass.simpleName}")
        false
    }

    /** 给底栏容器挂一个全局布局监听：每次重排（含角标/头像出现）都重新剥一遍。 */
    private fun watch(host: android.view.View) {
        if (watched.put(host, true) != null) return
        // 9.24：底栏子项是后挂的，attach 时 dump 只有壳 —— 分几个时间点再 dump，抓「红点在哪儿」。
        // 2026-12-22：只在调试模式下做这三次转储（原来无条件跑，属于调试残留）。
        if (DebugMode.on) {
            for (delay in longArrayOf(3000L, 8000L, 15000L)) {
                host.postDelayed({
                    if (dbgTree.getAndIncrement() < 3) runCatching { dumpTree(host, 0, intArrayOf(0)) }
                }, delay)
            }
        }
        val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
            runCatching { stripOnce(host) }
        }
        host.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)

        // ★ 9.24：`bubble_icon` 由数据中心改显隐，可能不触发 layout —— 加一个低频轮询兜底。
        //   2026-12-22 修两处：
        //   ① 轮询按开关门控（原实现无条件每 700ms 唤醒一次，即使两个开关全关）；
        //   ② 视图 detach 时把「布局监听 + 轮询」一起摘掉（原来只靠 isAttachedToWindow 停轮询，
        //      监听会一直挂在 viewTreeObserver 上）。WeakReference 避免 tick 持有底栏。
        val hostRef = java.lang.ref.WeakReference(host)
        val tick = object : Runnable {
            override fun run() {
                val h = hostRef.get() ?: return
                if (!h.isAttachedToWindow) return
                val on = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT) ||
                    Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
                if (on) runCatching { stripOnce(h) }
                h.postDelayed(this, if (on) POLL_MS else IDLE_POLL_MS)
            }
        }
        host.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) = Unit
            override fun onViewDetachedFromWindow(v: android.view.View) {
                runCatching { v.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener) }
                v.removeCallbacks(tick)
            }
        })
        host.postDelayed(tick, POLL_MS)
        host.post { runCatching { stripOnce(host) } }
        Logger.i("roam", "bottom_clean: view watcher attached")
    }
    private val dbgTree = java.util.concurrent.atomic.AtomicInteger(0)

    /** 一次性取证：把底栏子树里的类名/资源名打出来（找 9.24 的角标载体）。 */
    private fun dumpTree(v: android.view.View, depth: Int, budget: IntArray) {
        if (depth > 6 || budget[0] >= 70) return
        val name = runCatching {
            if (v.id == android.view.View.NO_ID) "" else v.resources.getResourceEntryName(v.id)
        }.getOrDefault("")
        budget[0]++
        Logger.d(
            "roam",
            "tab d=$depth ${v.javaClass.simpleName} id=$name vis=${v.visibility}",
        )
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) dumpTree(v.getChildAt(i), depth + 1, budget)
        }
    }

    /**
     * 把底栏里的「直播头像封面」与「数字红点」置 GONE。
     *
     * 只在开关开启时动手；250ms 节流，避免布局回调里反复扫描。
     */
    private fun stripOnce(host: android.view.View) {
        val stripDot = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
        val stripCover = Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
        if (!stripDot && !stripCover) return
        val now = System.currentTimeMillis()
        if (now - lastStrip < 250L) return
        lastStrip = now
        val res = host.resources
        var hidden = 0
        val dump = if (dbgView.get() < 3) StringBuilder() else null
        fun walk(v: android.view.View) {
            val id = v.id
            var name = ""
            if (id != android.view.View.NO_ID) {
                name = idNames.getOrPut(id) {
                    runCatching { res.getResourceEntryName(id) }.getOrDefault("")
                }
            }
            if (stripCover && name == ID_COVER && v.visibility != android.view.View.GONE) {
                v.visibility = android.view.View.GONE
                hidden++
            }
            // ★ 9.24 真机 dump：底栏每个 tab 单元是
            //   `TintFrameLayout → ConstraintLayout(normal_ll) → icon_layout / tab_text / tab_icon_cover / bubble_icon`。
            //   **「关注」的未读红点是 `BiliImageView#bubble_icon`**（不是 NumberBadgeView，也不是 bili_badge_view）。
            val looksBadge = name == ID_BADGE || name.contains("badge", true) ||
                name == "bubble_icon" || name.contains("bubble", true) ||
                v.javaClass.simpleName.contains("Badge")
            if (stripDot && looksBadge && v.visibility != android.view.View.GONE) {
                if (dump != null && dump.length < 300) {
                    dump.append('[').append(v.javaClass.simpleName).append(':').append(name)
                        .append(":vis=").append(v.visibility).append(']')
                }
                v.visibility = android.view.View.GONE
                hidden++
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(host)
        if (dump != null && dump.isNotEmpty()) {
            Logger.d("roam", "bottom badges hidden: $dump")
        }
        if (hidden > 0 && dbgView.incrementAndGet() <= 6) {
            Logger.i("roam", "bottom_clean: view stripped n=$hidden dot=$stripDot cover=$stripCover")
        }
    }

    private val dbgView = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 首选钩点：`q8w2` 的 `(String key, ldd badge, tlp0 cover)` 构造器。
     *
     * 命中时直接替换 `chain.args`：第 2 参（badge）置 null、第 3 参（cover）置 null。
     * 按**参数类型**定位而不是下标 —— 参数顺序被 R8 调整也不会误伤 key。
     */
    private fun installActionCtor(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        var actionName = ACTION_CLASS
        var badgeName = BADGE_CLASS
        var coverName = COVER_CLASS
        var actionCls: Class<*>? = null
        var ctor: java.lang.reflect.Constructor<*>? = null
        for (cand in listOf(
            Triple(ACTION_926, BADGE_926, COVER_926),
            Triple(ACTION_925, BADGE_925, COVER_925),
            Triple(ACTION_CLASS, BADGE_CLASS, COVER_CLASS),
            Triple(LEGACY_ACTION, LEGACY_BADGE, LEGACY_COVER),
        )) {
            val cls = runCatching { Class.forName(cand.first, false, cl) }.getOrNull() ?: continue
            val found = cls.declaredConstructors.firstOrNull { c ->
                if (c.parameterCount != 3) return@firstOrNull false
                val names = c.parameterTypes.map { it.name }
                names.any { it == cand.second || it.endsWith(".${cand.second}") } &&
                    names.any { it == cand.third || it.endsWith(".${cand.third}") }
            } ?: continue
            actionName = cand.first; badgeName = cand.second; coverName = cand.third
            actionCls = cls; ctor = found
            break
        }
        if (actionCls == null || ctor == null) return false
        val bagdeIdx = IntArray(1) { -1 }
        val coverIdx = IntArray(1) { -1 }
        val names = ctor.parameterTypes.map { it.name }
        bagdeIdx[0] = names.indexOfFirst { it == badgeName || it.endsWith(".$badgeName") }
        coverIdx[0] = names.indexOfFirst { it == coverName || it.endsWith(".$coverName") }
        ctor.isAccessible = true
        val id = HookRegistry.makeId(F, SITE, "bottom_clean#$actionName.<init>")
        xp.hook(ctor).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
            .intercept { chain ->
                val stripRedDot = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
                val stripCover = Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
                // ★ 2026-12-07 诊断：用户报「底栏去头像和红点没生效」，但
                //   `bottom_clean armed=true` 说明钩子装上了。先看这条到底有没有被调到、
                //   以及开关读到什么值 —— 分清「钩点没命中」与「开关没开」两种根因。
                if (dbgCtor.incrementAndGet() <= 5) {
                    Logger.i(
                        "roam",
                        "bottom_clean: ctor CALLED reddot=$stripRedDot cover=$stripCover args=" +
                            chain.args.joinToString(",") { it?.javaClass?.simpleName ?: "null" },
                    )
                }
                if (!stripRedDot && !stripCover) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                var touched = false
                if (stripRedDot && bagdeIdx[0] >= 0 && bagdeIdx[0] < args.size && args[bagdeIdx[0]] != null) {
                    args[bagdeIdx[0]] = null
                    touched = true
                }
                if (stripCover && coverIdx[0] >= 0 && coverIdx[0] < args.size && args[coverIdx[0]] != null) {
                    args[coverIdx[0]] = null
                    touched = true
                }
                if (touched) {
                    Logger.i("roam", "bottom_clean: ctor badge=${stripRedDot} cover=${stripCover}")
                    chain.proceed(args)
                } else {
                    chain.proceed()
                }
            }
        Logger.i("roam", "bottom_clean ctor armed badge=${bagdeIdx[0]} cover=${coverIdx[0]}")
        true
    }.getOrElse {
        Logger.w("roam", "bottom_clean ctor failed: ${it.javaClass.simpleName}")
        false
    }

    /**
     * 兜底钩点：`HomeFrameViewModel#z1(kce)`。
     *
     * 直接按**字段类型**剥（不认字段名）：`ldd` = 红点、`tlp0` = 头像。
     * 2026-12-05 之前这里按 `"badge"` 找字段，恒 null，从未生效。
     */
    private fun installDispatch(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        val vmCls = Class.forName(VIEW_MODEL_CLASS, false, cl)
        // 9.24 = F1(sle)，9.21 = z1(kce)：参数都是接口，另一个 1 参方法（如 9.24 的 G1(o862$a)）不是。
        var dispatchName = VIEW_MODEL_DISPATCH
        var badgeName = BADGE_CLASS
        var coverName = COVER_CLASS
        var method = vmCls.methods.firstOrNull {
            it.name == VIEW_MODEL_DISPATCH && it.parameterCount == 1 && it.parameterTypes[0].isInterface
        }
        if (method != null) {
            // 9.26 的 F1 入参是 edf（9.25 = gbf，9.24 = sle，9.21 = kce）：按接口名换 badge/cover 类型名。
            when (method.parameterTypes[0].name) {
                "edf" -> { badgeName = BADGE_926; coverName = COVER_926 }
                "gbf" -> { badgeName = BADGE_925; coverName = COVER_925 }
                "sle" -> { badgeName = BADGE_CLASS; coverName = COVER_CLASS }
            }
        }
        if (method == null) {
            method = vmCls.methods.firstOrNull {
                it.name == LEGACY_DISPATCH && it.parameterCount == 1 && it.parameterTypes[0].isInterface
            }
            if (method != null) {
                dispatchName = LEGACY_DISPATCH; badgeName = LEGACY_BADGE; coverName = LEGACY_COVER
            }
        }
        if (method == null) return false
        method.isAccessible = true
        val id = HookRegistry.makeId(F, SITE, "bottom_clean#${VIEW_MODEL_CLASS}.$dispatchName")
        xp.hook(method).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).setId(id)
            .intercept { chain ->
                val arg = chain.args.getOrNull(0)
                // ★ 2026-12-07 诊断：同上，先确认这条兜底钩点有没有被调到。
                if (dbgDispatch.incrementAndGet() <= 5) {
                    Logger.i(
                        "roam",
                        "bottom_clean: z1 CALLED arg=" + (arg?.javaClass?.simpleName ?: "null"),
                    )
                }
                if (arg != null) {
                    runCatching {
                        val stripRedDot = Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT)
                        val stripCover = Prefs.bool(Prefs.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR)
                        if (stripRedDot || stripCover) {
                            var touched = false
                            if (stripRedDot && clearFieldByType(arg, badgeName) != null) touched = true
                            if (stripCover && clearFieldByType(arg, coverName) != null) touched = true
                            if (touched) {
                                Logger.i("roam", "bottom_clean: z1 stripped dispatched=${arg.javaClass.name}")
                            }
                        }
                    }
                }
                chain.proceed()
            }
        true
    }.getOrElse {
        Logger.w("roam", "bottom_clean dispatch failed: ${it.javaClass.simpleName}")
        false
    }

    /**
     * 把对象里**类型名匹配**的那个字段置 null。
     *
     * @return "badge"/"cover" 之一表示已清空；null 表示没找到该类型字段、字段本来就是 null、
     *         或反射写失败。
     */
    private fun clearFieldByType(target: Any, typeName: String): String? {
        val f: Field = findFieldByType(target, typeName) ?: return null
        return runCatching {
            if (f.get(target) == null) return null
            f.set(target, null)
            typeName
        }.getOrNull()
    }

    private fun findFieldByType(target: Any, typeName: String): Field? =
        runCatching {
            var c: Class<*>? = target.javaClass
            while (c != null) {
                val f = c.declaredFields.firstOrNull {
                    it.type.name == typeName || it.type.simpleName == typeName
                }
                if (f != null) {
                    f.isAccessible = true
                    return f
                }
                c = c.superclass
            }
            null
        }.getOrNull()

    private const val F = HookRegistry.FEATURE_ROAM

    /** 底栏净化轮询间隔：开关打开时 1s（stripOnce 内还有 250ms 节流）；全关时空转间隔 2s。 */
    private const val POLL_MS = 1000L
    private const val IDLE_POLL_MS = 2000L
}
