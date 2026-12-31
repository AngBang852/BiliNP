package com.bilipnp.app.feature.roam

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.core.hook.IHookBridge
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean



/**
 * 「我的」页的模块入口（站点 138）—— **用用户提供的图标**，菜单本身不动。
 *
 * ## 形态
 *
 
 *
 *
 * ⇒ 入口 = 「我的」页里一条「哔哩NP」条目，点它进模块菜单（由前台 Activity 打开模块网页，
 * 该链路早先已真机验证可用）。菜单结构不做任何改动。
 *
 * ## 图标（用户给的透明图标，-21：我给图标了，就用它）
 *
 * 宿主渲染链路（`mine/holder/f#p2`）：
 * ```
 * placeholderImageResId(item.iconResId ?: c0.g)      ← 占位图（异步加载期间显示）
 * .url(item.icon).into(BiliImageView)                ← 真图来自 item.icon
 * ```
 * 宿主 `BiliImageLoaderHelper` 支持 `file://` / `res://` / `asset://android_asset/`（已反编译核实）。
 *
 * 因此我们的图标两路同时给：
 * 1. **落盘 + `file://` URL**：把源码里内嵌的 PNG 写到宿主 `filesDir/bilipnp/mine_entry.png`，
 *    再把 `item.icon` 设成该路径 ⇒ 宿主自己异步加载，尺寸按控件走，与宿主其它图标一致；
 * 2. **绑定后兜底 `setImageDrawable`**：`holder/f#d2` / `holder/d#d2` 执行完再设一次，
 *    按控件实际尺寸设 bounds + FIT_CENTER ⇒ 宫格里也不会被拉伸或留白。
 *
 * 为什么图标内嵌在代码里而不是读文件：模块 APK 路径在宿主进程里三条路都拿不到
 * （`PackageManager` → user 150 看不到；`/data/app` → SELinux 拒绝；`codeSource` → null）。
 *
 * ## 插入点只有两处（2026-10-21 教训：开三处 ⇒ 同屏出现 2~3 条）
 *
 * | 样式 | 数据源 | 插点 |
 * | --- | --- | --- |
 * | 列表样式 | 解析出口那份 `MenuGroup.itemList` | [injectEntry] |
 * | 按钮/宫格样式 | `holder/b#M0(List, MenuGroup)` 的入参 | [hookGridAdapter] |
 */
internal object MineEntryFeature {



    // 2026-12-31 审核修复（P2-2）：hookGridAdapter 簇整体搬到 MineEntryInject.kt，下面为入边名字的薄委托 / 别名。
    private const val F = MineEntryInject.F
    internal const val SITE = MineEntryInject.SITE
    internal const val SIG = MineEntryInject.SIG
    internal const val ENTRY_TITLE = MineEntryInject.ENTRY_TITLE
    internal const val ENTRY_URI = MineEntryInject.ENTRY_URI
    internal const val ENTRY_ID = MineEntryInject.ENTRY_ID
    internal const val MUSIC_TITLE = MineEntryInject.MUSIC_TITLE
    internal const val MUSIC_URI = MineEntryInject.MUSIC_URI
    internal const val MUSIC_ID = MineEntryInject.MUSIC_ID
    internal const val MORE_SERVICES_TITLE = MineEntryInject.MORE_SERVICES_TITLE
    internal const val HOST_SETTINGS_TITLE = MineEntryInject.HOST_SETTINGS_TITLE

    private var appContext
        get() = MineEntryInject.appContext
        set(v) { MineEntryInject.appContext = v }

    private var hostLoader
        get() = MineEntryInject.hostLoader
        set(v) { MineEntryInject.hostLoader = v }

    private fun entryTitle(): String = MineEntryInject.entryTitle()

    private fun entryKind(item: Any?): Int = MineEntryInject.entryKind(item)

    private fun isMenuEntry(item: Any?): Boolean = MineEntryInject.isMenuEntry(item)

    private fun isMusicEntry(item: Any?): Boolean = MineEntryInject.isMusicEntry(item)

    private fun musicEnabled(): Boolean = MineEntryInject.musicEnabled()

    private fun newItem(siblings: List<Any?>): Any? = MineEntryInject.newItem(siblings)

    private fun readField(target: Any?, name: String): Any? = MineEntryInject.readField(target, name)

    private fun set(target: Any, field: String, value: Any?) = MineEntryInject.set(target, field, value)

    internal fun insertionIndex(items: List<Any?>): Int = MineEntryInject.insertionIndex(items)

    private fun injectInto(items: MutableList<Any?>, from: String): Boolean = MineEntryInject.injectInto(items, from)

    private fun hookGridAdapter(xp: IHookBridge, cl: ClassLoader): Boolean = MineEntryInject.hookGridAdapter(xp, cl)

    private fun entryIconFileUrl(ctx: Context): String? = MineEntryIcons.entryIconFileUrl(ctx)

    private fun musicIconFileUrl(ctx: Context): String? = MineEntryIcons.musicIconFileUrl(ctx)


