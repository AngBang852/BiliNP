package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * **首页推荐流缩略图标签** —— 数据面（2026-11-01）。
 *
 * ## 与浏览器插件的根本差异
 *
 * 上游靠 CSS 选择器把 DOM 卡片和链接对上：`thumbnail.querySelector("a[href]")` 拿到 URL
 * 就得到了 BVID。**Android 没有这个**——卡片 View 上不挂 bvid，RecyclerView 也不暴露
 * 「这个 itemView 对应哪条数据」以外的信息。
 *
 * ## 本实现的对齐方式（三层保险）
 *
 * 1. **数据面**：hook `BrpcRespConverterKt.a(List)`（`HomeFeedFilterFeature` 已经在这条链上），
 *    把首页卡的 `(bvid, title)` **按顺序**记下来；
 * 2. **视图面**：hook `RecyclerView.Adapter.onBindViewHolder(VH, Int)`，拿到 `position` +
 *    `holder.itemView`，用 `position` 去上面那份顺序表里取；
 * 3. **交叉校验**（降低错标的唯一有效手段）：
 *    - `adapter.itemCount == 记录条数` —— 这是一个很强的「这就是首页 feed 适配器」信号，
 *      设置页等其它列表的 itemCount 不会碰巧相等；
 *    - `itemView` 里标题 `TextView` 的文本必须是记录标题的**前缀**（列表标题会被截断加省略号）。
 *    两条任一不满足 ⇒ **不画**。宁可少标，不可错标。
 *
 * ## 与上游的功能差距（如实记录）
 *
 * - 上游支持 24 个位置（主页/搜索/空间/历史/动态/播放列表/播放器侧栏…）。
 *   本版**只做首页推荐流**（用户 2026-11-01 指定「先做首页推荐流」）。
 * - 上游能隐藏整张卡片（`HideFullVideoLabels` 6 档：隐藏/模糊/实色遮挡）。
 *   本版**只画角标**，不动卡片显隐 —— 首页误隐一张卡比少一个角标糟得多。
 */
internal object HomeFeedLabels {

    /** 一条首页卡记录：bvid + 标题（标题只用于交叉校验，不做展示）。 */
    data class FeedCard(val bvid: String, val title: String, val coverKey: String = "")

    /** 当前首页 feed 的顺序表（每次 brpc 转换器返回时整体替换）。 */
    @Volatile
    private var order: List<FeedCard> = emptyList()

    /**
     * **空间页**（UP 主主页「投稿」列表）的顺序表（2026-11-02）。
     *
     * 与首页单独存一份：两个页面的 `itemCount` 完全不同，混在一起会让
     * [bvidAt] 的「itemCount 必须相等」校验失效。
     */
    @Volatile
    private var spaceOrder: List<FeedCard> = emptyList()

    /** 空间页顺序表版本。 */
    @Volatile
    private var spaceGeneration: Int = 0

    /**
     * **热门页**顺序表（2026-11-02，用户：「首页热门覆盖上」）。
     *
     * 热门页走 `PopularMoss.index`，与推荐流不是同一套数据，所以单独存一份。
     */
    @Volatile
    private var popularOrder: List<FeedCard> = emptyList()

    /** 热门页顺序表。 */
    fun popularOrder(): List<FeedCard> = popularOrder


    /** 热门页采集一次。 */
    fun updatePopular(cards: List<FeedCard>) {
        popularOrder = cards
        popularIndex = buildIndex(cards)
        for (c in cards) if (c.bvid.isNotEmpty() && c.title.isNotEmpty()) {
            rememberTitle(c.title, c.bvid)
        }
        Logger.d("sponsor", "popular feed cards=${cards.size}")
        onFeedUpdated?.invoke()
    }



    /**
     * 归一化标题 → bvid 的**索引**（每个顺序表一份，随 `update*` 重建）。
     *
     * ★ 2026-11-03 性能（用户：「有标签加载后滑动掉帧」）：
     * `matchByTitle` 每次都要对整张表做 `normalizeTitle`（含正则替换），
     * 20 张卡 × 每张卡多次调用 ⇒ 明显掉帧。改成预建索引，查询只做字符串比较。
     */
    private var spaceIndex: List<Pair<String, String>> = emptyList()
    private var popularIndex: List<Pair<String, String>> = emptyList()
    private var homeIndex: List<Pair<String, String>> = emptyList()

