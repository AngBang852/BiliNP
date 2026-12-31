package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import com.bilipnp.app.core.hook.IHookBridge
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * **缩略图角标扫描**（2026-12-13 从 `SponsorFeature` 拆出，第七刀）。
 *
 * 一条「视图 → bvid → 角标」的热路径：
 * `scanThumbnails` 遍历可见 RecyclerView 子项 → `resolveCardBvid`/`probeCard` 单趟解析 bvid
 * + 顺手找封面 View → `labelCard` 贴角标。
 *
 * ## 为什么这块单独成文件
 *
 * - 它是**主线程每 150ms 一轮**的活（`SponsorFeature.scheduleRescan` + 滚动监听），缓存键里带代次，
 *   错一位就是「角标乱标 / 消失」，所以必须能一眼看全；
 * - 与播放心跳、网络面零耦合，只读 [HomeFeedLabels] 的几张表。
 *
 * ## 三条缓存纪律（改之前先读）
 *
 * 1. `peekCardCache` / `writeCardCache` 把 bvid（**包括「解析不出来」**）缓存在 itemView 的 tag 上，
 *    键 = `代次|指纹|bvid`；`CACHE_ABSENT` 与「缓存过空结果」必须区分；
 * 2. 代次来自 `cardCacheGen()`（首页/空间/标题三份表的 generation 之和），任一份变就换代；
 * 3. 指纹是「第一个非指标文案的 TextView 文本 hashCode」，防 itemView 复用给另一条视频时命中旧缓存。
 *
 * ⚠️ 站点号与 sig 字符串原样保留（`HookRegistry.makeId` 用 sig 的 hashCode 算 id）。
 */
internal object SponsorThumbScan {


    // 2026-12-31 审核修复（P2-2）：扫描主循环子系统整体搬到 SponsorScan.kt，下面为入边名字的薄委托 / 别名。
    internal val LIST_ACTIVITIES get() = SponsorScan.LIST_ACTIVITIES
    internal val SPACE_ONLY_ACTIVITIES get() = SponsorScan.SPACE_ONLY_ACTIVITIES
    internal val RvAccess get() = SponsorScan.RvAccess
    internal val VIEW_BVID_KEY get() = SponsorScan.VIEW_BVID_KEY

    internal var lastScanAct
        get() = SponsorScan.lastScanAct
        set(v) { SponsorScan.lastScanAct = v }

    private var thumbDiag
        get() = SponsorScan.thumbDiag
        set(v) { SponsorScan.thumbDiag = v }

    internal fun mainTitleOf(card: android.view.View): String? = SponsorScan.mainTitleOf(card)

    internal fun currentActivityName(): String? = SponsorScan.currentActivityName()

    internal fun labelCard(
        child: android.view.View,
        bvid: String,
        index: Int,
        coverHint: android.view.View? = null,
        forcedCat: String? = null,
    ) = SponsorScan.labelCard(child, bvid, index, coverHint, forcedCat)

    internal fun directBvidOf(obj: Any): String? = SponsorScan.directBvidOf(obj)

    internal fun dumpCardTags(card: android.view.View, index: Int) = SponsorScan.dumpCardTags(card, index)

    internal fun resolveCardBvid(card: android.view.View, isSpace: Boolean): String? = SponsorScan.resolveCardBvid(card, isSpace)

    internal fun writeCardCache(itemView: android.view.View, bvid: String?) = SponsorScan.writeCardCache(itemView, bvid)

    internal fun scanRecyclerChildren(rv: android.view.View, kids: Int, isSpace: Boolean) = SponsorScan.scanRecyclerChildren(rv, kids, isSpace)

    internal fun rescanThisRecycler(rv: android.view.View) = SponsorScan.rescanThisRecycler(rv)


