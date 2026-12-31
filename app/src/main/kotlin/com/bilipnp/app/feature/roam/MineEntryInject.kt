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
 * 「我的页入口网格/列表注入」（2026-12-31 审核修复 P2-2：从 MineEntryFeature.kt 搬出，
 * 40 个成员 / 约 449 行，闭包 outbound 为空）。
 *
 * 内容：hookGridAdapter（宫格样式 onBindViewHolder 注入）、hookIconBind、injectInto / insertionIndex /
 * addEntryToList、entryKind / isMenuEntry / isMusicEntry / musicEnabled、newItem、moreServicesItems、
 * set / readField / setForce / dumpSection / gridDiag / injectedLogged / notifyGuard / heap 计数等。
 * 原 MineEntryFeature 保留入边名字的薄委托 / 别名（见其文件头）。
 */
internal object MineEntryInject {

    // 2026-12-31 审核修复（P2-2）：入口图标流水线整体搬到 MineEntryIcons.kt，下面为入边名字的薄委托。
    private fun entryIconFileUrl(ctx: Context): String? = MineEntryIcons.entryIconFileUrl(ctx)

    private fun musicIconFileUrl(ctx: Context): String? = MineEntryIcons.musicIconFileUrl(ctx)


    internal const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 138
    internal const val SIG = "roam.mine_entry(我的页入口)"

    internal const val ENTRY_TITLE = "哔哩NP"
    internal const val ENTRY_URI = "bilipnp://menu"
    internal const val ENTRY_ID = -20261021L

    // 2026-12-18：音乐播放器入口（开关 Prefs.K_ROAM_MUSIC_ON 打开时才注入）
    internal const val MUSIC_TITLE = "音乐播放器"
    internal const val MUSIC_URI = "bilipnp://music"
    internal const val MUSIC_ID = -20261218L
    internal const val MORE_SERVICES_TITLE = "更多服务"

    /**
     * 入口标题：有版本更新时带「（有新版本）」后缀（2026-12-17）。
     *
     * 只读 `UpdateCenter` 的宿主进程结论，不联网；`isOurs` 靠 uri/id 判定，不依赖 title。
     */
    internal fun entryTitle(): String =
        com.bilipnp.app.core.update.UpdateBadge.entryTitle(appContext, ENTRY_TITLE)

    internal var appContext: Context? = null


    /** 宫格诊断是否已留痕（适配器里我们的条目数）。 */
    private val gridDiag = AtomicBoolean(false)
    /** 已 dump 过的分区标题（取证只打一次）。 */
    private val dumpSeen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val injectedLogged = AtomicBoolean(false)

    /** 防递归：注入后的那次 notifyDataSetChanged 只排一次（避免 layout→M0→notify 死循环）。 */
    private val notifyGuard = AtomicBoolean(false)

    /**
     * **入口自愈的重试时刻**。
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


    /**
     * install 时传进来的**宿主** ClassLoader。
     *
     * ★ 2026-12-04：`newItem()` 的兜底分支原来写的是
     * `Class.forName("com.bilibili.lib.homepage.mine.MenuGroup\$Item", false, null)` ——
     * `null` 等于 **bootstrap classloader**，永远找不到宿主类，那条兜底恒返回 null
     * （「列表为空时要新建 item」的场景必失败）。现在存下来复用。
     */
    @Volatile
    internal var hostLoader: ClassLoader? = null