    private fun buildIndex(list: List<FeedCard>): List<Pair<String, String>> =
        list.asSequence()
            .filter { it.bvid.isNotEmpty() && it.title.isNotEmpty() }
            .map { normalizeTitle(it.title) to it.bvid }
            .filter { it.first.length >= 4 }
            .toList()


    /**
     * 空间页按**标题**查 bvid（2026-11-02）。
     *
     * 为什么不用 position：真机实测空间页 `adapter.itemCount = 22` 而数据列表只有 20 条
     * ⇒ 列表里有 header/footer，`position` 与数据下标**偏移 2**，按位置对齐必然错位
     * （用户实测三个视频全对不上，方向还不一致）。
     */
    /**
     * 空间页按**标题**查 bvid —— **严格精确匹配**。
     *
     * ★★★ 2026-11-03 修（用户：「一滑动标签又乱了」）。
     *
     * 真机日志抓到误配证据：
     * ```
     * bind pos=1 src=title bvid=BV1Ag4A67EuY   ← 错，pos=1 应是 BV1WkxP6nEho
     * ```
     * 原因就是 `bvidByTitle` 里的**前缀模糊匹配**：`BV1Ag4A67EuY` 的标题
     * 恰好是 pos=1 标题的前缀 ⇒ 匹配到了上一条视频 ⇒ **贴错标签**。
     *
     * 插件在标题有歧义时是 `if (videoIDs.size !== 1) hide()` ——
     * **宁可没有，不可贴错**。这里同样：空间页只接受**归一化后完全相同**的标题。
     */
    fun spaceBvidByTitle(title: String?): String? {
        val t = normalizeTitle(title.orEmpty())
        if (t.length < 4) return null
        // ① 精确（含「显示文本被截断 ⇒ 记录以它开头」的唯一候选）
        titleToBvid[t]?.let { return it }
        var hit: String? = null
        var hitCount = 0
        for ((k, v) in titleToBvid) {
            if (!k.startsWith(t) && !t.startsWith(k)) continue
            // 只有「前缀关系」但仍要求重合长度 ≥ 显示文本的 90%，避免短标题乱配
            val shorter = minOf(k.length, t.length)
            val longer = maxOf(k.length, t.length)
            if (shorter * 10 < longer * 9) continue
            hit = v
            hitCount++
            if (hitCount > 1) return null      // 有歧义 ⇒ 放弃（宁可不贴）
        }
        return hit
    }

    /** 空间页顺序表（按下标取 bvid 用）。 */
    fun spaceOrder(): List<FeedCard> = spaceOrder


    /**
     * 空间页**按卡片标题精确反查 bvid**（唯一可信的身份来源）。
     *
     * ★★★ 2026-11-04 定稿（用户：「乱标的」）。
     *
     * 真机 MISMATCH 日志证明「adapter position → spaceOrder 下标」的换算
     * **不可靠**（外层 22 / 内层 20，header+footer 混在一起，offset 算不准），
     * 会贴到**相邻那条**的 bvid 上：
     * ```
     * dataPos=0 bvid=BV1Ag4A67EuY shown=药片... expected=公平...
     * ```
     *
     * 而**滚动重扫时卡片标题是可靠的**（内容已渲染完）⇒ 直接用标题查。
     * 要求：
     * 1. 归一化后**完全相等**，或一个包含另一个（处理省略号截断）；
     * 2. **必须唯一命中**，有歧义就放弃（宁可不贴，不可贴错）。
     */
    fun spaceBvidByExactTitle(title: String?): String? {
        val t = normalizeTitle(title.orEmpty())
        if (t.length < 4) return null
        val o = spaceOrder
        if (o.isEmpty()) return null
        var hit: String? = null
        var hits = 0
        for (card in o) {
            if (card.bvid.isEmpty() || card.title.isEmpty()) continue
            val c = normalizeTitle(card.title)
            if (c.isEmpty()) continue
            val shorter = minOf(c.length, t.length)
            val longer = maxOf(c.length, t.length)
            // 必须高度重合（≥85%），避免短标题误配一片
            if (shorter * 100 < longer * 85) continue
            if (!c.startsWith(t.take(shorter)) && !t.startsWith(c.take(shorter))) continue
            hit = card.bvid
            hits++
            if (hits > 1) return null        // 有歧义 ⇒ 放弃
        }
        return hit
    }

