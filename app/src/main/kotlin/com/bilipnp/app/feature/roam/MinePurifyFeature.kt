package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.adblock.JsonHookFeature
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「我的」页三件净化 —— 净化红点 / 移除我的大会员横幅 / 屏蔽活动条（site 139）。
 *
 * ## 为什么要单开一个 feature（而不是继续挂在 fastjson 面上）
 *
 * 7.4.0 的「我的」页**不是 fastjson 解析**：`tv.danmaku.bili.ui.main2.api.AccountMine` 是
 * 用 **prostschema 生成**的数据类，而不是 `JSON.parseObject(String)` 这条入口；它甚至有
 * `toJsonObject()`（方向相反）。所以 [com.bilipnp.app.feature.adblock.JsonHookFeature]
 * 里那三条 `AccountMine` 分支在本宿主上**一次都不会触发** —— 菜单里三个开关能点、屏幕上没反应。
 *
 * 这里改成**渲染点兜底**（与 [MineStyleFeature] / [MineEntryFeature] 同一套锚点，7.4.0 实测在位）：
 * ```
 * tv.danmaku.bili.ui.main2.mine.holder.b#M0(List<Item>, MenuGroup)          ← 每个 section 一次
 * tv.danmaku.bili.ui.main2.mine.{f,d,c}#d2(MenuGroup.Item, MenuGroup)       ← 每次绑定
 * ```
 * 两条钩子都只**原地改字段**、绝不增删列表（红点 = int 清零；横幅/活动条 = 置 null），
 * 所以不可能把页面弄成空白；任何一步反射失败就放过（宁漏勿误杀）。
 *
 * ## 三个键的上游语义（BiliRoamingX，逐字）
 *
 * | 键 | 上游 | 语义 |
 * | --- | --- | --- |
 * | `adblock.purify_reddot` | `purify_drawer_reddot` | `itemList[].redDot` 等 int 载体清零 |
 * | `adblock.rm_my_vip_banner` | `remove_vip_section` | `AccountMine.vipSectionRight = null` |
 * | `roam.block_tips` | `block_tips` | `AccountMine.liveTip = null; gameTips = null` |
 *
 * ## 7.4.0 字段表实测（classes9.dex，2026-10-21）
 *
 * `MenuGroup$Item`：`redDot` / `localRedDot` / `globalRedDot`（三个 int 载体）、
 * `dismissRedDotOnClicked` / `redDotRorNew`（两个布尔）。
 * `AccountMine`：`liveTip`（**单个对象**，不是列表）、`gameTips`（List）、
 * `vipSectionRight`、`vipSectionV2`（两个横幅载体，`VipSectionV2` 内部持有 `this$0` 指回 AccountMine）。
 * `MenuGroup`：`button`（`MineButton`，带 `text`/`icon`/`jumpUrl`）、`tipTitle`/`tipIcon`、
 * `moduleMngInfo`（`titleColor`/`backgroundColor`/`subtitle`…）、`itemList`、`style`、`moduleType`。
 */
