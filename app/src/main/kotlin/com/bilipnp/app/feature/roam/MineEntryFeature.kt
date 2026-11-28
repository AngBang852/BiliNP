package com.bilipnp.app.feature.roam

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把**模块自己的 drawable** 注入宿主 Resources，拿到真实资源 id —— 老漫游同款（`Tj.java:50`）：
 * ```
 * AssetManager assets = context.getResources().getAssets();
 * XposedHelpers.callMethod(assets, "addAssetPath", moduleApkPath);
 * ```
 * 拿到 id 后交给宿主控件自己画：不落盘、不走 `file://`、不自行着色，
 * 观感与宿主原生图标完全一致（用户要的「正常图标模式」）。
 *
 * 模块 APK 路径：宿主进程里 `PackageManager`（模块在 user 150）、`/data/app`（SELinux）、
 * `codeSource`（框架 dex 注入，为 null）三条都拿不到 ⇒ 改成**从自己 ClassLoader 的 dexElements 里取**：
 * 我们的类一定来自模块 APK，那条路径就在其中。
 */
internal object ModuleRes {

    @Volatile
    private var cachedApk: String? = null


    private val logged = AtomicBoolean(false)


    private fun apkPath(): String? {
        cachedApk?.let { return it }
        var cl: ClassLoader? = ModuleRes::class.java.classLoader
        while (cl != null) {
            val pathList = runCatching {
                Class.forName("dalvik.system.BaseDexClassLoader")
                    .getField("pathList").apply { isAccessible = true }.get(cl)
            }.getOrNull()
            if (pathList != null) {
                val elements = runCatching {
                    pathList.javaClass.getField("dexElements").apply { isAccessible = true }
                        .get(pathList) as? Array<*>
                }.getOrNull()
                val paths = elements?.mapNotNull { el ->
                    el?.let { runCatching { it.javaClass.getField("path").get(it) as? String }.getOrNull() }
                }.orEmpty()
                if (paths.isNotEmpty() && logged.compareAndSet(false, true)) {
                    Logger.i("roam", "module_res dex paths=${paths.joinToString("|")}")
                }
                paths.firstOrNull { p ->
                    p.endsWith(".apk", true) && File(p).isFile &&
                        (p.contains("angbang852", true) || p.contains("bilipnp", true))
                }?.let {
                    cachedApk = it
                    if (logged.compareAndSet(false, true)) {
                        Logger.i("roam", "module_res dex paths=${paths.joinToString("|")}")
                    }
                    return it
                }
            }
            cl = cl.parent
        }
        return null
    }
}