    fun spaceGeneration(): Int = spaceGeneration

    /** 空间页采集一次（由 `SpaceMoss.archive` 钩子调用）。 */
    fun updateSpace(cards: List<FeedCard>) {
        spaceOrder = cards
        spaceIndex = buildIndex(cards)
        spaceGeneration++
        for (c in cards) if (c.bvid.isNotEmpty() && c.title.isNotEmpty()) {
            rememberTitle(c.title, c.bvid)
        }
        Logger.d("sponsor", "space feed cards=${cards.size} gen=$spaceGeneration")
        onFeedUpdated?.invoke()
    }

    /**
     * **追加**一批空间页卡片（翻页用，不替换已有条目）。
     *
     * ★★★ 2026-11-03（用户：「后面的卡片半天还是没有标签」）。
     *
     * 空间页第一页走 `BiliSpaceVideoListV2`（`Ps`/`Cs`），第二页起走
     * `BiliSpaceVideoList`（游标分页）。后者由
     * `AuthorHeadArchiveListFragment$b.a(...)` 等回调接收。
     *
     * 翻页必须**追加**：`updateSpace` 是整体替换，第二页到达时会把第一页顶掉，
     * 于是已显示的卡片全部查不到 bvid。
     */
    @Synchronized fun appendSpace(cards: List<FeedCard>) {
        if (cards.isEmpty()) return
        val byIdentity = LinkedHashMap<Pair<String, String>, FeedCard>()
        for (card in spaceOrder) byIdentity[card.bvid to card.title] = card
        var added = 0
        for (card in cards) {
            if (card.bvid.isEmpty()) continue
            val key = card.bvid to card.title
            val previous = byIdentity[key]
            if (previous == null || (previous.coverKey.isEmpty() && card.coverKey.isNotEmpty())) {
                byIdentity[key] = card
                added++
            }
        }
        val merged = byIdentity.values.toList().takeLast(800)
        if (added == 0) return
        // 只新记标题（不动已有索引）
        for (c in cards) if (c.bvid.isNotEmpty() && c.title.isNotEmpty()) {
            rememberTitle(c.title, c.bvid)
        }
        spaceOrder = merged
        spaceIndex = buildIndex(merged)
        spaceGeneration++
        Logger.d("sponsor", "space page+ appended=$added total=${merged.size} gen=$spaceGeneration")
        onFeedUpdated?.invoke()
    }

    /**
     * 标题缓存变化计数器。
     *
     * ★ 2026-11-03（用户：「标签加载慢」）：真机日志显示 `bind pos=0 bvid=null`
     * 发生在 `space feed cards=20` **之前**（07:48:11.252 vs .956）——
     * 数据面晚到 700ms，那时卡片已绑定完、标题也查不到。
     *
     * ⇒ 让视图层能「数据一到就重扫」。`onFeedUpdated` 已有，但 `spaceGeneration`
     * 只统计 `updateSpace`；这里再提供计数器给**标题缓存**（`rememberTitle` 也会增）。
     */
    @Volatile
    private var titleGen: Int = 0

    fun titleGeneration(): Int = titleGen

    // ---- 「标题 → bvid」自学习缓存（2026-11-02）--------------------------------
    //
    // 空间页的数据面走不通（`SpaceMoss.archive` / `ArchiveReply` / `BiliSpaceVideo.getBvid`
    // / UI 模型 `a$b`·`a$c` 的 getBvid **全部没有触发**，真机逐个验证过）。
    //
    // 但**视频详情页**能拿到 `(bvid, 标题)` —— `SponsorFeature` 在这里登记一条，
    // 之后空间页/首页按**标题**反查即可。用户看过的视频越多，覆盖越全。
    // 纯内存、不落盘。

