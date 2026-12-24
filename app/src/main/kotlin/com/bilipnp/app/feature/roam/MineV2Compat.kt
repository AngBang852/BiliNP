package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.JsonHookFeature
import com.bilipnp.app.core.hook.IHookBridge
import java.util.concurrent.atomic.AtomicBoolean

/** 9.20's Mine page is the Compose mineV2 page; the old RecyclerView holders no longer exist.
 *  This bridge applies the same user switches at the two surviving Compose entry points. */
internal object MineV2Compat {
    private const val GROUP_CLASS = "com.bilibili.lib.homepage.mine.MenuGroupV2"
    private const val MENU_GROUP_CLASS = "tv.danmaku.bili.ui.main2.mineV2.ui.menuGroups.MineNormalModuleGroupKt"
    private const val VIP_CLASS = "tv.danmaku.bili.ui.main2.mineV2.ui.MineVipModuleComposeKt"
    private val installed = AtomicBoolean(false)

    /**
     * 组对象 → 原始 itemList 快照（软隐藏的恢复源）。
     * ★ key 用组对象本身（IdentityHashMap）：清空时 title 被置 null，标题匹配失效；
     *   对象引用在进程内稳定。强引用：进程存活期间必须能恢复；进程重建后宿主重新拉数据。
     */
    private val itemBackup = java.util.IdentityHashMap<Any, List<Any?>>()

    /** 组对象 → 原标题（软隐藏置 null 前的标题，恢复时用）。 */
    private val titleBackup = java.util.IdentityHashMap<Any, String>()

    /** 一次性视图树取证（2026-11-28：确认「我的」页真实渲染管线与适配器）。 */
    private val treeDumped = AtomicBoolean(false)
    private val dumpCount = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 「我的」页整树 dump 开关（2026-12-14 默认关闭）。
     *
     * 打开它 = 每次进「我的」页遍历最多 900 个节点、逐节点打一行日志
     * （实测单次 139ms 的主线程开销，切一次页刷 400+ 行日志）。
     * 需要重新取证页面结构时改这里；平时必须保持 false。
     */
    private const val TREE_DUMP_ENABLED = false