internal object MinePurifyFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 139
    internal const val SIG = "roam.mine_purify(净化红点/大会员横幅/活动条)"

    /** 分区适配器（7.4.0：`holder/b`；`M0(List, MenuGroup)` 每个 section 调一次）。 */
    private const val HOLDER_B = "tv.danmaku.bili.ui.main2.mine.holder.b"

    /** 三种行 holder（宫格 `f` / 行式 `c` / `d`）—— 绑定方法都是 `d2(Item, MenuGroup)`。 */
    private val HOLDER_ROW_CLASSES = listOf(
        "tv.danmaku.bili.ui.main2.mine.holder.f",
        "tv.danmaku.bili.ui.main2.mine.holder.d",
        "tv.danmaku.bili.ui.main2.mine.holder.c",
    )

    /** 红点的 int 载体（`MenuGroup$Item` 字段表实测：三个都在）。 */
    internal val REDDOT_INT_FIELDS = listOf("redDot", "localRedDot", "globalRedDot")

    /** `MenuGroup$Item` 的两个布尔开关（清红点顺手处理，避免点完又冒出来）。 */
    internal const val ITEM_DISMISS_FIELD = "dismissRedDotOnClicked"
    internal const val ITEM_REDDOT_NEW_FIELD = "redDotRorNew"

    /** 活动条的两个载体（`AccountMine` 字段表实测：`liveTip` 单对象、`gameTips` List）。 */
    internal val TIP_FIELDS = listOf("liveTip", "gameTips")

    /** 大会员横幅载体（7.4.0 字段表实测：两代字段都在）。 */
    internal const val VIP_BANNER_FIELD = "vipSectionRight"
    internal const val VIP_BANNER_FIELD_V2 = "vipSectionV2"
    internal val VIP_BANNER_FIELDS = listOf(VIP_BANNER_FIELD, VIP_BANNER_FIELD_V2)

    /**
     * 分区级的「活动条」载体（`MenuGroup` 字段表实测）：
     * `button`（分区右上角那个活动按钮）、`tipTitle`/`tipIcon`（分区头的提示条）。
     *
     * 上游 `block_tips` 只清 `AccountMine.liveTip/gameTips`；7.4.0 的分区提示条是**另一处**
     * 承载同一个活动文案的地方，两处一起清才是用户看到的「活动条没了」。
     * 分区 `button` 只在**开关打开时**置空 —— 关着时一个字节都不动（BLOCKER-3）。
     */
    internal val SECTION_TIP_FIELDS = listOf("button", "tipTitle", "tipIcon")

    /** 三个开关的当前生效值（每次钩子触发都重读 —— 改完开关不必重启宿主）。 */
    internal fun redDotOn(): Boolean = Prefs.bool(Prefs.K_ADBLOCK_PURIFY_REDDOT, false)

    internal fun vipBannerOn(): Boolean = Prefs.bool(Prefs.K_ADBLOCK_RM_MY_VIP_BANNER, false)

    internal fun tipsOn(): Boolean = Prefs.bool(Prefs.K_ROAM_BLOCK_TIPS, false)

    internal fun enabled(): Boolean = redDotOn() || vipBannerOn() || tipsOn()

    private val installed = AtomicBoolean(false)
    private val firstRedDot = AtomicBoolean(false)
    private val firstSectionTop = AtomicBoolean(false)
    private val dumpMine = AtomicBoolean(false)
    private val redDotCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val hideCount = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * 最近一次「标题未被隐藏」的分区适配器（`holder/b`）。
     *
     * 分区按顺序渲染：标题被隐藏的分区把条目并入**上一个标题可见**分区的网格，
     * 于是它的条目会紧接着上一个分区的末尾继续排 —— 正好补上前一行剩下的空位
     * （2026-10-22 用户：「隐藏后留出的空位，后面的要能补上空位」）。
     */
    private val lastVisibleAdapter = java.util.concurrent.atomic.AtomicReference<Any?>(null)

    /**
     * 当前「标题可见」的那个分区网格的数据列表（`holder/b` 的字段 `b`）。
     *
     * ★ 2026-10-29：「更多服务」被合并进上一个网格后，它自己的 `itemList` 和 `M0` 入参都是空的 ——
     * 入口插进去等于插进空气。真正在屏幕上渲染的是**这个**列表，所以入口要补到这里。
     *
     * @return null = 还没绑定过任何可见分区
     */
    internal fun currentGridItems(): MutableList<Any?>? {
        val adapter = lastVisibleAdapter.get() ?: return null
        @Suppress("UNCHECKED_CAST")
        return CompatReflect.getField(adapter, "b") as? MutableList<Any?>
    }

    /** 本轮渲染里已经并入上一网格的分区（identity）→ 该分区整块 GONE。 */
    private val mergedSections: MutableSet<Any> =
        java.util.Collections.synchronizedSet(
            java.util.Collections.newSetFromMap(java.util.WeakHashMap()),
        )

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val adapter = hookSectionAdapter(xp, cl)
        val rows = hookRowBind(xp, cl)
        // ★ 大会员横幅：照抄老漫游（C0161h6 case 24 + Fe case 19）—— 钩
        //   HomeUserCenterFragment#onViewCreated，把 MineVipModuleManager（7.4.0 实测类名
        //   MineVipEntranceView，字段 P）设成 GONE。数据层 vipSectionRight=null 压不住它：
        //   2026-10-21 真机取证，置 null 后横幅粉色块（y=900-1080）一个像素都没变。
        val fragment = hookVipBannerView(xp, cl)
        val sectionBind = hookSectionBind(xp, cl)
        // ★ 2026-11-09 补接：`AccountMineHooks.install` 此前**没有任何调用点** ——
        //   「AccountMine 构造之后登记净化时机」这条线一直是断的（site140 从来没装上）。
        //   它自己负责登记 site140 的装钩结论，所以这里只发起调用，失败只记一行。
        runCatching { AccountMineHooks.install(xp, cl) }
            .onFailure {
                Logger.w("roam", "mine_purify AccountMine bean hook failed: ${it.javaClass.simpleName}")
            }
        MineV2Compat.install(xp, cl)
        MineV2Purify.install(xp, cl)
        HookRegistry.register(
            F, SITE, SIG,
            resolved = adapter || rows > 0,
            armed = adapter || rows > 0,
            reason = if (adapter || rows > 0) {
                "mine purify wired: reddot(int x3) / vip banner(GONE via onViewCreated=$fragment) / " +
                    "tips(null) / hide(items+section=$sectionBind) — adapter=$adapter rows=$rows"
            } else {
                "mine holder hooks unavailable (holder/b#M0, holder/*#d2)"
            },
        )
        Logger.i(
            "roam",
            "mine_purify armed adapter=$adapter rows=$rows vipBannerView=$fragment sectionBind=$sectionBind " +
                "reddot=${redDotOn()} vip=${vipBannerOn()} tips=${tipsOn()}",
        )
    }

    /**
     * 「我的」页大会员横幅隐藏（老漫游同款钩点，7.4.0 实测类名）：
     *
     * 老漫游：`hook HomeUserCenterFragment#onViewCreated` → 在 Fragment 字段里找类型名含
     * `MineVipModuleManager` 的字段 → 调它的单 boolean 方法(true)。
     * 7.4.0 的对应物（classes9 字段表实测）：`HomeUserCenterFragment.P : MineVipEntranceView`。
     *
     * 实现：onViewCreated after → 沿字段表找 `MineVipEntranceView` 类型字段 → `setVisibility(GONE)`。
     * 横幅 View 可能是延迟绑定的，所以同时钩 `MineVipEntranceView#setVipSectionV2UI(..)`
     * （它一被调就说明横幅要显示了）→ after 直接把自己 GONE，两道一起封死。
     */
    private fun hookVipBannerView(xp: XposedInterface, cl: ClassLoader): Boolean {
        var ok = false
        // ★ 9.21：旧的 MineVipEntranceView 整类消失，改由 `MineVipModuleManager`
        //   （modularvip 包）驱动；字段 a 是 `e2i` 视图持有者，getRoot() 就是横幅根视图。
        val managerCls = runCatching {
            Class.forName("tv.danmaku.bili.ui.main2.mine.modularvip.MineVipModuleManager", false, cl)
        }.getOrNull()
        if (managerCls != null) {
            val update = managerCls.declaredMethods.firstOrNull {
                it.name == "e" && it.parameterCount == 2 &&
                    it.parameterTypes[0].name.endsWith("AccountMine")
            }
            if (update != null) {
                update.isAccessible = true
                runCatching {
                    xp.hook(update)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, "$SIG/vip manager update"))
                        .intercept { chain ->
                            if (vipBannerOn()) {
                                runCatching { hideVipManagerRoot(chain.thisObject) }
                                return@intercept null
                            }
                            chain.proceed()
                        }
                    ok = true
                    Logger.i("roam", "mine_purify vip manager hooked (9.21)")
                }.onFailure {
                    Logger.w("roam", "mine_purify vip manager hook failed: ${it.javaClass.simpleName}")
                }
            }
        }
        val fragmentCls = runCatching {
            Class.forName("tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment", false, cl)
        }.getOrNull()
        val entranceCls = runCatching {
            Class.forName("tv.danmaku.bili.ui.main2.mine.widgets.MineVipEntranceView", false, cl)
        }.getOrNull()
        if (fragmentCls != null && entranceCls != null) {
            val m = fragmentCls.declaredMethods.firstOrNull {
                it.name == "onViewCreated" && it.parameterCount == 2
            }
            if (m != null) {
                m.isAccessible = true
                val hooked = runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, "$SIG/vip onViewCreated"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching { hideVipEntrance(chain.thisObject, entranceCls) }
                            r
                        }
                    true
                }.getOrElse { false }
                if (hooked) ok = true
            }
        }
        if (entranceCls != null) {
            val m = entranceCls.declaredMethods.firstOrNull { it.name == "setVipSectionV2UI" }
            if (m != null) {
                m.isAccessible = true
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(F, SITE, "$SIG/vip setVipSectionV2UI"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val self = chain.thisObject as? android.view.View
                                if (self != null && vipBannerOn()) {
                                    self.visibility = android.view.View.GONE
                                }
                                // ★ 渲染点兜底：MineVipEntranceView.y 持有 AccountMine。
                                //   2026-10-21 真机取证：冷启动后「我的」页数据走磁盘缓存、
                                //   **不走 fastjson parse** ⇒ 数据面（dispatch）的 garbEntrance/
                                //   showVideoup 清理不触发、活动条照样显示。这里每次横幅绑定
                                //   都把 AccountMine 再净一遍，缓存路径也覆盖。
                                val mineRef = CompatReflect.getField(chain.thisObject, "y")
                                if (mineRef != null) purifyAccountMine(mineRef)
                            }
                            r
                        }
                    ok = true
                }
            }
        }
        return ok
    }

    /** 9.21：MineVipModuleManager.a (e2i) -> getRoot() -> GONE。 */
    private fun hideVipManagerRoot(manager: Any?) {
        if (manager == null || !vipBannerOn()) return
        val holder = CompatReflect.getField(manager, "a") ?: return
        val root = runCatching {
            holder.javaClass.getMethod("getRoot").invoke(holder) as? android.view.View
        }.getOrNull() ?: return
        if (root.visibility != android.view.View.GONE) {
            root.visibility = android.view.View.GONE
            Logger.i("roam", "mine_purify vip manager root GONE")
        }
    }

    /** onViewCreated after：把 Fragment 上所有 `MineVipEntranceView` 类型字段 GONE。 */
    private fun hideVipEntrance(fragment: Any?, entranceCls: Class<*>) {
        if (fragment == null || !vipBannerOn()) return
        var hidden = 0
        for (f in fragment.javaClass.declaredFields) {
            if (!entranceCls.isAssignableFrom(f.type)) continue
            runCatching {
                f.isAccessible = true
                val v = f.get(fragment) as? android.view.View ?: return@runCatching
                v.visibility = android.view.View.GONE
                hidden++
            }
        }
        if (hidden > 0) Logger.i("roam", "mine_purify vip entrance GONE x$hidden (onViewCreated)")
    }

    // ---- 分区适配器（MenuGroup 级：分区活动条 + Item 红点） ----------------------

    /**
     * `holder/b#M0(List<MenuGroup.Item>, MenuGroup)`：每个 section 调用一次。
     *
     * 入参里同时有机会拿到**两样东西**：Item 清单（红点）与它所属的 `MenuGroup`
     * （分区活动条 `button`/`tipTitle`）。两者都在 proceed **之前**改，宿主渲染时读到的就是净化后的值。
     *
     * ★ 不假设形参的确切泛型：`it.parameterCount == 2 && List.isAssignableFrom(pt[0])` 定位，
     * 改动只走「按字段名反射」，列表结构一个字节都不动。
     */
    private fun hookSectionAdapter(xp: XposedInterface, cl: ClassLoader): Boolean {
        // ★ 2026-12-13 真机取证（SM-S9180 / 9.21.0）：`tv/danmaku/bili/ui/main2/mine/` 下
        //   **没有 holder 子包** —— 用 dexdump 扫 9.21 的 classes9.dex 实测，该包只有
        //   `a`..`h` / `fansachievement/*` / `HomeUserCenterFragment*` 等。
        //   我的页在 9.21 已迁 Compose（`MineV2Compat` / `MineChrome921` 接管），
        //   这条 adapter 锚点只在 7.4.0 / 9.20 成立。
        //   ⇒ 类不存在时按「锚点不适用」记 i 级，不要让它冒到下面的 getOrElse 报 W 级
        //   「adapter hook failed」——那条日志会把「版本不适用」误报成「装钩失败」。
        val cls = runCatching { Class.forName(HOLDER_B, false, cl) }.getOrNull()
        if (cls == null) {
            Logger.i("roam", "mine_purify adapter: $HOLDER_B 不存在（9.21 走 Compose 路径，锚点不适用）")
            return false
        }
        return runCatching {
            val m = cls.declaredMethods.firstOrNull {
                it.parameterCount == 2 &&
                    java.util.List::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, "$SIG/adapter"))
            .intercept { chain ->
                runCatching {
                    if (redDotOn()) {
                        @Suppress("UNCHECKED_CAST")
                        (chain.getArg(0) as? List<Any?>)?.let { clearRedDots(it) }
                    }
                    if (tipsOn()) purifySection(chain.getArg(1))
                }
                // ★ 2026-10-21「需要隐藏的项目」的渲染点兜底（数据面见 JsonHookFeature.applyMineHide）：
                //   用户勾选保存后当前页不重新解析 AccountMine ⇒ 数据面改不到已经在屏上的列表；
                //   冷启动走缓存同样不经过 fastjson。这里每次绑定按标题过滤。
                //
                // ★★ 绝不能就地改这个 list：`holder/b#M0` 的形参就是 AccountMine 里分区的
                //   `itemList` 本体（adapter 只是 `this.b.addAll(list)` 拷一份）。就地 `remove`
                //   等于把数据本体删掉 —— 用户取消勾选后再也恢复不了（2026-10-21 真机：
                //   「勾选后重启，之前勾选的项目都不见了，想取消还取消不了」）。
                //   因此这里**传一份过滤后的新列表**给 proceed，原数据一个元素都不动。
                val original = chain.getArg(0) as? List<Any?>
                val section = chain.getArg(1)
                // ★ 2026-10-29：把分区标题 + 条目标题补录进「需要隐藏的项目」候选快照。
                //   候选原来只有 fastjson 解析 AccountMine 一个来源，而冷启动走宿主缓存
                //   不经过 fastjson ⇒ 用户看到「条目不全」。M0 是两条装配路径的汇合处。
                runCatching {
                    com.bilipnp.app.feature.adblock.JsonHookFeature.observeMineEntries(
                        titleOf(section),
                        original.orEmpty().map { titleOf(it) },
                    )
                }.onFailure { Logger.d("roam", "mine observe failed: ${it.javaClass.simpleName}") }
                // ★★ 2026-10-22 真机：「启动后进我的页，模块入口和设置项不见」。日志：
                //   `mine_hide: 1 items merged into previous grid [我的服务]`
                //   → `mine_entry M0 section=[我的服务] items=0`
                //   即：合并把「更多服务」整块的条目搬进了上一个网格，之后 `M0` 拿到空表，
                //   入口（以及宿主自己的「设置」）**没有对象可插** ⇒ 首屏缺失。
                //
                //   正确顺序：**先插入口（在原始列表上），再按隐藏配置过滤，最后再合并**。
                //   这样入口会跟着那条搬家的列表一起进到上一个网格，永远不会因为"列表已空"而丢掉。
                if (section != null && titleOf(section) == JsonHookFeature.MORE_SERVICES_TITLE) {
                    @Suppress("UNCHECKED_CAST")
                    (chain.getArg(0) as? MutableList<Any?>)?.let {
                        // 入口不在隐藏清单里，插在原始列表上最安全（后续过滤不会删它）。
                        MineEntryFeature.injectIntoForPurify(it)
                    }
                }
                // ★ 2026-12-04 修：这两个调用原来**裸在 intercept 里**，而 intercept 落在
                //   `holder/b#M0` 上 —— 任何反射/宿主对象异常都会让下面的 `chain.proceed()`
                //   根本不执行，宿主拿不到列表，**整个分区渲染成空壳**（不是"过滤没生效"，
                //   是"什么都没有"）。现在各自兜住：失败就当作"不过滤 / 不合并"，
                //   proceed 一定会跑到。
                val filtered = runCatching {
                    filterMineItems(original, section, Prefs.string(Prefs.K_ROAM_MINE_HIDE))
                }.getOrElse {
                    Logger.w("roam", "mine_purify filter failed: ${it.javaClass.simpleName}")
                    null
                }
                // ★ 2026-10-22 用户：分区标题隐藏后，**后面的分区要能补上前一个网格的空位**
                //   （「隐藏后留出的空位，后面的要能补上空位」）。做法：标题被隐藏的分区不自己
                //   起一格，把它的条目**追加进上一个「标题可见」分区的网格**，自己整块 GONE
                //   （见 [mergeIntoPreviousGrid] / [applySectionVisibility]）。
                val merged = runCatching {
                    mergeIntoPreviousGrid(chain.thisObject, section, filtered ?: original)
                }.getOrElse {
                    Logger.w("roam", "mine_purify merge failed: ${it.javaClass.simpleName}")
                    false
                }
                if (section != null) {
                    if (merged) mergedSections.add(section) else mergedSections.remove(section)
                }
                // ★ 2026-10-29 用户：「入口有时没有有时有，切换页面才出现」。
                //   根因：「更多服务」标题被隐藏时，它整块被合并进上一个网格 ——
                //   我们插进它自己 itemList 的那一条跟着这条"空壳"一起不见了。
                //   所以在**合并完成之后**，把入口补到真正渲染的那个网格列表里。
                if (section != null && titleOf(section) == JsonHookFeature.MORE_SERVICES_TITLE) {
                    runCatching { ensureEntryInVisibleGrid(chain.thisObject) }
                        .onFailure { Logger.d("roam", "ensure entry failed: ${it.javaClass.simpleName}") }
                }
                val result = if (merged) emptyList<Any?>() else filtered
                if (result != null) {
                    chain.proceed(arrayOf(result, section))
                } else {
                    chain.proceed()
                }
            }
            true
        }.getOrElse {
            Logger.w("roam", "mine_purify adapter hook failed: ${it.javaClass.simpleName}: ${it.message}")
            false
        }
    }

    /**
     * 把「哔哩NP」入口补进**真正渲染的那个网格列表**（见 [currentGridItems]）。
     *
     * 幂等：列表里已有就不动。追加后 `notifyDataSetChanged` 投到主线程下一帧
     * （此刻 RecyclerView 可能正在 layout，同步 notify 会抛 IllegalStateException）。
     */
    private fun ensureEntryInVisibleGrid(adapter: Any?) {
        // 2026-11-11：`currentGridItems()` 依赖 lastVisibleAdapter —— 首帧可能还没记录过，
        // 这时退回这个适配器自己的 `b`，否则「入口不出现、切页才出现」。
        @Suppress("UNCHECKED_CAST")
        val list = currentGridItems()
            ?: (adapter?.let { CompatReflect.getField(it, "b") as? MutableList<Any?> })
            ?: return
        MineEntryFeature.reinjectInto(list)
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { CompatReflect.callMethod(adapter, "notifyDataSetChanged") }
            }
        }
    }

    /**
     * 「需要隐藏的项目」过滤（纯逻辑，单测守护）：按标题把条目从这个分区的**视图列表**里去掉。
     *
     * 与数据面 `JsonHookFeature.applyMineHide` **同一套值域**（标题集，[JsonHookFeature.parseHiddenTitles]），
     * 两者幂等叠加：数据面已经删掉的，这里自然找不到。
     *
     * 分区标题命中 = 整块隐藏（返回空列表；调用方还会把该分区的标题/提示/按钮一并清掉，
     * 否则屏幕上只剩一个光秃秃的分区标题 —— 2026-10-21 用户：「我的服务和更多服务隐藏不了」）。
     *
     * ★ 受保护条目永不移除：`设置`（宿主设置入口，上游 `JSONPatch.customizeMine` 同样显式
     *   `!"设置".equals(itemTitle)` 保它）与本模块入口 `哔哩NP`（用户：「模块入口都没选项怎么也被隐藏」）。
     *
     * @return 过滤后的新列表；null = 没配隐藏或一条没命中（调用方原样 proceed，零开销）
     */
    internal fun filterMineItems(
        items: List<Any?>?,
        section: Any?,
        raw: String?,
    ): List<Any?>? {
        val hidden = JsonHookFeature.parseHiddenTitles(raw)
        if (hidden.isEmpty() || items == null) return null
        // ★ 分区标题命中时**不再清空条目**：标题由 [applySectionHeaderVisibility] 单独隐藏，
        //   条目照常渲染 —— 这样「更多服务」里的「设置」/「哔哩NP」不会跟着没
        //   （2026-10-21 用户：「更多服务没隐藏」「设置没勾选怎么被隐藏」）。
        val kept = items.filterNot { it != null && shouldHideItem(titleOf(it), hidden) }
        val removed = items.size - kept.size
        if (removed <= 0) return null
        val n = hideCount.addAndGet(removed)
        Logger.i("roam", "mine_hide applied at bind: -$removed (total $n)")
        return kept
    }

    /**
     * 把「标题被隐藏」的分区条目**追加进上一个标题可见分区的网格**（补空位）。
     *
     * ★ 2026-10-22 用户口径（逐字）：
     * > 当我的服务和更多服务没隐藏时，我的服务里有空位，更多服务里的图标也不去补；
     * > 只有我的服务和更多服务隐藏了，我的服务里有空位，更多服务里的图标就要补上去，
     * > 我的服务上面离线缓存那一排也一样。
     *
     * 即：**分区标题没隐藏 = 各自独立成格，谁也不补谁的**；**标题隐藏了 = 并进上一个网格补齐**。
     * 实现上直接改上一个适配器的数据列表（`holder/b` 的字段 `b`）再 `notifyDataSetChanged`，
     * 追加的条目自然从上一个网格的末尾继续排 —— 4 列宫格下正好落在空位上。
     *
     * 只追加、不删除，且用「列表里是否已有该项」做幂等守卫（同一轮渲染重复调用不会翻倍）。
     * 条目**原数据不动**：源分区的 `itemList` 一个元素都不改，取消勾选即恢复。
     *
     * @return true = 已并入上一个网格（调用方应让本分区渲染空列表并整块 GONE）
     */
    internal fun mergeIntoPreviousGrid(adapter: Any?, section: Any?, items: List<Any?>?): Boolean {
        if (adapter == null || section == null || items.isNullOrEmpty()) return false
        val hidden = hiddenTitles()
        if (hidden.isEmpty()) return false
        // 标题没被隐藏 → 它是新网格的起点，记下拉供后面的分区并入。
        if (!JsonHookFeature.shouldHideByTitle(titleOf(section), hidden)) {
            lastVisibleAdapter.set(adapter)
            return false
        }
        val prev = lastVisibleAdapter.get() ?: return false
        if (prev === adapter) return false
        val prevList = CompatReflect.getField(prev, "b") as? MutableList<Any?> ?: return false
        // 幂等守卫：同一轮里重复调用（同一个分区再次 M0）不重复追加。
        if (prevList.contains(items[0])) return true
        if (!runCatching { prevList.addAll(items) }.isSuccess) return false
        CompatReflect.callMethod(prev, "notifyDataSetChanged")
        Logger.i(
            "roam",
            "mine_hide: ${items.size} items merged into previous grid [${titleOf(section)}]",
        )
        return true
    }

    /** 受保护条目标题：宿主设置入口 + 本模块入口，任何情况下都不隐藏。 */
    internal val PROTECTED_TITLES = setOf("设置", "哔哩NP")

    /** 单条目是否该隐藏：命中隐藏集 + 不在受保护名单里。 */
    internal fun shouldHideItem(title: String?, hidden: Set<String>): Boolean =
        title != null && title in hidden && title !in PROTECTED_TITLES

    /**
     * 分区标题是否该隐藏（纯逻辑，单测守护）。
     *
     * 2026-10-21 用户三次反馈的最终口径：**只按标题命中判定**。
     * 不再看「分区里有没有受保护条目」—— 那条规则会让「更多服务」永远藏不掉
     * （它里面有 `哔哩NP`），而用户要的是「分区标题消失、入口留下」。
     * 实现上标题藏在 [applySectionHeaderVisibility]（只 GONE holder 的 `b`），
     * 条目照常渲染，所以受保护条目不会丢。
     */
    internal fun shouldHideSectionTitle(section: Any?, hidden: Set<String>): Boolean =
        hidden.isNotEmpty() && JsonHookFeature.shouldHideByTitle(titleOf(section), hidden)

    /** 分区标题隐藏的配置源（与数据面同一键）。 */
    internal fun hiddenTitles(): Set<String> =
        JsonHookFeature.parseHiddenTitles(Prefs.string(Prefs.K_ROAM_MINE_HIDE))


    /**
     * 分区绑定钩（`holder/t#k2(MenuGroup)`）：分区标题按隐藏配置隐藏，条目列表保留。
     *
     * ★ 2026-10-21 用户三次反馈的最终形态：
     *   1. 第一版只清空条目 → 屏幕上留下一个光秃秃的分区标题（「我的服务和更多服务隐藏不了」）；
     *   2. 第二版整块 GONE → 连 `设置` / `哔哩NP` 一起没了（「设置没勾选怎么被隐藏？模块入口都没选项
     *      怎么也被隐藏？」），于是加了「含受保护条目就不许整块隐藏」，结果「更多服务」永远藏不掉；
     *   3. 现在：**分区标题（holder 字段 `b`）按配置 GONE，条目列表（字段 `i`）照常渲染** ——
     *      标题没了，`设置` / `哔哩NP` 这两条还在，用户既看不到分区标题、又不会丢掉入口。
     *
     * `t` 的字段（classes9 反编译 `jd-t.java` 实测）：
     * `b` = 分区头容器（`View`，`k2` 里按 `title` 空不空 setVisibility）、
     * `c` = 分区标题文字（`MineNightTextView`）、`e` = 右侧按钮容器、`i` = 条目 `RecyclerView`。
     * 只动 `b`，不碰 `i`。
     */
    private fun hookSectionBind(xp: XposedInterface, cl: ClassLoader): Boolean {
        // 2026-12-13：与 [hookSectionAdapter] 同因 —— `main2.mine.holder.t` 在 9.21 里也不存在
        // （该包整体没有 holder 子包，dexdump 实证）。类缺失按「锚点不适用」记 i 级。
        val cls = runCatching { Class.forName("tv.danmaku.bili.ui.main2.mine.holder.t", false, cl) }
            .getOrNull()
        if (cls == null) {
            Logger.i("roam", "mine_purify section bind: mine.holder.t 不存在（9.21 不适用）")
            return false
        }
        return runCatching {
            val m = cls.declaredMethods.firstOrNull {
                it.name == "k2" && it.parameterCount == 1 &&
                    it.parameterTypes[0].name.endsWith("MenuGroup")
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, "$SIG/section bind"))
            .intercept { chain ->
                // ★ 必须先改再 proceed：`k2` 内部会按 `title` 是否为空给 `b` 设 0/8，
                //   写在之后会被它覆盖（红点第一版踩过同样的坑）。
                runCatching { applySectionVisibility(chain.thisObject, chain.getArg(0)) }
                val r = chain.proceed()
                // proceed 之后补一次：`k2` 里 `this.b.setVisibility(0)` 会盖掉我们的 GONE。
                // 同时这一步才是**权威判断** —— 「是否并入上一网格」是 `k2` 内部调 `M0` 时
                // 才定下来的（我们的 `M0` 钩子在那时写入 [mergedSections]）。
                runCatching { applySectionVisibility(chain.thisObject, chain.getArg(0)) }
                r
            }
            true
        }.getOrElse {
            Logger.w("roam", "mine_purify section bind hook failed: ${it.javaClass.simpleName}")
            false
        }
    }

    /**
     * 分区显示状态（在分区绑定时调用，`proceed` 前后各一次）。
     *
     * 两种隐藏，两种处理：
     * 1. **条目已并入上一网格**（[mergedSections] 命中）→ 整块 `itemView` GONE：
     *    条目已经搬到上一个分区里去了，这块留着只会是一段空白（2026-10-22 用户要的「补空位」）；
     * 2. **只隐藏标题**（条目还在本分区）→ 只 GONE 标题容器 `b`，条目照常渲染
     *    （保证 `设置`/`哔哩NP` 不会跟着没）。
     *
     * 两种情况都要**双向设置**：RecyclerView 会复用 holder，只设 GONE 不设 VISIBLE 会串味。
     */
    internal fun applySectionVisibility(holder: Any?, section: Any?) {
        if (holder == null || section == null) return
        val view = CompatReflect.getField(holder, "itemView") as? android.view.View
        if (mergedSections.contains(section)) {
            if (view != null && view.visibility != android.view.View.GONE) {
                view.visibility = android.view.View.GONE
                Logger.i("roam", "mine_hide section merged+GONE: [${titleOf(section)}]")
            }
            return
        }
        if (view != null && view.visibility != android.view.View.VISIBLE) {
            view.visibility = android.view.View.VISIBLE
        }
        applySectionHeaderVisibility(holder, section)
    }

    /**
     * 把该分区的**标题容器**按配置隐藏（条目列表不动）。
     *
     * 需要 `proceed` 之后再补一次：`k2` 里 `this.b.setVisibility(0)` 会覆盖我们的 GONE，
     * 所以调用方在 proceed 前后各调一次（幂等，代价是一次字段读）。
     */
    internal fun applySectionHeaderVisibility(holder: Any?, section: Any?) {
        if (holder == null || section == null) return
        val hidden = JsonHookFeature.parseHiddenTitles(Prefs.string(Prefs.K_ROAM_MINE_HIDE))
        if (hidden.isEmpty()) return
        if (!JsonHookFeature.shouldHideByTitle(titleOf(section), hidden)) return
        val header = CompatReflect.getField(holder, "b") as? android.view.View ?: return
        if (header.visibility != android.view.View.GONE) {
            header.visibility = android.view.View.GONE
            Logger.i("roam", "mine_hide section header GONE: [${titleOf(section)}]")
        }
    }

    /** 取 bean 的 `title` 字段（宿主 `MenuGroup` / `MenuGroup$Item` 都是 public）。 */
    private fun titleOf(obj: Any?): String? =
        (CompatReflect.getField(obj, "title") as? String)?.takeIf { it.isNotEmpty() }

    // ---- 行绑定（每次绑定兜一次） ---------------------------------------------

    private fun hookRowBind(xp: XposedInterface, cl: ClassLoader): Int {
        var armed = 0
        for (name in HOLDER_ROW_CLASSES) {
            val cls = runCatching { Class.forName(name, false, cl) }.getOrNull() ?: continue
            val m = cls.declaredMethods.firstOrNull {
                it.name == "d2" && it.parameterCount == 2 &&
                    it.parameterTypes[0].name.endsWith("MenuGroup\$Item")
            } ?: continue
            m.isAccessible = true
            runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG/bind:${cls.simpleName}"))
                    .intercept { chain ->
                        // ★ 段级 try：反射在**方法进入前**失败（字段持有者类型漂移等）时本段整个跳过，
                        //   不影响这次调用的返回值、更不影响宿主后续流程。
                        runCatching {
                            if (redDotOn()) clearRedDot(chain.getArg(0))
                            if (tipsOn()) purifySection(chain.getArg(1))
                        }
                        chain.proceed()
                    }
                armed++
            }.onFailure {
                Logger.w("roam", "mine_purify bind hook failed (${cls.simpleName}): ${it.javaClass.simpleName}")
            }
        }
        return armed
    }

    // ---- 字段操作 --------------------------------------------------------------

    /** 把一批 `MenuGroup$Item` 的红点清零（数据层）。 */
    internal fun clearRedDots(items: List<Any?>): Int {
        var n = 0
        for (item in items) if (item != null && clearRedDot(item)) n++
        return n
    }

    /**
     * 单个 Item 的清零：三个 int 载体 + 两个布尔开关。
     *
     * 返回 true = 至少改了一个字段（供日志/单测判断"到底动没动"）。
     */
    internal fun clearRedDot(item: Any?): Boolean {
        if (item == null) return false
        var touched = false
        for (f in REDDOT_INT_FIELDS) {
            if (CompatReflect.setIntField(item, f, 0)) touched = true
        }
        if (CompatReflect.setBooleanField(item, ITEM_DISMISS_FIELD, true)) touched = true
        if (CompatReflect.setBooleanField(item, ITEM_REDDOT_NEW_FIELD, false)) touched = true
        if (touched && firstRedDot.compareAndSet(false, true)) {
            Logger.i("roam", "mine_purify reddot cleared on ${item.javaClass.simpleName}")
        }
        if (touched) {
            val n = redDotCount.incrementAndGet()
            if (n % 50 == 1) Logger.i("roam", "mine_purify reddot items cleared=$n")
        }
        return touched
    }

    /**
     * 分区级活动条净化（`MenuGroup`）：`button` 置 null、`tipTitle`/`tipIcon` 置空。
     *
     * 只在 [tipsOn] 时由调用方调用；字段不存在（别的版本/别的分区形态）= 跳过。
     * 返回改动字段数。
     */
    internal fun purifySection(section: Any?): Int {
        if (section == null) return 0
        var n = 0
        if (CompatReflect.getField(section, "button") != null &&
            CompatReflect.setField(section, "button", null)
        ) n++
        if (CompatReflect.setField(section, "tipTitle", "")) n++
        if (CompatReflect.setField(section, "tipIcon", "")) n++
        if (n > 0 && firstSectionTop.compareAndSet(false, true)) {
            Logger.i("roam", "mine_purify section tip cleared fields=$n on ${section.javaClass.simpleName}")
        }
        return n
    }

    /**
     * `AccountMine` 字段本体的净化（数据层；被 [AccountMineHooks] 与单测调用）。
     *
     * - [VIP_BANNER_FIELDS] → null（移除我的大会员横幅）
     * - [TIP_FIELDS] → null（屏蔽活动条：直播提示 / 游戏活动条）
     *
     * 返回实际改动的字段数。
     */
    /** 一次性字段取证（由 JsonHookFeature 的 ACCOUNT_MINE 分支调用）。 */
    internal fun dumpAccountMine(mine: Any?) {
        if (mine == null || !dumpMine.compareAndSet(false, true)) return
        runCatching {
            val sb = StringBuilder("mine_purify AccountMine fields:")
            for (f in mine.javaClass.fields) {
                val v = runCatching { f.get(mine) }.getOrNull() ?: continue
                val text = when (v) {
                    is String -> if (v.isEmpty()) continue else "\"" + v.take(30) + "\""
                    is Number, is Boolean -> v.toString()
                    is Collection<*> -> "list(" + v.size + ")"
                    else -> v.javaClass.simpleName
                }
                sb.append(' ').append(f.name).append('=').append(text)
            }
            Logger.i("roam", sb.toString())
        }
    }

    internal fun purifyAccountMine(mine: Any?): Int {
        if (mine == null) return 0
        dumpAccountMine(mine)
        var n = 0
        if (vipBannerOn()) {
            for (f in VIP_BANNER_FIELDS) {
                if (CompatReflect.getField(mine, f) != null && CompatReflect.setField(mine, f, null)) n++
            }
        }
        if (tipsOn()) {
            for (f in TIP_FIELDS) {
                // 只在字段当前非空时动它（= 真的屏上有一条提示条），日志才有意义。
                if (CompatReflect.getField(mine, f) != null && CompatReflect.setField(mine, f, null)) n++
            }
            // ★ 2026-10-21 字段 dump 对号（见 dumpAccountMine）：7.4.0「我的」页顶部两条活动条
            //   不在 liveTip/gameTips 里 ——
            //   「领限定头像挂件，赢活动奖金」= garbEntrance（mall_home 下发的装扮活动入口；
            //     老漫游 custom_theme 分支在 <7.48.0 时同样置 null，JSONPatch.java:358）；
            //   「发布你的第一个视频 / 有奖发布」= showVideoup=1（投稿引导开关，置 0 隐藏）。
            if (CompatReflect.getField(mine, "garbEntrance") != null &&
                CompatReflect.setField(mine, "garbEntrance", null)
            ) n++
            if (CompatReflect.setIntField(mine, "showVideoup", 0)) n++
        }
        if (n > 0) Logger.i("roam", "mine_purify AccountMine fields cleared=$n")
        return n
    }
}