    private fun paddedIcon(size: Int): android.graphics.Bitmap? = MineEntryIcons.paddedIcon(size)

    private fun paddedMusicIcon(size: Int): android.graphics.Bitmap = MineEntryIcons.paddedMusicIcon(size)


    /** 我们的条目被 holder 绑定了几次（这一屏出现几次）。 */
    private val bindCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val bindLogged = AtomicBoolean(false)

    private val clickLogged = AtomicBoolean(false)

    /** install 级幂等守卫（2026-10-22：Module.kt 早装一次、registerFeatures 再装一次）。 */
    private val installedGuard = AtomicBoolean(false)

    internal fun install(xp: IHookBridge, cl: ClassLoader, ctx: Context? = null) {
        if (ctx != null) appContext = ctx
        hostLoader = cl
        if (!installedGuard.compareAndSet(false, true)) return
        val clickArmed = hookClick(xp, cl)
        val gridArmed = hookGridAdapter(xp, cl)
        // 图标完全交给宿主的加载链（只给 item.icon=file://），不再自己 setImageDrawable，
        // 避免出现「和正常图标模式不一样」的观感。
        val iconArmed = hookIconBind(xp, cl)
        // ★ 2026-11-28：9.20/9.21 的「我的」页都是 Compose mineV2，真正渲染的是
        //   `hrm1.<init>` 里对 `MenuGroupV2#getItemList()` 的拷贝（只收 localShow=true 的条目）。
        //   旧 holder 链接（holder.b#M0）在 9.20 已整包消失；v2 数据层是唯一可用落点。
        val v2ListArmed = hookV2ItemList(xp, cl)
        val v2ClickArmed = hookV2Click(xp, cl)
        // ★ 9.21 真机：我的页仍可能走旧 `HomeUserCenterFragment` + `MenuGroup`（非 V2）管线。
        //   两条管线都接：哪条渲染都能出现入口。
        val legacyArmed = hookLegacyMineUpdate(xp, cl)
        val legacyClickArmed = hookLegacyClick(xp, cl)
        HookRegistry.register(
            F, SITE, SIG, resolved = true,
            armed = clickArmed || gridArmed || v2ListArmed || v2ClickArmed || legacyArmed ||
                legacyClickArmed,
            reason = when {
                legacyArmed && (v2ListArmed || clickArmed || gridArmed) ->
                    "mine entry '$ENTRY_TITLE' via legacy MenuGroup + V2 MenuGroupV2"
                legacyArmed -> "mine entry '$ENTRY_TITLE' via HomeUserCenterFragment#Uf(MenuGroup)"
                v2ListArmed && v2ClickArmed ->
                    "mine entry '$ENTRY_TITLE' via MenuGroupV2#getItemList + BLRouter click"
                v2ListArmed -> "mine entry '$ENTRY_TITLE' injected; click anchor MISSED"
                clickArmed || gridArmed -> "mine entry '$ENTRY_TITLE' + user icon (legacy holder)"
                else -> "mine entry hooks unavailable"
            },
        )
        Logger.i(
            "roam",
            "mine_entry armed=click:$clickArmed grid:$gridArmed v2list:$v2ListArmed " +
                "v2click:$v2ClickArmed legacy:$legacyArmed legacyClick:$legacyClickArmed site=$SITE",
        )
    }

    // ========================================================================
    // 9.20.0（Compose mineV2）唯一汇聚点：MenuGroupV2#getItemList()
    // ========================================================================
    //
    // 2026-11-25 静态取证（dexsql dataset-3）：
    //  - `MenuGroupV2.itemList` 这个**字段**在全 APK 只被 MenuGroupV2 自己的方法访问
    //    （component2 / copy$default / equals / hashCode / toString / write$Self / 构造器），
    //    外部**没有任何一处**读字段 —— 也就是说所有外部消费者都必须走 `getItemList()`。
    //  - `getItemList()` 共 20 个调用点，覆盖整条渲染链：
    //      `MineUserCenterPageKt$MineUserCenterPage$3$1…lambda$0$0(MenuGroupV2)Sequence`
    //      `MineUserCenterViewModelV2$1$1.a(j, Continuation)`（Flow collector，6 处）
    //      `MineUserCenterViewModelV2.y1(J,List)`、`Lw4n1.<init>(…)`、`cx0.b(List)`
    //  - 反证：`MineNormalModuleGroupKt.e/i/j` 在整个 APK **零调用者**，`f/l` 也不读 itemList
    //    （只读 `MenuGroupV2$Item.$stable`）—— 所以之前 hook e/i/f 天然空转。
    //
    // 实现要点（决定成败）：
    //  - **不能原地 add**：Compose 的 `changed()` 用 equals 判等，同一个 List 实例改内容后
    //    equals 仍相等 → 不重组 → 页面看不到。
    //  - **必须返回新的 List 实例**；但每次 new 会让 Compose 认为一直在变 → 用
    //    「原 List 身份 + size + 首尾元素身份」做 key 缓存稳定实例，key 不变就复用。
    //  - 只对「更多服务」那一组动手（判据：组内已有「联系客服」条目，或组标题是
    //    「其他设置 / 更多服务 / 推荐服务」），其他组原样返回。
    private const val V2_GROUP = "com.bilibili.lib.homepage.mine.MenuGroupV2"
    private const val SITE_V2_ITEM_LIST = 153