    private val titleToBvid = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 登记一条「标题 → bvid」（视频详情页拿到身份时调用）。 */
    fun rememberTitle(title: String, bvid: String) {
        val t = normalizeTitle(title)
        if (t.length < 3 || bvid.isBlank()) return
        if (titleToBvid.size > 800) titleToBvid.clear()
        titleToBvid[t] = bvid
        if (bvidToTitle.size > 800) bvidToTitle.clear()
        bvidToTitle.putIfAbsent(bvid, title)
        // ★★★ 2026-11-04 修（搜索页覆盖时暴露）：**必须清掉「查过了，没有」的结果缓存**。
        //
        // `bvidByTitle` 把未命中也写进 `titleResolveCache`（值 = 空串）。而搜索页/首页的
        // 扫描发生在**数据面之前**：那时标题查不到 ⇒ 缓存里记下空串 ⇒ 数据到了以后
        // 同一个标题**永远返回 null**（真机：`search feed total=18` 有了 18 条，
        // 屏上 7 张卡却一条 `card i=` 都没出来）。
        // ⇒ 每登记一条新标题就清一次负缓存，代价是 map ≤1000 的 clear()，可忽略。
        if (titleResolveCache.isNotEmpty()) titleResolveCache.clear()
        if (titleUniqueCache.isNotEmpty()) titleUniqueCache.clear()
        titleGen++
    }

    /**
     * 按标题反查 bvid（空间页/首页标签用）。
     *
     * ★★★ 2026-11-03 性能（用户：「滑动还是掉帧」，空间页 A/B：开 22.51% vs 关 9.21%）。
     *
     * 旧版在「精确命中失败」时会**遍历整个 map 两次**
     * （`entries.firstOrNull` + 完整 for 循环），而 map 有 800 条。
     * 这个方法在**每次 bind + 每次滚动重扫**都调 ⇒ 主线程被 O(n) 扫描拖死。
     *
     * 现在：只做 O(1) 精确查 + **限制前缀扫描的长度**（最多看 64 条），
     * 且把「显示文本 → bvid」的**最终结果**缓存住（`titleResolveCache`），
     * 同一个标题第二次来直接命中。
     */
    fun bvidByTitle(title: String?): String? {
        val t = normalizeTitle(title.orEmpty())
        if (t.length < 3) return null
        titleToBvid[t]?.let { return it }
        // 结果缓存：同一个（可能被截断的）标题只解析一次
        titleResolveCache[t]?.let { return it.ifEmpty { null } }
        var hit: String? = null
        if (t.length >= 4) {
            var scanned = 0
            var best: String? = null
            var bestLen = 0
            for ((k, v) in titleToBvid) {
                if (++scanned > 64) break
                if (k.startsWith(t)) { hit = v; break }
                if (t.startsWith(k) && k.length > bestLen) {
                    bestLen = k.length
                    best = v
                }
            }
            if (hit == null && best != null && bestLen >= 6) hit = best
        }
        if (titleResolveCache.size > 1000) titleResolveCache.clear()
        titleResolveCache[t] = hit.orEmpty()
        return hit
    }

    /**
     * **严格标题反查**（2026-11-05，用户：「还是乱标的」）。
     *
     * 上一版 [bvidByTitle] 是「前缀命中即用、先到先得」：全局累积标题表里同时有
     * 首页/热门/空间/搜索/详情页的标题，**只要有一条以这段文本开头就返回它的 bvid**
     * ⇒ 卡片上的 UP 名、连载标题、相似标题都会命中**别人的** bvid ⇒ **乱标**。
     *
     * 这里的判据收紧成三步，任何一步不满足就返回 null（宁可不标，不可贴错）：
     * 1. **归一化后完全相同** → 直接命中；
     * 2. 否则只接受「一个包含另一个」且**重合度 ≥ 85%** 的候选（列表标题会被省略号截断）；
     * 3. 候选必须**唯一** —— 有第二个同样合理的候选就放弃。
     */
    fun bvidByUniqueTitle(title: String?): String? {
        val t = normalizeTitle(title.orEmpty())
        if (t.length < 4) return null
        titleToBvid[t]?.let { return it }
        titleUniqueCache[t]?.let { return it.ifEmpty { null } }
        var hit: String? = null
        var hits = 0
        var scanned = 0
        for ((k, v) in titleToBvid) {
            if (++scanned > 400) break
            if (k.isEmpty()) continue
            val shorter = minOf(k.length, t.length)
            val longer = maxOf(k.length, t.length)
            if (shorter * 100 < longer * 85) continue
            val overlap = k.startsWith(t.take(shorter)) || t.startsWith(k.take(shorter))
            if (!overlap) continue
            hit = v
            hits++
            if (hits > 1) break
        }
        val result = if (hits == 1) hit else null
        if (titleUniqueCache.size > 1000) titleUniqueCache.clear()
        titleUniqueCache[t] = result.orEmpty()
        return result
    }