    fun install(xp: IHookBridge, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            val groupCls = Class.forName(GROUP_CLASS, false, cl)
            val menuCls = Class.forName(MENU_GROUP_CLASS, false, cl)
            val groupMethods = menuCls.declaredMethods.filter {
                it.parameterTypes.any { p -> p == groupCls }
            }
            Logger.i("roam", "mine_v2 compat groupCls=${groupCls.name} methods=${groupMethods.joinToString(",") { it.name }}")
            for (f in groupMethods) {
                val groupIndex = f.parameterTypes.indexOfFirst { it == groupCls }
                f.isAccessible = true
                xp.hook(f).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    Logger.i("roam", "mine_v2 group hook ${f.name} group=${chain.getArg(groupIndex)?.javaClass?.simpleName}")
                    val group = chain.getArg(groupIndex)
                    if (group != null) {
                        val title = field(group, "title") as? String
                        if (MinePurifyFeature.tipsOn() &&
                            (title?.contains("活动") == true || title?.contains("福利") == true)) {
                            return@intercept null // skip the activity strip group entirely
                        }
                        val value = JsonHookFeature.drawerStyleValue(Prefs.string(Prefs.K_ROAM_DRAWER_STYLE))
                        if (value != null) setField(group, "style", value)
                        val hidden = MineHideAction.selected()
                        if (hidden.isNotEmpty()) {
                            val items = field(group, "itemList") as? MutableList<Any?>
                            items?.removeAll { item ->
                                val t = field(item, "title") as? String
                                t != null && t in hidden
                            }
                        }
                    }
                    chain.proceed()
                }
            }
            // The actual group projection lambda inside the 9.20 page. The public
            // MineNormalModuleGroupKt composables are inlined by Compose, but this lambda still
            // receives every MenuGroupV2 before it is handed to the renderer.
            val projectorCls = Class.forName("tv.danmaku.bili.ui.main2.mineV2.MineUserCenterPageKt\$MineUserCenterPage\$3\$1", false, cl)
            val projector = projectorCls.declaredMethods.firstOrNull {
                it.name == "a" && it.parameterTypes.firstOrNull()?.name == "com.bilibili.lib.homepage.mine.MenuGroupV2"
            }
            Logger.i("roam", "mine_v2 compat projector=${projector?.name}")
            if (projector != null) {
                projector.isAccessible = true
                xp.hook(projector).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val group = chain.getArg(0)
                    if (group != null) {
                        Logger.i("roam", "mine_v2 projector hit")
                        val title = field(group, "title") as? String
                        if (MinePurifyFeature.tipsOn() &&
                            (title?.contains("活动") == true || title?.contains("福利") == true)) {
                            return@intercept emptySequence<Any?>()
                        }
                        val value = JsonHookFeature.drawerStyleValue(Prefs.string(Prefs.K_ROAM_DRAWER_STYLE))
                        if (value != null) setField(group, "style", value)
                        val hidden = MineHideAction.selected()
                        if (hidden.isNotEmpty()) {
                            val items = field(group, "itemList") as? MutableList<Any?>
                            items?.removeAll { item ->
                                val t = field(item, "title") as? String
                                t != null && t in hidden
                            }
                        }
                    }
                    chain.proceed()
                }
            }
            for (fragName in listOf(
                "tv.danmaku.bili.ui.main2.mineV2.HomeUserCenterFragmentV2",
                "tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment",
            )) {
            val fragCls = runCatching { Class.forName(fragName, false, cl) }.getOrNull() ?: continue
            val onCreateView = fragCls.declaredMethods.firstOrNull { it.name == "onCreateView" }
            if (onCreateView != null) {
                onCreateView.isAccessible = true
                xp.hook(onCreateView).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val result = chain.proceed()
                    Logger.i("roam", "mine_v2 fragment onCreateView $fragName hit view=${result?.javaClass?.name}")
                    result
                }
            }
            val onViewCreated = fragCls.declaredMethods.firstOrNull { it.name == "onViewCreated" }
            if (onViewCreated != null) {
                onViewCreated.isAccessible = true
                xp.hook(onViewCreated).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    Logger.i("roam", "mine_v2 fragment onViewCreated $fragName hit")
                    chain.proceed()
                    runCatching { applyMineViewRules(chain.getArg(0) as? android.view.View) }
                        .onFailure { Logger.w("roam", "mine_v2 view rules failed: ${it.javaClass.simpleName}") }
                }
            }
            // 从设置页回来时 Fragment 不会重建，
            //   onViewCreated 只跑一次，页面用的还是**改配置前**渲染的组。onResume 时把
            //   渲染点规则重放一遍（applyMineViewRules 现读 Prefs，改完切页即生效）。
            val onResumeFn = fragCls.declaredMethods.firstOrNull { it.name == "onResume" && it.parameterCount == 0 }
            if (onResumeFn != null) {
                onResumeFn.isAccessible = true
                xp.hook(onResumeFn).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    // 切底栏回来时先做一次（旧列表仍挂着），再 proceed 后做一次（宿主刷新完）。
                    // 这样首帧尽量直接呈现净化后的状态，减少「先变一下」。
                    val frag = chain.thisObject
                    val view = runCatching {
                        frag?.javaClass?.getMethod("getView")?.invoke(frag) as? android.view.View
                    }.getOrNull()
                    runCatching { applyMineViewRules(view) }
                    val r = chain.proceed()
                    runCatching {
                        Logger.i("roam", "mine_v2 fragment onResume $fragName re-apply")
                        applyMineViewRules(view)
                    }.onFailure { Logger.w("roam", "mine_v2 onResume re-apply failed: ${it.javaClass.simpleName}") }
                    r
                }
            }
            }
            val pageCls = Class.forName("tv.danmaku.bili.ui.main2.mineV2.ui.UserCenterPageKt", false, cl)
            val pageRoot = pageCls.declaredMethods.firstOrNull {
                it.name == "a" && it.parameterTypes.firstOrNull()?.name == "tv.danmaku.bili.ui.main2.mineV2.MineUserCenterViewModelV2"
            }
            Logger.i("roam", "mine_v2 compat pageCls=${pageCls.name} root=${pageRoot?.name}")
            if (pageRoot != null) {
                pageRoot.isAccessible = true
                xp.hook(pageRoot).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    Logger.i("roam", "mine_v2 page root hit")
                    chain.proceed()
                }
            }
            val userCls = Class.forName("tv.danmaku.bili.ui.main2.mineV2.ui.UserInfoKt", false, cl)
            for (m in userCls.declaredMethods.filter { mm ->
                mm.parameterTypes.any { it.name.contains("VipThemeInfo") }
            }) {
                m.isAccessible = true
                xp.hook(m).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    if (MinePurifyFeature.vipBannerOn()) null else chain.proceed()
                }
                Logger.i("roam", "mine_v2 compat vipUserFn=${m.name}")
            }
            val vipCls = Class.forName(VIP_CLASS, false, cl)
            val vipMethods = vipCls.declaredMethods.filter { m ->
                m.parameterTypes.any { p -> p.name == "androidx.compose.runtime.Composer" }
            }
            Logger.i("roam", "mine_v2 compat vipCls=${vipCls.name} methods=${vipMethods.joinToString(",") { it.name }}")
            for (vipRoot in vipMethods) {
                vipRoot.isAccessible = true
                xp.hook(vipRoot).setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE).intercept { chain ->
                    if (MinePurifyFeature.vipBannerOn()) null else chain.proceed()
                }
            }
            hookLegacyUpdate(xp, cl)
        }.onFailure {
            // ★ 2026-12-04 修（审核 P1-35）：整段 install 原来包在**裸 runCatching** 里，
            //   既没有 onFailure 也没有分段保护 —— `Class.forName("...UserInfoKt")` 等
            //   任一类缺失就整段抛出，后面所有钩子（含 hookLegacyUpdate）静默不装，
            //   日志里一个字都没有。至少让失败可见。
            Logger.w("roam", "mine_v2 install failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * 9.20 的「我的」页实际仍是 `HomeUserCenterFragment`（RecyclerView + 旧 `MenuGroup`）。
     *
     * `HomeUserCenterFragment#sg(AccountMine)` 是每次数据更新的唯一渲染出口：
     * 它先 `a1.clear()`，再从 AccountMine 重新装配整份分组列表，最后 `notifyDataSetChanged`。
     * 因此只在适配器列表上删组会被下一次更新覆盖（日志里每几秒「hidden removed=4」重复出现），
     * 必须在**每次装配完成后**统一过滤一遍：
     *   - 标题命中的分区整组移出 `a1`；
     *   - 分区内命中条目用**克隆的 MenuGroup**（只换 itemList）替换，
     *     绝不改 AccountMine 本体 —— 避免历史缓存污染问题；
     *   - 隐藏分区里的 `设置`/`哔哩NP` 先并入最近存活分区。
     */
    private val legacyHooked = AtomicBoolean(false)

    private fun hookLegacyUpdate(xp: IHookBridge, cl: ClassLoader) {
        if (!legacyHooked.compareAndSet(false, true)) return
        val frag = runCatching {
            Class.forName("tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment", false, cl)
        }.getOrNull() ?: return
        // 9.20 = sg(AccountMine)；9.21 = Uf(AccountMine)；9.24 = Ef/Gf/Jf/qf/zf 五个同形方法。
        // ★ 只钩一个会让「真正的装配入口」漏网 ⇒ 首帧原样渲染、随后才被视图层规则改掉，
        //   用户看到的就是「所有项目先闪一下再变成过滤后的样子」。这里全部挂上。
        val candidates = frag.declaredMethods.filter {
            !it.name.startsWith("<") && it.parameterCount == 1 &&
                it.parameterTypes[0].name.endsWith("AccountMine") && it.returnType == Void.TYPE
        }
        if (candidates.isEmpty()) return
        Logger.i("roam", "mine_old candidates=${candidates.joinToString(",") { it.name }}")
        var armed = 0
        for (m in candidates) {
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(com.bilipnp.app.core.framework.HookRegistry.makeId(
                        com.bilipnp.app.core.framework.HookRegistry.FEATURE_ROAM, 158, "mine_old#${m.name}",
                    ))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val frag = chain.thisObject
                            filterLegacyGroups(frag)
                            // 数据重建后要在布局完成后重新跑一遍视图规则（adapter 列表是新的，
                            // 之前那次规则只作用在旧列表上）；两次延迟覆盖首帧与异步填充。
                            val view = frag?.javaClass?.getMethod("getView")?.invoke(frag) as? android.view.View
                            if (view != null) {
                                runCatching { applyMineViewRules(view) }
                                view.post { runCatching { applyMineViewRules(view) } }
                            }
                        }.onFailure { Logger.w("roam", "mine_old filter failed: ${it.javaClass.simpleName}") }
                        r
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        Logger.i("roam", "mine_old hooked armed=$armed/${candidates.size}")
    }

    /** 过滤旧页的分组列表（`HomeUserCenterFragment.a1`），只替换 UI 用的克隆对象。 */
    private fun filterLegacyGroups(frag: Any?) {
        if (frag == null) return
        val hidden = MineHideAction.selected()
        val tips = MinePurifyFeature.tipsOn()
        val styleMode = Prefs.string(Prefs.K_ROAM_DRAWER_STYLE)
        val styleValue = JsonHookFeature.drawerStyleValue(styleMode)
        if (hidden.isEmpty() && !tips && styleValue == null) return
        // 9.20 字段是 a1；9.21 叫 f1；9.24 R8 重排后叫 g1；9.25 叫 j1（List<MenuGroup>，d0 是另一份标志位列表）。
        val list = (field(frag, "j1") as? MutableList<Any?>)
            ?: (field(frag, "g1") as? MutableList<Any?>)
            ?: (field(frag, "f1") as? MutableList<Any?>)
            ?: (field(frag, "a1") as? MutableList<Any?>)
            ?: return
        val groups = list.toList()
        if (groups.isEmpty()) return
        val hiddenGroups = groups.filter { g ->
            val t = field(g, "title") as? String
            MineV2Purify.shouldHideTitle(t, hidden)
        }
        val out = ArrayList<Any?>(groups.size)
        var changed = false
        // ★ 图标模式下「设置」要排在「个性装扮」后面。
        //   当连续多个分区标题都被隐藏时，把它们的存活条目合并进**同一个**无标题分区，
        //   否则每组各占一行（个性装扮一行、设置一行），看起来就是「设置没挪过来」。
        var mergedItems: MutableList<Any?>? = null
        for (g in groups) {
            if (g == null) { out.add(null); mergedItems = null; continue }
            val t = field(g, "title") as? String
            val items = field(g, "itemList") as? List<*>
            val kept = items?.filterNot { MineV2Purify.shouldHideItem(it, hidden) }
            if (items != null && kept != null && kept.isEmpty()) continue
            if (MinePurifyFeature.redDotOn()) {
                MineV2Purify.clearGroupRedDots(g)
                for (item in (kept ?: items ?: emptyList<Any?>())) {
                    MineV2Purify.clearItemRedDots(item)
                }
            }
            if (tips) {
                // 屏蔽活动条：分区右上角按钮 / 分区头 tip / 整组菜单提示全部清空（原地写字段）。
                for (f in listOf(
                    "button", "tipTitle", "tipIcon", "clickBarTips", "clickLink", "menuItemTips",
                )) {
                    if (runCatching { setField(g, f, null) }.isSuccess) changed = true
                }
            }
            if (MineV2Purify.shouldHideTitle(t, hidden)) {
                // ★ 分区标题命中 ≠ 整块清空：只藏标题，**未勾选的条目照常显示**
                //   （勾了「我的服务」标题，但没勾 免流量服务/我的直播/公益/充电 时，
                //   这四项应该继续在页面上）。全部条目都被勾掉时才整组消失。
                changed = true
                if (kept.isNullOrEmpty()) continue
                val merged = mergedItems
                if (merged != null) {
                    merged.addAll(kept)
                    continue
                }
                val noTitle = cloneGroup(g, kept)
                if (noTitle != null) {
                    setField(noTitle, "title", null)
                    out.add(noTitle)
                    mergedItems = field(noTitle, "itemList") as? MutableList<Any?>
                }
                continue
            }
            mergedItems = null
            if (items != null && kept != null && kept.size != items.size) {
                out.add(cloneGroup(g, kept) ?: g)
                changed = true
            } else {
                out.add(g)
            }
        }
        // 样式跟随配置：每次重建都把 style/moduleType 写一遍，避免刷新后回落到宿主默认
        // （下拉刷新会重建 MenuGroup，旧实现只在解析出口写一次，刷新后就变回宫格）。
        if (styleValue != null) {
            for (g in out) {
                if (g == null) continue
                val beforeStyle = field(g, "style")
                val beforeModule = field(g, "moduleType")
                runCatching { setField(g, "style", styleValue) }
                val gridType = JsonHookFeature.gridModuleType
                if (styleMode == JsonHookFeature.DRAWER_STYLE_BUTTON && gridType != 0) {
                    val title = field(g, "title") as? String
                    if (title == JsonHookFeature.MINE_GRID_SECTION_TITLE) {
                        runCatching { setField(g, "moduleType", gridType) }
                    }
                }
                if (field(g, "style") != beforeStyle || field(g, "moduleType") != beforeModule) {
                    changed = true
                }
            }
        }
        if (!changed) return
        list.clear()
        list.addAll(out)
        // 9.20 = Z0；9.21 = e1。
        val adapter = field(frag, "e1") ?: field(frag, "Z0")
        runCatching { adapter?.javaClass?.getMethod("notifyDataSetChanged")?.invoke(adapter) }
        Logger.i(
            "roam",
            "mine_old filtered groups=${groups.size}->${out.size} hidden=${hiddenGroups.size} " +
                "tips=$tips style=$styleMode/$styleValue",
        )
    }

    /** 浅克隆 MenuGroup（反射拷贝所有非 itemList 字段），只改 UI 列表里的副本。 */
    private fun cloneGroup(src: Any, items: List<Any?>): Any? = runCatching {
        val ctor = src.javaClass.getDeclaredConstructor().apply { isAccessible = true }
        val dst = ctor.newInstance()
        var c: Class<*>? = src.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                if (f.name == "itemList") continue
                f.isAccessible = true
                runCatching { f.set(dst, f.get(src)) }
            }
            c = c.superclass
        }
        setField(dst, "itemList", ArrayList(items))
        dst
    }.getOrNull()

    private fun idOf(v: android.view.View, name: String): Int =
        v.resources.getIdentifier(name, "id", "tv.danmaku.bili")

    private fun applyMineViewRules(root: android.view.View?) {
        if (root == null) return
        if (MinePurifyFeature.vipBannerOn()) {
            root.findViewById<android.view.View>(idOf(root, "mine_vip_layout_refactoring"))?.visibility = android.view.View.GONE
        }
        val recycle = root.findViewById<android.view.ViewGroup>(idOf(root, "mine_recycle"))
        if (recycle == null) {
            // onResume 时 view 树可能还没挂好 mine_recycle —— 延迟重试一次
            root.postDelayed({ runCatching { applyMineViewRules(root) } }, 500L)
            return
        }
        Logger.i("roam", "mine_v2 view rules recycle=${recycle.childCount} tips=${MinePurifyFeature.tipsOn()} vip=${MinePurifyFeature.vipBannerOn()}")
        // ★ 2026-11-28 取证：记录真实视图树与所有 RecyclerView/ComposeView
        //   （页面加载出内容后再 dump，最多两次：冷启动一次、切页一次）。
        // ★★ 2026-12-14 性能事故修复：`dumpTreeOnce` 是 2026-11-28 的一次性取证
        //   （把「我的」页整棵视图树打进日志，最多 900 个节点 × 2 次）。它的结论早已拿到
        //   （9.21 底栏是 View 版 TabHost、我的页是 Compose mineV2），但仍留在生产路径上。
        //   真机热点统计：`HomeUserCenterFragment#Uf` 我们自己耗时 **139ms/次**，
        //   其中绝大部分就是这里 —— 900 行日志 × 每行过 6 条脱敏正则 + logcat 写入。
        //   日志里切一次「我的」页刷 400+ 行 `mine_tree ········` 就是它。
        //   改成仅在显式开启调试开关时才 dump（默认关闭）。
        if (TREE_DUMP_ENABLED && recycle.childCount > 0 && dumpCount.get() < 2) {
            treeDumped.set(false)
            dumpTreeOnce(recycle)
        }
        // ★ 翻案：32 条隐藏清单不是误全选，是用户真实要隐藏一大片 ——
        //   旧「size>30 忽略」闸门把整份清单拦掉了（真机日志 mine_v2 hidden=32 ignored as
        //   accidental select-all），这正是「需要隐藏的项目未生效」的直接原因。撤掉该闸门，
        //   改为全量应用（MineHideAction.MAX_ROWS=64、parse 上限 32，全选本来就是合法输入）。
        val hidden = MineHideAction.selected()
        val style = Prefs.string(Prefs.K_ROAM_DRAWER_STYLE)
        fun applyGroups() {
            runCatching {
                val adapter = recycle.javaClass.getMethod("getAdapter").invoke(recycle) ?: return@runCatching
                val current = field(adapter, "a") as? List<*> ?: return@runCatching
                val groups = current.toMutableList()
                val styleValue = JsonHookFeature.drawerStyleValue(style)
                Logger.i(
                    "roam",
                    "mine_v2 adapter list=${current.javaClass.name} size=${current.size} " +
                        "hidden=${hidden.size} style=$style set=$hidden",
                )
                // ★ 2026-11-28：本地缓存装配路径（冷启动不走 AccountMineV2 ctor）的分组
                //   也要补录进「需要隐藏的项目」候选快照 —— 否则这条路渲染的条目
                //   （在用小程序/我的课程/稿件管理/数据中心…）在勾选页里根本不出现。
                runCatching {
                    for (g0 in groups) {
                        if (g0 == null) continue
                        val t0 = field(g0, "title") as? String
                        val items0 = field(g0, "itemList") as? List<*> ?: continue
                        JsonHookFeature.observeMineEntries(t0, items0.map { field(it, "title") as? String })
                    }
                }
                // ★ 2026-11-29 统一在这里做完整净化：标题/条目/样式/空组/合并。
                //   用 clone 替换（不改宿主 itemList 本身）——9.21 的 itemList 可能是
                //   不可变 List，原地 removeAll 会静默失败，这正是「勾了没生效」的根因。
                val out = ArrayList<Any?>(groups.size)
                var mergedItems: MutableList<Any?>? = null
                for (group in groups) {
                    if (group == null) { out.add(null); mergedItems = null; continue }
                    val title = field(group, "title") as? String
                    if (MinePurifyFeature.tipsOn() && title != null &&
                        (title.contains("活动") || title.contains("福利"))) {
                        mergedItems = null
                        continue
                    }
                    runCatching {
                        val dbg = field(group, "itemList") as? List<*>
                        Logger.i("roam", "mine_v2 dbg title=$title items=${dbg?.map { field(it, "title") as? String }}")
                    }
                    val items = field(group, "itemList") as? List<*>
                    val kept = items?.filterNot { item ->
                        item == null || MineV2Purify.shouldHideItem(item, hidden)
                    }
                    if (MinePurifyFeature.redDotOn()) {
                        MineV2Purify.clearGroupRedDots(group)
                        for (item in (kept ?: items ?: emptyList<Any?>())) {
                            MineV2Purify.clearItemRedDots(item)
                        }
                    }
                    if (items != null && kept != null && kept.isEmpty()) {
                        // 条目全被隐藏：整组不渲染，避免宿主按组高/间距留下空白带。
                        continue
                    }
                    val titleHidden = MineV2Purify.shouldHideTitle(title, hidden)
                    var working: Any = group
                    if ((items != null && kept != null && kept.size != items.size) || titleHidden) {
                        working = cloneGroup(group, kept ?: emptyList()) ?: group
                        if (titleHidden) setField(working, "title", null)
                    }
                    if (titleHidden) {
                        val merge = mergedItems
                        if (merge != null) {
                            merge.addAll(kept ?: emptyList())
                            continue
                        }
                        mergedItems = field(working, "itemList") as? MutableList<Any?>
                    } else {
                        mergedItems = null
                    }
                    // ★ 2026-11-29 空白组：9.21 的「创作中心」类分组 viewType=5，
                    //   标题被隐藏后宿主仍按特殊头布局占高但不画条目。无标题时降级成普通列表组，
                    //   让未勾选的「稿件管理/有奖活动/我的游戏/游戏排行榜」正常显示。
                    if (field(working, "title") == null && (field(working, "viewType") as? Int) == 5) {
                        setField(working, "viewType", 3)
                        Logger.i("roam", "mine_v2 blank group viewType 5 -> 3")
                    }
                    if (styleValue != null) {
                        setField(working, "style", styleValue)
                        // Grid modules also need the module type; list mode must clear it.
                        setField(working, "moduleType", if (style == "button") JsonHookFeature.gridModuleType else 0)
                    }
                    val first = (field(working, "itemList") as? List<*>)?.firstOrNull()
                    Logger.i("roam", "mine_v2 group title=${field(working, "title") ?: "?"} style=$style module=${field(working, "moduleType")} itemCls=${first?.javaClass?.simpleName} itemType=${field(first, "type")} itemView=${field(first, "viewType")}")
                    out.add(working)
                }
                if (current is MutableList<*>) {
                    runCatching {
                        (current as MutableList<Any?>).clear()
                        (current as MutableList<Any?>).addAll(out)
                    }
                }
                adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter)
                runCatching {
                    for (g in out) {
                        if (g == null) continue
                        val ts = (field(g, "itemList") as? List<*>)?.map {
                            "${field(it, "title")}:v=${field(it, "visible")}:s=${field(it, "localShow")}:t=${field(it, "type")}"
                        }
                        Logger.i(
                            "roam",
                            "mine_v2 out title=${field(g, "title") ?: "?"} " +
                                "viewType=${field(g, "viewType")} moduleType=${field(g, "moduleType")} items=$ts",
                        )
                    }
                }
                Logger.i("roam", "mine_v2 groups applied style=$style size=${out.size}")
            }.onFailure { Logger.w("roam", "mine_v2 groups failed: ${it.javaClass.simpleName}") }
        }
        fun textsOf(row: android.view.View): List<String> {
            // ★ 2026-11-28 过度隐藏根因：递归收集整个子树文字后 `any { it in hidden }`，
            //   只要容器里任意一个 cell 命中隐藏集，**整个容器（甚至整页）都被 GONE** ——
            //   「好多没勾的也消失了」就是它干的。改成只看该行**直接**文字（非递归），
            //   容器行（子树 text 数 > 4）一律不动，交给数据层整组删除处理。
            val texts = ArrayList<String>()
            fun collectShallow(v: android.view.View) {
                if (v is android.widget.TextView) v.text?.toString()?.let { if (it.length < 50) texts += it }
            }
            if (row is android.view.ViewGroup) {
                for (j in 0 until row.childCount) collectShallow(row.getChildAt(j))
            } else {
                collectShallow(row)
            }
            return texts
        }
        /**
         * ★ 2026-11-28 最终渲染兜底：宫格 cell 不在 mine_recycle 里（宿主双管线——
         *   旧 fragment recycle 只装了 4 行，游戏中心/我的服务宫格来自页面上其它容器）。
         *   遍历 **整棵视图树** 找「叶子行」：自身文字命中隐藏集、且没有带文字的子容器
         *   （即它就是显示该文字的最小单元）→ GONE。容器一律不动，杜绝整页误杀。
         *   只处理有文字命中的叶子，其余不碰；恢复由 host 数据重建 + 重放自动完成。
         */
        fun hideLeafRows(root: android.view.View, gone: IntArray) {
            if (root.visibility == android.view.View.GONE) return
            if (root is android.view.ViewGroup) {
                var childTextCount = 0
                for (j in 0 until root.childCount) {
                    val c = root.getChildAt(j) ?: continue
                    if (c is android.widget.TextView && !c.text.isNullOrBlank()) childTextCount++
                }
                val myTexts = textsOf(root)
                val hitMine = myTexts.any { it in hidden }
                // 叶子判定：子 View 里没有「再带子 View 的 ViewGroup」
                var hasChildGroups = false
                if (root is android.view.ViewGroup) {
                    for (j in 0 until root.childCount) {
                        val c = root.getChildAt(j)
                        if (c is android.view.ViewGroup && c.childCount > 0) { hasChildGroups = true; break }
                    }
                }
                // ★ 八次修正：去掉 hasChildGroups 限制 —— 宿主的宫格 cell 外面套着深层
                //   容器（TextView 与 ImageView 平级），「叶子」判定永远不成立 → 只走
                //   strip 分支 → 图标残留。现在：行内文字全部命中（或分区标题命中）→
                //   **直接 GONE 整个容器**（图标随容器消失）；有未命中文字才走 strip。
                if (hitMine && myTexts.size <= 4) {
                    // 容器内只有命中文字 → 整行 GONE；
                    // 混合行（如 游戏中心标题 + 活动横幅）→ 只 GONE 命中的 TextView，保留横幅。
                    if (myTexts.all { it in hidden || it.contains("发布你的第一个视频") }) {
                        root.visibility = android.view.View.GONE
                    } else {
                        for (j in 0 until root.childCount) {
                            val c = root.getChildAt(j)
                            if (c is android.widget.TextView) {
                                val t = c.text?.toString()?.trim().orEmpty()
                                if (t in hidden || (MinePurifyFeature.tipsOn() && t.contains("发布你的第一个视频"))) {
                                    c.visibility = android.view.View.GONE
                                }
                            }
                        }
                    }
                    gone[0]++
                    return
                }
                for (j in 0 until root.childCount) {
                    val c = root.getChildAt(j) ?: continue
                    hideLeafRows(c, gone)
                }
            }
        }
        /**
         * 第二遍：子树全隐藏收纳 —— 某容器的**全部**后代文字都命中隐藏集（且至少一条），
         * 说明这个区块（分区头+宫格）已无可见内容，把整个区块 GONE，
         * 消除「标题还在、格子全空」的破相（游戏中心 头部就是这样残留的）。
         * 页面根节点因混有非隐藏文字（设置/免流量服务等）永不命中，安全。
         */
        fun collapseEmptySections(root: android.view.View, gone: IntArray) {
            if (root.visibility == android.view.View.GONE) return
            if (root !is android.view.ViewGroup) return
            var allHidden = true
            var anyText = false
            fun collect(v: android.view.View) {
                if (!allHidden) return
                if (v.visibility == android.view.View.GONE) return  // 已被剥离的 TextView 不算可见文字
                if (v is android.widget.TextView) {
                    val t = v.text?.toString()?.trim().orEmpty()
                    if (t.isNotEmpty() && t.length < 50) {
                        anyText = true
                        if (t !in hidden) allHidden = false
                    }
                }
                if (v is android.view.ViewGroup) for (j in 0 until v.childCount) collect(v.getChildAt(j))
            }
            for (j in 0 until root.childCount) collect(root.getChildAt(j))
            if (anyText && allHidden) {
                root.visibility = android.view.View.GONE
                gone[0]++
                return
            }
            for (j in 0 until root.childCount) {
                val c = root.getChildAt(j) ?: continue
                collapseEmptySections(c, gone)
            }
        }
        fun applyRows() {
            // ★ 2026-11-28 下线视图层隐藏：条目/分区已经在数据层（适配器列表）移除，
            //   视图层再 GONE 只会留下「大块空白 + 下拉后残影」。
            //   这里仅保留与隐藏清单无关的「发布你的第一个视频」活动行处理。
            for (i in 0 until recycle.childCount) {
                val row = recycle.getChildAt(i) ?: continue
                val texts = textsOf(row)
                if (MinePurifyFeature.tipsOn() && texts.any { it.contains("发布你的第一个视频") } &&
                    row.visibility != android.view.View.GONE) {
                    row.visibility = android.view.View.GONE
                }
            }
        }
        // Direct RecyclerView child only; never climb from a TextView to an arbitrary page container.
        fun applyActivityRow() {
            if (!MinePurifyFeature.tipsOn()) return
            for (i in 0 until recycle.childCount) {
                val row = recycle.getChildAt(i)
                if (textsOf(row).any { it.contains("发布你的第一个视频") }) {
                    row.visibility = android.view.View.GONE
                    Logger.i("roam", "mine_v2 activity direct row hidden")
                }
            }
        }
        // 是否需要再过滤：宿主持有的适配器列表里仍存在「命中隐藏集」的分区/条目。
        // 用它做幂等判定（过滤完成后为 false，不会因自身 notify 触发的布局回调而死循环），
        // 同时兜住「下拉刷新 / 数据更新后列表被宿主重建」的情况。
        fun needsApply(): Boolean {
            if (hidden.isEmpty()) return false
            return runCatching {
                val adapter = recycle.javaClass.getMethod("getAdapter").invoke(recycle) ?: return false
                val list = field(adapter, "a") as? List<*> ?: return false
                for (g in list) {
                    if (g == null) continue
                    val t = field(g, "title") as? String
                    if (MineV2Purify.shouldHideTitle(t, hidden)) return true
                    val items = field(g, "itemList") as? List<*> ?: continue
                    if (items.any { MineV2Purify.shouldHideItem(it, hidden) }) return true
                }
                false
            }.getOrDefault(false)
        }
        recycle.postDelayed({ applyGroups(); applyRows(); applyActivityRow() }, 700L)
        recycle.postDelayed({ applyGroups() }, 1600L)
        recycle.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ ->
            applyRows(); applyActivityRow()
            if (needsApply()) applyGroups()
        }
        // ★ 2026-11-28 止血：全局视图层 GONE 会造成「大块空白 + 下拉后图标复现」，
        //   且每次 GONE 都触发布局回调 → 规则死循环（日志 200ms 一条 gone=17）。
        //   先停用全局重放，改为数据层解决；保留代码便于回退对比。
        if (false) runCatching {
            val root = recycle.rootView
            root.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> scheduleViewRules(root) }
            // 兜底：数据刷新不一定触发 layout（cell 复用）→ 周期惰性重放
            val h = android.os.Handler(android.os.Looper.getMainLooper())
            val periodic = object : Runnable {
                override fun run() {
                    if (!isMineVisible(root)) { h.postDelayed(this, 1500); return }
                    scheduleViewRules(root)
                    h.postDelayed(this, 1200)
                }
            }
            h.postDelayed(periodic, 1200)
        }
    }

    private val rulePending = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 一次性取证：把「我的」页真实视图树 + 所有 RecyclerView/ComposeView 打进日志。
     *
     * 目的：确认页面到底是 RecyclerView 行（原生 View）还是 Compose 渲染，
     * 以及宫格所在容器/适配器，别再靠猜。
     */
    private fun dumpTreeOnce(recycle: android.view.ViewGroup) {
        if (!treeDumped.compareAndSet(false, true)) return
        dumpCount.incrementAndGet()
        runCatching {
            val root = recycle.rootView ?: recycle
            // 适配器与数据字段（谁是渲染源）
            runCatching {
                val rv = recycle as? androidx.recyclerview.widget.RecyclerView
                val a = rv?.adapter
                Logger.i("roam", "mine_rv adapter=${a?.javaClass?.name} count=${a?.itemCount} child=${recycle.childCount}")
                var c: Class<*>? = a?.javaClass
                while (c != null && c != Any::class.java) {
                    for (f in c.declaredFields) {
                        if (!List::class.java.isAssignableFrom(f.type)) continue
                        f.isAccessible = true
                        val v = runCatching { f.get(a) }.getOrNull()
                        val first = (v as? List<*>)?.firstOrNull()
                        Logger.i("roam", "mine_rv field ${f.name}:${v?.javaClass?.simpleName}/${(v as? List<*>)?.size} first=${first?.javaClass?.name}")
                    }
                    c = c.superclass
                }
            }
            for (i in 0 until minOf(4, recycle.childCount)) {
                val ch = recycle.getChildAt(i) ?: continue
                Logger.i("roam", "mine_rv child$i=${ch.javaClass.name} vis=${ch.visibility} n=${(ch as? android.view.ViewGroup)?.childCount} h=${ch.height}")
            }
            var count = 0
            fun walk(v: android.view.View, depth: Int) {
                if (count >= 900 || depth > 32) return
                count++
                val id = v.id
                val idName = if (id != 0) runCatching { v.resources.getResourceEntryName(id) }.getOrNull() ?: "" else ""
                val text = (v as? android.widget.TextView)?.text?.toString()
                    ?.replace('\n', ' ')?.take(24).orEmpty()
                val kids = (v as? android.view.ViewGroup)?.childCount ?: 0
                Logger.i(
                    "roam",
                    "mine_tree " + "·".repeat(depth) + v.javaClass.simpleName +
                        (if (idName.isNotEmpty()) "#$idName" else "") +
                        " vis=${v.visibility} n=$kids" +
                        (if (text.isNotEmpty()) " t=$text" else ""),
                )
                if (v is androidx.recyclerview.widget.RecyclerView) {
                    val a = v.adapter
                    Logger.i(
                        "roam",
                        "mine_tree_rv id=$idName adapter=${a?.javaClass?.name} count=${a?.itemCount} " +
                            "lm=${v.layoutManager?.javaClass?.simpleName}",
                    )
                }
                if (v.javaClass.name.contains("ComposeView")) {
                    Logger.i("roam", "mine_tree_compose id=$idName vis=${v.visibility}")
                }
                if (v is android.view.ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i) ?: continue, depth + 1)
                }
            }
            walk(root, 0)
            Logger.i("roam", "mine_tree done nodes=$count")
        }.onFailure { Logger.w("roam", "mine_tree failed: ${it.javaClass.simpleName}") }
    }

    /** 惰性重放：合并同一帧内的多次布局回调，避免每帧全树遍历。 */
    private fun scheduleViewRules(root: android.view.View) {
        if (!rulePending.compareAndSet(false, true)) return
        root.post {
            rulePending.set(false)
            runCatching { applyGlobalViewRules(root) }
        }
    }

    /** 根视图级重放：在整棵树上跑 leaves+strip（与 applyRows 相同规则，但作用于 root）。 */
    private fun applyGlobalViewRules(root: android.view.View) {
        if (!MinePurifyFeature.tipsOn() && MineHideAction.selected().isEmpty() &&
            JsonHookFeature.drawerStyleValue(Prefs.string(Prefs.K_ROAM_DRAWER_STYLE)) == null
        ) return
        val gone = intArrayOf(0)
        hideGlobalLeafRows(root, gone)
        collapseGlobalSections(root, gone)
        if (gone[0] > 0) Logger.d("roam", "mine_v2 global rules gone=${gone[0]}")
    }

    private fun isMineVisible(root: android.view.View): Boolean {
        // 简单判定：树里存在「离线缓存」文字（我的页特征）
        val found = booleanArrayOf(false)
        fun walk(v: android.view.View) {
            if (found[0]) return
            if (v is android.widget.TextView && v.text?.toString() == "离线缓存") { found[0] = true; return }
            if (v is android.view.ViewGroup) for (j in 0 until v.childCount) walk(v.getChildAt(j))
        }
        walk(root)
        return found[0]
    }

    /** 全树叶子隐藏（与 applyRows.hideLeafRows 同规则，但作用于任意根）。 */
    private fun hideGlobalLeafRows(root: android.view.View, gone: IntArray) {
        val hidden = MineHideAction.selected()
        if (hidden.isEmpty()) return
        fun walk(v: android.view.View) {
            if (v.visibility == android.view.View.GONE) return
            if (v is android.view.ViewGroup) {
                val myTexts = textsOfGlobal(v)
                val hitMine = myTexts.any { it in hidden }
                var hasChildGroups = false
                for (j in 0 until v.childCount) {
                    val c = v.getChildAt(j)
                    if (c is android.view.ViewGroup && c.childCount > 0) { hasChildGroups = true; break }
                }
                // ★ 八次修正：去掉 hasChildGroups 限制 —— 宿主的宫格 cell 外面套着深层
                //   容器（TextView 与 ImageView 平级），「叶子」判定永远不成立 → 只走
                //   strip 分支 → 图标残留。现在：行内文字全部命中（或分区标题命中）→
                //   **直接 GONE 整个容器**（图标随容器消失）；有未命中文字才走 strip。
                if (hitMine && myTexts.size <= 4) {
                    // ★ 七次修正：判定「该行是否分区标题行」——行内任一文字命中隐藏集里的
                    //   **分区级**标题（如 游戏中心/我的服务/更多服务），或行文字全部命中
                    //   （纯条目行）→ 整行 GONE（图标随行消失，不再留无字空格子）。
                    //   只有「混合行且命中的都是条目级文字」才只剥离 TextView。
                    val sectionTitles = setOf("游戏中心", "我的服务", "更多服务", "创作中心", "推荐服务", "其他设置")
                    val allHit = myTexts.all { it in hidden || it.contains("发布你的第一个视频") }
                    val isSectionRow = myTexts.any { it in sectionTitles && it in hidden }
                    if (allHit || isSectionRow) {
                        v.visibility = android.view.View.GONE
                    } else {
                        for (j in 0 until v.childCount) {
                            val c = v.getChildAt(j)
                            if (c is android.widget.TextView) {
                                val t = c.text?.toString()?.trim().orEmpty()
                                val hit = t in hidden || (MinePurifyFeature.tipsOn() && t.contains("发布你的第一个视频"))
                                if (!hit) continue
                                // ★ 九次修正：命中 TextView 向上找最小 cell 容器（同时含
                                //   ImageView/ImageButton 的直接祖先），GONE 整个 cell ——
                                //   只藏文字会留下无字空图标。
                                var cell: android.view.View? = c
                                var p = c.parent as? android.view.View
                                while (p != null && p !== v) {
                                    if (p is android.view.ViewGroup) {
                                        var hasIcon = false
                                        for (k in 0 until p.childCount) {
                                            val cc = p.getChildAt(k)
                                            if (cc is android.widget.ImageView || cc is android.widget.ImageButton) { hasIcon = true; break }
                                        }
                                        if (hasIcon) { cell = p; break }
                                    }
                                    p = p.parent as? android.view.View
                                }
                                cell?.visibility = android.view.View.GONE
                            }
                        }
                        // 剥离后若容器无剩余可见文字且无子容器 → 也整行 GONE（防图标残留）
                        val remain = textsOfGlobal(v)
                        if (remain.none { it.isNotBlank() }) v.visibility = android.view.View.GONE
                    }
                    gone[0]++
                    return
                }
                for (j in 0 until v.childCount) walk(v.getChildAt(j))
            }
        }
        walk(root)
    }

    /** 全树区块收纳（与 applyRows.collapseEmptySections 同规则）。 */
    private fun collapseGlobalSections(root: android.view.View, gone: IntArray) {
        val hidden = MineHideAction.selected()
        if (hidden.isEmpty()) return
        fun walk(v: android.view.View) {
            if (v.visibility == android.view.View.GONE) return
            if (v !is android.view.ViewGroup) return
            var allHidden = true
            var anyText = false
            fun collect(c0: android.view.View) {
                if (!allHidden) return
                if (c0.visibility == android.view.View.GONE) return
                if (c0 is android.widget.TextView) {
                    val t = c0.text?.toString()?.trim().orEmpty()
                    if (t.isNotEmpty() && t.length < 50) {
                        anyText = true
                        if (t !in hidden) allHidden = false
                    }
                }
                if (c0 is android.view.ViewGroup) for (j in 0 until c0.childCount) collect(c0.getChildAt(j))
            }
            for (j in 0 until v.childCount) collect(v.getChildAt(j))
            if (anyText && allHidden) { v.visibility = android.view.View.GONE; gone[0]++; return }
            for (j in 0 until v.childCount) walk(v.getChildAt(j))
        }
        walk(root)
    }

    /** 全树浅层文字收集。 */
    private fun textsOfGlobal(v: android.view.View): List<String> {
        val out = ArrayList<String>()
        if (v is android.view.ViewGroup) {
            for (j in 0 until v.childCount) {
                val c = v.getChildAt(j)
                if (c is android.widget.TextView) c.text?.toString()?.let { if (it.length < 50) out += it }
            }
        }
        return out
    }

    private fun field(owner: Any?, name: String): Any? = runCatching {
        var c: Class<*>? = owner?.javaClass
        while (c != null) {
            val f = c.getDeclaredField(name).apply { isAccessible = true }
            return f.get(owner)
        }
        null
    }.getOrNull()

    private fun setField(owner: Any?, name: String, value: Any?) {
        runCatching {
            var c: Class<*>? = owner?.javaClass
            while (c != null) {
                val f = c.getDeclaredField(name).apply { isAccessible = true }
                f.set(owner, value)
                return@runCatching
            }
        }
    }
}