    private val v2ListLock = Any()
    private var v2ListKey: String = ""
    private var v2ListCached: List<Any?>? = null
    @Volatile
    private var v2ListProbe = 0

    private fun hookV2ItemList(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName(V2_GROUP, false, cl)
        val m = cls.declaredMethods.firstOrNull {
            it.name == "getItemList" && it.parameterCount == 0 &&
                java.util.List::class.java == it.returnType
        } ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2_ITEM_LIST, "mine_entry_v2_getItemList"))
            .intercept { chain ->
                val orig = chain.proceed() as? List<*> ?: return@intercept null
                val group = chain.thisObject
                val title = readField(group, "title") as? String
                // 9.20/9.21 真机：真正的「更多服务」组 title 可能为空，但一定含「设置」/「联系客服」。
                val hasSettings = orig.any { readField(it, "title") == HOST_SETTINGS_TITLE }
                val hasContact = orig.any { readField(it, "title") == "联系客服" }
                // 只认真正有内容的「更多服务」组：9.21 本地默认组可能叫「推荐服务」；
                // 「其他设置」通常只有 1 条，不能插（否则同屏出现第二个入口）。
                // 9.24：用户把「更多服务」整组隐藏后，页面只剩本地装配的「其他设置」组
                // （里面是受保护的「设置」条目），入口必须能落到这个存活组，否则入口消失。
                val hit = title == MORE_SERVICES_TITLE || title == "其他设置" ||
                    ((hasSettings || hasContact) && orig.size >= 3)
                if (!hit) return@intercept orig
                // moduleType==2 的组（游戏中心）在 ViewModel 里会把 getItemList 的返回原地
                // clear()+addAll()，不能给它换成新 List；入口也不需要插在那里。
                if ((readField(group, "moduleType") as? Int) == 2) return@intercept orig
                val proto = orig.lastOrNull { it != null } ?: return@intercept orig
                val wantMusic = musicEnabled()
                val hasMenu = orig.any { isMenuEntry(it) }
                val hasMusic = orig.any { isMusicEntry(it) }
                if (hasMenu && (!wantMusic || hasMusic)) return@intercept orig
                if (v2ListProbe++ < 8) {
                    val st = Thread.currentThread().stackTrace.drop(3).take(6).joinToString(" <- ") {
                        it.className.substringAfterLast('.') + "#" + it.methodName
                    }
                    Logger.i("roam", "mine_entry v2list caller[$title]: $st")
                }
                // Compose 的 changed() 用 equals 判等：同内容的新 List 会让页面反复重组。
                // key = group 身份 + 原列表 size + 首尾条目身份 + 音乐开关状态；key 不变就复用同一份返回实例。
                val key = System.identityHashCode(group).toString() + ":" + orig.size + ":" +
                    System.identityHashCode(orig.firstOrNull()).toString() + ":" +
                    System.identityHashCode(proto) + ":" + (if (wantMusic) 1 else 0)
                val cached = synchronized(v2ListLock) {
                    if (key == v2ListKey) v2ListCached else null
                }
                if (cached != null) return@intercept cached
                val out = ArrayList<Any?>(orig.size + 2)
                out.addAll(orig)
                if (!wantMusic) out.removeAll { isMusicEntry(it) }
                val toAdd = ArrayList<Any>()
                if (!hasMenu) buildV2Entry(proto, 1)?.let { toAdd.add(it) }
                if (wantMusic && !hasMusic) buildV2Entry(proto, 2)?.let { toAdd.add(it) }
                if (toAdd.isEmpty()) return@intercept orig
                var at = insertionIndex(out)
                for (e in toAdd) {
                    out.add(at, e)
                    at++
                }
                synchronized(v2ListLock) {
                    v2ListKey = key
                    v2ListCached = out
                }
                Logger.i(
                    "roam",
                    "mine_entry v2list injected: group=[$title] size=${out.size} at=$at music=$wantMusic",
                )
                out
            }
        Logger.i("roam", "mine_entry v2list hooked: MenuGroupV2#getItemList")
        true
    }.onFailure { Logger.w("roam", "mine_entry v2list hook threw: ${it.javaClass.simpleName}: ${it.message}") }.getOrDefault(false)

    // ========================================================================
    // 旧管线：HomeUserCenterFragment#Uf(AccountMine) -> List<MenuGroup>
    // ========================================================================
    //
    // 9.21 真机实测：我的页仍会走 `tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment`，
    // 数据模型是旧 `com.bilibili.lib.homepage.mine.MenuGroup`（字段 public、itemList 是 ArrayList）。
    // 入口必须同时兼容这条管线，否则「设置」上面的「哔哩NP」不会出现。
    private const val LEGACY_FRAGMENT = "tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment"
    private const val SITE_LEGACY = 159

    @Volatile
    private var legacyProbe = 0

    private fun hookLegacyMineUpdate(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName(LEGACY_FRAGMENT, false, cl)
        // 9.21 的 `Uf` 是主数据入口；再兜住同类单参 AccountMine 方法（dg/ig/kg/ng 等），
        // 宿主重构入口名时仍能命中。全部按「方法返回后 f1 里有没有设置组」判断，幂等去重。
        val candidates = cls.declaredMethods.filter {
            !it.name.startsWith("<") && it.parameterCount == 1 &&
                it.parameterTypes[0].name.endsWith("AccountMine") &&
                it.returnType == Void.TYPE
        }
        Logger.i(
            "roam",
            "mine_entry legacy candidates=" + candidates.joinToString(",") { it.name },
        )
        if (candidates.isEmpty()) return@runCatching false
        var armed = 0
        for (m in candidates) {
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_LEGACY, "mine_entry_legacy_${m.name}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val frag = chain.thisObject
                            // 9.21 = f1；9.24 R8 重排后同一列表字段改名为 g1；9.25 叫 j1（List<MenuGroup>）。
                            val f1 = (readField(frag, "j1") as? MutableList<Any?>)
                                ?: (readField(frag, "g1") as? MutableList<Any?>)
                                ?: (readField(frag, "f1") as? MutableList<Any?>)
                            if (f1 != null) {
                                dumpLegacyGroups(f1)
                                injectLegacyGroups(f1, "f1")
                            }
                            // 9.24 的 RecyclerView 字段是 e1；9.25 重排为 h1（adapter 由 i1 持有）。
                            val adapter = readField(frag, "h1") ?: readField(frag, "e1")
                            val adapterList = readField(adapter, "a") as? MutableList<Any?>
                            if (adapterList != null && adapterList !== f1) {
                                injectLegacyGroups(adapterList, "adapter")
                            }
                            if (adapter != null) {
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    runCatching { CompatReflect.callMethod(adapter, "notifyDataSetChanged") }
                                }
                            }
                        }
                        r
                    }
                true
}.onFailure { Logger.w("roam", "mine_entry hook threw: ${it.javaClass.simpleName}: ${it.message}") }.getOrDefault(false)
            if (ok) armed++
        }
        if (armed > 0) Logger.i("roam", "mine_entry legacy hooked armed=$armed/${candidates.size}")
        armed > 0
    }.getOrElse {
        Logger.w("roam", "mine_entry legacy hook failed: ${it.javaClass.simpleName}: ${it.message}")
        false
    }

    /** 旧页条目点击：`HomeUserCenterFragment$e.c(MenuGroup$Item)`（以及 `b(Int,MenuGroup,Item)`）。 */
    private const val LEGACY_CALLBACK = "tv.danmaku.bili.ui.main2.mine.HomeUserCenterFragment\$e"
    private const val SITE_LEGACY_CLICK = 160

    private fun hookLegacyClick(xp: IHookBridge, cl: ClassLoader): Boolean = runCatching {
        var armed = 0
        fun hookOne(owner: Class<*>, m: java.lang.reflect.Method, selfIsFragment: Boolean) {
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_LEGACY_CLICK, "mine_entry_legacy_click_${m.name}"))
                    .intercept { chain ->
                        val item = chain.args.firstOrNull {
                            it != null && it.javaClass.name.endsWith("MenuGroup\$Item")
                        }
                        val kind = entryKind(item)
                        if (kind != 0) {
                            if (clickLogged.compareAndSet(false, true)) {
                                Logger.i("roam", "mine_entry legacy clicked kind=$kind (${m.name})")
                            }
                            val host = chain.thisObject
                            val frag = if (selfIsFragment) host else readField(host, "a")
                            val ctx = runCatching {
                                frag?.javaClass?.getMethod("getContext")?.invoke(frag) as? Context
                            }.getOrNull() ?: appContext
                            if (kind == 2) com.bilipnp.app.feature.music.MusicOverlay.show(ctx, cl)
                            else com.bilipnp.app.ui.nativeui.NativeMenuDialog.show(ctx, cl)
                            return@intercept null
                        }
                        chain.proceed()
                    }
                true
}.onFailure { Logger.w("roam", "mine_entry hook threw: ${it.javaClass.simpleName}: ${it.message}") }.getOrDefault(false)
            if (ok) armed++
        }
        val callback = runCatching { Class.forName(LEGACY_CALLBACK, false, cl) }.getOrNull()
        if (callback != null) {
            for (name in listOf("c", "b")) {
                val m = callback.declaredMethods.firstOrNull {
                    it.name == name && it.parameterTypes.any { p -> p.name.endsWith("MenuGroup\$Item") }
                } ?: continue
                hookOne(callback, m, selfIsFragment = false)
            }
        }
        // 注意：不要 hook `HomeUserCenterFragment.Wf(Item,Z)`。9.21 反编译确认它是
        // 「为每个带 uri 的条目注册路由处理器」的装配方法，页面加载时会对我们注入的
        // 「哔哩NP」条目自动调用一次 —— 挂它会在用户点「我的」页时自动打开模块菜单。
        // 真正的点击回调是 HomeUserCenterFragment$e.c/b，上面已经处理。
        if (armed > 0) Logger.i("roam", "mine_entry legacy click hooked armed=$armed")
        armed > 0
}.onFailure { Logger.w("roam", "mine_entry hook threw: ${it.javaClass.simpleName}: ${it.message}") }.getOrDefault(false)

    private fun dumpLegacyGroups(groups: List<*>) {
        if (legacyProbe++ > 3) return
        val text = groups.joinToString("|") { g ->
            val t = readField(g, "title") as? String ?: "?"
            val vt = readField(g, "viewType") ?: "?"
            val mt = readField(g, "moduleType") ?: "?"
            val items = readField(g, "itemList") as? List<*> ?: emptyList<Any>()
            "$t/vt=$vt/mt=$mt:${items.size}[" +
                items.joinToString(",") { readField(it, "title") as? String ?: "?" } + "]"
        }
        Logger.i("roam", "mine_entry legacy groups=${groups.size}: $text")
    }

    /** 往旧 `MenuGroup.itemList` 插入口（克隆同组最后一条，清掉原动作载荷）。 */
    private fun injectLegacyGroups(groups: List<Any?>, from: String): Boolean {
        val group = groups.firstOrNull { g ->
            val t = readField(g, "title") as? String
            if (t == MORE_SERVICES_TITLE || t == "其他设置") return@firstOrNull true
            val items = readField(g, "itemList") as? List<*> ?: return@firstOrNull false
            items.any { readField(it, "title") == HOST_SETTINGS_TITLE }
        } ?: return false
        val items = readField(group, "itemList") as? MutableList<Any?> ?: return false
        var changed = false
        if (!musicEnabled() && items.removeAll { isMusicEntry(it) }) changed = true
        val kinds = if (musicEnabled()) intArrayOf(2, 1) else intArrayOf(1)
        for (kind in kinds) {
            if (items.any { entryKind(it) == kind }) continue
            val proto = items.lastOrNull { it != null && entryKind(it) == 0 }
                ?: items.lastOrNull { it != null } ?: continue
            val item = newItem(items) ?: continue
            readField(proto, "type")?.let { t ->
                runCatching { item.javaClass.getField("type").set(item, t) }
            }
            val title = if (kind == 2) MUSIC_TITLE else entryTitle()
            set(item, "id", if (kind == 2) MUSIC_ID else ENTRY_ID)
            set(item, "title", title)
            set(item, "uri", if (kind == 2) MUSIC_URI else ENTRY_URI)
            set(item, "visible", 1)
            set(item, "localShow", true)
            set(item, "icon", appContext?.let { if (kind == 2) musicIconFileUrl(it) else entryIconFileUrl(it) } ?: "")
            for (f in listOf("commonOpItem", "itemMngResource", "redDotSecond")) {
                runCatching { item.javaClass.getField(f).set(item, null) }
            }
            set(item, "needLogin", 0)
            set(item, "redDot", 0)
            set(item, "globalRedDot", 0)
            set(item, "localRedDot", 0)
            val at = insertionIndex(items)
            if (runCatching { items.add(at, item) }.isSuccess) {
                changed = true
                Logger.i(
                    "roam",
                    "mine_entry legacy injected: group=[${readField(group, "title")}] via=$from " +
                        "title=$title items=${items.size} at=$at",
                )
            }
        }
        return changed
    }

    /** 9.21 Compose 条目点击：最终都走 `BLRouter.routeTo(RouteRequest, Context)`。 */
    private const val SITE_V2_CLICK = 158

    private fun hookV2Click(xp: IHookBridge, cl: ClassLoader): Boolean {
        var armed = 0
        // ① 稳定锚点：BLRouter（包名/类名跨版本稳定，7.4~9.21 都在）。
        runCatching {
            val routerCls = Class.forName("com.bilibili.lib.blrouter.BLRouter", false, cl)
            val reqCls = Class.forName("com.bilibili.lib.blrouter.RouteRequest", false, cl)
            val ctxCls = Class.forName("android.content.Context", false, cl)
            val m = routerCls.declaredMethods.firstOrNull {
                it.name == "routeTo" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == reqCls && it.parameterTypes[1] == ctxCls
            } ?: return@runCatching
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_V2_CLICK, "mine_entry_v2_router"))
                .intercept { chain ->
                    val request = chain.args.getOrNull(0)
                    val uri = runCatching {
                        request?.javaClass?.getMethod("getData")?.invoke(request)?.toString()
                    }.getOrNull()
                    if (uri == ENTRY_URI) {
                        if (clickLogged.compareAndSet(false, true)) {
                            Logger.i("roam", "mine_entry v2 clicked -> open module menu (BLRouter)")
                        }
                        com.bilipnp.app.ui.nativeui.NativeMenuDialog.show(
                            chain.args.getOrNull(1) as? Context, cl,
                        )
                        return@intercept okRouteResponse(cl, request)
                    }
                    if (uri == MUSIC_URI) {
                        Logger.i("roam", "mine_entry v2 clicked -> open music player (BLRouter)")
                        com.bilipnp.app.feature.music.MusicOverlay.show(
                            chain.args.getOrNull(1) as? Context, cl,
                        )
                        return@intercept okRouteResponse(cl, request)
                    }
                    chain.proceed()
                }
            armed++
        }.onFailure {
            Logger.w("roam", "mine_entry v2 router click hook failed: ${it.javaClass.simpleName}")
        }
        // ② 9.21 的菜单点击委托类 `csm1`（无包名）；找不到就靠 ① 兜底。
        runCatching {
            val cls = Class.forName("csm1", false, cl)
            val m = cls.declaredMethods.firstOrNull {
                it.name == "c" && it.parameterCount == 2 &&
                    it.parameterTypes[1].name.endsWith("MenuGroupV2\$Item")
            } ?: return@runCatching
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_V2_CLICK, "mine_entry_v2_click_delegate"))
                .intercept { chain ->
                    val item = chain.args.getOrNull(1)
                    val kind = entryKind(item)
                    if (kind == 2) {
                        Logger.i("roam", "mine_entry v2 clicked -> open music player (delegate)")
                        com.bilipnp.app.feature.music.MusicOverlay.show(
                            chain.args.getOrNull(0) as? Context, cl,
                        )
                        return@intercept null
                    }
                    if (kind == 1) {
                        if (clickLogged.compareAndSet(false, true)) {
                            Logger.i("roam", "mine_entry v2 clicked -> open module menu (delegate)")
                        }
                        com.bilipnp.app.ui.nativeui.NativeMenuDialog.show(
                            chain.args.getOrNull(0) as? Context, cl,
                        )
                        return@intercept null
                    }
                    chain.proceed()
                }
            armed++
        }.onFailure {
            Logger.w("roam", "mine_entry v2 delegate hook failed: ${it.javaClass.simpleName}")
        }
        if (armed > 0) Logger.i("roam", "mine_entry v2 click hooked armed=$armed")
        return armed > 0
    }

    /** 给 BLRouter 返回一个合法的 OK 响应；构造失败就返回 null（`csm1.c` 忽略返回值）。 */
    private fun okRouteResponse(cl: ClassLoader, request: Any?): Any? = runCatching {
        if (request == null) return null
        val respCls = Class.forName("com.bilibili.lib.blrouter.RouteResponse", false, cl)
        val codeCls = Class.forName("com.bilibili.lib.blrouter.RouteResponse\$Code", false, cl)
        val ok = codeCls.getField("OK").get(null)
        respCls.getConstructor(codeCls, request.javaClass).newInstance(ok, request)
    }.getOrNull()

    /** 用同组第一条做模板克隆，再覆盖 title/uri/id/icon。[kind]：1=哔哩NP，2=音乐播放器。 */
    private fun buildV2Entry(proto: Any?, kind: Int): Any? {
        val p = proto ?: return null
        val title = if (kind == 2) MUSIC_TITLE else entryTitle()
        val id = if (kind == 2) MUSIC_ID else ENTRY_ID
        val uri = if (kind == 2) MUSIC_URI else ENTRY_URI
        val item = cloneV2Item(p, title, id, uri) ?: return null
        // ★ Kotlin data class 的字段都是 private final，`getField` 只能拿 public → 必须强开声明字段。
        setForce(item, "icon", appContext?.let { if (kind == 2) musicIconFileUrl(it) else entryIconFileUrl(it) } ?: "")
        setForce(item, "visible", 1)
        setForce(item, "localShow", true)
        setForce(item, "localDefault", false)
        setForce(item, "localRedDot", 0)
        setForce(item, "redDot", 0)
        setForce(item, "globalRedDot", 0)
        // 克隆体不能继承模板的跳转/角标载荷，否则点击会执行「设置」或「联系客服」的原动作。
        setForce(item, "commonOpItem", null)
        setForce(item, "itemMngResource", null)
        setForce(item, "redDotSecond", null)
        setForce(item, "tempIcon", "")
        setForce(item, "iconResId", 0)
        setForce(item, "needLogin", 0)
        setForce(item, "dismissRedDotOnClicked", false)
        setForce(item, "redDotRorNew", false)
        setForce(item, "isReportMngResourceId", false)
        // 组内可能按 bizKey 去重；克隆体与模板同 bizKey 会被丢掉。
        setForce(item, "bizKey", if (kind == 2) "bilinp_music" else "bilinp_entry")
        Logger.i(
            "roam",
            "mine_entry v2list item: title=" + readField(item, "title") +
                " uri=" + readField(item, "uri") +
                " id=" + readField(item, "id") +
                " biz=" + readField(item, "bizKey") +
                " vis=" + readField(item, "visible") +
                " show=" + readField(item, "localShow") +
                " type=" + readField(item, "type"),
        )
        return item
    }

    /** 强开声明字段写入（沿继承链；private final 也能写）。 */
    private fun setForce(target: Any?, field: String, value: Any?) {
        if (target == null) return
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
            val hit = runCatching {
                cls!!.getDeclaredField(field).apply { isAccessible = true }.set(target, value)
                true
}.onFailure { Logger.w("roam", "mine_entry hook threw: ${it.javaClass.simpleName}: ${it.message}") }.getOrDefault(false)
            if (hit) return
            cls = cls.superclass
        }
    }


    /** 无参构造 + 逐字段复制（MenuGroupV2$Item 有 no-arg ctor，字段可反射写）。 */
    private fun cloneV2Item(proto: Any, title: String, id: Long, uri: String): Any? = runCatching {
        val cls = proto.javaClass
        val copy = cls.getDeclaredConstructor().newInstance()
        for (f in cls.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            val v = f.get(proto)
            when (f.name) {
                "title" -> f.set(copy, title)
                "uri" -> f.set(copy, uri)
                "id" -> f.set(copy, id)
                else -> f.set(copy, v)
            }
        }
        copy
    }.onFailure {
        Logger.w("roam", "mine_entry v2 clone err=" + it.javaClass.simpleName + ":" + it.message)
    }.getOrNull()

    // 图标数据 --------------------------------------------------------------

    /** 绑定后兜底设图（真图异步加载完成后会覆盖，两者都是同一张图，无副作用）。 */
    private fun hookIconBind(xp: IHookBridge, cl: ClassLoader): Int {
        var armed = 0
        for (name in listOf(
            "tv.danmaku.bili.ui.main2.mine.holder.f",
            "tv.danmaku.bili.ui.main2.mine.holder.d",
            "tv.danmaku.bili.ui.main2.mine.holder.a",
        )) {
            val cls = runCatching { Class.forName(name, false, cl) }.getOrNull() ?: continue
            val m = cls.declaredMethods.firstOrNull {
                it.name == "d2" && it.parameterCount == 2 &&
                    it.parameterTypes[0].name.endsWith("MenuGroup\$Item")
            } ?: continue
            m.isAccessible = true
            runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG/icon:${cls.simpleName}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val holder = chain.thisObject ?: return@runCatching
                            val kind = entryKind(readField(holder, "a"))
                            if (kind == 0) return@runCatching
                            val n = bindCount.incrementAndGet()
                            // ★ 2026-10-21 真机取证（截屏 + 像素测量）：
                            //   ① 绑定后直接 `setImageDrawable`（本段）是唯一能让**我们自己这张图**上屏的路；
                            //   ② 但宿主这个图标槽自带 tint（深色近白 / 浅色深灰），会把用户给的**粉色**图
                            //      冲成中性灰（实测 avgRGB 194,194,195），而**同一排宿主自己的图标是粉的**
                            //      （实测 设置/客服/听视频 avgRGB≈211~217,88~101,131~136）⇒ 观感「不是一套」的
                            //      根因就是这层 tint，所以设图前先把 tint 清掉；
                            //   ③ 用户这张图是**满幅**的（96×96 里墨迹占 0,1-95,95），直接铺满槽位会比
                            //      同排宿主图标大一圈（实测 82px vs 60~72px）⇒ 按 [ICON_INK_RATIO] 收进来。
                            val iv = (readField(holder, "f") ?: readField(holder, "e")) as? android.widget.ImageView
                            if (iv != null) {
                                runCatching { iv.imageTintList = null }
                                runCatching { iv.colorFilter = null }
                                iv.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                                // ★ 2026-10-21 真机取证：绑定后**同一帧**直接 setImageDrawable 会被宿主的
                                //   异步取图回调（item.icon 为空 ⇒ 加载失败 ⇒ 回落到灰度占位图）覆盖掉，
                                //   屏幕上留下的是宿主的灰色占位图标。所以① 等一帧（拿到真实控件尺寸）、
                                //   ② 再晚一点补一次，压过那次失败回调。
                                val apply = Runnable {
                                    val side = if (iv.width > 0) iv.width else 120
                                    val bmp = (if (kind == 2) paddedMusicIcon(side) else paddedIcon(side)) ?: return@Runnable
                                    val d = android.graphics.drawable.BitmapDrawable(iv.context.resources, bmp)
                                    d.setBounds(0, 0, bmp.width, bmp.height)
                                    runCatching { iv.imageTintList = null }
                                    runCatching { iv.colorFilter = null }
                                    iv.setImageDrawable(d)
                                }
                                iv.post(apply)
                                iv.postDelayed(apply, 350)
                                if (bindLogged.compareAndSet(false, true)) {
                                    Logger.i(
                                        "roam",
                                        "mine_entry bind seen (holder=${holder.javaClass.simpleName}) total=$n " +
                                            "iv=true tintCleared=${iv.imageTintList == null} " +
                                            "viewW=${iv.width}(deferred)",
                                    )
                                }
                            }
                        }
                        r
                    }
                armed++
            }
        }
        return armed
    }

    // 点击 ------------------------------------------------------------------

    /** 点击：`mine.holder.a#onClick(View)`（两种样式的 holder 都 super 到这里，真机确证命中）。 */
    private fun hookClick(xp: IHookBridge, cl: ClassLoader): Boolean {
        val cls = runCatching {
            Class.forName("tv.danmaku.bili.ui.main2.mine.holder.a", false, cl)
        }.getOrNull() ?: return false
        val m = cls.declaredMethods.firstOrNull {
            it.name == "onClick" && it.parameterCount == 1 &&
                it.parameterTypes[0].name == "android.view.View"
        } ?: return false
        m.isAccessible = true
        return runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG/click"))
                .intercept { chain ->
                    val self = chain.thisObject
                    val kind = entryKind(readField(self, "a"))
                    if (kind != 0) {
                        if (clickLogged.compareAndSet(false, true)) {
                            Logger.i("roam", "mine_entry clicked kind=$kind")
                        }
                        val ctx = (chain.args.firstOrNull() as? android.view.View)?.context ?: contextOf(self)
                        if (kind == 2) com.bilipnp.app.feature.music.MusicOverlay.show(ctx, cl)
                        else com.bilipnp.app.ui.nativeui.NativeMenuDialog.show(ctx, cl)
                        return@intercept null
                    }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
    }

    // 插入 ------------------------------------------------------------------

    /** 列表样式：解析出口那份 `MenuGroup.itemList`（调用点见 `JsonHookFeature` 的 `ACCOUNT_MINE`）。 */
    @Suppress("UNCHECKED_CAST")
    internal fun injectEntry(mine: Any) {
        val sections = runCatching {
            mine.javaClass.getField("sectionListV2").get(mine) as? List<Any?>
        }.getOrNull() ?: return
        moreServicesItems(sections)?.let { injectInto(it, "json") }
    }

    /**
     * 供 [MinePurifyFeature] 在 `M0` 里**先插入口、再过滤合并**（2026-10-22：
     * 反之会在「更多服务」被并入上一个网格后拿到空列表、入口无处可插 ⇒ 首屏缺入口）。
     */
    internal fun injectIntoForPurify(items: MutableList<Any?>): Boolean = injectInto(items, "M0")

    /**
     * 把一个入口条目补进**任意**列表（供 [MinePurifyFeature.ensureEntryInVisibleGrid] 调）。
     *
     * 与 [injectInto] 同一套字段与幂等判定，只是不写"通过哪个入口插入"的日志噪声。
     */
    internal fun reinjectInto(items: MutableList<Any?>): Boolean = injectInto(items, "grid")

    /**
     * 目标分区：**只**认标题逐字等于「更多服务」的那个；
     * 找不到就返回 null（不插）。
     *
     * ★ 2026-10-21 真机：早先这里有个「否则第一个有内容的」fallback，会把入口插进
     * 「我的」页顶部快捷入口分区（离线缓存那一排），那一排被挤到放不下 ⇒ 图标堆一起、文字渲染不出来。
     * 现在宁可没有入口，也不许插到别的分区。
     */
    @Suppress("UNCHECKED_CAST")
    private fun moreServicesItems(sections: List<Any?>): MutableList<Any?>? {
        for (section in sections) {
            if (section == null) continue
            val title = runCatching { section.javaClass.getField("title").get(section) as? String }.getOrNull()
            if (title != MORE_SERVICES_TITLE) continue
            val list = runCatching {
                section.javaClass.getField("itemList").get(section) as? MutableList<Any?>
            }.getOrNull() ?: return null
            return if (list.isNotEmpty()) list else null
        }
        return null
    }

    // 杂项 ------------------------------------------------------------------

    /**
     * 拿一个**能弹 Dialog 的 Context**。
     *
     *
     * 根因：这里原来先试 `holder.getClass().getMethod("getContext")` —— 但
     * `RecyclerView.ViewHolder` **没有** `getContext()`（那是 `View` 的方法），反射必然失败，
     * 于是退回 `appContext`（Application）。`NativeMenuDialog.show` 沿 `ContextWrapper`
     * 链找不到 Activity ⇒ 返回 false ⇒ 走 fallback `startActivity(设置页 Intent)`，
     * 宿主设置页再把它自己换成模块菜单 —— 用户看到的就是「先闪一下 B 站设置」。
     *
     * 正确顺序：`holder.itemView.context`（ViewHolder 的 View，一定是 Activity）
     * → `holder` 自身若就是 Context → 最后才退回 appContext。
     */
    private fun contextOf(holder: Any?): Context? {
        // ① ViewHolder.itemView.context（最可靠：RecyclerView 的 View 一定挂在 Activity 上）
        (readField(holder, "itemView") as? android.view.View)?.context?.let { return it }
        // ② holder 自身是 Context（少数自定义 holder 会这样）
        if (holder is Context) return holder
        // ③ 兜底：反射 getContext（有的 holder 自己实现了这个方法）
        holder?.let {
            runCatching { it.javaClass.getMethod("getContext").invoke(it) as? Context }.getOrNull()
        }?.let { return it }
        return appContext
    }
}
