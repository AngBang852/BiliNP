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

    internal fun scanRecyclerChildren(rv: android.view.View, kids: Int, isSpace: Boolean) {
        // ★ 2026-11-04 性能剖析（用户：「再想想看怎么做到速度快性能好」）：
        //   外面用 `dumpsys gfxinfo` 量的是**整机合成**（图像解码、网络都在里面，噪声极大），
        //   要判断「我们这段代码贵不贵」，只能量自己：每 50 次扫描打一行
        //   `scan perf n / avg / max`。开销是两次 `nanoTime`，可以常驻。
        val t0 = System.nanoTime()
        scanLastHits = 0
        scanLastWalks = 0
        try {
            scanRecyclerChildrenInner(rv, kids, isSpace)
        } finally {
            val us = (System.nanoTime() - t0) / 1000L
            scanPerfCount++
            scanPerfTotalUs += us
            if (us > scanPerfMaxUs) scanPerfMaxUs = us
            // 慢扫单条记一笔：37ms 那种必须能定位到「哪一次、几张卡、命中还是走了子树」。
            if (us > 8_000L) {
                Logger.i(
                    "sponsor",
                    "scan slow us=$us kids=$kids space=$isSpace " +
                        "hit=$scanLastHits walk=$scanLastWalks",
                )
            }
            if (scanPerfCount % 50L == 0L) {
                Logger.i(
                    "sponsor",
                    "scan perf n=$scanPerfCount avg=${scanPerfTotalUs / scanPerfCount}us " +
                        "max=${scanPerfMaxUs}us kids=$kids hit=$scanLastHits walk=$scanLastWalks",
                )
            }
        }
    }

    /** 扫描性能计数。 */
    @Volatile
    internal var scanPerfCount = 0L

    @Volatile
    internal var scanPerfTotalUs = 0L

    @Volatile
    internal var scanPerfMaxUs = 0L

    internal fun scanRecyclerChildrenInner(rv: android.view.View, kids: Int, isSpace: Boolean) {
        // 空间页用「位置索引」重新解析未缓存的卡（内层 adapter，下标严格对齐）
        val rvAdapter = if (isSpace) runCatching { RvAccess.adapter(rv) }.getOrNull() else null
        // ★ 2026-11-04：每次重扫先同步 fragment 的完整列表（翻页后它会长大）
        if (isSpace) runCatching { SponsorFeature.syncSpaceListFromAdapter(rvAdapter) }
        // ★ 2026-11-03 诊断（按插件思路）：dump 一张卡的**所有 View 的 tag 对象类型**
        //   插件是靠卡片自带 `<a href>` 取 bvid；Android 上对应的是 `View.getTag()` 挂的数据对象。
        //   之前只打印 `tag as? String`，对象 tag 全被漏掉了。
        if (!isSpace && cardTagDumpDone.compareAndSet(false, true)) {
            runCatching {
                // ★ 前几张多是 banner/直播卡（无 tag、无 bvid），dump 前 4 张
                for (i in 0 until minOf(kids, 4)) {
                    val c = RvAccess.childAt(rv, i) ?: continue
                    dumpCardTags(c, i)
                }
            }
        }
        // ---- 搜索页探针（2026-11-04，一次性）----------------------------------
        //
        // 搜索页的卡片数据对象是什么、有没有 bvid/aid，只能实测。
        // 这里把前 3 张卡的**每个 View 的 tag 类名**和**tag 对象的字段**打出来 ——
        // 有了这份 dump 才能写「搜索页怎么取 bvid」，而不是猜一个类名去反射。
        if (SponsorFeature.SEARCH_DIAG && lastScanAct == SponsorFeature.SEARCH_ACTIVITY && searchProbeDone.compareAndSet(false, true)) {
            runCatching {
                for (i in 0 until minOf(kids, 3)) {
                    val c = RvAccess.childAt(rv, i) ?: continue
                    dumpCardTags(c, i)
                    dumpCardTagObjects(c, i)
                }
            }
        }
        // ★ 2026-11-04 搜索页诊断（首批 20 次）：每次扫描把「这个 RV 有幾张卡 + 前 3 张卡的
        //   全部文本」打出来。没有这份事实就无法判断「搜索结果的卡片到底有没有被扫到」
        //   —— 只靠「解析出 bvid 才打一行」的日志，扫不到卡时会完全静默。
        if (SponsorFeature.SEARCH_DIAG && lastScanAct == SponsorFeature.SEARCH_ACTIVITY && searchScanProbe < 6) {
            searchScanProbe++
            val ad = runCatching { RvAccess.adapter(rv)?.javaClass?.simpleName }.getOrNull()
            val out = StringBuilder("search scan rv=$ad kids=$kids | ")
            for (i in 0 until minOf(kids, 3)) {
                val c = runCatching { RvAccess.childAt(rv, i) }.getOrNull() ?: continue
                out.append("#$i={").append(textsOf(c).joinToString("/")).append("} ")
            }
            Logger.i("sponsor", out.toString().take(600))
        }
        // ★★★ 2026-11-04 分片扫描（用户：「再想想看怎么做到速度快性能好」）。
        //
        // 自带剖析（`scan perf` / `scan slow`）给出的真机事实：
        // ```
        // scan slow us=26075 kids=7 hit=0 walk=7   ← 冷的那一次：7 张卡全走子树 = 26ms（掉帧）
        // scan perf n=150  avg=890us  hit=7 walk=0 ← 稳态：全部命中缓存，几乎不花时间
        // ```
        // ⇒ 贵的只有「第一次解析」（JIT 冷 + 类加载 + 反射首用），而它一帧里做 7 张。
        // ⇒ 每帧最多解析 `MAX_WALKS_PER_SCAN` 张，其余排队下一帧续跑：
        //   主线程单帧额外开销被钉死在 2~3 张卡的量级，标签在几十毫秒内陆续出现（无感）。
        var walkBudget = MAX_WALKS_PER_SCAN
        // 9.20 首页 adapter `boy1`：字段 `b` 就是 `List<PegasusHolderData>`，
        // 用 `getChildAdapterPosition` 拿到下标后可直接取卡片本体 → bvid，
        // 不再依赖标题文本（标题截断时一定失败）。
        val homeAdapter = RvAccess.adapter(rv)
        val adapterList = runCatching {
            if (homeAdapter?.javaClass?.name in setOf("boy1", "n6y1")) {
                CompatReflect.getField(homeAdapter, "b") as? List<*>
            } else null
        }.getOrNull()
        for (i in 0 until kids) {
            val child = runCatching { RvAccess.childAt(rv, i) }.getOrNull() ?: continue
            val peeked = peekCardCache(child)
            var bvid: String?
            var coverHint: android.view.View? = null
            if (peeked === CACHE_ABSENT) {
                if (walkBudget <= 0) {
                    enqueueCard(child, isSpace)
                    continue
                }
                walkBudget--
                scanLastWalks++
                val adapterItem = runCatching {
                    adapterList?.getOrNull(RvAccess.childAdapterPosition(rv, child))
                }.getOrNull()
                if (adapterItem != null) {
                    bvid = directBvidOf(adapterItem) ?: SponsorFeature.bvidOfCard(adapterItem)
                    if (bvid.isNullOrEmpty()) {
                        // 兜底：旧路径（标题/tag）
                        val probe = probeCard(child, isSpace)
                        bvid = probe.bvid
                        coverHint = probe.cover
                    }
                } else {
                    val probe = probeCard(child, isSpace)
                    bvid = probe.bvid
                    coverHint = probe.cover
                }
                writeCardCache(child, bvid)
            } else {
                bvid = peeked as? String
            }
            if (bvid.isNullOrEmpty()) {
                // ★★★ 2026-11-04 修（用户：「关注页怎么不是视频都标了？」）：
                //   上一版验收模式对**所有卡**强制贴标，于是关注页的动态图文卡、UP 卡、
                //   广告卡（没有 bvid）也被贴了角标 —— 那不是真实行为，是验收开关的副作用。
                //   ⇒ 收窄成「**解析出 bvid 的卡**才强制贴标」：真实视频照样全贴（方便逐页验收），
                //     非视频卡回归「不贴」。默认关（`SponsorFeature.FORCE_LABEL_ALL=false`）时本段完全不生效。
                // ★★★ 2026-11-05（用户：「还是乱标的」）：
                //   这一支原来只是 `continue`，**不动已经贴在卡上的角标** ——
                //   卡片滚进来、解析不出 bvid 时，上一轮复用留下的 overlay 就留在卡上
                //   ⇒ 看到的角标属于**别的视频**（乱标）。
                //   ⇒ 解析不出就必须把角标摘掉（快路径 O(1)，不遍历、不布局）。
                ThumbnailLabel.apply(child, null)
                if (SponsorFeature.SEARCH_DIAG && lastScanAct == SponsorFeature.SEARCH_ACTIVITY && searchMissProbe < 4) {
                    searchMissProbe++
                    Logger.i(
                        "sponsor",
                        "search miss i=$i texts=${textsOf(child).take(2)} " +
                            "cacheN=${HomeFeedLabels.titleCacheSize()}",
                    )
                }
                continue
            }
            // ★★★ 2026-11-04 修（用户：「等了半天，后面的视频也没标记」）。
            //   滚动重扫拿到 bvid 后**必须触发拉取**，否则这些卡永远没人查
            //   （bind 路径在空间页走 `src=defer`，拿不到 bvid，自然不会拉）。
            // 2026-12-13 诊断：这是首页**真正**的贴标入口（`scanThumbnails`/`annotateThumb` 那条路
            // 首页走不到）。打印「解析出的 bvid + 缓存里的分类」，区分「没解析出 bvid」与「没拉到分类」。
            if (thumbDiag++ < 12) {
                android.util.Log.i(
                    "BiliNP-Diag",
                    "label pos=" + i + " bvid=" + bvid +
                        " cat=" + (VideoLabelCache.cachedOnly(bvid) ?: "none") +
                        " cover=" + (coverHint != null),
                )
            }
            labelCard(child, bvid, i, coverHint)
        }
        drainPending(rv)
    }

    /**
     * 每帧最多解析几张卡（2026-11-04 分片）。
     *
     * 3 张 ≈ 冷态 3 × 3ms = 9ms、暖态 3 × 0.2ms；比原来「一帧 7 张 = 26ms」稳得多。
     */
    private const val MAX_WALKS_PER_SCAN = 3

    /** 贴标后的身份核验日志计数（前 40 条）。 */
    @Volatile
    internal var labelVerifyProbe = 0

    /** 标题反查被丢弃的次数（诊断）。 */
    @Volatile
    internal var mismatchProbe = 0

    /** 封面至少要占卡片面积的百分比（与 `ThumbnailLabel.COVER_MIN_RATIO` 同一判据）。 */
    private const val COVER_MIN_RATIO_PCT = 12

    /** 待解析队列（卡片 View + 是否空间页）。 */
    internal val pendingCards = java.util.ArrayDeque<Pair<android.view.View, Boolean>>()

    /** 是否已排了一次「续跑」。 */
    @Volatile
    internal var drainPosted = false

    /** 入队（同一张卡不重复入队；上限 24，防极端滚动下无限增长）。 */
    internal fun enqueueCard(child: android.view.View, isSpace: Boolean) {
        if (pendingCards.size >= 24) return
        if (pendingCards.any { it.first === child }) return
        pendingCards.addLast(child to isSpace)
    }

    /**
     * 下一帧继续解析排队的卡片。
     *
     * 用 `postDelayed(16ms)` 而不是 `post`：让**当前这一帧先画出来**，
     * 把解析推到下一帧开头，避免和这一帧的 layout/绘制抢时间。
     */
    internal fun drainPending(rv: android.view.View) {
        if (pendingCards.isEmpty() || drainPosted) return
        drainPosted = true
        rv.postDelayed({
            drainPosted = false
            runCatching {
                var budget = MAX_WALKS_PER_SCAN
                while (budget > 0 && pendingCards.isNotEmpty()) {
                    val (child, isSpace) = pendingCards.removeFirst()
                    if (!child.isAttachedToWindow) continue
                    budget--
                    scanLastWalks++
                    val bvid = resolveCardBvid(child, isSpace)
                    writeCardCache(child, bvid)
                    if (!bvid.isNullOrEmpty()) labelCard(child, bvid, -1)
                }
            }
            runCatching { drainPending(rv) }
        }, 16L)
    }

    /**
     * 给一张卡贴标签（解析出 bvid 之后的全部收尾：查分类 → 触发拉取 → apply）。
     *
     * 抽出来是因为「当帧扫描」与「分片续跑」两条路要走**完全一样**的收尾逻辑。
     */
    internal fun labelCard(
        child: android.view.View,
        bvid: String,
        index: Int,
        coverHint: android.view.View? = null,
        /** 验收用：非 null 时直接用这个分类画，不查缓存、也不需要 bvid。 */
        forcedCat: String? = null,
    ) {
        var cat = forcedCat ?: VideoLabelCache.cachedOnly(bvid) ?: VideoLabelCache.labelOf(bvid)
        // ★★★ 2026-11-04 诊断开关（用户：「先测试下各个页面能不能正常贴标」）。
        //
        // ★ 2026-12-13 修正（用户：「先查询，不管查询到什么数据都贴标，你查都没查就贴标？」）：
        //   旧实现在 `cat == null` 时**立刻**画 `sponsor` —— 而此刻 `labelOf` 只是刚把请求
        //   排进队列，**服务器还没答复**。那等于「没查就贴」，验收不到任何东西。
        //   现在改成两步：本次只负责**发起查询**（不贴标），等它的回调触发重扫，
        //   重扫时若该 prefix **已经查过**（`contains(prefix)`，空结果也算查过）才落标。
        //   ⇒ 每一张贴上标的卡，背后都确实完成过一次服务器查询。
        if (SponsorFeature.FORCE_LABEL_ALL && cat == null) {
            val prefix = runCatching {
                SponsorClient.hashPrefix(bvid, VideoLabelCache.LABEL_PREFIX_LEN)
            }.getOrNull()
            if (prefix != null && VideoLabelCache.contains(prefix)) {
                cat = SponsorFeature.FORCE_LABEL_CATEGORY
            }
        }
        // ★ 2026-11-05：带分类的卡额外打一行「bvid + 卡片标题」，用来核验
        //   「这条 bvid 的登记标题 == 这张卡的标题」（乱标的唯一客观判据）。
        if (cat != null && labelVerifyProbe < 40) {
            labelVerifyProbe++
            Logger.i(
                "sponsor",
                "LABEL-BIND bvid=" + bvid + " cat=" + cat +
                    " cardTitle=" + (mainTitleOf(child)?.take(20) ?: "-") +
                    " knownTitle=" + HomeFeedLabels.titleOf(bvid).take(20),
            )
        }
        if (SponsorFeature.cardScanProbe < 200) {
            SponsorFeature.cardScanProbe++
            // 标题那一段要走一次 `mainTitleOf` 全树遍历，只在诊断开关打开时才取。
            Logger.i(
                "sponsor",
                if (SponsorFeature.SEARCH_DIAG) {
                    "card i=$index bvid=$bvid cat=${cat ?: "-"} " +
                        "title=${mainTitleOf(child)?.take(16) ?: "-"}"
                } else {
                    "card i=$index bvid=$bvid cat=${cat ?: "-"}"
                },
            )
        }
        // ★ 2026-11-04（搜索页覆盖）：搜索卡与首页卡同一版式 —— 封面在父容器里
        //   有内边距（左图右文），必须按 `cover.left/top` 偏移才落在封面内。
        //
        // ⚠ **只对搜索页开这个开关**：空间页 `cover.left≈0`，用户已验收过位置
        //   （「原来就很好了，一改就不对」）；首页上一轮也已验收，扫描路径保持原样。
        // ★★★ 2026-11-04 修（逐页验收发现：**热门页 `inside=false`**）。
        //
        // 真机证据（强制贴标模式下每张卡都画，一眼就能看出几何错）：
        // ```
        // VERIFY cat=sponsor inside=false label=0,2340 | cover=42,2375 | card=0,2340
        // ```
        // 热门卡是「封面在自己父容器里有 42px 左内边距」的版式，而 `alignToCover=false`
        // ⇒ 只按父容器贴 6dp ⇒ 标签落到封面左边外面。
        //
        // ⇒ 现在 `alignToCover` **对所有页面都开**：`create()` 里的自校正逻辑是按
        //   **封面矩形**算的（`wantX = cover.x + 6dp`），所以：
        //   - 空间页 `cover.left=42`、标签原本就在 63 ⇒ 算出来还是 63，**一个像素不动**；
        //   - 首页/热门/搜索 都自动落进封面内。
        // ★ 2026-11-04 逐页验收（用户：「热门页的标太靠边了，上边距和左边距要加些」）：
        //   同一套自校正逻辑，**按页面给不同 inset** ——
        //   - 搜索页 / 空间页：6dp（用户已逐页验收过）；
        //   - 首页 / 热门：10dp（热门卡封面更宽、留白更多，6dp 贴得太靠边）。
        val insetDp = if (lastScanAct == SponsorFeature.HOME_ACTIVITY) 10 else 6
        ThumbnailLabel.apply(
            child, cat,
            alignToCover = true,
            coverHint = coverHint,
            insetStartDp = insetDp,
            insetTopDp = insetDp,
        )
    }

    /** 卡片 tag dump 是否已做。 */
    internal val cardTagDumpDone = AtomicBoolean(false)

    /**
     * 诊断：dump 一张卡里**每个 View 的 tag 对象**（类名 + 若为 String 则打印值）。
     *
     * 插件用 `a[href]` 取 bvid；Android 上最接近的是 `View.getTag()` 挂的数据对象。
     */
    internal fun dumpCardTags(card: android.view.View, index: Int) {
        val out = ArrayList<String>(16)
        fun walk(v: android.view.View, d: Int) {
            if (d > 6 || out.size >= 20) return
            val tagObj = v.tag
            if (tagObj != null) {
                val desc = when (tagObj) {
                    is String -> "S('${tagObj.take(40)}')"
                    else -> tagObj.javaClass.name.take(70)
                }
                out.add("${v.javaClass.simpleName}[$d]tag=$desc")
            }
            v.contentDescription?.toString()?.take(50)?.let {
                if (it.isNotBlank()) out.add("${v.javaClass.simpleName}[$d]cd='$it'")
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        Logger.i("sponsor", "CARD TAGS #$index: " + out.joinToString(" | ").take(900))
    }

    /** 最近一次扫描时前台的 Activity（搜索页探针用；`onListLayout` / `rescanThisRecycler` 写入）。 */
    @Volatile
    internal var lastScanAct: String? = null

    /** 搜索页扫描诊断计数（首批 20 次）。 */
    @Volatile
    internal var searchScanProbe = 0

    /** 搜索页「卡片没解析出 bvid」诊断计数（前 8 张）。 */
    @Volatile
    internal var searchMissProbe = 0

    /** 搜索页探针是否已跑过（一次性，避免每次滚动都 dump）。 */
    internal val searchProbeDone = AtomicBoolean(false)

    /**
     * 诊断：dump 一张卡里**每个 tag 对象自身的字段**（类名 + 字段名/值）。
     *
     * `dumpCardTags` 只给「tag 是什么类」；搜索页要知道的是「这个类里有没有 bvid / aid /
     * uri 之类能定位视频的字段」—— 所以再往里挖一层。只用于一次性探针，不进热路径。
     */
    internal fun dumpCardTagObjects(card: android.view.View, index: Int) {
        var n = 0
        fun walk(v: android.view.View, d: Int) {
            if (d > 6 || n >= 4) return
            val t = v.tag
            if (t != null && t !is String && SponsorFeature.looksLikeCardData(t)) {
                n++
                Logger.i("sponsor", "SEARCH TAG OBJ #$index.${n} cls=${t.javaClass.name}")
                runCatching { SponsorFeature.dumpObjFields("SEARCH OBJ#$index.${n}", t, 2) }
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        if (n == 0) Logger.i("sponsor", "SEARCH TAG OBJ #$index none (no card-data tag)")
    }

    /**
     * 挂 **`RecyclerView.dispatchOnScrolled(int,int)`** 钩子（全局一次），
     * 滚动时重扫。
     *
     * ★★★ 2026-11-03 三次修正（用户：「滑动会跑到其他卡片上」）：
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
        // ★★★ 2026-11-03 修（用户：「后面的卡片半天还是没有标签」）：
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
     * 滚动扫描调度 —— **尾部触发**（2026-11-04 性能，用户：「首页信息量多，快速滑动就掉帧」）。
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

        // ★★★ 2026-11-04 二次修正（用户：「有了标签的一滑动都没有了？」）。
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

    /** 重扫单个 RecyclerView（滚动回调里用）。 */
    internal fun rescanThisRecycler(rv: android.view.View) {
        val act = currentActivityName() ?: return
        if (act !in LIST_ACTIVITIES) return
        if (!HomeFeedLabels.enabled()) return
        lastScanAct = act
        val kids = runCatching { RvAccess.childCount(rv) }.getOrDefault(0)
        if (kids <= 0) return
        // 诊断（前几次）：空间页的 RecyclerView 用的 adapter 到底是哪个类
        if (spaceRvProbe < 6) {
            spaceRvProbe++
            val ad = runCatching { RvAccess.adapter(rv) }.getOrNull()
            val count = runCatching {
                ad?.javaClass?.getMethod("getItemCount")?.invoke(ad) as? Int
            }.getOrNull()
            // 挖内层 adapter（section 包装类的字段 a）
            val inner = runCatching { CompatReflect.getField(ad, "a") }.getOrNull()
            val innerCount = runCatching {
                inner?.javaClass?.getMethod("getItemCount")?.invoke(inner) as? Int
            }.getOrNull()
            Logger.i(
                "sponsor",
                "rv ad=${ad?.javaClass?.simpleName} n=$count " +
                    "inner=${inner?.javaClass?.simpleName} innerN=$innerCount " +
                    "act=${act.substringAfterLast('.')}",
            )
        }
        scanRecyclerChildren(rv, kids, act in SPACE_ONLY_ACTIVITIES)
    }

    /** 空间页 RV adapter 诊断计数。 */
    @Volatile
    internal var spaceRvProbe = 0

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

    /**
     * RecyclerView 的**反射方法缓存**。
     *
     * 真机实证：存在两个类加载器下的同名 `RecyclerView` ⇒ `as?` 判断不可靠，
     * 只能反射；但方法查找可以按实现类缓存，避免每帧 `getMethod`。
     */
    internal object RvAccess {
        private val cache = java.util.concurrent.ConcurrentHashMap<Class<*>, Array<java.lang.reflect.Method>>()

        private fun methods(cls: Class<*>): Array<java.lang.reflect.Method> =
            cache.getOrPut(cls) {
                arrayOf(
                    cls.getMethod("getChildCount"),
                    cls.getMethod("getChildAt", Integer.TYPE),
                    cls.getMethod("getAdapter"),
                    cls.getMethod("getLayoutManager"),
                )
            }

        fun childCount(rv: android.view.View): Int =
            methods(rv.javaClass)[0].invoke(rv) as? Int ?: 0

        fun childAt(rv: android.view.View, i: Int): android.view.View? =
            methods(rv.javaClass)[1].invoke(rv, i) as? android.view.View

        fun adapter(rv: android.view.View): Any? =
            runCatching { methods(rv.javaClass)[2].invoke(rv) }.getOrNull()

        fun layoutManager(rv: android.view.View): Any? =
            runCatching { methods(rv.javaClass)[3].invoke(rv) }.getOrNull()

        private val vhCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method?>()

        /** `RecyclerView.getChildAdapterPosition(View)`（9.20 首页卡片 → adapter 下标）。 */
        private val posCache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method?>()

        fun childAdapterPosition(rv: android.view.View, child: android.view.View): Int = runCatching {
            val m = posCache.getOrPut(rv.javaClass) {
                runCatching {
                    rv.javaClass.getMethod("getChildAdapterPosition", android.view.View::class.java)
                }.getOrNull()
            } ?: return -1
            (m.invoke(rv, child) as? Number)?.toInt() ?: -1
        }.getOrDefault(-1)
    }

    /** 卡片里所有可当标题的文本（诊断用）。 */
    internal fun textsOf(card: android.view.View): List<String> {
        val out = ArrayList<String>(6)
        fun walk(v: android.view.View, d: Int) {
            if (out.size >= 6 || d > 6) return
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.length >= 4 && !isMetricText(t)) out.add(t.take(12))
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        return out
    }

    /**
     * 「没有可用缓存」的哨兵值 —— 与「缓存里记的就是空结果」区分开。
     *
     * ★★★ 2026-11-04 性能（用户：「再优化优化封面标签的性能」）。
     *
     * 扫描面把 bvid（**包括「解析不出来」**）缓存在 `itemView` 的 tag 上，键里带代次：
     * - 命中且有值 → 直接贴标签（O(1)）；
     * - 命中且为空 → 这张卡本来就没有恰饭，本轮直接跳过（不再走子树）；
     * - 无缓存/代次过期 → 才真的去遍历子树。
     *
     * 旧实现「空结果不缓存」，于是每轮重扫都会对同一批没恰饭的卡重复走两趟树
     * （滚动时 150ms 一轮）——这是当时隐形的固定开销。
     */
    internal val CACHE_ABSENT = Any()

    /** 读卡片缓存：`String` = 有 bvid；`null` = 缓存过「没有」；[CACHE_ABSENT] = 无有效缓存。 */
    internal fun peekCardCache(itemView: android.view.View): Any? {
        val gen = cardCacheGen()
        val raw = itemView.getTag(VIEW_BVID_KEY) as? String ?: return CACHE_ABSENT
        val p1 = raw.indexOf('|')
        if (p1 <= 0) return CACHE_ABSENT
        val p2 = raw.indexOf('|', p1 + 1)
        if (p2 <= 0) return CACHE_ABSENT
        if (raw.substring(0, p1).toIntOrNull() != gen) return CACHE_ABSENT
        // ★★★ 2026-11-05（用户：「还是乱标的」）：
        //   只按「数据代次」缓存是不够的 —— itemView 复用给**另一条视频**时，
        //   代次可能没变（数据面没更新），缓存里还是上一条的 bvid ⇒ 角标贴到别人卡上。
        //   ⇒ 缓存里再存一份**卡片内容指纹**（第一段文本的 hash），读的时候重算比对，
        //     对不上就当没缓存、重新解析。
        val fpStored = raw.substring(p1 + 1, p2).toIntOrNull() ?: return CACHE_ABSENT
        if (fpStored != cardFingerprint(itemView)) return CACHE_ABSENT
        scanLastHits++
        return raw.substring(p2 + 1).ifEmpty { null }
    }

    /** 写卡片缓存（空结果也写，代次/内容任一变化就失效）。 */
    internal fun writeCardCache(itemView: android.view.View, bvid: String?) {
        itemView.setTag(
            VIEW_BVID_KEY,
            "${cardCacheGen()}|${cardFingerprint(itemView)}|${bvid.orEmpty()}",
        )
    }

    /**
     * 卡片内容指纹：**第一段像标题的文本**的 hash。
     *
     * 代价是深度受限的一次遍历，但**找到第一段就返回**（通常两步之内），
     * 且只在「读/写缓存」时各调一次；换来的是「itemView 换了视频，缓存一定失效」。
     */
    internal fun cardFingerprint(card: android.view.View): Int {
        var fp = 0
        fun walk(v: android.view.View, d: Int): Boolean {
            if (d > 6) return false
            if (v is android.widget.TextView) {
                val s = v.text?.toString()?.trim().orEmpty()
                if (s.length >= 4 && !isMetricText(s)) {
                    fp = s.hashCode()
                    return true
                }
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) {
                    if (walk(v.getChildAt(i), d + 1)) return true
                }
            }
            return false
        }
        walk(card, 0)
        return fp
    }

    /** 上一次扫描里「缓存命中 / 走了子树」的卡片数（性能剖析用）。 */
    @Volatile
    internal var scanLastHits = 0

    @Volatile
    internal var scanLastWalks = 0

    /** 卡片 bvid 缓存的代次：数据面三份表 + 标题累积缓存任一变化都会让它换代。 */
    internal fun cardCacheGen(): Int =
        HomeFeedLabels.generation() +
            HomeFeedLabels.spaceGeneration() +
            HomeFeedLabels.titleGeneration()

    /**
     * **单趟**解析一张卡的 bvid（2026-11-04 性能）。
     *
     * 旧实现是两趟子树遍历：
     * - `bvidFromViewTag`：找「tag 是卡数据对象」的 View（空间页主路径）；
     * - `resolveBvidByTexts`：把每个 TextView 的文本拿去查三份表（首页/搜索主路径）。
     *
     * 一张卡两趟、一屏 7~10 张卡、滚动时每 150ms 一轮 ⇒ 主线程上的固定开销。
     * 现在合并成一趟：同一次遍历里既收「第一个看起来像卡数据的 tag」，
     * 也收最多 4 段候选标题；遍历结束后先试 tag（更准），再按标题查表。
     *
     * 自己的角标 View（tag = `bilipnp.sponsor.label*`）**整棵跳过** ——
     * 它的文本是「赞助/恰饭」，混进标题候选里迟早配到一条同名视频上。
     */
    /**
     * 一次遍历的产物：bvid + **顺手找到的封面 View**。
     *
     * 封面为什么要在这里一起找：`ThumbnailLabel.create()` 里为了定位角标父容器，
     * 会调用 `largestImage()`（深度 24 的全树遍历）。既然解析 bvid 时**已经把整棵子树
     * 走了一遍**，就顺手记下「面积最大的可见 ImageView」，再通过
     * `ThumbnailLabel.apply(coverHint=…)` 传下去 —— 每次建角标少走一整棵树。
     */
    internal class CardProbe(val bvid: String?, val cover: android.view.View?)

    /**
     * **严格取本卡 bvid**：只接受对象自身（含父类）的 `bvid` 字段或 `getBvid()`。
     *
     * 不做递归、不扫字符串 —— 卡片数据对象里常常还挂着「关联视频 / 广告位 / 预告」的
     * bvid，递归去挖会挖到别人的，那就是乱标的根源（2026-11-05）。
     */
    internal fun directBvidOf(obj: Any): String? {
        runCatching { obj.javaClass.getMethod("getBvid").invoke(obj) as? String }
            .getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            val cls = c
            val f = runCatching { cls.getDeclaredField("bvid") }.getOrNull()
            if (f != null && f.type == String::class.java) {
                val v = runCatching { f.isAccessible = true; f.get(obj) as? String }.getOrNull()
                if (!v.isNullOrBlank()) return v
            }
            c = c.superclass
        }
        // 9.20：`getArgs().getAid()` → 官方 aid → bvid（比标题匹配可靠）
        return runCatching {
            val args = CompatReflect.callMethod(obj, "getArgs")
            val aid = (args?.let { CompatReflect.callMethod(it, "getAid") } as? Number)?.toLong() ?: 0L
            if (aid > 0) com.bilipnp.app.core.util.BvConverter.toBvid(aid) else null
        }.getOrNull()
    }

    /** 兼容旧调用（只要 bvid 的地方）。 */
    internal fun resolveCardBvid(card: android.view.View, isSpace: Boolean): String? =
        probeCard(card, isSpace).bvid

    internal fun probeCard(card: android.view.View, isSpace: Boolean): CardProbe {
        var tagBvid: String? = null
        var tagObj: Any? = null
        var bestCover: android.view.View? = null
        var bestArea = 0
        val texts = ArrayList<String>(4)

        fun walk(v: android.view.View, d: Int) {
            if (d > 6) return
            val tag = v.tag
            if (tag is String && tag.startsWith("bilipnp.sponsor.label")) return
            // 9.20 的卡片根节点把完整标题放在 contentDescription（`视频,<标题>,xx万观看,...`），
            // 比截断的 TextView 更可靠 —— 先收它，标题反查命中率最高。
            val cd = v.contentDescription?.toString().orEmpty()
            if (cd.contains("观看") && texts.size < 4) {
                val seg = cd.split(',').getOrNull(1)?.trim().orEmpty()
                if (seg.length >= 4 && !seg.startsWith("视频") && !seg.startsWith("竖版")) texts.add(seg)
            }
            if (tagObj == null && tag != null && tag !is String && SponsorFeature.looksLikeCardData(tag)) {
                tagObj = tag
            }
            if (v is android.widget.ImageView && v.visibility == android.view.View.VISIBLE) {
                val area = v.width * v.height
                if (area > bestArea) {
                    bestArea = area
                    bestCover = v
                }
            }
            // （封面相对面积过滤在 `walk` 之后统一做，见下方 `cardArea` 判定）
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.length >= 4 && !isMetricText(t) && texts.size < 4) texts.add(t)
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        // ★ 2026-11-04：与 `ThumbnailLabel.largestImage` 同一条相对面积判据 ——
        //   否则这里会把 UP 头像当成封面带下去（关注/动态流卡片实测过）。
        val cardArea = card.width * card.height
        val cover = if (bestArea > 0 &&
            (cardArea <= 0 || bestArea * 100 >= cardArea * COVER_MIN_RATIO_PCT)
        ) bestCover else null

        // ★★★ 2026-11-05（用户：「还是乱标的」）：
        //   这里原来用 `SponsorUtil.digBvid(obj, 0)` —— 它会把对象里**任意层级**的「看起来像 BV 号
        //   的字符串」都当成这张卡的 bvid。首页/热门的卡数据对象里往往还挂着
        //   关联视频、广告位、预告的 bvid ⇒ **贴到别人的分类上**（真正的乱标源）。
        //   ⇒ 只认「对象自己直接带 bvid 字段 / getBvid()」。拿不到就走标题反查。
        tagObj?.let { tagBvid = directBvidOf(it) }
        if (!tagBvid.isNullOrEmpty()) return CardProbe(tagBvid, cover)

        // 空间页：只信空间页顺序表的**严格唯一命中**（标题撞车就放弃）。
        if (isSpace) {
            val title = texts.maxByOrNull { it.length }
            return CardProbe(HomeFeedLabels.spaceBvidByExactTitle(title), cover)
        }
        // 首页 / 热门 / 搜索：**严格唯一命中**（2026-11-05，用户：「还是乱标的」）
        //
        // 旧的 `homeBvidByTitle / popularBvidByTitle / bvidByTitle` 都是
        // **前缀匹配、先到先得**：卡片上的 UP 名、系列标题、相似标题只要以某条登记标题
        // 开头，就会拿到**别人的** bvid ⇒ 角标整片贴错（用户说的「乱标」）。
        //
        // ⇒ 现在只认 `bvidByUniqueTitle`：归一化完全相同，或有且只有一个 ≥85% 重合的候选；
        //   再过一道 `bvidMatchesCardTexts`（拿 bvid 反查它登记的标题，要求与卡片文本吻合）。
        for (t in texts) {
            val bv = HomeFeedLabels.bvidByUniqueTitle(t) ?: continue
            if (HomeFeedLabels.bvidMatchesCardTexts(bv, texts)) return CardProbe(bv, cover)
            if (mismatchProbe < 12) {
                mismatchProbe++
                Logger.i(
                    "sponsor",
                    "title mismatch drop bv=" + bv.take(12) + " text=" + t.take(16),
                )
            }
        }
        return CardProbe(null, cover)
    }

    /**
     * 卡片 tag key（缓存已解析的 bvid，避免每次布局都重算）。
     *
     * 用一个不会和宿主冲突的**固定 key**（宿主不会用这么大的 tag id）。
     */
    internal val VIEW_BVID_KEY = 0x7B1B0F01

    /** 指标类文本（播放量/时长/日期/弹幕数），不可能是标题。 */
    internal val METRIC_REGEX = Regex("""^[\d.:万亿美元,]+$""")
    internal val DATE_REGEX = Regex("""^\d{4}-\d{1,2}-\d{1,2}.*$""")

    internal fun isMetricText(t: String): Boolean {
        if (METRIC_REGEX.matches(t)) return true
        if (t.endsWith("万") || t.endsWith("亿")) return true
        if (DATE_REGEX.matches(t) && t.length <= 20) return true
        return false
    }

    /**
     * 卡片里「最长的那段文本」= 视频标题（短的都是播放量/时长/日期）。
     *
     * ★★★ 2026-11-03 性能（用户：「滑动还是掉帧」，空间页 A/B：开 22.51% vs 关 9.21%）。
     *
     * 旧版在 `walk` 内部**为每个 TextView 都 `Regex(...)` 新建三个正则对象**
     * （`^[\d.:万亿美元]+$`、`^\d{4}-\d{1,2}-\d{1,2}$`）。
     * 正则**编译**是重量级操作，一屏 6 张卡 × 每卡 10 个 TextView × 每次滚动
     * ⇒ 每秒编译几百个 Pattern ⇒ 主线程被打爆。
     *
     * ⇒ 正则提到伴生常量，只编译一次；再用 `isMetricText` 复用。
     */
    internal fun mainTitleOf(card: android.view.View): String? {
        var best = ""
        fun walk(v: android.view.View, d: Int) {
            if (d > 5) return
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (!isMetricText(t) && t.length > best.length) best = t
            }
            if (v is android.view.ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(card, 0)
        return best.takeIf { it.length >= 4 }
    }

    /**
     * 需要扫封面标签的**列表页** Activity。
     *
     * ★ 2026-11-02 用户：「首页推荐能不能生效？首页热门覆盖上，关注页覆盖上。」
     *   这三个 tab 都在 `MainActivityV2` 里（底部导航切换），
     *   所以加上它就同时覆盖 推荐 / 热门 / 关注。
     */
    internal val LIST_ACTIVITIES = setOf(
        // UP 主空间页（2026-11-02）
        "com.bilibili.app.authorspace.ui.AuthorSpaceActivity",
        // ★ 2026-11-28 9.20 新空间页（真机 topResumedActivity 实测）
        "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity",
        // 首页：推荐 / 热门 / 关注（2026-11-02）
        SponsorFeature.HOME_ACTIVITY,
        // 搜索页（2026-11-04 用户：「覆盖到搜索页」）
        SponsorFeature.SEARCH_ACTIVITY,
    )

    /** 只按「空间页规则」（标题查 spaceOrder）处理的 Activity。 */
    internal val SPACE_ONLY_ACTIVITIES = setOf(
        "com.bilibili.app.authorspace.ui.AuthorSpaceActivity",
        "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity",
    )

    /** 当前前台 Activity 类名。 */
    internal fun currentActivityName(): String? =
        runCatching { SponsorUi.currentActivityOrNull()?.javaClass?.name }.getOrNull()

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
        // ★ 2026-11-02 用户：「做广告恰饭视频封面标记，现在覆盖 up 主用户空间页面」。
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
            // ★★ 2026-12-13 根因修复（用户：「首页推荐很长时间没看到标记」）：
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
     * ★★★ 2026-11-03 回滚（用户：「用户页没恢复之前的状态，有时候标签还不显示」）。
     *
     * 上一版我把它改成「遍历卡片所有 TextView、第一个命中即用」——
     * 那是**错的**：空间页卡片里除了标题还有 UP 名、播放量、日期等文本，
     * 第一个命中的可能是 UP 名（如果 UP 名恰好是某个视频标题的前缀），
     * 或者根本没命中标题 ⇒ 标签错位 / 不显示。
     *
     * ⇒ **恢复原逻辑**：用 [mainTitleOf] 取「卡片里最长的、非指标类文本」——
     *   实测这才是标题，之前空间页位置与匹配都是对的。
     */
    /** 诊断计数：首页贴标链路只打印前 12 次（2026-12-13）。 */
    private var thumbDiag = 0

    internal fun annotateThumb(itemView: android.view.View, position: Int, isSpace: Boolean = false) {
        val title = mainTitleOf(itemView)
        val bvid = HomeFeedLabels.spaceBvidByTitle(title) ?: HomeFeedLabels.bvidByTitle(title)
        // ★ 2026-12-13 诊断：`thumb_label` 开关确认是开的，但首页看不到角标。
        //   `resolveCardBvid` 这条链是「视图标题 → 表里查 bvid → 缓存查分类」，
        //   任一跳 miss 都会静默不贴，所以这里把**输入与每一跳的输出**打出来。
        //   用 `android.util.Log` 是为了绕开 Logger 的 bvid 脱敏（本地日志、仅前 12 条）。
        if (thumbDiag++ < 12) {
            android.util.Log.i(
                "BiliNP-Diag",
                "thumb pos=" + position + " space=" + isSpace +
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