/**
 * `AccountMine`（prostschema 数据类）层面的净化钩 —— site 140。
 *
 * ## 为什么钩构造器
 *
 * 7.4.0 的 `AccountMine` 里**没有** `setXxx` 方法（method_ids 表实测：非混淆方法只有
 * `<init>()`、`getLabelPath`、`isEffectiveVip`、`toJsonObject` 这几个），字段是
 * public ivar 直接赋值/由 `toJsonObject()` 反向导出。所以唯一稳定的「拿到 bean 本体的时刻」
 * 就是它被 `new AccountMine()` 出来的那一瞬 —— 钩 `<init>()V` 的 after。
 *
 * 此时字段还是空的，净化**当场是空操作**；真正的价值是：这里顺手把
 * [MinePurifyFeature.purifyAccountMine] 登记成「每帧渲染再兜一次」的时机
 * （宿主每重建一次 bean，就意味着一次整页刷新）。
 *
 * 更关键的是**渲染点那两条**（[MinePurifyFeature] 的 `M0` / `d2`）：它们在数据真正上屏前
 * 生效，不依赖 bean 生命周期。本类只做「装好了没 / 抓到几次」的可观测性登记。
 */
internal object AccountMineHooks {

    private const val ACCOUNT_MINE = "tv.danmaku.bili.ui.main2.api.AccountMine"

