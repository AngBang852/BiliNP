package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.roam.HiddenGateFeature
import com.bilipnp.app.feature.roam.HomeFilterFeature
import com.bilipnp.app.feature.roam.HomeFilterPolicy
import com.bilipnp.app.feature.roam.HomeTabPolicy
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * fastjson 钩面（批1净化补全，2026-10-14）。
 *
 * 源自哔哩漫游 C0122fb.b() + C0012ab 的 JSON 层净化语义：
 * 钩 `com.alibaba.fastjson.JSON` 全部 **static parse/parseObject(String, …)** 重载，
 * after 按返回值运行时类名白名单分发 —— 这是漫游在 7.4.x 上的原始做法
 * （钩 fastjson parse(String,Type,int,Feature[]) 全量面）。
 *
 * 分发目标（对应批1功能清单）：
 * - [K_ADBLOCK_PURIFY_SPACE]  → BiliSpace：`adV2` 字段置 null + `adblock.space.keys`
 *   自定义字段名集合逐键置 null（漫游 customize_space set 语义）；
 * - [K_ADBLOCK_PURIFY_GAME]   → EventEntranceModel：`online`=null、`hash`=""（漫游 purify_game）；
 * - [K_ADBLOCK_PURIFY_REDDOT] → AccountMine：`sectionListV2` 每个 section 的 `itemList`
 *   项目红点清零（漫游 C0078db `setIntField(obj,"redDot",0)`；本节额外清 `localRedDot`/
 *   `globalRedDot` 两个同义载体，见 [REDDOT_FIELDS]）；
 * - [K_ADBLOCK_RM_MY_VIP_BANNER] → AccountMine：`vipSectionRight`=null（漫游无条件置 null，
 *   这里跟随开关：默认关 = 装上即无行为变化，BLOCKER-3）；
 * - [K_ROAM_DRAWER_STYLE]      → AccountMine：`sectionListV2` 每个 section（= `MenuGroup`，
 *   7.4.0 泛型实测）的 `style` int 改写（漫游 C0012ab L223-224 `drawer_style_switch` +
 *   `drawer_style` 两键合一，见 [drawerStyleValue]）；
 * - [K_ROAM_MINE_HIDE]         → AccountMine：按标题集隐藏分区/项目/按钮/提示条
 *   （漫游 `customize_drawer` + `hided_drawer_items`，见 [applyMineHide]）；
 * - [K_ADBLOCK_NO_LIVE_MASK]  → 直播间 bean：`areaMaskInfo`=null（漫游 no_live_mask）。
 *
 * 红线：
 * 1. 类不存在 / 字段反射失败 = 该维度跳过并如实登记，绝不抛出（PROTECTIVE）；
 * 2. 只置字段，不动列表结构；全部分发首步是类名 String 比较（热路径 O(1)）；
 * 3. 判定失败按"不处理"处理（宁可漏放，不可误杀）。
 */
object JsonHookFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK
    private const val FASTJSON = "com.alibaba.fastjson.JSON"

    // 分发白名单（漫游 C0122fb findClassIfExists 清单的 7.4.0 子集；
    // BiliSpace classes14 定义已实测，其余运行时 findClass 探测）
    private const val BILI_SPACE = "com.bilibili.app.authorspace.api.BiliSpace"
    private const val EVENT_ENTRANCE = "tv.danmaku.bili.ui.main.event.model.EventEntranceModel"
    private const val ACCOUNT_MINE = "tv.danmaku.bili.ui.main2.api.AccountMine"
    private const val LIVE_ROOM_INFO =
        "com.bilibili.bililive.videoliveplayer.net.beans.gateway.roominfo.BiliLiveRoomInfo"
    private const val MASK_FIELD = "areaMaskInfo"

    /** 首页标签响应（7.4.0 classes9 实证；8.99 在 classes13/27 同名）。 */
    internal const val TAB_RESPONSE = "tv.danmaku.bili.ui.main2.resource.MainResourceManager\$TabResponse"
    internal const val GAME_URI_PREFIX = "bilibili://game_center/home"

    // ---- 我的页面样式（漫游 drawer_style_switch + drawer_style 两键合一） -----------------

    /** 模式：保持宿主原样（上游 drawer_style_switch=false）。 */
    internal const val DRAWER_STYLE_OFF = "off"

    /** 模式：列表样式（上游 drawer_style_switch=true && drawer_style=true）。 */
    internal const val DRAWER_STYLE_LIST = "list"

    /** 模式：按钮样式（上游 drawer_style_switch=true && drawer_style=false）。 */
    internal const val DRAWER_STYLE_BUTTON = "button"

    /**
     * `MenuGroup.style` 取值。
     *
     * ★ 2026-10-20 真机改判（用户：「点了切换没生效没变化，为什么不是列表切换？」）：
     * 7.4.0 的渲染分支取证 `smali9\tv\danmaku\bili\ui\main2\mine\holder\t.smali:445-482`：
     * ```
     * style == holder/b.d (1) 或 == holder/b.e (3) → GridLayoutManager(ctx, 4)  ← 四列（按钮/宫格）
     * 其它（0 / 2 / 任意值）                        → GridLayoutManager(ctx, 1)  ← 单列（列表）
     * ```
     * 上游的 2/0 **两个值都落在单列分支**（所以切换看不出变化）。现在：
     * 列表 = 2（单列），按钮 = **1**（四列）—— 两个模式视觉上才真的不同。
     */
    internal const val STYLE_VALUE_LIST = 2
    internal const val STYLE_VALUE_BUTTON = 1

    /** 我的页面项目红点的 int 载体（漫游 C0078db 只清 `redDot`，这里一并清同义字段）。 */
    internal val REDDOT_FIELDS = listOf("redDot", "localRedDot", "globalRedDot")

    /** AccountMine 的 section 列表字段（7.4.0 泛型 `List<MenuGroup>` 实测）。 */
    internal const val SECTIONS_FIELD = "sectionListV2"

    // ---- 「我的」页分区标题常量 --------------------------------------------------------

    /** 目标分区标题（上游逐字比较）。 */
    internal const val MORE_SERVICES_TITLE = "更多服务"

    /** 宿主真宫格分区的标题（`moduleType=4` 的来源）。 */
    internal const val MINE_GRID_TEMPLATE_TITLE = "我的服务"

    /** 按钮档下要变成图标宫格的分区标题。 */
    internal const val MINE_GRID_SECTION_TITLE = MORE_SERVICES_TITLE


    /** 模式 → `MenuGroup.style` 值；off/未知 = 不改（纯逻辑，单测守护）。 */
    internal fun drawerStyleValue(mode: String?): Int? = when (mode?.trim()?.lowercase()) {
        DRAWER_STYLE_LIST -> STYLE_VALUE_LIST
        DRAWER_STYLE_BUTTON -> STYLE_VALUE_BUTTON
        else -> null
    }

    // ---- 自定义「我的」页面（漫游 customize_drawer / hided_drawer_items） ----------------

    internal const val KIND_SECTION = "分区"
    internal const val KIND_ITEM = "项目"
    internal const val KIND_BUTTON = "按钮"
    internal const val KIND_LIVE_TIP = "提示条"

    /** 可隐藏条目的快照（最后一次 AccountMine 解析结果，供菜单展示/排错）。 */
    internal data class MineEntry(val kind: String, val label: String)

    /**
     * 隐藏集：标题/按钮文案/提示 id，换行或逗号分隔。
     * ★ 2026-11-28 上限 32→64：与 [MineHideAction.MAX_ROWS]=64 对齐 —— 旧值 32 会把
     * 第 33 条起的勾选在**读回时**静默丢弃（保存允许 64、读取只认 32），
     * 用户视角就是「勾了的项目勾选不上/勾选后消失」。
     */
    internal fun parseHiddenTitles(raw: String?): Set<String> =
        raw.orEmpty().split('\n', ',', '，', '、')
            .map { it.trim() }.filter { it.isNotEmpty() }.take(64).toSet()

    /** 命中隐藏集即处理；标题取不到 = 保留（宁漏勿误杀）。 */
    internal fun shouldHideByTitle(title: String?, hidden: Set<String>): Boolean =
        title != null && hidden.isNotEmpty() && title in hidden

    /**
     * 受保护条目：`设置`（宿主设置入口）与 `哔哩NP`（本模块入口）。
     *
     * ★ 2026-10-21 用户反馈：「设置没勾选怎么被隐藏？模块入口都没选项怎么也被隐藏？」
     * 根因是整块隐藏分区时把这两条一起删了。上游同样显式保护 `设置`
     * （`JSONPatch.customizeMine`：`!"设置".equals(itemTitle)`）。
     */
    internal val PROTECTED_MINE_TITLES = setOf("设置", "哔哩NP")

    /** 条目是否该隐藏（受保护条目永不隐藏）。 */
    internal fun shouldHideEntry(entry: Any?, hidden: Set<String>): Boolean {
        if (entry == null) return false
        val title = textOf(entry, "title")
        return shouldHideByTitle(title, hidden) && (title == null || title !in PROTECTED_MINE_TITLES)
    }


    /** 底栏 tab 字段的一次性诊断（见 `purifyHomeTabs`）。 */
    private val tabDump = java.util.concurrent.atomic.AtomicBoolean(false)

    private val mineSnapshot = java.util.Collections.synchronizedList(ArrayList<MineEntry>())

    /** 最近一次解析出的可隐藏条目（不可变副本）。 */
    internal fun lastMineEntries(): List<MineEntry> =
        synchronized(mineSnapshot) { ArrayList(mineSnapshot) }

    /**
     * 渲染点补录条目（2026-10-29 用户：「我的页里面的需要隐藏的项目的条目不全」）。
     *
     * 根因：候选原来只有 `applyMineHide` 一个来源 —— 它只在 **fastjson 解析 AccountMine**
     * 时跑一次。而「我的」页有两条装配路径：
     * ① 网络首次装配 → 走 fastjson（快照有数据）；
     * ② 冷启动读宿主缓存 → **不经过 fastjson**（快照为空/残缺）。
     * 于是用户看到「条目不全」。
     *
     * 渲染点 `holder/b#M0(List, MenuGroup)` 是**两条路径的汇合处**（每次绑定都会拿到
     * 该分区真实的 itemList），所以这里把分区标题与条目标题补录进同一份快照：
     * - 只补录、不删除（`applyMineHide` 的清空重建仍然优先，它看到的是数据面真值）；
     * - 去重 + 保序 + 上限 [MAX_MINE_ENTRIES]，避免脏数据把配置撑爆；
     * - 受保护条目（`设置` / `哔哩NP`）不列（它们不可隐藏，列了也是僵尸勾选）。
     */
    internal fun observeMineEntries(sectionTitle: String?, itemTitles: List<String?>) {
        if (sectionTitle == null && itemTitles.isEmpty()) return
        synchronized(mineSnapshot) {
            val seen = mineSnapshot.map { it.label }.toHashSet()
            fun add(kind: String, label: String?) {
                val t = label?.trim().orEmpty()
                if (t.isEmpty() || t.startsWith("(")) return
                if (t in PROTECTED_MINE_TITLES) return
                if (mineSnapshot.size >= MAX_MINE_ENTRIES) return
                if (seen.add(t)) mineSnapshot.add(MineEntry(kind, t))
            }
            // 分区标题排在本分区条目之前（勾它 = 隐藏整个分区标题）
            add(KIND_SECTION, sectionTitle)
            for (t in itemTitles) add(KIND_ITEM, t)
        }
    }

    /** 候选条目上限（与 `Prefs.MAX_STRSET_ITEMS` 同量级）。 */
    internal const val MAX_MINE_ENTRIES = 64

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$FASTJSON#parse-entries"
        val drawerMode = Prefs.string(Prefs.K_ROAM_DRAWER_STYLE)
        val drawerOn = drawerStyleValue(drawerMode) != null
        val hiddenTitles = parseHiddenTitles(Prefs.string(Prefs.K_ROAM_MINE_HIDE))
        val anyTargetOn =
            HiddenGateFeature.gate(Prefs.bool(Prefs.K_ADBLOCK_PURIFY_GAME, false)) ||
            Prefs.bool(Prefs.K_ADBLOCK_PURIFY_REDDOT, false) ||
            Prefs.bool(Prefs.K_ADBLOCK_RM_MY_VIP_BANNER, false) ||
            Prefs.bool(Prefs.K_ADBLOCK_NO_LIVE_MASK, false) ||
            // ★ 2026-10-31：净化直播间浮窗改成多选集合（旧 Bool 键仍参与门控，见 LivePurifyPolicy.current）
            com.bilipnp.app.feature.roam.LivePurifyPolicy.current().isNotEmpty() ||
            Prefs.bool(Prefs.K_ROAM_REMOVE_LIVE_WATERMARK, false) ||
            Prefs.bool(Prefs.K_ROAM_LIVE_NO_BLOCK, false) ||
            Prefs.bool(Prefs.K_ROAM_BLOCK_TIPS, false) ||
            // 批次14：屏蔽个性化推荐指引（`RecommendModeGuidanceConfig` → null）也挂在这个钩面上
            Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE, false) ||
            // ★ 2026-11-29：首页顶部标签隐藏也走 TabResponse 的 fastjson 出口；
            //   之前漏在总门控外，菜单勾了但 JsonHookFeature 根本不装。
            HomeTabPolicy.parse(Prefs.string(HomeTabPolicy.KEY)).isNotEmpty() ||
            drawerOn || hiddenTitles.isNotEmpty()
        if (!anyTargetOn) {
            HookRegistry.register(F, 22, sig, resolved = true, armed = false, reason = "disabled by config")
            return
        }
        val ok = runCatching {
            val json = Class.forName(FASTJSON, false, cl)
            val entries = json.declaredMethods.filter { isJsonParseEntry(it) }
            if (entries.isEmpty()) return@runCatching false
            var hooked = 0
            for (m in entries) {
                val id = HookRegistry.makeId(F, 22, "$FASTJSON#${m.name}(${m.parameterTypes.size}p)")
                runCatching {
                    xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching { dispatch(r) }
                            // 批次14：唯一「整条丢成 null」的维度（上游 JSONPatch.java:204 的 return null）。
                            // 其余维度都是原地净化，绝不丢包；这里也只在命中 RecommendModeGuidanceConfig
                            // 且开关开启时返回 null，别的类一律原样返回。
                            if (HomeFilterFeature.shouldDropJson(r?.javaClass?.name)) null else r
                        }
                    hooked++
                }
            }
            hooked > 0
        }.getOrElse { false }
        HookRegistry.register(F, 22, sig, resolved = true, armed = ok,
            reason = if (ok) "fastjson parse surface hooked; dispatch=space/game/reddot/vip_banner/live_mask/live_popups/live_watermark/live_block/tabs/drawer_style"
            else "fastjson JSON class or parse entries not found")
        // 我的页面样式 / 自定义我的页面是 roam 维度，但共用同一个 fastjson 钩面
        // → 在 roam 名下单独登记一行，让统计能反映该维度是否真的在位（不重复 hook，避免双份拦截）。
        HookRegistry.register(HookRegistry.FEATURE_ROAM, 26, "$FASTJSON#AccountMine.mine_dims",
            resolved = ok, armed = ok && (drawerOn || hiddenTitles.isNotEmpty()),
            reason = "drawer=$drawerMode(${drawerStyleValue(drawerMode)}), hide=${hiddenTitles.size} titles")
        // 批次14：屏蔽个性化推荐指引同样共用这个 fastjson 钩面，在 roam 名下登记 site 66
        // （钩只挂一次，状态行由 HomeFilterFeature 打）。
        HookRegistry.register(
            HookRegistry.FEATURE_ROAM,
            HomeFilterPolicy.SITE_GUIDANCE,
            HomeFilterPolicy.SIG_GUIDANCE,
            resolved = ok,
            armed = ok && Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE, false),
            reason = "fastjson drop ${HomeFilterPolicy.GUIDANCE_CLASS} → null (shared hook with site22)",
        )
        Logger.i("adblock", "json hooks installed ok=$ok")
    }

    /** 判定 fastjson 方法是否为要钩的 parse 入口（纯逻辑，单测守护）。 */
    internal fun isJsonParseEntry(m: Method): Boolean {
        if (!Modifier.isStatic(m.modifiers)) return false
        if (m.name != "parse" && m.name != "parseObject") return false
        val pts = m.parameterTypes
        if (pts.isEmpty() || pts[0] != String::class.java) return false
        // 排除带 OutputStream/Writer 的 IO 面（不是内存 parse）
        return pts.none { it == java.io.OutputStream::class.java || it == java.io.Writer::class.java }
    }

    /** 返回值按类名分发到各净化维度（失败静默，宁漏勿误杀）。 */
    internal fun dispatch(result: Any?) {
        if (result == null) return
        when (result.javaClass.name) {
            // 用户空间页净化/添加专栏标签已按用户要求删除（2026-11-30）。
            EVENT_ENTRANCE -> {
                // 上游 C0012ab.java:119-125：`purify_game && hidden`。
                if (HiddenGateFeature.gate(Prefs.bool(Prefs.K_ADBLOCK_PURIFY_GAME, false))) purifyGame(result)
            }
            ACCOUNT_MINE -> {
                // 一次性取证：AccountMine 全部非空字段（定位「我的」页顶部活动条的真实载体）。
                runCatching { com.bilipnp.app.feature.roam.MinePurifyFeature.dumpAccountMine(result) }
                    .onFailure { Logger.d("roam", "mine dump failed: ${it.javaClass.simpleName}") }
                if (Prefs.bool(Prefs.K_ADBLOCK_PURIFY_REDDOT, false)) clearMineRedDot(result)
                if (Prefs.bool(Prefs.K_ADBLOCK_RM_MY_VIP_BANNER, false)) clearVipBanner(result)
                // 屏蔽活动条：上游 `JSONPatch.java:361` → mine.liveTip = null; mine.gameTips = null;
                if (Prefs.bool(Prefs.K_ROAM_BLOCK_TIPS, false)) blockMineTips(result)
                val mode = Prefs.string(Prefs.K_ROAM_DRAWER_STYLE)
                if (drawerStyleValue(mode) != null) applyDrawerStyle(result, mode)
                applyMineHide(result, parseHiddenTitles(Prefs.string(Prefs.K_ROAM_MINE_HIDE)))
                // 「我的」页模块入口：列表样式那份 itemList（宫格样式的插点在 MineEntryFeature 内，两处各自去重）
                runCatching { com.bilipnp.app.feature.roam.MineEntryFeature.injectEntry(result) }
                    .onFailure { Logger.d("roam", "mine_entry inject failed: ${it.javaClass.simpleName}") }
            }
            LIVE_ROOM_INFO -> {
                if (Prefs.bool(Prefs.K_ADBLOCK_NO_LIVE_MASK, false)) clearLiveMask(result)
                // ★ 2026-10-31：多选集合（内部兼容旧 Bool 键）
                purifyLivePopups(result)
                if (Prefs.bool(Prefs.K_ROAM_REMOVE_LIVE_WATERMARK, false)) removeLiveWatermark(result)
                // 屏蔽实名认证弹窗：上游 `live_no_block` → `roomInfo.blockInfo = null`
                if (Prefs.bool(Prefs.K_ROAM_LIVE_NO_BLOCK, false)) setField(result, "blockInfo", null)
            }
            TAB_RESPONSE -> purifyHomeTabs(result)
        }
    }

    /**
     * 首页标签净化（漫游 C0012ab L108-127 语义）：
     * tabData.bottom 按 adblock.home.tabs（tabId 集，换行分隔）移除；
     * 净化游戏中心开时 tabData.top 移除游戏中心入口（Y0.f：uri 前缀 bilibili://game_center/home）。
     * 游戏入口那一半带上游 `hidden` 总闸（C0012ab.java:119-125 是 `purify_game && hidden`）；
     * 按 tabId 的底栏移除是上游 `purify_home` 语义、无 hidden 门控，故不受总闸影响。
     */
    @Suppress("UNCHECKED_CAST")
    private fun purifyHomeTabs(resp: Any) {
        val hidden = parseHiddenTabs(Prefs.string(Prefs.K_ADBLOCK_HOME_TABS))
        // 用户 2026-11-29 明确要「隐藏游戏中心图标」：不再要求额外开启隐藏总闸，
        // 开关本身就是唯一门控（TabResponse 的 top 游戏入口 + EventEntranceModel 同键）。
        val dropGame = Prefs.bool(Prefs.K_ADBLOCK_PURIFY_GAME, false)
        val hideTop = HomeTabPolicy.parse(Prefs.string(HomeTabPolicy.KEY))
        // ★ 2026-10-21：净化红点同时覆盖底栏 tab 角标（MainResourceManager$Tab.redDot，
        //   RedDot{number,type}；用户：「底栏关注按钮有红点」——关注流未读数 9 那个）。
        // ★ 2026-11-30：底栏红点新增独立开关（功能 → 底栏 → 净化红点），
        //   与「我的页净化红点」互不影响；任一开启即清底栏角标。
        val clearTabRedDot = Prefs.bool(Prefs.K_ADBLOCK_PURIFY_REDDOT, false) ||
            Prefs.bool(Prefs.K_ROAM_BOTTOM_PURIFY_REDDOT, false)
        if (hidden.isEmpty() && !dropGame && hideTop.isEmpty() && !clearTabRedDot) return
        val tabData = getFieldValue(resp, "tabData") ?: return
        if (clearTabRedDot) {
            val bottom = getFieldValue(tabData, "bottom") as? List<Any?>
            if (bottom != null) {
                // 一次性诊断（2026-10-22 用户「底栏关注按钮又有红点了」）：
                // 把底栏每个 tab 的角标/扩展字段打出来，判断那个红圈到底由哪个字段驱动。
                if (tabDump.compareAndSet(false, true)) {
                    runCatching {
                        for (tab in bottom) {
                            if (tab == null) continue
                            val sb = StringBuilder("tab: ")
                            for (f in tab.javaClass.fields) {
                                val v = runCatching { f.get(tab) }.getOrNull() ?: continue
                                val text = when (v) {
                                    is String -> if (v.isEmpty()) continue else "\"" + v.take(110) + "\""
                                    is Number, is Boolean -> v.toString()
                                    is Collection<*> -> "list(" + v.size + ")"
                                    else -> v.javaClass.simpleName
                                }
                                sb.append(f.name).append('=').append(text).append(' ')
                            }
                            Logger.i("adblock", sb.toString())
                        }
                    }
                }
                val cleared = clearBottomTabRedDots(bottom)
                if (cleared > 0) Logger.i("adblock", "tab: bottom redDot cleared=$cleared")
            }
        }
        if (hidden.isNotEmpty()) {
            val bottom = getFieldValue(tabData, "bottom") as? MutableList<Any?> ?: return
            filterInPlace(bottom) { shouldDropHomeTab(getFieldValue(it, "tabId") as? String, hidden) }
        }
        if (hideTop.isNotEmpty()) {
            // 上游 customizeHomeTab → configTab：`data.tab.removeIf` 按 uri 的 switch 分类，
            // 7 类对应 live/promo/hottopic/bangumi/movie/korea/other_tabs（见 HomeTabPolicy.keyOf）。
            val top = getFieldValue(tabData, "tab") as? MutableList<Any?>
                ?: getFieldValue(tabData, "top") as? MutableList<Any?>
            if (top != null) {
                filterInPlace(top) {
                    HomeTabPolicy.shouldHideKnown(
                        getFieldValue(it, "uri") as? String,
                        getFieldValue(it, "name") as? String,
                        hideTop,
                    )
                }
            }
        }
        if (dropGame) {
            val top = getFieldValue(tabData, "top") as? MutableList<Any?> ?: return
            filterInPlace(top) { isGameCenterTab(getFieldValue(it, "uri") as? String) }
        }
    }

    /** 隐藏 tabId 集：换行/逗号分隔，trim，去空，上限 32。 */
    internal fun parseHiddenTabs(raw: String?): Set<String> =
        raw.orEmpty().split('\n', ',', '，', '、')
            .map { it.trim() }.filter { it.isNotEmpty() }.take(32).toSet()

    /** 漫游 C0078db case1：按 tabId 命中隐藏集即移除（tabId 取不到=保留，宁漏勿误杀）。 */
    internal fun shouldDropHomeTab(tabId: String?, hidden: Set<String>): Boolean =
        tabId != null && tabId in hidden

    /** 漫游 Y0.f：uri 前缀命中游戏中心即移除。 */
    internal fun isGameCenterTab(uri: String?): Boolean =
        uri != null && uri.startsWith(GAME_URI_PREFIX)

    /**
     * 底栏 tab 角标清零（净化红点的底栏维度，2026-10-21）。
     *
     * `MainResourceManager$Tab` 的 public 字段 `redDot : RedDot{number:I, type:I}` 是底栏
     * （关注流未读数等）角标的数据载体 —— 置 null 后宿主渲染按「无角标」分支走。
     * 字段不存在（其它版本形态）= 跳过，宁漏勿误杀。返回清掉的个数。
     */
    internal fun clearBottomTabRedDots(bottom: List<Any?>): Int {
        var cleared = 0
        for (tab in bottom) {
            if (tab == null) continue
            var touched = false
            if (getFieldValue(tab, "redDot") != null && setField(tab, "redDot", null)) touched = true
            // 9.21 还有 showRedDotOnTab:boolean 控制「小圆点」显示；数字角标清掉后它也一并关。
            if (getFieldValue(tab, "showRedDotOnTab") == true && setField(tab, "showRedDotOnTab", false)) {
                touched = true
            }
            if (touched) cleared++
        }
        return cleared
    }

    /** clear+addAll 原位过滤（fastjson List 可能只保证 List 接口）。 */
    private inline fun filterInPlace(list: MutableList<Any?>, drop: (Any?) -> Boolean) {
        runCatching {
            val kept = list.filter { !drop(it) }
            if (kept.size != list.size) {
                list.clear()
                list.addAll(kept)
            }
        }
    }

    /** 读字段值：公字段优先，private 沿继承链回退；obj 为 null 或失败返回 null。 */
    private fun getFieldValue(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return runCatching {
            obj.javaClass.getField(name).get(obj)
        }.recoverCatching {
            var c: Class<*>? = obj.javaClass
            while (c != null) {
                val cur: Class<*> = c
                val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
                if (f != null) {
                    f.isAccessible = true
                    return@recoverCatching f.get(obj)
                }
                c = cur.superclass
            }
            null
        }.getOrNull()
    }

    /** BiliSpace：adV2 置 null + 自定义字段集逐键 null（漫游 d0(obj,key,null) 语义）。 */
    private fun purifySpace(space: Any) {
        setField(space, "adV2", null)
        Prefs.string(Prefs.K_ADBLOCK_SPACE_KEYS)
            .split(',', '，', '\n', '、').map { it.trim() }.filter { it.isNotEmpty() }.take(32)
            .forEach { key -> setField(space, key, null) }
    }

    /**
     * BiliSpace：「投稿」子标签里补一个「专栏」（漫游 `Settings.AddArticleTab`）。
     *
     * 上游语义（`JSONPatch.customizeSpace`，逐字）：只处理 `param == "contribute"` 的顶层 tab，
     * 先扫 `tab.items` 的 `param` —— 遇到 `article` 就不再补；遇到第一个 `opus` 记下下标并停止；
     * 若「没有 article 且找到 opus」则 new 一个 `Tab { title = "专栏"; param = "article" }` 插在 opus 前。
     * 新 Tab 的类取自同级 subTab 的 `javaClass`（取不到再按 `BiliSpace$Tab` 全限定名找）。
     */
    @Suppress("UNCHECKED_CAST")
    private fun addArticleTab(space: Any) {
        val tabs = getFieldValue(space, "tab") as? MutableList<Any?> ?: return
        for (tab in tabs) {
            if (tab == null) continue
            if (getFieldValue(tab, "param") as? String != "contribute") continue
            val subTabs = getFieldValue(tab, "items") as? MutableList<Any?> ?: continue
            val idx = articleInsertIndex(subTabs.map { getFieldValue(it, "param") as? String }) ?: continue
            val articleTab = newTabOf(space, subTabs) ?: continue
            if (runCatching { subTabs.add(idx, articleTab) }.isSuccess) {
                Logger.i("adblock", "space: 专栏 tab inserted at $idx (of ${subTabs.size})")
            }
        }
    }

    /** 造一个空的 `BiliSpace$Tab` 并写上 `title`/`param`。 */
    private fun newTabOf(space: Any, subTabs: List<Any?>): Any? {
        val cls = subTabs.firstOrNull { it != null }?.javaClass
            ?: runCatching {
                Class.forName("${space.javaClass.name}\$Tab", false, space.javaClass.classLoader)
            }.getOrNull()
            ?: return null
        val tab = runCatching {
            cls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        }.getOrNull() ?: return null
        setField(tab, "title", "专栏")
        setField(tab, "param", "article")
        return tab
    }


    /** AccountMine 的活动条字段（漫游 `Settings.BlockTips` → `mine.liveTip = null; mine.gameTips = null;`）。 */
    internal val MINE_TIP_FIELDS: List<String> = listOf("liveTip", "gameTips")

    private fun blockMineTips(mine: Any) {
        var cleared = 0
        for (f in MINE_TIP_FIELDS) if (setField(mine, f, null)) cleared++
        Logger.i("adblock", "mine: tips cleared=$cleared/${MINE_TIP_FIELDS.size}")
    }

    /**
     * 「专栏」子标签该插在第几个位置（纯函数，可单测）。逐字对齐上游：
     * 遇到 `article` → 不插（null）；遇到第一个 `opus` → 插在它的下标上；都没有 → 不插（null）。
     */
    internal fun articleInsertIndex(params: List<String?>): Int? {
        var opusIndex = -1
        for ((i, p) in params.withIndex()) {
            when (p) {
                "article" -> return null
                "opus" -> { opusIndex = i; break }
            }
        }
        return if (opusIndex >= 0) opusIndex else null
    }

    /** EventEntranceModel：online=null + hash=""（漫游 purify_game）。 */
    private fun purifyGame(model: Any) {
        setField(model, "online", null)
        setField(model, "hash", "")
    }

    /**
     * AccountMine：`sectionListV2` → 每个 section（`MenuGroup`）的 `itemList` → 项目红点清零。
     *
     * 漫游 C0078db（`purify_drawer_reddot`，标题「净化我的页面红点」，summary
     * 「净化【我的】页面下方项目红点」）对 `itemList` 项 `setIntField(obj,"redDot",0)`；
     * 7.4.0 的 `MenuGroup$Item` 另有 `localRedDot`/`globalRedDot` 两个 int 载体，
     * 一并清零（宿主可能用其中之一渲染角标）。返回清零成功的字段次数，便于日志/测试。
     */
    internal fun clearMineRedDot(mine: Any): Int {
        var patched = 0
        for (section in mineSections(mine)) {
            val items = getFieldValue(section, "itemList") as? List<*> ?: continue
            for (item in items) {
                if (item == null) continue
                for (field in REDDOT_FIELDS) {
                    if (setIntField(item, field, 0)) patched++
                }
            }
        }
        return patched
    }

    /**
     * AccountMine：`sectionListV2` → 每个 section（`MenuGroup`）的 `style` int 改写。
     *
     * 上游 C0012ab L223-224：`if (drawer_style_switch) setIntField(next,"style", drawer_style ? 2 : 0)`
     * —— `next` 即 sectionListV2 的元素；7.4.0 实测该元素类型为 `com.bilibili.lib.homepage.mine.MenuGroup`
     * （classes3，`public int style`）。返回改写成功的 section 数。
     */
    private val mineStyleLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 「我的服务」那个分区的 `moduleType`（宿主真宫格的值，7.4.0 实测 = 4）。
     * 供 [MineStyleFeature] 在绑定期套用到「更多服务」上；0 = 还没量到。
     */
    @Volatile
    internal var gridModuleType: Int = 0

    internal fun applyDrawerStyle(mine: Any, mode: String?): Int {
        val value = drawerStyleValue(mode) ?: return 0
        var patched = 0
        var failed = 0
        for (section in mineSections(mine)) {
            // ★ 2026-10-21 用户定案：「按钮样式」就是要让「更多服务」也变成图标宫格（四列图标+文字），
            //   之前那版「只对原生宫格分区生效」的保守闸门让这一档形同虚设，已撤回。
            //   分段 runCatching：某一段字段类型意外时只跳过它，不能让整个我的页解析崩掉。
            runCatching { setIntField(section, "style", value) }
                .onSuccess { if (it) patched++ else failed++ }
                .onFailure { failed++ }
        }
        // ★ 2026-10-21 真机取证（分区字段 dump 对号）：只改 `style` **不足以**变成图标宫格——
        //   `style` 只决定 GridLayoutManager 的列数，视图类型由 `moduleType` 决定：
        //     group[我的服务] moduleType=4 → 图标在上、文字在下、无箭头（真宫格）
        //     group[更多服务] moduleType=0 → 小图标 + 单行文字（省略号）+ `>`（行式）
        //   所以按钮档要把「更多服务」的 moduleType 照抄「我的服务」那个值（不写死 4）。
        val gridType = sectionTemplateModuleType(mine)
        if (value == STYLE_VALUE_BUTTON && gridType != 0) {
            gridModuleType = gridType
            var modulePatched = 0
            for (section in mineSections(mine)) {
                if (textOf(section, "title") != MINE_GRID_SECTION_TITLE) continue
                if (runCatching { setIntField(section, "moduleType", gridType) }.getOrDefault(false)) {
                    modulePatched++
                }
            }
            if (mineStyleLogged.compareAndSet(false, true)) {
                Logger.i("roam", "mine_style moduleType=$gridType applied=$modulePatched to [$MINE_GRID_SECTION_TITLE]")
            }
        }
        if (mineStyleLogged.compareAndSet(false, true)) {
            Logger.i("roam", "mine_style mode=$mode value=$value patched=$patched failed=$failed sections=${mineSections(mine).size}")
        }
        return patched
    }

    /** 宿主真宫格分区（「我的服务」）的 `moduleType`；量不到返回 0。 */
    private fun sectionTemplateModuleType(mine: Any): Int {
        for (section in mineSections(mine)) {
            if (textOf(section, "title") != MINE_GRID_TEMPLATE_TITLE) continue
            val v = (getFieldValue(section, "moduleType") as? Number)?.toInt() ?: continue
            if (v != 0) return v
        }
        return 0
    }

    /** `sectionListV2` 非空 section 列表（取不到 = 空表，调用方自然 no-op）。 */
    private fun mineSections(mine: Any): List<Any> =
        (getFieldValue(mine, SECTIONS_FIELD) as? List<*>)
            ?.filterNotNull()
            ?: emptyList()

    /**
     * 自定义「我的」页面：按标题集隐藏分区/项目/按钮/提示条（上游 C0012ab L132-248）。
     *
     * 上游用同一个 `hided_drawer_items` StringSet 匹配四处：
     * 1. 分区 `title` 命中 → 整块移除（上游 `C0100eb` 过滤 `sectionListV2`）；
     * 2. 项目 `itemList[].title` 命中 → 移除该项（上游 `C0078db` case3）；
     * 3. `button.text` 命中 → `button=null`；
     * 4. `liveTip.id` 命中 → `liveTip=null`。
     *
     * 本方法**始终**刷新条目快照（[lastMineEntries]，供菜单展示可配置标题），
     * 隐藏集为空时不做任何结构改动（零动作，BLOCKER-3）。返回移除/置空的条目数。
     */
    @Suppress("UNCHECKED_CAST")
    internal fun applyMineHide(mine: Any, hidden: Set<String>): Int {
        val sections = getFieldValue(mine, SECTIONS_FIELD) as? MutableList<Any?>
        val entries = ArrayList<MineEntry>()
        var changed = 0
        if (sections != null) {
            val kept = ArrayList<Any?>(sections.size)
            for (section in sections) {
                if (section == null) continue
                val title = textOf(section, "title")
                val button = getFieldValue(section, "button")
                val items = getFieldValue(section, "itemList") as? MutableList<Any?>
                entries += MineEntry(KIND_SECTION, title ?: "(无标题分区)")
                if (button != null) entries += MineEntry(KIND_BUTTON, textOf(button, "text") ?: "(无文案按钮)")
                if (items != null) {
                    for (item in items) {
                        if (item != null) entries += MineEntry(KIND_ITEM, textOf(item, "title") ?: "(无标题项目)")
                    }
                }
                // ★ 2026-10-21 最终口径：分区标题命中**不删分区对象**（那会让「设置」「哔哩NP」
                //   一起消失），标题的隐藏交给渲染点 `MinePurifyFeature.applySectionHeaderVisibility`
                //   （只 GONE 分区头容器 `b`，条目照常渲染）。
                if (items != null && hidden.isNotEmpty()) {
                    val before = items.size
                    filterInPlace(items) { entry ->
                        entry != null && shouldHideEntry(entry, hidden)
                    }
                    changed += before - items.size
                }
                if (button != null && shouldHideByTitle(textOf(button, "text"), hidden)) {
                    if (setField(section, "button", null)) changed++
                }
                kept += section
            }
            if (hidden.isNotEmpty() && kept.size != sections.size) {
                sections.clear()
                sections.addAll(kept)
            }
        }
        val liveTip = getFieldValue(mine, "liveTip")
        if (liveTip != null) {
            val id = textOf(liveTip, "id")
            entries += MineEntry(KIND_LIVE_TIP, id ?: "(无 id 提示条)")
            if (shouldHideByTitle(id, hidden) && setField(mine, "liveTip", null)) changed++
        }
        synchronized(mineSnapshot) {
            mineSnapshot.clear()
            mineSnapshot.addAll(entries)
        }
        return changed
    }

    /** 字段值转文本（上游 `String.valueOf(getObjectField(...))` 语义；取不到返回 null）。 */
    private fun textOf(obj: Any, field: String): String? = getFieldValue(obj, field)?.toString()

    /** AccountMine：vipSectionRight=null（漫游 C0012ab L250-253）。 */
    private fun clearVipBanner(mine: Any) {
        setField(mine, "vipSectionRight", null)
    }

    /** 直播间 bean：areaMaskInfo=null（漫游 no_live_mask；字段缺失=老版本形态，跳过）。 */
    private fun clearLiveMask(info: Any) {
        setField(info, MASK_FIELD, null)
    }

    /**
     * 直播间卡片类浮窗净化（上游 `json/JSONPatch.java:119-145`，2026-10-16）。
     *
     * 上游 `purify_live_popups` 是多选集合，本模块暴露为**一个开关**，一次清掉上游那几个"整块置 null"的维度：
     * `functionCard.followCard`（关注引导卡）、`functionCard.wishlistCard`（心愿单卡）、
     * `bannerInfo`（横幅）、`revenueGiftPendantInfo.liveGiftStarPendantInfo`（礼星挂件）、
     * `dmComboInfo`（连击信息）。字段缺失 = 7.4.0 没有这一块，跳过（宁漏勿误杀）。
     */
    private fun purifyLivePopups(room: Any) {
        val picked = com.bilipnp.app.feature.roam.LivePurifyPolicy.current()
        if (picked.isEmpty()) return
        val p = com.bilipnp.app.feature.roam.LivePurifyPolicy
        if (p.wants(picked, p.TOKEN_FOLLOW) || p.wants(picked, p.TOKEN_WISHLIST)) {
            val card = getFieldValue(room, "functionCard")
            if (card != null) {
                if (p.wants(picked, p.TOKEN_FOLLOW)) setField(card, "followCard", null)
                if (p.wants(picked, p.TOKEN_WISHLIST)) setField(card, "wishlistCard", null)
            }
        }
        if (p.wants(picked, p.TOKEN_BANNER)) setField(room, "bannerInfo", null)
        if (p.wants(picked, p.TOKEN_GIFT_STAR)) {
            val pendant = getFieldValue(room, "revenueGiftPendantInfo")
            if (pendant != null) setField(pendant, "liveGiftStarPendantInfo", null)
        }
        if (p.wants(picked, p.TOKEN_COMBO)) setField(room, "dmComboInfo", null)
    }

    /**
     * 直播间播放器水印（上游 `remove_live_watermark`）：
     * `roomInfo.newSwitchInfo["room-player-watermark"] = 0`。
     *
     * `newSwitchInfo` 是 `Map<String,Object>`，用反射调 `put` 而不是 Kotlin 强转，
     * 免得碰上 `Collections.unmodifiableMap` 时抛 `UnsupportedOperationException`（runCatching 兜底）。
     */
    private fun removeLiveWatermark(room: Any) {
        val map = getFieldValue(room, "newSwitchInfo") ?: return
        runCatching {
            map.javaClass.getMethod("put", Any::class.java, Any::class.java)
                .invoke(map, "room-player-watermark", 0)
        }
    }

    // ---- 反射工具（fastjson bean 公字段优先，private 沿继承链回退） ------------------

    private fun setField(obj: Any, name: String, value: Any?): Boolean = runCatching {
        obj.javaClass.getField(name).set(obj, value)
        true
    }.recoverCatching {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            val cur: Class<*> = c
            val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                f.set(obj, value)
                return@recoverCatching true
            }
            c = cur.superclass
        }
        false
    }.getOrDefault(false)

    private fun setIntField(obj: Any, name: String, value: Int): Boolean = runCatching {
        obj.javaClass.getField(name).setInt(obj, value)
        true
    }.recoverCatching {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            val cur: Class<*> = c
            val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (f != null && f.type == Int::class.javaPrimitiveType) {
                f.isAccessible = true
                f.setInt(obj, value)
                return@recoverCatching true
            }
            c = cur.superclass
        }
        false
    }.getOrDefault(false)
}