    /** 宫格/按钮样式：适配器数据入口 `holder/b#M0(List, MenuGroup)`。 */
    internal fun hookGridAdapter(xp: IHookBridge, cl: ClassLoader): Boolean {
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
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG/grid"))
                .intercept { chain ->
                    // 真机诊断（2026-10-21）：只插 `MenuGroup.itemList` 时 `oursInAdapter=0` ——
                    // 说明宫格渲染的是**另一份** section（宿主把数据转成了自己的视图模型），
                    // 所以宫格这条必须往适配器入参里插；两处各自按 list 内容去重，不会叠加。
                    // ★ 2026-10-21 根因：`M0(List, MenuGroup)` 是**每个 section
                    //   各调用一次**（`holder/t` 为每个分组建一个适配器），早先在这里无条件插 ⇒ 三个宫格
                    //   分组各插一条 = 3 个入口。现在只对「更多服务」那个 section 插。
                    // ★ 2026-10-21 第二个真机问题（「离线缓存旁多个模块入口，图标文字挤在一起、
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
                    // ★ 2026-10-29：入口必须**一直可见**。
                    //   `M0` 的入参列表不等于适配器真正渲染的 `b`（宿主自己 addAll；分区被合并时
                    //   入参还会被清空），所以 proceed 之后再看一次 `b`，缺了就补。
                    if (sectionTitle == MORE_SERVICES_TITLE) {
                        runCatching { ensureInAdapter(chain.thisObject) }
                        // 2026-11-11：首屏时序兜底 —— 见 scheduleSelfHeal 的 KDoc
                        runCatching { scheduleSelfHeal(chain.thisObject) }
                    }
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
     * 列数，视图类型由别的字段决定。每类分区只打一次，避免刷屏。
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

    internal fun injectInto(items: MutableList<Any?>, from: String): Boolean {
        var changed = false
        // 关闭开关时把旧音乐入口从列表里摘掉（宿主列表可能仍留着上次注入的条目）
        if (!musicEnabled() && items.removeAll { isMusicEntry(it) }) changed = true
        // 先补音乐入口（后插的在后面），再补模块入口 → 顺序：设置、哔哩NP、音乐播放器
        val kinds = if (musicEnabled()) intArrayOf(2, 1) else intArrayOf(1)
        for (kind in kinds) {
            if (items.any { entryKind(it) == kind }) continue
            if (addEntryToList(items, kind, from)) changed = true
        }
        return changed
    }

    /**
     * 往列表里补一条我们的入口（[kind]：1=哔哩NP，2=音乐播放器）。
     *
     * type 沿用同分区兄弟条目（宫格 1 / 行式 3）；插在「设置」后面（见 [insertionIndex]）。
     */
    private fun addEntryToList(items: MutableList<Any?>, kind: Int, from: String): Boolean {
        val sibling = items.firstOrNull { it != null && entryKind(it) == 0 }
        val siblingType = readField(sibling, "type")
        val item = newItem(items) ?: return false
        if (siblingType != null) {
            runCatching { item.javaClass.getField("type").set(item, siblingType) }
        }
        val title = if (kind == 2) MUSIC_TITLE else entryTitle()
        set(item, "id", if (kind == 2) MUSIC_ID else ENTRY_ID)
        set(item, "title", title)
        set(item, "uri", if (kind == 2) MUSIC_URI else ENTRY_URI)
        set(item, "visible", 1)
        set(item, "localShow", true)
        // 图标**给一份真实地址**：空 icon 在宫格分支下会把整个分区渲染弄塌。
        set(item, "icon", appContext?.let { if (kind == 2) musicIconFileUrl(it) else entryIconFileUrl(it) } ?: "")
        val at = insertionIndex(items)
        if (!runCatching { items.add(at, item) }.isSuccess) return false
        // ★ 每次插入都留痕（不再只打第一次）：插错分区时这条日志是唯一的对号依据。
        Logger.i(
            "roam",
            "mine_entry injected: '$title' into [$MORE_SERVICES_TITLE] via $from " +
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
     * 入口必须**一直在**：在 `M0` 返回后检查适配器真正渲染用的列表（字段 `b`），缺了就补。
     *
     * ★ 2026-10-29 「能启动 B 站后入口不可见，切换一下页面才出现。怎么样才能一直可见？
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
        @Suppress("UNCHECKED_CAST")
        val visible = MinePurifyFeature.currentGridItems()
        @Suppress("UNCHECKED_CAST")
        val own = readField(adapter, "b") as? MutableList<Any?>
        // 优先补到当前可见网格；它空/不存在时退回适配器自己的 b
        val list = when {
            visible != null && visible.isNotEmpty() -> visible
            own != null && own.isNotEmpty() -> own
            else -> visible ?: own
        }
        if (list == null) {
            Logger.i("roam", "mine_entry: no grid list yet (visible=null, adapter.b=null)")
            return false
        }
        val want = musicEnabled()
        val needMenu = !list.any { isMenuEntry(it) }
        val needMusic = want && !list.any { isMusicEntry(it) }
        val removeMusic = !want && list.any { isMusicEntry(it) }
        if (!needMenu && !needMusic && !removeMusic) return false
        Logger.i(
            "roam",
            "mine_entry: visible grid size=${list.size} menu=$needMenu music=$needMusic removeMusic=$removeMusic " +
                "titles=${list.take(8).joinToString("|") { (readField(it, "title") as? String).orEmpty() }}",
        )
        var changed = false
        if (removeMusic && list.removeAll { isMusicEntry(it) }) changed = true
        val kinds = if (want) intArrayOf(2, 1) else intArrayOf(1)
        for (kind in kinds) {
            if (list.any { entryKind(it) == kind }) continue
            if (addEntryToList(list, kind, "adapter")) changed = true
        }
        if (changed) {
            runCatching {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching { CompatReflect.callMethod(adapter, "notifyDataSetChanged") }
                }
            }
        }
        return changed
    }

    /**
     * **入口自愈**。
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
    /**
     * 入口是否齐全（2026-12-18 改为多入口）：可见网格（或适配器 b）里
     * 模块入口在、音乐入口按开关在/不在。
     */
    private fun entriesComplete(adapter: Any?): Boolean {
        if (adapter == null) return true
        val visible = MinePurifyFeature.currentGridItems()
        @Suppress("UNCHECKED_CAST")
        val own = readField(adapter, "b") as? List<Any?>
        val list = visible?.takeIf { it.isNotEmpty() }
            ?: own?.takeIf { it.isNotEmpty() } ?: visible ?: own ?: return false
        if (!list.any { isMenuEntry(it) }) return false
        if (musicEnabled() && !list.any { isMusicEntry(it) }) return false
        if (!musicEnabled() && list.any { isMusicEntry(it) }) return false
        return true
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
                    if (entriesComplete(adapter)) {
                        Logger.i("roam", "mine_entry heal +${delay}ms ok")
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

    internal fun newItem(siblings: List<Any?>): Any? {        val cls = siblings.firstOrNull { it != null }?.javaClass
            ?: runCatching {
                // ★ 2026-12-04：原来第三个参数传 `null`（bootstrap classloader）⇒ 永远
                //   NameNotFound，这条兜底从不生效。用 install 时存下的宿主 loader。
                val loader = hostLoader ?: return@runCatching null
                Class.forName("com.bilibili.lib.homepage.mine.MenuGroup\$Item", false, loader)
            }.getOrNull()
            ?: return null
        return runCatching {
            cls.getDeclaredConstructor().also { it.isAccessible = true }.newInstance()
        }.getOrNull()
    }

    /**
     * 入口类型：0=不是我们的；1=哔哩NP；2=音乐播放器（2026-12-18 多入口）。
     *
     * uri 优先，其次 title / id（宿主可能改写其中一个）。
     */
    internal fun entryKind(item: Any?): Int {
        if (item == null) return 0
        val uri = readField(item, "uri") as? String
        val title = readField(item, "title") as? String
        val id = (readField(item, "id") as? Number)?.toLong()
        return when {
            uri == ENTRY_URI || title == ENTRY_TITLE || id == ENTRY_ID -> 1
            uri == MUSIC_URI || title == MUSIC_TITLE || id == MUSIC_ID -> 2
            else -> 0
        }
    }

    internal fun isMenuEntry(item: Any?): Boolean = entryKind(item) == 1
    internal fun isMusicEntry(item: Any?): Boolean = entryKind(item) == 2
    private fun isOurs(item: Any?): Boolean = entryKind(item) != 0
    internal fun musicEnabled(): Boolean =
        runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_ON) }.getOrDefault(false)


    internal fun set(target: Any, field: String, value: Any?) {
        runCatching { target.javaClass.getField(field).set(target, value) }
    }

    /** 读字段：先 public，再沿继承链强开（`holder/a` 的 `a` 是 protected 且声明在父类）。 */
    internal fun readField(target: Any?, name: String): Any? {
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