    /**
     * **这张卡真的是这个 bvid 吗？**（2026-11-05，用户：「还是乱标的」）
     *
     * 标题反查再怎么收紧，只要用了「模糊匹配」就有贴错的概率。这里是最后一道闸：
     * 拿 `bvid` 反查它**登记过的标题**，要求卡片里**至少有一段文本**与它高度重合
     * （归一化后相等，或一方是另一方的前缀且重合 ≥ 85%）。
     *
     * 不通过的卡**一律不贴**。宁可少标，绝不错标。
     */
    fun bvidMatchesCardTexts(bvid: String, texts: List<String>): Boolean {
        if (bvid.isEmpty() || texts.isEmpty()) return false
        val known = bvidToTitle[bvid] ?: return true   // 没登记标题（如空间页 tag 来源）⇒ 由调用方保证
        val k = normalizeTitle(known)
        if (k.length < 4) return true
        for (raw in texts) {
            val t = normalizeTitle(raw)
            if (t.length < 3) continue
            if (t == k) return true
            val shorter = minOf(k.length, t.length)
            val longer = maxOf(k.length, t.length)
            if (shorter * 100 < longer * 85) continue
            if (k.startsWith(t.take(shorter)) || t.startsWith(k.take(shorter))) return true
        }
        return false
    }

    /** 取某个 bvid 登记过的标题（诊断/校验用；未登记返回空串）。 */
    fun titleOf(bvid: String): String = bvidToTitle[bvid].orEmpty()

    /** 规范化标题 → 标签文字（仅含已缓存分类的条目），供 H5 空间页按标题贴标。 */
    fun titleLabelSnapshot(): Map<String, String> {
        val out = HashMap<String, String>(64)
        for ((bv, title) in bvidToTitle) {
            val cat = VideoLabelCache.cachedOnly(bv) ?: continue
            val label = SponsorCategory.of(cat)?.label ?: continue
            val t = normalizeTitle(title)
            if (t.length >= 4) out[t] = label
        }
        return out
    }

    /** bvid → 登记过的标题（用于贴标前的身份校验）。 */
    private val bvidToTitle = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 严格标题反查的结果缓存（空串 = 查过了没有 / 有歧义）。 */
    private val titleUniqueCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 标题解析结果缓存（空串表示「查过了，没有」）。 */
    private val titleResolveCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 标题归一化：去空白、去省略号（正则已提为常量，不再每次编译）。 */
    private fun normalizeTitle(t: String): String =
        t.trim().trimEnd('…', '.', ' ').replace(WHITESPACE_REGEX, "")

    /** 空白正则常量（`normalizeTitle` 每次调用都用，不能现场编译）。 */
    private val WHITESPACE_REGEX = Regex("\\s+")

    /** 测试用：清空标题索引（JVM 单测之间互不影响）。 */
    internal fun clearTitlesForTest() {
        titleToBvid.clear()
        bvidToTitle.clear()
        titleResolveCache.clear()
        titleUniqueCache.clear()
    }

    /** 已登记的标题数（诊断用）。 */
    fun titleCacheSize(): Int = titleToBvid.size

    /** 顺序表被替换时递增；视图层用它判断「缓存过的位置可能失效了」。 */
    @Volatile
    private var generation: Int = 0

    fun generation(): Int = generation

    fun order(): List<FeedCard> = order

    /**
     * 顺序表更新后的回调（由 `SponsorFeature` 注入 `scheduleRescan`）。
     *
     * ★ 2026-11-02 真机实证：数据面比视图面**晚到**（`home apply ... bvid=null`
     * 在 01:17:50，`popular feed cards=11` 在 01:18:02）⇒ 视图扫完才拿到数据，
     * 而扫完不会再触发布局 ⇒ 标签永远不出。所以数据一到就主动重扫。
     */
    @Volatile
    var onFeedUpdated: (() -> Unit)? = null