    /**
     * 挂 **`RecyclerView.dispatchOnScrolled(int,int)`** 钩子（全局一次），
     * 滚动时重扫。
     *
     * ★★★ 2026-11-03 三次修正：
     * 1. `RecyclerView.onLayout` 只在布局变化时触发；滚动只平移子 View、不重新布局
     *    ⇒ 滚进屏幕的新卡片没被扫过、滚出去的旧标签还挂着；
     * 2. 想用 `addOnScrollListener` + `Proxy` —— **失败**：
     *    宿主把 `OnScrollListener` 做成了**抽象类而不是接口**
     *    （日志 `…OnScrollListener is not an interface`），Proxy 无法实现；
     * 3. ⇒ 直接 hook **`RecyclerView.dispatchOnScrolled(II)V`**（dexsql 实证存在）。
     *    它是 RecyclerView 自己分发滚动事件的入口，**每次滚动都会调用**，
     *    与监听器列表无关，也不需要构造任何接口实例。
     */
    internal fun installScrollScan(xp: IHookBridge, cl: ClassLoader): Boolean {
        if (scrollScanArmed) return true
        var armed = 0
        // ★★★ 2026-11-03 修：
        //   真机实测 `dispatchOnScrolled` 只触发 **1 次** —— 宿主把 RecyclerView
        //   做成了子类（`FocusInterpretableRecycleView` / `InterceptHorizontalRecyclerView`），
        //   子类**重写了** `dispatchOnScrolled` ⇒ 钩基类方法收不到后续调用。
        //   ⇒ 同时钩**所有已知子类**的 `dispatchOnScrolled`（谁被调用都能收到）。
        for (clsName in RECYCLER_SUBCLASSES) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                val m = cls.getDeclaredMethod(
                    "dispatchOnScrolled",
                    Integer.TYPE,
                    Integer.TYPE,
                )
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(
                        HookRegistry.makeId(
                            HookRegistry.FEATURE_SPONSOR, 9,
                            "sponsor.list_scan(dispatchOnScrolled:${cls.simpleName})",
                        ),
                    )
                    .intercept { chain ->
                        val r = chain.proceed()
                        scheduleScrollScan(chain.thisObject as? android.view.View)
                        r
                    }
                armed++
            }
        }
        // 基类也挂（`RecyclerView` 自己那份）
        runCatching {
            val rvCls = Class.forName("androidx.recyclerview.widget.RecyclerView", false, cl)
            val m = rvCls.getDeclaredMethod("dispatchOnScrolled", Integer.TYPE, Integer.TYPE)
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(
                    HookRegistry.makeId(
                        HookRegistry.FEATURE_SPONSOR, 9,
                        "sponsor.list_scan(dispatchOnScrolled)",
                    ),
                )
                .intercept { chain ->
                    val r = chain.proceed()
                    scheduleScrollScan(chain.thisObject as? android.view.View)
                    r
                }
            armed++
        }
        scrollScanArmed = armed > 0
        Logger.i("sponsor", "list scan(dispatchOnScrolled) armed=$armed")
        return scrollScanArmed
    }

    /** 已知的 RecyclerView 子类（真机日志里出现过的）。 */
    internal val RECYCLER_SUBCLASSES = listOf(
        "tv.danmaku.bili.widget.FocusInterpretableRecycleView",
        "tv.danmaku.bili.widget.InterceptHorizontalRecyclerView",
        "tv.danmaku.bili.widget.section.SectionRecyclerView",
    )

    /**
     * 滚动扫描调度 —— **尾部触发**（2026-11-04 性能，。
     *
     * 旧版是**头部触发**：第一个滚动事件就 `postDelayed(150ms)`，之后 150ms 到了照扫不误 ——
     * 一次两秒的快速滑动里会扫十来次，而每次扫描都可能给「刚绑定的卡」建角标
     * （`addView` ⇒ requestLayout）⇒ 滑动中不断插入布局，帧就掉了。
     *
     * 新版：**滚动停下 150ms 之后才扫一次**（尾部）。滑动过程中一次都不扫，
     * 停下瞬间一次性把可见卡处理完 —— 用户看到的是「停下就出标签」，不是「边滑边卡」。
     */
    internal fun scheduleScrollScan(v: android.view.View?) {
        v ?: return
        scrollPendingAt = android.os.SystemClock.uptimeMillis()
        if (scrollJobScheduled) return

        // ★★★ 2026-11-04 二次修正。
        //
        // 上一版是**纯尾部**（滚动静默 150ms 才扫一次）⇒ 滑动过程中绑定面把标签清掉
        // （`bind CLEAR pos=… src=defer`，真机实测一次甩动 8 次），而没人补
        // ⇒ 屏幕上的角标「一滑就没」。用户不接受这个取舍。
        //
        // ⇒ 现在恢复**节流**（120ms 一次，不是「停下才扫」），但扫描本身已经是便宜的：
        //   稳态 `hit=N walk=0` ≈ 0.4~0.6ms，且首次解析被分片限到每帧 3 张。
        //   这样滑动中标签能跟上，单帧开销也钉得住。
        // ★ 2026-12-14 性能：切 tab/翻页瞬间宿主自己就在主线程跑切换动画，
        //   此时插入全 RV 扫描（哪怕 0.4ms）也会叠出大尖峰（dumpsys gfxinfo 实测
        //   99th=350ms）。markPageSwitch() 后 400ms 内一律推迟到尾部，让动画先跑完。
        val now = android.os.SystemClock.uptimeMillis()
        val pageSwitching = lastPageSwitchAt != Long.MIN_VALUE && (now - lastPageSwitchAt) < 400L
        val wait = (SCROLL_THROTTLE_MS - (now - lastScrollScanAt))
            .coerceAtLeast(0L)
        val deferred = if (pageSwitching) 400L - (now - lastPageSwitchAt) else 0L
        scrollJobScheduled = true
        v.postDelayed({
            scrollJobScheduled = false
            scrollPendingAt = 0L
            lastScrollScanAt = android.os.SystemClock.uptimeMillis()
            runCatching { rescanThisRecycler(v) }
        }, wait.coerceAtLeast(deferred))
    }

    /** 滚动扫描的最小间隔（毫秒）。 */
    private const val SCROLL_THROTTLE_MS = 120L

    /** 上一次滚动扫描的时刻。 */
    @Volatile
    internal var lastScrollScanAt = 0L


    /** 滚动扫描钩子是否已挂。 */
    @Volatile
    internal var scrollScanArmed = false

    /** 最近一次滚动时刻（`uptimeMillis`），0 = 没有待处理的滚动。 */
    @Volatile
    internal var scrollPendingAt: Long = 0L

    /** 是否已排了一个延后扫描任务（合并高频滚动）。 */
    @Volatile
    internal var scrollJobScheduled = false

    /** 上一次列表扫描的指纹与时刻（节流用）。 */
    @Volatile
    internal var lastListStamp: Long = Long.MIN_VALUE

    @Volatile
    internal var lastListAtMs: Long = 0L

    /** 页面/列表内容最近一次变动的时间（切 tab/翻页时刷新，推迟扫描用）。 */
    @Volatile
    internal var lastPageSwitchAt: Long = Long.MIN_VALUE

    /** 标记一次页面切换（切 tab / 翻页 / 数据刷新）。 */
    internal fun markPageSwitch() {
        lastPageSwitchAt = android.os.SystemClock.uptimeMillis()
    }

    /** 由 `SponsorUi.install` 注入的 hook API 与宿主 ClassLoader（列表扫描用）。 */
    @Volatile
    internal var hookApi: IHookBridge? = null

    @Volatile
    internal var hostClassLoader: ClassLoader? = null

    /** 视图面是否可用（由 [installThumbnailLabels] 置位；`SponsorUi` 扫描前会问）。 */
    @Volatile
    var thumbScanArmed: Boolean = false

    /**
     * 扫一遍屏幕上的 RecyclerView，给可见卡片贴分类角标。
     *
     * 由 `SponsorUi` 的 layout listener 在**首页**调用（[HomeFeedLabels.enabled] 为真时）。
     * 只处理 `itemCount == 记录条数` 的那个列表 —— 那是「首页 feed」的最强判据。
     *
     * @param roots 当前窗口里所有 View（含 RecyclerView 的子项）
     */
    fun scanThumbnails(roots: List<android.view.View>) {
        if (!thumbScanArmed || !HomeFeedLabels.enabled()) return
        //   现在同时扫**两份**顺序表：首页推荐流 + 空间页投稿列表。
        //   两者的 `itemCount` 不同，靠这个天然区分，不会互相串。
        val lists = listOfNotNull(
            HomeFeedLabels.order().takeIf { it.isNotEmpty() }
                ?.let { it to false },
            HomeFeedLabels.spaceOrder().takeIf { it.isNotEmpty() }
                ?.let { it to true },
        )
        if (lists.isEmpty()) return
        for (v in roots) {
            val rv = v as? androidx.recyclerview.widget.RecyclerView ?: continue
            val adapter = rv.adapter ?: continue
            val lm = rv.layoutManager ?: continue
            // 找一个 itemCount 对得上的表
            // ★★ 2026-12-13 根因修复：
            //   原来是**精确相等** `adapter.itemCount == list.size`。但 9.21 首页的 adapter
            //   会在数据之外多挂 header / 加载中占位（实测 order()=10 而 itemCount=12），
            //   一旦不等就 `continue` —— **整张列表一个都不扫**，日志里连 `scan perf` 都没有。
            //   现在改成「差值 ≤2 且取最接近的那个表」：header/footer 造成的 1~2 个偏差
            //   仍能配对，同时不会把首页表和空间页表搞混（两者条数差得远）。
            val hit = lists.minByOrNull { (list, _) -> kotlin.math.abs(adapter.itemCount - list.size) }
                ?.takeIf { (list, _) -> kotlin.math.abs(adapter.itemCount - list.size) <= 2 }
                ?: continue
            val isSpace = hit.second
            for (i in 0 until rv.childCount) {
                val child = rv.getChildAt(i) ?: continue
                val pos = runCatching { lm.getPosition(child) }.getOrDefault(-1)
                if (pos < 0) continue
                annotateThumb(child, pos, isSpace)
            }
        }
    }

    /** 给一张卡贴角标（校验交给 [HomeFeedLabels.bvidAt] / [spaceBvidAt]）。 */
    /**
     * 空间页卡片标注（按标题在 `spaceOrder` 里查 bvid）。
     *
     * ★ 2026-11-03 性能：与首页统一，用「遍历所有 TextView 逐个查」+
     *   itemView tag 缓存，避免 `mainTitleOf` 取到指标串导致误匹配。
     */
    /**
     * 空间页卡片标注：**按标题在 `spaceOrder` 里查 bvid**（回退用标题自学习缓存）。
     *
     * ★★★ 2026-11-03 回滚。
     *
     * 上一版我把它改成「遍历卡片所有 TextView、第一个命中即用」——
     * 那是**错的**：空间页卡片里除了标题还有 UP 名、播放量、日期等文本，
     * 第一个命中的可能是 UP 名（如果 UP 名恰好是某个视频标题的前缀），
     * 或者根本没命中标题 ⇒ 标签错位 / 不显示。
     *
     * ⇒ **恢复原逻辑**：用 [mainTitleOf] 取「卡片里最长的、非指标类文本」——
     *   实测这才是标题，之前空间页位置与匹配都是对的。
     */
    internal fun annotateThumb(itemView: android.view.View, position: Int, isSpace: Boolean = false) {
        val title = mainTitleOf(itemView)
        val bvid = HomeFeedLabels.spaceBvidByTitle(title) ?: HomeFeedLabels.bvidByTitle(title)
        // ★ 2026-12-13 诊断：`thumb_label` 开关确认是开的，但首页看不到角标。
        //   `resolveCardBvid` 这条链是「视图标题 → 表里查 bvid → 缓存查分类」，
        //   任一跳 miss 都会静默不贴，所以这里把**输入与每一跳的输出**打出来。
        //   用 `android.util.Log` 是为了绕开 Logger 的 bvid 脱敏（本地日志、仅前 12 条）。
        if (thumbDiag++ < 12) {
            Logger.d("ui", "thumb pos=" + position + " space=" + isSpace +
                    " title=" + (title?.take(18) ?: "null") +
                    " bvid=" + (bvid ?: "null") +
                    " cat=" + (if (bvid.isNullOrEmpty()) "-" else VideoLabelCache.cachedOnly(bvid) ?: "none"),
            )
        }
        if (bvid.isNullOrEmpty()) {
            ThumbnailLabel.apply(itemView, null)
            return
        }
        val category = VideoLabelCache.labelOf(bvid) { SponsorFeature.scheduleRescan() }
        ThumbnailLabel.apply(itemView, category)
    }
}