/**
 * 「我的」页的模块入口（站点 138）—— **用用户提供的图标**，菜单本身不动。
 *
 * ## 形态（老漫游同款入口 + 现有菜单）
 *
 * 老漫游帮助文案（`jadx-biliroaming\resources\res\values\strings.xml` 的 `_0x230700a2`）：
 * > 进入【我的】页面，就能看到【哔哩漫游设置】
 *
 * ⇒ 入口 = 「我的」页里一条「哔哩NP」条目，点它进模块菜单（由前台 Activity 打开模块网页，
 * 该链路早先已真机验证可用）。菜单结构不做任何改动。
 *
 * ## 图标（用户给的透明图标，用户 2026-10-21：我给图标了，就用它）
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

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 138
    internal const val SIG = "roam.mine_entry(我的页入口)"

    internal const val ENTRY_TITLE = "哔哩NP"
    internal const val ENTRY_URI = "bilipnp://menu"
    internal const val ENTRY_ID = -20261021L
    internal const val MORE_SERVICES_TITLE = "更多服务"

    /**
     * 图标墨迹占图标槽位的比例。
     *
     * 真机实测（2026-10-21，截屏后按像素量）：宿主「更多服务」列表里的图标槽约 82px，
     * 宿主自己的图标墨迹 60~78px（客服 66、听视频 62、设置 78）；用户给的图是满幅的（96/96），
     * 直接铺满会明显比同排大一圈。取 0.78 ⇒ 墨迹 ≈ 64px，落在宿主区间内。
     */
    private const val ICON_INK_RATIO = 0.78f

    /** 入口图标（96×96 PNG 的 Base64；由 `图标\透明android-icons.zip` 的 192 图缩放而来）。 */
    private val ENTRY_ICON_B64: String =
        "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"

    @Volatile
    private var appContext: Context? = null

    /** 落盘图标的 `file://` 地址（缓存）。 */
    @Volatile
    private var cachedFileUrl: String? = null

    /** 我们的条目被 holder 绑定了几次（这一屏出现几次）。 */
    private val bindCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val bindLogged = AtomicBoolean(false)

    /** 宫格诊断是否已留痕（适配器里我们的条目数）。 */
    private val gridDiag = AtomicBoolean(false)
    /** 已 dump 过的分区标题（取证只打一次）。 */
    private val dumpSeen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val injectedLogged = AtomicBoolean(false)
    private val clickLogged = AtomicBoolean(false)

    /** 防递归：注入后的那次 notifyDataSetChanged 只排一次（避免 layout→M0→notify 死循环）。 */
    private val notifyGuard = AtomicBoolean(false)

    /**
     * **入口自愈的重试时刻**（2026-11-11 用户：「模块入口有时不出现需要换页面才出现」）。
     *
     * 首屏 `M0` 常常早于适配器 attach / 早于数据落进 `b`，一次性 notify 未必赶上这一帧；
     * 这里在 0 / 150 / 400 / 900 / 1800ms 各查一次，缺了就补、补了就 notify，
     * 已有就立刻停 —— 覆盖「慢机型 + 首屏」和「切回来重建」两种情况。
     */
    private val HEAL_DELAYS_MS = longArrayOf(0L, 150L, 400L, 900L, 1800L)

    /** 自愈节流（同一个适配器 2s 内只排一轮）。 */
    private val healLock = Any()
    @Volatile private var healAdapter: Any? = null
    @Volatile private var healAt: Long = 0L

    /** install 级幂等守卫（2026-10-22：Module.kt 早装一次、registerFeatures 再装一次）。 */
    private val installedGuard = AtomicBoolean(false)

    internal fun install(xp: XposedInterface, cl: ClassLoader, ctx: Context? = null) {
        if (ctx != null) appContext = ctx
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

    private fun hookV2ItemList(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val cls = Class.forName(V2_GROUP, false, cl)
        val m = cls.declaredMethods.firstOrNull {
            it.name == "getItemList" && it.parameterCount == 0 &&
                java.util.List::class.java == it.returnType
        } ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2_ITEM_LIST, "mine_entry_v2_getItemList"))
            .intercept { chain ->
                val orig = chain.proceed() as? List<*> ?: return@intercept null
                val group = chain.getThisObject()
                val title = readField(group, "title") as? String
                // 9.20/9.21 真机：真正的「更多服务」组 title 可能为空，但一定含「设置」/「联系客服」。
                val hasSettings = orig.any { readField(it, "title") == HOST_SETTINGS_TITLE }
                val hasContact = orig.any { readField(it, "title") == "联系客服" }
                // 只认真正有内容的「更多服务」组：9.21 本地默认组可能叫「推荐服务」；
                // 「其他设置」通常只有 1 条，不能插（否则同屏出现第二个入口）。
                val hit = title == MORE_SERVICES_TITLE ||
                    ((hasSettings || hasContact) && orig.size >= 3)
                if (!hit) return@intercept orig
                if (orig.any { isOurs(it) }) return@intercept orig
                // moduleType==2 的组（游戏中心）在 ViewModel 里会把 getItemList 的返回原地
                // clear()+addAll()，不能给它换成新 List；入口也不需要插在那里。
                if ((readField(group, "moduleType") as? Int) == 2) return@intercept orig
                val proto = orig.lastOrNull { it != null } ?: return@intercept orig
                if (v2ListProbe++ < 8) {
                    val st = Thread.currentThread().stackTrace.drop(3).take(6).joinToString(" <- ") {
                        it.className.substringAfterLast('.') + "#" + it.methodName
                    }
                    Logger.i("roam", "mine_entry v2list caller[$title]: $st")
                }
                // Compose 的 changed() 用 equals 判等：同内容的新 List 会让页面反复重组。
                // key = group 身份 + 原列表 size + 首尾条目身份；key 不变就复用同一份返回实例。
                val key = System.identityHashCode(group).toString() + ":" + orig.size + ":" +
                    System.identityHashCode(orig.firstOrNull()).toString() + ":" +
                    System.identityHashCode(proto)
                val cached = synchronized(v2ListLock) {
                    if (key == v2ListKey) v2ListCached else null
                }
                if (cached != null) return@intercept cached
                val entry = buildV2Entry(proto) ?: return@intercept orig
                val out = ArrayList<Any?>(orig.size + 1)
                out.addAll(orig)
                val at = insertionIndex(out)
                out.add(at, entry)
                synchronized(v2ListLock) {
                    v2ListKey = key
                    v2ListCached = out
                }
                Logger.i(
                    "roam",
                    "mine_entry v2list injected: group=[$title] size=${out.size} at=$at",
                )
                out
            }
        Logger.i("roam", "mine_entry v2list hooked: MenuGroupV2#getItemList")
        true
    }.getOrDefault(false)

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

    private fun hookLegacyMineUpdate(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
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
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_LEGACY, "mine_entry_legacy_${m.name}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val frag = chain.getThisObject()
                            val f1 = readField(frag, "f1") as? MutableList<Any?>
                            if (f1 != null) {
                                dumpLegacyGroups(f1)
                                injectLegacyGroups(f1, "f1")
                            }
                            val adapter = readField(frag, "e1")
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
            }.getOrDefault(false)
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

    private fun hookLegacyClick(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        var armed = 0
        fun hookOne(owner: Class<*>, m: java.lang.reflect.Method, selfIsFragment: Boolean) {
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_LEGACY_CLICK, "mine_entry_legacy_click_${m.name}"))
                    .intercept { chain ->
                        val item = chain.args.firstOrNull {
                            it != null && it.javaClass.name.endsWith("MenuGroup\$Item")
                        }
                        if (isOurs(item)) {
                            if (clickLogged.compareAndSet(false, true)) {
                                Logger.i("roam", "mine_entry legacy clicked -> open module menu (${m.name})")
                            }
                            val host = chain.thisObject
                            val frag = if (selfIsFragment) host else readField(host, "a")
                            val ctx = runCatching {
                                frag?.javaClass?.getMethod("getContext")?.invoke(frag) as? Context
                            }.getOrNull() ?: appContext
                            com.bilipnp.app.ui.nativeui.NativeMenuDialog.show(ctx, cl)
                            return@intercept null
                        }
                        chain.proceed()
                    }
                true
            }.getOrDefault(false)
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
        val frag = runCatching { Class.forName(LEGACY_FRAGMENT, false, cl) }.getOrNull()
        if (frag != null) {
            val wf = frag.declaredMethods.firstOrNull {
                it.name == "Wf" && it.parameterCount >= 1 &&
                    it.parameterTypes[0].name.endsWith("MenuGroup\$Item")
            }
            if (wf != null) hookOne(frag, wf, selfIsFragment = true)
        }
        if (armed > 0) Logger.i("roam", "mine_entry legacy click hooked armed=$armed")
        armed > 0
    }.getOrDefault(false)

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
        if (items.any { isOurs(it) }) return false
        val proto = items.lastOrNull { it != null } ?: return false
        val item = newItem(items) ?: return false
        readField(proto, "type")?.let { t ->
            runCatching { item.javaClass.getField("type").set(item, t) }
        }
        set(item, "id", ENTRY_ID)
        set(item, "title", ENTRY_TITLE)
        set(item, "uri", ENTRY_URI)
        set(item, "visible", 1)
        set(item, "localShow", true)
        set(item, "icon", appContext?.let { entryIconFileUrl(it) } ?: "")
        for (f in listOf("commonOpItem", "itemMngResource", "redDotSecond")) {
            runCatching { item.javaClass.getField(f).set(item, null) }
        }
        set(item, "needLogin", 0)
        set(item, "redDot", 0)
        set(item, "globalRedDot", 0)
        set(item, "localRedDot", 0)
        val at = insertionIndex(items)
        if (!runCatching { items.add(at, item) }.isSuccess) return false
        Logger.i(
            "roam",
            "mine_entry legacy injected: group=[${readField(group, "title")}] via=$from " +
                "items=${items.size} at=$at",
        )
        return true
    }

    /** 9.21 Compose 条目点击：最终都走 `BLRouter.routeTo(RouteRequest, Context)`。 */
    private const val SITE_V2_CLICK = 158

    private fun hookV2Click(xp: XposedInterface, cl: ClassLoader): Boolean {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_V2_CLICK, "mine_entry_v2_click_delegate"))
                .intercept { chain ->
                    if (isOurs(chain.args.getOrNull(1))) {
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

    /** 用同组第一条做模板克隆，再覆盖 title/uri/id/icon。 */
    private fun buildV2Entry(proto: Any?): Any? {
        val p = proto ?: return null
        val item = cloneV2Item(p, ENTRY_TITLE, ENTRY_ID, ENTRY_URI) ?: return null
        // ★ Kotlin data class 的字段都是 private final，`getField` 只能拿 public → 必须强开声明字段。
        setForce(item, "icon", appContext?.let { entryIconFileUrl(it) } ?: "")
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
        setForce(item, "bizKey", "bilinp_entry")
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
            }.getOrDefault(false)
            if (hit) return
            cls = cls.superclass
        }
    }

    /** MenuGroupV2$Item.copy(...)：若 UI 复制条目，这里能改到真正的渲染对象。 */
    private const val V2_ITEM = "com.bilibili.lib.homepage.mine.MenuGroupV2\$Item"
    private const val SITE_V2_ITEM = 151

    @Volatile
    private var itemCopyProbe = 0

    private fun hookV2ItemCopy(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_ITEM, false, cl)
        val m = c.declaredMethods.firstOrNull {
            it.name == "copy" && it.parameterCount >= 10 &&
                it.returnType.name == V2_ITEM
        } ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2_ITEM, "mine_entry_v2_item_copy"))
            .intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val v = r ?: return@runCatching
                    val t = (readField(v, "title") as? String).orEmpty()
                    if (itemCopyProbe++ < 8) {
                        Logger.i("roam", "mine_entry v2 item copy title=" + t)
                    }
                    if (t == "联系客服") {
                        set(v, "title", ENTRY_TITLE)
                        set(v, "uri", ENTRY_URI)
                        set(v, "id", ENTRY_ID)
                        Logger.i("roam", "mine_entry v2 item copy rewritten -> $ENTRY_TITLE")
                    }
                }
                r
            }
        Logger.i("roam", "mine_entry v2 item copy hooked")
        true
    }.getOrDefault(false)

    /** pl62$a.deserialize：本地「更多服务」行的反序列化入口。 */
    private const val V2_ROWS_SER = "pl62\$a"
    private const val SITE_V2_ROWS_SER = 152

    @Volatile
    private var rowsSerProbe = 0

    private fun hookV2RowsSerializer(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_ROWS_SER, false, cl)
        val m = c.declaredMethods.firstOrNull {
            it.name == "deserialize" && it.parameterCount == 1
        } ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2_ROWS_SER, "mine_entry_v2_rows_ser"))
            .intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    val v = r ?: return@runCatching
                    if (!v.javaClass.name.endsWith("pl62")) return@runCatching
                    val f = v.javaClass.getDeclaredField("b")
                    f.isAccessible = true
                    @Suppress("UNCHECKED_CAST")
                    val list = f.get(v) as? MutableList<Any?> ?: return@runCatching
                    if (rowsSerProbe++ > 3) return@runCatching
                    val proto = list.lastOrNull() ?: return@runCatching
                    val clone = proto.javaClass.getDeclaredConstructor().newInstance()
                    for (pf in proto.javaClass.declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(pf.modifiers)) continue
                        pf.isAccessible = true
                        val pv = pf.get(proto)
                        when (pf.name) {
                            "a" -> pf.set(clone, ENTRY_TITLE)
                            "b" -> pf.set(clone, ENTRY_URI)
                            else -> pf.set(clone, pv)
                        }
                    }
                    list.add(0, clone)
                    Logger.i("roam", "mine_entry v2 rows ser injected size=" + list.size)
                }
                r
            }
        Logger.i("roam", "mine_entry v2 rows serializer hooked")
        true
    }.getOrDefault(false)

    /** mineV2 状态入口：A1(mineV2/j) 是 ViewModel 接收数据的落点（诊断用）。 */
    private const val V2_VM = "tv.danmaku.bili.ui.main2.mineV2.MineUserCenterViewModelV2"
    private const val SITE_V2_STATE = 141

    private fun hookV2State(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_VM, false, cl)
        val m = c.declaredMethods.firstOrNull { it.name == "A1" && it.parameterCount == 1 }
            ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2_STATE, "mine_entry_v2_state"))
            .intercept { chain ->
                chain.proceed()
                runCatching {
                    val j = chain.getArg(0) ?: return@runCatching
                    val sb = StringBuilder("mine_entry v2 state " + j.javaClass.name + ": ")
                    for (f in j.javaClass.declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                        f.isAccessible = true
                        val v = f.get(j)
                        val desc = when (v) {
                            is List<*> -> "List(" + v.size + ")=" +
                                v.take(3).joinToString(",") { it?.javaClass?.simpleName ?: "null" }
                            null -> "null"
                            else -> v.javaClass.simpleName
                        }
                        sb.append(f.name).append('=').append(desc).append("; ")
                    }
                    Logger.i("roam", sb.toString())
                }
            }
        Logger.i("roam", "mine_entry v2 state hooked: $V2_VM#A1")
        true
    }.getOrDefault(false)

    /** mineV2 的 Flow collector：emit/a 收到的是 Compose 列表的上游数据。 */
    private const val V2_COLLECTOR =
        "tv.danmaku.bili.ui.main2.mineV2.MineUserCenterViewModelV2\$1\$1"
    private const val SITE_V2_FLOW = 142

    private fun hookV2Flow(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_COLLECTOR, false, cl)
        var armed = 0
        for (name in listOf("emit", "a")) {
            val m = c.declaredMethods.firstOrNull { it.name == name && it.parameterCount >= 1 }
                ?: continue
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_V2_FLOW, "mine_entry_v2_flow#" + name))
                    .intercept { chain ->
                        runCatching {
                            val v = chain.getArg(0)
                            Logger.i(
                                "roam",
                                "mine_entry v2 flow $name arg=" + (v?.javaClass?.name ?: "null") +
                                    " isList=" + (v is List<*>),
                            )
                            if (v is List<*>) injectV2(v)
                        }
                        chain.proceed()
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        if (armed > 0) Logger.i("roam", "mine_entry v2 flow hooked: $V2_COLLECTOR armed=$armed")
        armed > 0
    }.getOrDefault(false)

    /** Compose 渲染入口：MineNormalModuleGroupKt.e/i 直接吃 List<MenuGroupV2$Item>。 */
    private const val V2_GROUP_KT =
        "tv.danmaku.bili.ui.main2.mineV2.ui.menuGroups.MineNormalModuleGroupKt"
    private const val SITE_V2_RENDER = 143

    private fun hookV2Render(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_GROUP_KT, false, cl)
        var armed = 0
        for (name in listOf("e", "i", "f")) {
            val m = c.declaredMethods.firstOrNull {
                it.name == name && it.parameterTypes.any { t ->
                    java.util.List::class.java == t || t.name.endsWith("MenuGroupV2")
                }
            } ?: continue
            m.isAccessible = true
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_V2_RENDER, "mine_entry_v2_render#" + name))
                    .intercept { chain ->
                        runCatching {
                            for (idx in 0 until m.parameterCount) {
                                val v = chain.getArg(idx)
                                if (v is List<*>) {
                                    Logger.i(
                                        "roam",
                                        "mine_entry v2 render $name list=${v.size} " +
                                            "first=" + v.firstOrNull()?.javaClass?.simpleName,
                                    )
                                    injectV2Items(v)
                                } else if (v != null && v.javaClass.name.endsWith("MenuGroupV2")) {
                                    val items = (readField(v, "itemList") as? List<*>)
                                    if (items != null) {
                                        Logger.i(
                                            "roam",
                                            "mine_entry v2 render $name group items=${items.size}",
                                        )
                                        injectV2Items(items)
                                    }
                                }
                            }
                        }
                        chain.proceed()
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        if (armed > 0) Logger.i("roam", "mine_entry v2 render hooked: armed=$armed")
        armed > 0
    }.getOrDefault(false)

    /** 往 Compose 的 item 列表里插一条（幂等）。 */
    private fun injectV2Items(raw: List<*>) {
        val first = raw.firstOrNull() ?: return
        if (!first.javaClass.name.endsWith("MenuGroupV2\$Item")) return
        if (raw.any { (readField(it, "uri") as? String) == ENTRY_URI }) return
        val proto = raw.lastOrNull() ?: return
        val cloned = cloneV2Item(proto, ENTRY_TITLE, ENTRY_ID, ENTRY_URI) ?: return
        @Suppress("UNCHECKED_CAST")
        runCatching { (raw as MutableList<Any?>).add(0, cloned) }
        Logger.i("roam", "mine_entry v2 render injected items=${raw.size}")
    }

    /** 9.20.0 缓存预热入口：preloadFromCacheV2 的返回/字段是 Compose 列表的候选来源。 */
    private const val V2_PRELOAD_KT = "tv.danmaku.bili.ui.main2.mineV2.MineUserCenterViewModelV2Kt"
    private const val SITE_V2_PRELOAD = 144

    private fun hookV2Preload(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_PRELOAD_KT, false, cl)
        val m = c.declaredMethods.firstOrNull { it.name == "preloadFromCacheV2" }
            ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2_PRELOAD, "mine_entry_v2_preload"))
            .intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    Logger.i(
                        "roam",
                        "mine_entry v2 preload ret=" + (r?.javaClass?.name ?: "null"),
                    )
                    val v = r ?: return@runCatching
                    for (f in v.javaClass.declaredFields) {
                        if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                        f.isAccessible = true
                        val fv = f.get(v)
                        if (fv is List<*>) {
                            Logger.i(
                                "roam",
                                "mine_entry v2 preload field " + f.name + " size=" + fv.size +
                                    " first=" + (fv.firstOrNull()?.javaClass?.name ?: "null"),
                            )
                        }
                    }
                }
                r
            }
        Logger.i("roam", "mine_entry v2 preload hooked")
        true
    }.getOrDefault(false)

    /** AccountMineV2 事件包装：j$k.<init>(AccountMineV2) 是数据进入 Compose 前的落点。 */
    private const val V2_EVENT = "tv.danmaku.bili.ui.main2.mineV2.j\$k"
    private const val SITE_V2_EVENT = 145

    private fun hookV2Event(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_EVENT, false, cl)
        var armed = 0
        for (ctor in c.declaredConstructors) {
            ctor.isAccessible = true
            val ok = runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(
                        HookRegistry.makeId(
                            F, SITE_V2_EVENT, "mine_entry_v2_event#" + ctor.parameterCount,
                        ),
                    )
                    .intercept { chain ->
                        runCatching {
                            for (i in 0 until chain.args.size) {
                                val a = chain.args[i] ?: continue
                                if (!a.javaClass.name.endsWith("AccountMineV2")) continue
                                for (f in a.javaClass.declaredFields) {
                                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                                    f.isAccessible = true
                                    val x = f.get(a)
                                    if (x is List<*> && x.firstOrNull()?.javaClass?.name
                                            ?.contains("MenuGroupV2") == true
                                    ) {
                                        runCatching { injectV2(x) }
                                    }
                                }
                            }
                        }
                        chain.proceed()
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        if (armed > 0) Logger.i("roam", "mine_entry v2 event hooked armed=$armed")
        armed > 0
    }.getOrDefault(false)

    /** Compose 本地默认行的文案函数 fqf0.j(int,String) —— 探测它是不是行标题来源。 */
    private const val V2_LOCAL_KT = "fqf0"
    private const val SITE_V2_LOCAL = 146

    @Volatile
    private var localProbe = 0

    private fun hookV2LocalText(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_LOCAL_KT, false, cl)
        val m = c.declaredMethods.firstOrNull {
            it.name == "j" && it.parameterCount == 2 &&
                it.parameterTypes[0] == Integer.TYPE &&
                it.parameterTypes[1] == String::class.java
        } ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2_LOCAL, "mine_entry_v2_local_text"))
            .intercept { chain ->
                val r = chain.proceed() as? String
                runCatching {
                    if (localProbe++ < 20) {
                        Logger.i(
                            "roam",
                            "mine_entry v2 local j(" + chain.getArg(0) + "," + chain.getArg(1) + ")=" + r,
                        )
                    }
                }
                r
            }
        Logger.i("roam", "mine_entry v2 local text hooked")
        true
    }.getOrDefault(false)

    /** AccountMineV2 构造：反序列化完成后立刻能拿到 List 字段（C/D/O/R）。 */
    private const val V2_MODEL = "tv.danmaku.bili.ui.main2.api.AccountMineV2"
    private const val SITE_V2_MODEL = 147

    @Volatile
    private var modelProbe = 0

    private fun hookV2Model(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_MODEL, false, cl)
        var armed = 0
        for (ctor in c.declaredConstructors) {
            ctor.isAccessible = true
            val ok = runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(
                        HookRegistry.makeId(
                            F, SITE_V2_MODEL, "mine_entry_v2_model#" + ctor.parameterCount,
                        ),
                    )
                    .intercept { chain ->
                        chain.proceed()
                        runCatching {
                            if (modelProbe > 6) return@runCatching
                            modelProbe++
                            val v = chain.getThisObject() ?: return@runCatching
                            runCatching {
                                for (f2 in v.javaClass.declaredFields) {
                                    if (java.lang.reflect.Modifier.isStatic(f2.modifiers)) continue
                                    f2.isAccessible = true
                                    val x = f2.get(v)
                                    if (x is List<*> &&
                                        x.firstOrNull()?.javaClass?.name?.contains("MenuGroupV2") == true
                                    ) {
                                        injectV2(x)
                                    }
                                }
                            }
                            val sb = StringBuilder("mine_entry v2 model: ")
                            for (f in v.javaClass.declaredFields) {
                                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                                f.isAccessible = true
                                val fv = f.get(v)
                                if (fv is List<*>) {
                                    sb.append(f.name).append("=List(").append(fv.size).append("){")
                                        .append(fv.firstOrNull()?.javaClass?.name ?: "null")
                                        .append("}; ")
                                }
                            }
                            Logger.i("roam", sb.toString())
                        }
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        if (armed > 0) Logger.i("roam", "mine_entry v2 model hooked armed=$armed")
        armed > 0
    }.getOrDefault(false)

    /** pl62 = 「更多服务」本地默认行数据（b:List<pl62$b>）。 */
    private const val V2_LOCAL_ROWS = "pl62"
    private const val SITE_V2_ROWS = 149

    @Volatile
    private var rowsProbe = 0

    private fun hookV2LocalRows(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_LOCAL_ROWS, false, cl)
        var armed = 0
        for (ctor in c.declaredConstructors) {
            ctor.isAccessible = true
            val ok = runCatching {
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(
                        HookRegistry.makeId(
                            F, SITE_V2_ROWS, "mine_entry_v2_rows#" + ctor.parameterCount,
                        ),
                    )
                    .intercept { chain ->
                        chain.proceed()
                        runCatching {
                            if (rowsProbe > 4) return@runCatching
                            val v = chain.getThisObject() ?: return@runCatching
                            val f = v.javaClass.getDeclaredField("b")
                            f.isAccessible = true
                            val list = f.get(v) as? List<*> ?: return@runCatching
                            rowsProbe++
                            val sb = StringBuilder("mine_entry v2 rows=" + list.size + ": ")
                            list.take(8).forEach { it2 ->
                                if (it2 == null) return@forEach
                                val t = runCatching {
                                    it2.javaClass.getDeclaredField("a").apply { isAccessible = true }.get(it2)
                                }.getOrNull()
                                val u = runCatching {
                                    it2.javaClass.getDeclaredField("b").apply { isAccessible = true }.get(it2)
                                }.getOrNull()
                                sb.append("[").append(t).append("|").append(u).append("] ")
                            }
                            Logger.i("roam", sb.toString())
                        }
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        if (armed > 0) Logger.i("roam", "mine_entry v2 rows hooked armed=$armed")
        armed > 0
    }.getOrDefault(false)

    /** bj62$b.j 返回 pl62（本地「更多服务」行容器）。 */
    private const val V2_LOCAL_VM = "bj62\$b"
    private const val SITE_V2_LOCAL_VM = 150

    @Volatile
    private var localVmProbe = 0

    private fun hookV2LocalVm(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        var armed = 0
        for (clsName in listOf(V2_LOCAL_VM, "bj62\$a", "bj62")) {
            val c = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
            for (m in c.declaredMethods) {
                if (m.parameterCount > 2) continue
                if (m.returnType == Void.TYPE) continue
                m.isAccessible = true
                val ok = runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                F, SITE_V2_LOCAL_VM,
                                "mine_entry_v2_local_vm#" + clsName + "#" + m.name,
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                if (localVmProbe > 12) return@runCatching
                                val name = r?.javaClass?.name ?: return@runCatching
                                if (!name.contains("pl62")) return@runCatching
                                localVmProbe++
                                Logger.i(
                                    "roam",
                                    "mine_entry v2 localrows hit " + clsName + "#" + m.name +
                                        " -> " + name,
                                )
                                if (r is List<*>) {
                                    Logger.i(
                                        "roam",
                                        "mine_entry v2 localrows list=" + r.size +
                                            " first=" + (r.firstOrNull()?.javaClass?.name),
                                    )
                                }
                            }
                            r
                        }
                    true
                }.getOrDefault(false)
                if (ok) armed++
            }
        }
        if (armed > 0) Logger.i("roam", "mine_entry v2 local vm hooked armed=$armed")
        armed > 0
    }.getOrDefault(false)

    /** 9.20.0 的 MenuGroup -> MenuGroupV2 转换器（混淆名）。 */
    private const val V2_CONVERTER = "cx0"
    private const val SITE_V2 = 140

    private fun hookV2Converter(xp: XposedInterface, cl: ClassLoader): Boolean = runCatching {
        val c = Class.forName(V2_CONVERTER, false, cl)
        val m = c.declaredMethods.firstOrNull {
            it.name == "b" && it.parameterCount == 1 &&
                java.util.List::class.java.isAssignableFrom(it.parameterTypes[0])
        } ?: return@runCatching false
        m.isAccessible = true
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE_V2, "mine_entry_v2_converter"))
            .intercept { chain ->
                val r = chain.proceed()
                runCatching {
                    if (!rewriteV2Existing(r)) injectV2(r)
                }
                r
            }
        Logger.i("roam", "mine_entry v2 converter hooked: $V2_CONVERTER#b(List)")
        true
    }.getOrDefault(false)

    /**
     * 9.20.0 兜底：把「其他设置」里已渲染的那一条（联系客服）直接改成入口。
     * Compose 只认这份实例，克隆新条目不会渲染。
     */
    private fun rewriteV2Existing(list: Any?): Boolean {
        val groups = list as? List<*> ?: return false
        for (g in groups) {
            if (g == null) continue
            val items = (readField(g, "itemList") as? List<*>) ?: continue
            val target = items.firstOrNull {
                (readField(it, "title") as? String) == "联系客服"
            } ?: continue
            set(target, "title", ENTRY_TITLE)
            set(target, "uri", ENTRY_URI)
            set(target, "id", ENTRY_ID)
            Logger.i("roam", "mine_entry v2 rewritten 联系客服 -> $ENTRY_TITLE")
            return true
        }
        return false
    }

    /** 在 MenuGroupV2 的「更多服务」分区插入入口条目（克隆同分区最后一个条目再改字段）。 */
    private fun injectV2(list: Any?) {
        val groups = list as? List<*> ?: return
        Logger.i(
            "roam",
            "mine_entry v2 groups=" + groups.size + ": " + groups.joinToString("|") { g ->
                val t = (g?.let { readField(it, "title") } as? String) ?: "?"
                val up = (g?.let { readField(it, "upTitle") } as? String) ?: ""
                val be = (g?.let { readField(it, "beUpTitle") } as? String) ?: ""
                val items = (g?.let { readField(it, "itemList") } as? List<*>) ?: emptyList<Any>()
                val titles = items.joinToString(",") { (readField(it, "title") as? String) ?: "?" }
                "$t/$up/$be:${items.size}[$titles]"
            },
        )
        var hit = false
        // 9.20.0 实测：真正的「更多服务」组 title 为空、含 4 条（联系客服/听视频/…/设置）。
        // 优先选含「设置」或「联系客服」的组，其次按标题兜底。
        fun itemsOf(g: Any?): List<*> =
            (g?.let { readField(it, "itemList") } as? List<*>) ?: emptyList<Any>()
        fun hasItem(g: Any?, name: String): Boolean =
            itemsOf(g).any { (readField(it, "title") as? String) == name }

        val ordered = ArrayList<Any?>()
        groups.firstOrNull { hasItem(it, "设置") }?.let { ordered.add(it) }
        groups.firstOrNull { hasItem(it, "联系客服") }?.let { ordered.add(it) }
        groups.firstOrNull { (readField(it, "title") as? String) == MORE_SERVICES_TITLE }?.let { ordered.add(it) }
        groups.firstOrNull { (readField(it, "title") as? String) == "其他设置" }?.let { ordered.add(it) }
        groups.forEach { if (!ordered.contains(it)) ordered.add(it) }

        for (g in ordered) {
            val title = (readField(g, "title") as? String) ?: "更多服务"
            val items = (readField(g, "itemList") as? List<*>)?.toMutableList() ?: continue
            Logger.i("roam", "mine_entry v2 section=$title items=${items.size}")
            if (items.any { (readField(it, "uri") as? String) == ENTRY_URI }) {
                hit = true
                continue
            }
            val proto = items.lastOrNull() ?: continue
            val cloned = cloneV2Item(proto, ENTRY_TITLE, ENTRY_ID, ENTRY_URI)
            if (cloned == null) {
                Logger.w("roam", "mine_entry v2: clone failed proto=" + proto.javaClass.name)
                continue
            }
            items.add(0, cloned)
            g?.let { set(it, "itemList", items) }
            hit = true
            Logger.i("roam", "mine_entry v2 injected: section=$title items=${items.size}")
            break
        }
        if (!hit) Logger.i(
            "roam",
            "mine_entry v2: no target in " + groups.size + " groups: " +
                groups.joinToString("|") { g ->
                    val t = (g?.let { readField(it, "title") } as? String) ?: "?"
                    val up = (g?.let { readField(it, "upTitle") } as? String) ?: ""
                    val be = (g?.let { readField(it, "beUpTitle") } as? String) ?: ""
                    val n = (g?.let { readField(it, "itemList") } as? List<*>)?.size ?: -1
                    "$t/$up/$be:$n"
                },
        )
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

    // ---- 图标数据 --------------------------------------------------------------

    private fun iconBytes(): ByteArray? = runCatching {
        android.util.Base64.decode(ENTRY_ICON_B64, android.util.Base64.DEFAULT)
    }.getOrNull()

    /**
     * 把（已按 [ICON_INK_RATIO] 收过的）图标写到宿主外部私有目录，返回 `file://` 地址。
     *
     * ★ 2026-10-21 真机取证：**`item.icon` 为空是「按钮样式下整个『更多服务』分区不渲染」的嫌疑根因**——
     * 列表样式/默认样式下空 icon 没事，但宫格（style=1）那条分支下宿主按 icon 决定视图类型，
     * 空值会让整组渲染塌掉（实测：分区标题在、内容空白、只剩分页指示点）。
     * 所以这里给一个**真实可加载的地址**：宿主加载成功就按它自己的规则画（与同排图标同一管线），
     * 加载失败也还有 [hookIconBind] 里那一次兜底 setImageDrawable。
     */
    private fun entryIconFileUrl(ctx: Context): String? {
        cachedFileUrl?.let { return it }
        val bmp = paddedIcon(192) ?: return null
        return runCatching {
            val dir = File(ctx.getExternalFilesDir(null), "bilipnp").apply { mkdirs() }
            val out = File(dir, "mine_entry.png")
            val ms = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, ms)
            val bytes = ms.toByteArray()
            if (!out.isFile || out.length() != bytes.size.toLong()) out.writeBytes(bytes)
            "file://${out.absolutePath}".also {
                cachedFileUrl = it
                Logger.i("roam", "mine_entry icon file ready: bytes=${bytes.size}")
            }
        }.getOrElse {
            Logger.w("roam", "mine_entry icon write failed: ${it.javaClass.simpleName}")
            null
        }
    }

    /** 解码内嵌的原始图标（用户提供的透明 PNG）。 */
    private fun iconBitmap(): android.graphics.Bitmap? = runCatching {
        iconBytes()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }.getOrNull()

    /**
     * 把用户这张**满幅**图标收进宿主图标槽的观感里：同排宿主图标墨迹约占槽位 0.6~0.88
     * （真机实测 设置 78/82、客服 66/82、听视频 62/82），用户图墨迹 100% ⇒ 取 0.78 居中缩放。
     */
    private fun paddedIcon(size: Int): android.graphics.Bitmap? {
        val art = iconBitmap() ?: return null
        val side = if (size > 0) size else 120
        return runCatching {
            val out = android.graphics.Bitmap.createBitmap(
                side, side, android.graphics.Bitmap.Config.ARGB_8888,
            )
            val c = android.graphics.Canvas(out)
            val p = android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.FILTER_BITMAP_FLAG,
            )
            val ink = (side * ICON_INK_RATIO).toInt()
            val off = (side - ink) / 2
            c.drawBitmap(
                art, null,
                android.graphics.Rect(off, off, off + ink, off + ink),
                p,
            )
            out
        }.getOrNull()
    }

    /** 绑定后兜底设图（真图异步加载完成后会覆盖，两者都是同一张图，无副作用）。 */
    private fun hookIconBind(xp: XposedInterface, cl: ClassLoader): Int {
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
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG/icon:${cls.simpleName}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val holder = chain.thisObject ?: return@runCatching
                            if (!isOurs(readField(holder, "a"))) return@runCatching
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
                                    val bmp = paddedIcon(side) ?: return@Runnable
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

    // ---- 点击 ------------------------------------------------------------------

    /** 点击：`mine.holder.a#onClick(View)`（两种样式的 holder 都 super 到这里，真机确证命中）。 */
    private fun hookClick(xp: XposedInterface, cl: ClassLoader): Boolean {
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
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG/click"))
                .intercept { chain ->
                    val self = chain.thisObject
                    if (isOurs(readField(self, "a"))) {
                        if (clickLogged.compareAndSet(false, true)) {
                            Logger.i("roam", "mine_entry clicked -> open module menu")
                        }
                        val ctx = (chain.args.firstOrNull() as? android.view.View)?.context ?: contextOf(self)
                        com.bilipnp.app.ui.nativeui.NativeMenuDialog.show(ctx, cl)
                        return@intercept null
                    }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
    }

    // ---- 插入 ------------------------------------------------------------------

    /** 列表样式：解析出口那份 `MenuGroup.itemList`（调用点见 `JsonHookFeature` 的 `ACCOUNT_MINE`）。 */
    @Suppress("UNCHECKED_CAST")
    internal fun injectEntry(mine: Any) {
        val sections = runCatching {
            mine.javaClass.getField("sectionListV2").get(mine) as? List<Any?>
        }.getOrNull() ?: return
        moreServicesItems(sections)?.let { injectInto(it, "json") }
    }

    /** 宫格/按钮样式：适配器数据入口 `holder/b#M0(List, MenuGroup)`。 */
    private fun hookGridAdapter(xp: XposedInterface, cl: ClassLoader): Boolean {
        val cls = runCatching {
            Class.forName("tv.danmaku.bili.ui.main2.mine.holder.b", false, cl)
        }.getOrNull() ?: return false
        val m = cls.declaredMethods.firstOrNull {
            it.name == "M0" && it.parameterCount == 2 &&
                java.util.List::class.java.isAssignableFrom(it.parameterTypes[0])
        } ?: return false
        m.isAccessible = true
        return runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG/grid"))
                .intercept { chain ->
                    // 真机诊断（2026-10-21）：只插 `MenuGroup.itemList` 时 `oursInAdapter=0` ——
                    // 说明宫格渲染的是**另一份** section（宿主把数据转成了自己的视图模型），
                    // 所以宫格这条必须往适配器入参里插；两处各自按 list 内容去重，不会叠加。
                    // ★ 2026-10-21 根因（用户「还是 3 个入口」）：`M0(List, MenuGroup)` 是**每个 section
                    //   各调用一次**（`holder/t` 为每个分组建一个适配器），早先在这里无条件插 ⇒ 三个宫格
                    //   分组各插一条 = 3 个入口。现在只对「更多服务」那个 section 插。
                    // ★ 2026-10-21 第二个真机问题（用户：「离线缓存旁多个模块入口，图标文字挤在一起、
                    //   文字显示不出来」）：早先这里写的是 `sectionTitle == null || sectionTitle == 更多服务`，
                    //   那条 **null 兜底**会把入口也插进「我的」页顶部的快捷入口分区（离线缓存那一排，3 条），
                    //   把那排挤到 4 条、文字全部渲染不出来。真机日志可对号：
                    //   `injected (items=4)`（3→4，快捷那排）与 `grid diag innerSize=5`（4→5，更多服务）。
                    //   ⇒ 只认**标题逐字等于「更多服务」**，读不到标题一律不插（宁可没有，也不许污染别的分区）。
                    val sectionTitle = readField(chain.getArg(1), "title") as? String
                    // 每个 section 调一次 ⇒ 每次都留痕（标题 + 条目数），插错分区时这就是唯一对号依据。
                    val incoming = (chain.getArg(0) as? List<*>)
                    Logger.i(
                        "roam",
                        "mine_entry M0 section=[$sectionTitle] items=${incoming?.size ?: -1} " +
                            "oursAlready=${incoming?.count { isOurs(it) } ?: -1}",
                    )
                    // ★ 2026-10-21 取证：把「我的服务」（宿主真宫格）与「更多服务」（行式）的
                    //   MenuGroup 全部字段、以及各自第一条 Item 的全部字段打出来，找出决定视图类型的那个字段。
                    //   （只打非空值，避免刷屏；每类只打一次。）
                    runCatching { dumpSection(chain.getArg(1), sectionTitle, incoming) }
                    var injectedNow = false
                    if (sectionTitle == MORE_SERVICES_TITLE) {
                        // ★ 2026-10-29 根因（真机日志）：`M0` 的**入参列表经常是空的**
                        //   （`M0 section=[更多服务] items=0`）—— 因为宿主的「更多服务」条目
                        //   早被 [MinePurifyFeature.mergeIntoPreviousGrid] 搬进上一个网格，
                        //   这一份传进来时已经没内容了。插进空入参 = 插进空气，
                        //   所以首屏看不到入口，切页重绑时才偶尔命中。
                        //
                        //   修法：**插进分区自己的 `itemList`（持久数据）**，而不是入参列表。
                        //   这样无论宿主后面怎么传参、怎么合并，我们的条目始终在这份数据里，
                        //   跟随分区一起渲染 / 一起被合并，永远不会「有时有有时没有」。
                        val sectionObj = chain.getArg(1)
                        val persistent = readField(sectionObj, "itemList") as? MutableList<Any?>
                        if (persistent != null) {
                            injectedNow = injectInto(persistent, "section")
                        }
                        // 入参不是同一个列表时也补一份（列表样式走这条路）
                        val arg = chain.getArg(0) as? MutableList<Any?>
                        if (arg != null && arg !== persistent) {
                            if (injectInto(arg, "M0")) injectedNow = true
                        }
                    }
                    val r = chain.proceed()
                    // ★ 2026-10-29：入口必须**一直可见**（用户：「不能出现有时没有有时有的情况」）。
                    //   `M0` 的入参列表不等于适配器真正渲染的 `b`（宿主自己 addAll；分区被合并时
                    //   入参还会被清空），所以 proceed 之后再看一次 `b`，缺了就补。
                    if (sectionTitle == MORE_SERVICES_TITLE) {
                        runCatching { ensureInAdapter(chain.thisObject) }
                        // 2026-11-11：首屏时序兜底 —— 见 scheduleSelfHeal 的 KDoc
                        runCatching { scheduleSelfHeal(chain.thisObject) }
                    }
                    // ★ 2026-10-22 用户：「启动 b 站进我的页，模块入口和设置项不见，必须切换页面才会出现」。
                    //   根因：`M0` 注入发生在适配器已经开始**测量/布局**之后，宿主这一帧用的是旧列表；
                    //   要等下一次 relayout（切页 / 滚动）才重新读 ⇒ 首屏缺条目。
                    //   这里在 proceed 之后主动通知适配器数据变了，让宿主立刻重排。
                    if (injectedNow && notifyGuard.compareAndSet(false, true)) {
                        // 投到主线程下一帧：此刻 RecyclerView 可能正处在 layout 中，
                        // 同步 notifyDataSetChanged 会触发 IllegalStateException("Cannot call this method 
                        // while RecyclerView is computing a layout")。
                        runCatching {
                            val adapter = chain.thisObject
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                runCatching {
                                    CompatReflect.callMethod(adapter, "notifyDataSetChanged")
                                    Logger.i("roam", "mine_entry: notifyDataSetChanged after inject")
                                }
                                notifyGuard.set(false)
                            }
                        }
                    }
                    runCatching {
                        val inner = readField(chain.thisObject, "b") as? List<*> ?: return@runCatching
                        if (gridDiag.compareAndSet(false, true)) {
                            Logger.i(
                                "roam",
                                "mine_entry grid diag: oursInAdapter=${inner.count { isOurs(it) }} innerSize=${inner.size}",
                            )
                        }
                    }
                    r
                }
            true
        }.getOrElse { false }
    }

    /**
     * 取证：把分区对象与第一条 Item 的**全部字段**打到日志（只留非空值）。
     *
     * 目的：找出「我的服务」（宿主真宫格：图标在上、文字在下、无箭头）与「更多服务」
     * （行式：小图标 + 单行文字 + `>`）在数据上到底差哪个字段 —— `style` 只决定 GridLayoutManager
     * 的列数，视图类型由别的字段决定。每类分区只打一次，避免刷屏。
     */
    private fun dumpSection(group: Any?, title: String?, items: List<*>?) {
        val key = title ?: "null"
        if (!dumpSeen.add(key)) return
        val sb = StringBuilder()
        sb.append("dump group[").append(key).append("] = {")
        group?.let { g ->
            for (f in g.javaClass.fields) {
                val v = runCatching { f.get(g) }.getOrNull() ?: continue
                val text = when (v) {
                    is String -> if (v.isEmpty()) continue else "\"" + v.take(24) + "\""
                    is Number, is Boolean -> v.toString()
                    is Collection<*> -> "list(" + v.size + ")"
                    else -> v.javaClass.simpleName
                }
                sb.append(f.name).append('=').append(text).append(' ')
            }
        }
        sb.append("}")
        Logger.i("roam", sb.toString())

        val first = items?.firstOrNull { it != null } ?: return
        val ib = StringBuilder()
        ib.append("dump item[").append(key).append("] = {")
        for (f in first.javaClass.fields) {
            val v = runCatching { f.get(first) }.getOrNull() ?: continue
            val text = when (v) {
                is String -> if (v.isEmpty()) continue else "\"" + v.take(24) + "\""
                is Number, is Boolean -> v.toString()
                is Collection<*> -> "list(" + v.size + ")"
                else -> v.javaClass.simpleName
            }
            ib.append(f.name).append('=').append(text).append(' ')
        }
        ib.append("}")
        Logger.i("roam", ib.toString())
    }

    /** 在列表头部插入入口（幂等：同 uri/title/id 已存在直接跳过）。 */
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

    private fun injectInto(items: MutableList<Any?>, from: String): Boolean {
        if (items.any { isOurs(it) }) return false
        // ★ 2026-10-21 用户「有两个入口」：`M0` 每个 section 调一次；两个 section 都命中判定 ⇒ 两条。
        // 每套样式各插一次（宫格与列表读的是两份不同 List），但**总条目数仍为 1**：
        // 用「列表引用 → 已插过」的记忆代替全局一次性标记（2026-10-21 真机：全局标记把宫格也挡掉了，
        // 出现「列表有、宫格没有」）。
        // ★ 2026-10-22 真机：「启动后进我的页，模块入口和设置项不见，切页才出现」。
        //   根因：首帧 `M0` 传进来的是**空列表**（日志 `M0 section=[更多服务] items=0`），
        //   而空列表是 `Collections.emptyList()` 这类**单例**；用 `identityHashCode(items)` 去重
        //   时第一次就把这个单例登记成"已插过"，之后所有空分区全被跳过 ⇒ 永远插不进去。
        //   改为「按列表内容判断是否已含我们的条目」（上面那行 `items.any { isOurs(it) }` 已经是
        //   这个语义），不再需要按对象身份的记忆 —— 空列表本来就没有内容可去重。
        // ★★ 2026-10-21 用户第二轮：「按钮模式下，更多服务下面那些项目的图标还是小图标，文字挤成省略号
        //   没在图标下方，> 号还在」——根因（`holder/b` 反编译 classes9.dex 确证）：
        //   ```
        //   public static int d = 1;   // 宫格
        //   public static int e = 3;
        //   onCreateViewHolder(vg, i) { int t = this.b.get(i).type;
        //       if (d == t) return f.n2(vg, c);              // type==1 → holder.f：图标在上、文字在下
        //       return e == t ? d.k2(vg, c) : c.k2(vg, c);   // 其它（含 0）→ holder.c：小图标 + 单行文字 + `>`
        //   }
        //   ```
        //   我们 `newItem()` 出来的条目 `type` 是默认值 0 ⇒ 必然走**行式** holder.c，
        //   所以在四列宫格里就成了「小图标 + 挤成省略号的文字 + 箭头」。
        //   ⇒ 照抄**同分区兄弟条目**的 `type`（不写死 1：列表样式下宿主给的值不一样）。
        val sibling = items.firstOrNull { it != null && !isOurs(it) }
        val siblingType = readField(sibling, "type")
        val item = newItem(items) ?: return false
        if (siblingType != null) {
            runCatching { item.javaClass.getField("type").set(item, siblingType) }
        }
        set(item, "id", ENTRY_ID)
        set(item, "title", ENTRY_TITLE)
        set(item, "uri", ENTRY_URI)
        set(item, "visible", 1)
        set(item, "localShow", true)
        // 图标**给一份真实地址**（见 [entryIconFileUrl]）：空 icon 在宫格分支下会把整个分区渲染弄塌。
        // 观感仍由 [hookIconBind] 的兜底 setImageDrawable 保证（两处都是同一张图）。
        set(item, "icon", appContext?.let { entryIconFileUrl(it) } ?: "")
        // ★ 2026-10-21 用户：「模块入口插在设置下面后面不要在前面了」。
        //   定位宿主「设置」那一行，插到它**后面**；找不到「设置」就追加到末尾
        //   （不退回 index 0 —— 那样又变成排在频道中心前面了）。
        val at = insertionIndex(items)
        if (!runCatching { items.add(at, item) }.isSuccess) return false
        // ★ 每次插入都留痕（不再只打第一次）：插错分区时这条日志是唯一的对号依据。
        Logger.i(
            "roam",
            "mine_entry injected: '$ENTRY_TITLE' into [$MORE_SERVICES_TITLE] via $from " +
                "(items=${items.size} at=$at type=${readField(item, "type")})",
        )
        if (injectedLogged.compareAndSet(false, true)) {
            Logger.i("roam", "mine_entry first injection via $from")
        }
        return true
    }

    /**
     * 入口该插在第几位（纯逻辑，单测守护）。
     *
     * 用户 2026-10-21：「模块入口插在设置下面后面不要在前面了」——
     * 找标题逐字等于 [HOST_SETTINGS_TITLE] 的那一行，插在它**之后**；
     * 该分区没有「设置」时追加到末尾（保持「排在最后」的语义，不回落到 index 0）。
     */
    internal fun insertionIndex(items: List<Any?>): Int {
        val idx = items.indexOfFirst { readField(it, "title") == HOST_SETTINGS_TITLE }
        return if (idx >= 0) idx + 1 else items.size
    }

    /** 宿主「我的」页的设置入口标题（入口插在它后面）。 */
    internal const val HOST_SETTINGS_TITLE = "设置"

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

    // ---- 杂项 ------------------------------------------------------------------

    /**
     * 入口必须**一直在**：在 `M0` 返回后检查适配器真正渲染用的列表（字段 `b`），缺了就补。
     *
     * ★ 2026-10-29 用户：「能启动 B 站后入口不可见，切换一下页面才出现。怎么样才能一直可见？
     *   不能出现有时没有有时有的情况，只要模块启用了就要一直显示」。
     *
     * 根因（真机日志可对号）：`M0(List, MenuGroup)` 的入参列表**不是**适配器最终渲染的那份 ——
     * 宿主内部把入参 `addAll` 到自己的 `b` 字段，而「更多服务」分区在标题被隐藏时还会被
     * [MinePurifyFeature.mergeIntoPreviousGrid] 整块搬走（日志 `items=0`）⇒ 我们插进入参的那一条
     * 根本没进 `b`。首屏因此没有入口，切页触发重新 bind 才补上。
     *
     * 修法：`proceed()` 之后直接看 `b`；没有我们的条目就补一条并 `notifyDataSetChanged`。
     * 只追加、幂等（按内容判定），投到主线程下一帧避免 layout 期间 notify 抛异常。
     *
     * @return true = 这次补插了
     */
    private fun ensureInAdapter(adapter: Any?): Boolean {
        if (adapter == null) return false
        // ★ 2026-10-29 真机日志：`adapter.b size=0` —— 「更多服务」这一格在标题被隐藏后
        //   整块被 [MinePurifyFeature.mergeIntoPreviousGrid] 搬进上一个网格，它自己的列表是空的。
        //   所以入口要补到**当前可见的那个网格**（`MinePurifyFeature.currentGridItems()`），
        //   而不是这个已经空掉的分区。
        //
        // ★ 2026-11-11 用户：「模块入口有时不出现需要换页面才出现」——
        //   `currentGridItems()` 依赖 `lastVisibleAdapter`，**首帧还没 bind 过任何可见分区时它是 null**，
        //   于是这里直接 return false、什么也不做 ⇒ 首屏没有入口，切页重绑才补上。
        //   兜底：拿不到「可见网格」就用**这个适配器自己的 `b`**（`M0` 的 thisObject 就是它）。
        @Suppress("UNCHECKED_CAST")
        val visible = MinePurifyFeature.currentGridItems()
        @Suppress("UNCHECKED_CAST")
        val own = readField(adapter, "b") as? MutableList<Any?>
        // 两个候选列表里只要**任意一个**已经有我们的条目，就说明入口在渲染链上，不动
        if ((visible?.count { isOurs(it) } ?: 0) > 0) return false
        if ((own?.count { isOurs(it) } ?: 0) > 0) return false
        // 都还没有：挑「更可能被渲染」的那个 —— 条目多的优先（空的分区列表是死壳）
        val list = when {
            visible == null -> own
            own == null -> visible
            own.size > visible.size -> own
            else -> visible
        }
        if (list == null) {
            Logger.i("roam", "mine_entry: no grid list yet (visible=null, adapter.b=null)")
            return false
        }
        val ours = list.count { isOurs(it) }
        Logger.i(
            "roam",
            "mine_entry: visible grid size=${list.size} ours=$ours " +
                "titles=${list.take(8).joinToString("|") { (readField(it, "title") as? String).orEmpty() }}",
        )
        if (ours > 0) return false
        // 兄弟条目取第一条非我们的：拿它的 type（宫格 1 / 行式 3）与类
        val sibling = list.firstOrNull { it != null && !isOurs(it) }
        val item = newItem(list) ?: return false
        readField(sibling, "type")?.let { t ->
            runCatching { item.javaClass.getField("type").set(item, t) }
        }
        set(item, "id", ENTRY_ID)
        set(item, "title", ENTRY_TITLE)
        set(item, "uri", ENTRY_URI)
        set(item, "visible", 1)
        set(item, "localShow", true)
        set(item, "icon", appContext?.let { entryIconFileUrl(it) } ?: "")
        val at = insertionIndex(list)
        if (!runCatching { list.add(at, item) }.isSuccess) return false
        Logger.i("roam", "mine_entry: re-injected into adapter.b (size=${list.size} at=$at)")
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                runCatching { CompatReflect.callMethod(adapter, "notifyDataSetChanged") }
            }
        }
        return true
    }

    /**
     * **入口自愈**（2026-11-11 用户：「模块入口有时不出现需要换页面才出现」）。
     *
     * 现状：入口在 `M0` 里插进分区 `itemList` + 入参 + 适配器 `b`（[ensureInAdapter]）。
     * 但首屏时序很刁钻 —— `M0` 可能发生在
     * ① 适配器还没 attach / 还没 bind（`b` 是空的、`currentGridItems()` 是 null）；
     * ② 或者插完之后宿主整块重建了列表（下拉刷新 / 切 tab 回来）。
     * 这两种情况下注入成功但**没渲染**，用户必须切页才看到。
     *
     * 这里在 `M0` 之后按 [HEAL_DELAYS_MS] 补几次检查：主线程上读适配器的 `b`，
     * 没有我们的条目就补插 + `notifyDataSetChanged`；已有就停（不刷屏、不反复扰动列表）。
     */
    /**
     * 当前「可见网格 ∪ 适配器 b」里我们条目的数量（2026-11-11）。
     *
     * 只看 `adapter.b` 会误判：「更多服务」被合并进上一个网格后，它自己的 `b` 恒为 0，
     * 而入口其实已经在上一个网格里渲染。两个都查才不会一直误报「missing」。
     */
    private fun oursCount(adapter: Any?): Int {
        val visible = MinePurifyFeature.currentGridItems()?.count { isOurs(it) } ?: 0
        @Suppress("UNCHECKED_CAST")
        val own = (readField(adapter, "b") as? List<Any?>)?.count { isOurs(it) } ?: 0
        return maxOf(visible, own)
    }

    private fun scheduleSelfHeal(adapter: Any?) {
        if (adapter == null) return
        // `M0` 每个 section 调一次 ⇒ 同一次渲染会进来好几次；2s 内只排一轮，避免刷屏
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(healLock) {
            if (healAdapter === adapter && now - healAt < 2000L) return
            healAdapter = adapter
            healAt = now
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        for (delay in HEAL_DELAYS_MS) {
            handler.postDelayed({
                runCatching {
                    // 读「可见网格 ∪ 适配器自身 b」——只读 adapter.b 会把合并后的网格误判成空
                    val present = oursCount(adapter)
                    if (present > 0) {
                        Logger.i("roam", "mine_entry heal +${delay}ms ok (ours=$present)")
                        return@runCatching
                    }
                    val injected = ensureInAdapter(adapter)
                    Logger.i("roam", "mine_entry heal +${delay}ms missing -> reinject=$injected")
                    if (injected) {
                        runCatching { CompatReflect.callMethod(adapter, "notifyDataSetChanged") }
                    }
                }
            }, delay)
        }
    }

    private fun newItem(siblings: List<Any?>): Any? {        val cls = siblings.firstOrNull { it != null }?.javaClass
            ?: runCatching {
                Class.forName("com.bilibili.lib.homepage.mine.MenuGroup\$Item", false, null)
            }.getOrNull()
            ?: return null
        return runCatching {
            cls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        }.getOrNull()
    }

    private fun isOurs(item: Any?): Boolean {
        if (item == null) return false
        val uri = readField(item, "uri") as? String
        val title = readField(item, "title") as? String
        val id = (readField(item, "id") as? Number)?.toLong()
        return uri == ENTRY_URI || title == ENTRY_TITLE || id == ENTRY_ID
    }

    /**
     * 拿一个**能弹 Dialog 的 Context**。
     *
     * ★ 2026-10-29 用户：「点哔哩NP怎么会先跳转 B 站设置页再出现模块设置页？」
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

    private fun set(target: Any, field: String, value: Any?) {
        runCatching { target.javaClass.getField(field).set(target, value) }
    }

    /** 读字段：先 public，再沿继承链强开（`holder/a` 的 `a` 是 protected 且声明在父类）。 */
    private fun readField(target: Any?, name: String): Any? {
        if (target == null) return null
        runCatching { target.javaClass.getField(name).get(target) }.getOrNull()?.let { return it }
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java) {
            val hit = runCatching {
                cls!!.getDeclaredField(name).apply { isAccessible = true }.get(target)
            }.getOrNull()
            if (hit != null) return hit
            cls = cls.superclass
        }
        return null
    }
}