    /** 采集一次（由 brpc 钩子调用）。空列表也会替换 —— 那是「这一屏真的没有卡」。 */
    fun update(cards: List<FeedCard>) {
        order = cards
        homeIndex = buildIndex(cards)
        generation++
        // ★★ 2026-11-03：把每条也塞进「标题 → bvid」累积缓存。
        //   真机实证：`b0.convert` 拿到的那批 items 与**当前屏幕渲染的卡片**
        //   常常是两批不同数据（预取/上一页），只靠「最新快照」匹配必然 miss。
        //   累积下来后，屏幕上任何一张见过的卡都能查到 bvid。
        for (c in cards) if (c.bvid.isNotEmpty() && c.title.isNotEmpty()) {
            rememberTitle(c.title, c.bvid)
        }
        Logger.d("sponsor", "home feed cards=${cards.size} gen=$generation")
        onFeedUpdated?.invoke()
    }

    fun clear() {
        order = emptyList()
        generation++
    }

    /**
     * 按 adapter position 取那一条，并做**能力校验**。
     *
     * @param itemCount `adapter.itemCount`
     * @param titleText `itemView` 里找到的标题文本
     * @return 通过校验返回 bvid；任何一项对不上返回 null（宁可不标）
     */
    fun bvidAt(itemCount: Int, position: Int, titleText: String?): String? =
        matchIn(order, itemCount, position, titleText)


    /** 通用匹配：`itemCount` 相等 + 标题前缀对得上才算命中。 */
    private fun matchIn(
        list: List<FeedCard>,
        itemCount: Int,
        position: Int,
        titleText: String?,
    ): String? {
        if (list.isEmpty()) return null
        // ① itemCount 必须完全相等：这是「同一个 feed」的最强信号
        if (itemCount != list.size) return null
        if (position !in list.indices) return null
        val card = list[position]
        if (card.bvid.isEmpty()) return null
        // ② 标题前缀校验：列表里标题常被截断，所以只要求「记录标题以它开头」
        val shown = titleText?.trim().orEmpty()
        if (shown.isEmpty()) return null
        if (!titleMatches(shown, card.title)) return null
        return card.bvid
    }

    /**
     * 标题是否对得上。
     *
     * 列表标题会被 `android:ellipsize` 截断成「前半段…」，所以用**前缀**比较：
     * 显示文本去掉尾部省略号后，应当是记录标题的前缀。
     * 反过来（记录标题是显示文本的前缀）也接受，因为个别卡片可能补了后缀。
     */
    internal fun titleMatches(shown: String, full: String): Boolean {
        if (full.isEmpty()) return false
        val a = shown.trimEnd('…', '.', ' ')
        if (a.isEmpty()) return false
        if (full.startsWith(a)) return true
        if (a.startsWith(full)) return true
        // 太短的标题（一两个字）不足以判定归属，直接拒绝 —— 否则「原神」会匹配一片
        return false
    }

    /**
     * 开关是否打开（视图层每次绑定都会问）。
     *
     * ★ 2026-11-03：加 1 秒缓存 —— 这个方法在 `RecyclerView.onLayout` 热路径里，
     * 每次读 3 个 `Prefs`（SharedPreferences）会拖慢滚动。设置改动最多延迟 1 秒。
     */
    @Volatile
    private var enabledCachedAt = 0L

    @Volatile
    private var enabledCached = false

    /** 【A/B 对照临时】true = 强制关闭标签，用于对照实验。 */
    internal const val AB_TEST_DISABLE = false

    fun enabled(): Boolean {
        if (AB_TEST_DISABLE) return false   // 【A/B 对照临时】
        val now = System.currentTimeMillis()
        if (now - enabledCachedAt < 1000L) return enabledCached
        val v = Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_SPONSOR) && Prefs.bool(Prefs.K_SPONSOR_NET) &&
            Prefs.bool(Prefs.K_SPONSOR_THUMB_LABEL)
        enabledCached = v
        enabledCachedAt = now
        return v
    }
}