    private val installed = AtomicBoolean(false)
    private val hits = java.util.concurrent.atomic.AtomicInteger(0)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        val cls = runCatching { Class.forName(ACCOUNT_MINE, false, cl) }.getOrNull()
        if (cls == null) {
            Logger.w("roam", "mine_purify: $ACCOUNT_MINE not found; bean hook skipped")
            HookRegistry.register(
                HookRegistry.FEATURE_ROAM, MinePurifyFeature.SITE + 1,
                "$ACCOUNT_MINE#<init>", false, false, "class not found on host",
            )
            return
        }
        val ctor = cls.declaredConstructors.firstOrNull { it.parameterCount == 0 }
        if (ctor == null) {
            HookRegistry.register(
                HookRegistry.FEATURE_ROAM, MinePurifyFeature.SITE + 1,
                "$ACCOUNT_MINE#<init>", true, false, "no no-arg constructor",
            )
            return
        }
        ctor.isAccessible = true
        val armed = runCatching {
            xp.hook(ctor)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(
                    HookRegistry.makeId(
                        HookRegistry.FEATURE_ROAM, MinePurifyFeature.SITE + 1, "$ACCOUNT_MINE#<init>",
                    ),
                )
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val self = chain.thisObject ?: return@runCatching
                        val n = hits.incrementAndGet()
                        if (n % 20 == 1) {
                            Logger.i("roam", "mine_purify AccountMine instances seen=$n")
                        }
                        MinePurifyFeature.purifyAccountMine(self)
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.w("roam", "mine_purify ctor hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            HookRegistry.FEATURE_ROAM, MinePurifyFeature.SITE + 1,
            "$ACCOUNT_MINE#<init>", true, armed,
            reason = if (armed) "bean ctor observed (render-time hooks do the actual purifying)"
            else "hook() rejected by framework",
        )
        Logger.i("roam", "mine_purify AccountMine ctor armed=$armed")
    }
}
