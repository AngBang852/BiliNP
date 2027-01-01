package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect

/**
 * 缩略图标签 / 绑定扫描子系统（2026-12-31 审核修复 P2-2：从 SponsorFeature.kt 整体搬出，
 * 22 个成员 / 约 680 行）。
 *
 * 内容：`installThumbnailLabels`（首页/空间页封面标签安装）、`installAdapterBinds` /
 * `onAdapterBindWithItem`（adapter onBindViewHolder 钩子）、`looksLikeCardData` / `dataItemOfHolder` /
 * `holderBvid` / `dumpObjFields`、`ADAPTER_CLASSES`、`DYN_ARCHIVE` 与各诊断计数。
 *
 * 边界：只引用 `SponsorFeature.enabled()`、`SponsorFeature.SEARCH_DIAG`、`SponsorFeature.SEARCH_ACTIVITY`
 * 与同包的 `SponsorSpaceArchive`（`bvidFromItemStrict` / `installSpaceArchiveData` / `scheduleRescan` 等委托）。
 * SponsorFeature 保留 `installThumbnailLabels` / `scheduleRescan` / `looksLikeCardData` / `dumpObjFields`
 * 的薄委托，调用方不变。
 */
internal object SponsorThumbLabels {

    /** 动态流视频卡模型（关注页用）。 */
    private const val DYN_ARCHIVE = "com.bapis.bilibili.app.dynamic.v2.MdlDynArchive"


    /** Adapter 绑定回调次数（诊断）。 */
    @Volatile
    private var bindProbe = 0

    private var bindItemProbe = 0

    /**
     * 给「首页/热门」的 Adapter 实现类挂 `onBindViewHolder`。
     *
     * 这是**最可靠的定位方式**：参数里 `position` = items 下标，
     * `holder.itemView` = 卡片 View，一次调用两边都有。
     *
     * @return 挂上的个数
     */
    /**
     * **搜索页数据面**。
     *
     * ## 为什么搜索页必须走数据面
     *
     * 空间页能靠「卡片根 View 的 tag 挂着卡数据对象」拿到 bvid，但**搜索页没有这回事**：
     * 真机探针 `SEARCH TAG OBJ #0 none (no card-data tag)` + `CARD TAGS #0:` 空 ——
     * 搜索结果的卡片 View 上一个 tag 都没有（`CARD TAGS` 连一个非空 tag 都没打出来）。
     *
     * ⇒ 只能从数据面拿「标题 → bvid」，视图侧再按标题反查（与首页/关注同一条路）。
     *
     * ## 锚点（dexsql 实证，`classes` 表里 `polymer/app/search/v1/` 共 453 个类）
     *
     * `SearchMoss#searchAll/searchByType` 的同步（1 参，返回 Response）与
     * 异步（2 参，带 `MossResponseHandler`）两个重载 —— 与 `SearchPurifyFeature`
     * 用的是同一批锚点（那边已验证 7.4.0 在位）。
     *
     * ## bvid 从哪来（AvItem/Item 里**没有** bvid 字段）
     *
     * `dexsql` 查 `class_fields` 实证：
     * ```
     * AvItem: cover_ ctime_ danmaku_ duration_ goto_ param_ play_ position_ title_ uri_   ← 无 bvid、无 aid
     * Item  : cardItem_ goto_ linktype_ param_ position_ trackid_ uri_                     ← 无 bvid、无 aid
     * ```
     * ⇒ 只能从 `uri_`（`bilibili://video/<aid>`）或 `param_`（纯数字 aid）里取 aid，
     *   再用模块自带的 [BvConverter] 本地换算成 bvid（不发任何请求，见该文件注释）。
     *
     * 这条链路**只读旁听**（`proceed()` 之后处理，绝不改返回值），
     * 任何一环失败都只是「搜索页没有角标」，不影响搜索本身。
     */


    private fun installAdapterBinds(xp: IHookBridge, cl: ClassLoader): Int {
        val sig = "sponsor.thumb_label(onBindViewHolder)"
        val holderCls = runCatching {
            Class.forName("androidx.recyclerview.widget.RecyclerView\$ViewHolder", false, cl)
        }.getOrNull() ?: return 0
        var armed = 0
        for (clsName in ADAPTER_CLASSES) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                // ★ 2026-11-03 真机实证：首页主 adapter 用的是
                //   `onBindViewHolder(VH, int, List)` **三参版**（ListAdapter 风格），
                //   两参版根本不存在 ⇒ 两种签名都试。
                val candidates = listOfNotNull(
                    runCatching {
                        cls.getDeclaredMethod("onBindViewHolder", holderCls, Integer.TYPE)
                    }.getOrNull(),
                    runCatching {
                        cls.getDeclaredMethod(
                            "onBindViewHolder",
                            holderCls,
                            Integer.TYPE,
                            java.util.List::class.java,
                        )
                    }.getOrNull(),
                )
                for (m in candidates) {
                    runCatching {
                        xp.hook(m)
                            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(
                                HookRegistry.makeId(
                                    HookRegistry.FEATURE_SPONSOR, 4,
                                    "$sig#${cls.simpleName}/${m.parameterCount}",
                                ),
                            )
                            .intercept { chain ->
                                val r = chain.proceed()
                                runCatching {
                                    val holder = chain.args.getOrNull(0)
                                    val pos = (chain.args.getOrNull(1) as? Number)?.toInt()
                                        ?: return@runCatching
                                    val itemView = CompatReflect.getField(holder!!, "itemView")
                                        as? android.view.View ?: return@runCatching
                                    // ★★★ 2026-11-03 按插件思路重写：
                                    //   插件是「从卡片自带的 `<a href>` 取 bvid」，
                                    //   Android 上的等价物就是**ViewHolder 绑定时传入的数据对象**。
                                    //   三参版 `onBindViewHolder(VH, int, List)` 的第 3 个参数
                                    //   就是 `ListAdapter` 的 `currentList` = 这一屏的 items，
                                    //   `list[position]` 就是这张卡的**数据本体**（确定，不是猜）。
                                    // ★★★ 2026-11-03 按插件思路定稿：
                                    //   三参版第 3 个参数是 **payloads**（不是数据源）。
                                    //   但 **ViewHolder 自己挂着这张卡的数据对象**
                                    //   （真机 dump：banner holder `i:V8Banner`、
                                    //     LargeCoverSingleV9Card holder `i:c`）
                                    //   ⇒ 从 holder 的字段里找「有 goto/cardGoto 的对象」= 卡数据本体。
                                    // 9.20 首页 adapter `boy1`：数据在字段 `b`（ArrayList），
                                    // 优先用它 —— holder 里的“数据对象”不一定是卡片本体。
                                    val item = runCatching {
                                        (CompatReflect.getField(chain.thisObject, "b") as? List<*>)?.getOrNull(pos)
                                    }.getOrNull() ?: dataItemOfHolder(holder)
                                    if (bindItemProbe < 6) {
                                        bindItemProbe++
                                        val aid = runCatching {
                                            (CompatReflect.callMethod(
                                                CompatReflect.callMethod(item, "getArgs"),
                                                "getAid",
                                            ) as? Number)?.toLong()
                                        }.getOrNull()
                                        Logger.i(
                                            "sponsor",
                                            "bindobj " + item?.javaClass?.name + " adapter " +
                                                chain.thisObject?.javaClass?.simpleName + " a " + aid,
                                        )
                                    }
                                    // ★★★ 2026-11-03：`chain.thisObject` **就是 adapter 本身**
                                    //   （`onBindViewHolder` 是 Adapter 的方法）。翻页兜底
                                    //   直接用它，不用再去找 RecyclerView（真机实证找不到）。
                                    onAdapterBindWithItem(
                                        itemView, pos, item, holder,
                                        adapter = chain.thisObject,
                                        fromBind = true,
                                    )
                                }
                                r
                            }
                        armed++
                        Logger.i("sponsor", "bind hook armed ${cls.simpleName} p${m.parameterCount}")
                    }
                }
            }
        }
        return armed
    }

    /**
     * Adapter 绑定回调（**插件思路**）：用 `list[position]` 的**数据对象**取 bvid。
     *
     * 插件 `labelThumbnailProcess`：
     * ```js
     * const links = thumbnail.querySelectorAll(getLinkSelectors(containerType));
     * const videoIDs = new Set(links.map(l => getBvIDFromURL(l.getAttribute(getLinkAttribute(containerType)))));
     * if (videoIDs.size !== 1) { hide(); return null; }   // 找不到/多义 ⇒ 不标
     * ```
     *
     * Android 等价物：`onBindViewHolder(VH, position, List)` 的第 3 个参数
     * `list[position]` = 这张卡的数据本体，里面有 `goto` / `uri` / `param` / `title`。
     *
     * **拿不到就明确清掉**（插件也是 `hideThumbnailLabel`），不做任何猜测。
     */

    /**
     * Adapter 绑定回调（**插件思路**）：用卡数据对象取 bvid。
     *
     * ★★★ 2026-11-03 定稿。
     *
     * **两个致命 bug，都在「缓存」上**：
     * 1. `holderBvid` 缓存：RecyclerView 把同一个 holder 复用到**另一个视频**时，
     *    `onBindViewHolder` 会再调一次，但我先读缓存 ⇒ 拿到上一条的 bvid ⇒ **标签串卡**。
     *    ⇒ `fromBind=true` 时**必须重新解析并覆盖**，绝不读旧值。
     * 2. `ThumbnailLabel.apply` 的「分类没变就 return」：封面 View 是同一个对象，
     *    校验永远通过 ⇒ 标签留在旧视频上。
     *    ⇒ 绑定路径一律 `force=true`（见 `ThumbnailLabel.apply`）。
     *
     * 滚动重扫（`fromBind=false`）时才用 holder 缓存 —— 那时它必然已被 bind 更新过。
     */
    private fun onAdapterBindWithItem(
        itemView: android.view.View,
        position: Int,
        item: Any?,
        holder: Any? = null,
        allowFetch: Boolean = true,
        fromBind: Boolean = false,
        adapter: Any? = null,
    ) {
        // ---- ① bvid ----
        var bvid: String? = null
        var src = "cache"
        if (!fromBind && holder != null) {
            bvid = synchronized(holderBvid) { holderBvid[holder] }
        }
        // ★★★ 2026-11-04 修（—— **必须清掉旧值**。
        //
        // `holder` 是 RecyclerView 复用的对象：同一个 holder 先后承载**不同视频**。
        // 之前 bind 时若解析失败（数据还没到），我**没有清空** holder 缓存
        // ⇒ 里面仍是**上一条视频**的 bvid ⇒ 滚动重扫读到旧 bvid
        // ⇒ 把上一条的分类贴到这一条上 ⇒ **乱标**。
        //
        // ⇒ `fromBind=true`（即「这个 holder 现在换了视频」）时**先清空**，
        //   解析成功才写回。
        if (fromBind) {
            // ★★★ 2026-11-05：
            //   角标挂在封面 ImageView 的 overlay 上，而复用时封面对象常常是**同一个**
            //   ⇒ 不清掉的话它就跟到新视频的卡上去了。绑定 = 换视频 ⇒ 先摘掉。
            runCatching { ThumbnailLabel.detach(itemView) }
            if (holder != null) synchronized(holderBvid) { holderBvid.remove(holder) }
            // ★ 2026-11-04 性能重写的配套：扫描面现在把 bvid（含「没解析出来」）缓存在
            //   **itemView 的 tag** 上，而绑定就是「这个 itemView 换视频了」的唯一可靠信号
            //   ⇒ 必须在这里一起清掉，否则新视频会继承上一条的缓存（乱标的根源）。
            runCatching { itemView.setTag(SponsorThumbScan.VIEW_BVID_KEY, null) }
        }
        // ★★★ 2026-11-04 回退：
        //   上一版滑动中直接 return ⇒ 滑动过程中标签一片空白，用户不接受。
        //   现在绑定面照常走（缓存已在上面清空，解析结果不会串到上一条视频），
        //   掉帧改由「扫描分片 + 尾部重扫」控制。
        // ---- ② 缓存没有（或来自 bind ⇒ 必须重解析）----
        if (bvid == null) {
            src = if (item != null) "item" else "title"
            bvid = if (item != null) bvidFromItemStrict(item) else null
            if (bvid.isNullOrEmpty()) {
                // ★★★ 2026-11-04 定稿。
                //
                // 两条路都试过、都不可靠：
                // 1. `SponsorThumbScan.mainTitleOf` 在 **bind 期间**读到的是上一条的文本
                //    （RecyclerView 还没更新 TextView）⇒ 必须**等布局完成**再读；
                // 2. `adapter position → spaceOrder 下标` 换算也不可靠
                //    （外层 22 / 内层 20，header/footer 混在一起，MISMATCH 实证全错位）。
                //
                // ⇒ **bind 阶段不解析 bvid**（拿不到可信数据），
                //   交给布局完成后的**滚动重扫**：那时标题已渲染、用
                //   `spaceBvidByExactTitle` 精确反查，唯一命中才贴。
                src = "defer"
            }
            // ★★ 2026-11-03 **不做适配器兜底**（实测无效且有害）。
            //
            // 真机 dump 证明：
            // - `tv.danmaku.bili.widget.section.adapter.b.Q0(I)` **返回 null**，
            //   它不是「取条目」的方法；
            // - 它的内层 adapter（字段 `a`）是 `AuthorVideosFragmentV2$j`，
            //   `getItemCount() = 20` —— **空间页真的只有 20 条投稿**。
            //
            // ⇒ 滚动到 pos 21+ 出现的是**推荐区**（另一个 adapter），
            //   不在 `spaceOrder` 里，也不在这个 adapter 里，按 position 猜必然错。
            //   插件在这种情况下也是 `hide()`。这里同样：拿不到就不贴。
            if (holder != null && !bvid.isNullOrEmpty()) {
                synchronized(holderBvid) { holderBvid[holder] = bvid }
            }
        }
        if (bindProbe <= 40) {
            bindProbe++
            Logger.i("sponsor", "bind pos=$position src=$src bvid=${bvid ?: "null"}")
        }
        // ★ 2026-11-04 诊断：position ≥ 20 且拿不到 bvid 时，dump holder 的字段，
        //   查「第 2 页起」的数据到底挂在哪个字段上。
        // ---- 搜索页 holder 探针（2026-11-04，一次性）-------------------------
        // 搜索结果卡片**没有任何 View tag**（`CARD TAGS` 全空），所以卡数据只能挂在 holder
        // 字段里。这里 dump 前两个 holder 的字段，看数据对象到底是什么类、带不带 bvid/aid/uri。
        if (SponsorFeature.SEARCH_DIAG && searchHolderProbe < 2 && holder != null &&
            runCatching { SponsorThumbScan.currentActivityName() == SponsorFeature.SEARCH_ACTIVITY }.getOrDefault(false)
        ) {
            searchHolderProbe++
            Logger.i(
                "sponsor",
                "search holder=${holder.javaClass.name} item=${item?.javaClass?.name ?: "null"}",
            )
            runCatching { dumpObjFields("searchHolder", holder, 3) }
        }
        if (position >= 20 && bvid.isNullOrEmpty() && deepDumpProbe < 4) {
            deepDumpProbe++
            Logger.i(
                "sponsor",
                "pos$position holder=${holder?.javaClass?.name} item=${item?.javaClass?.name}",
            )
            runCatching { dumpObjFields("holder@$position", holder, 3) }
            // 关键：dump 这张卡所有 View 的 tag（数据可能挂在 itemView/子 View 上）
            runCatching { SponsorThumbScan.dumpCardTags(itemView, position) }
        }
        // ★ 2026-11-04 校验：把「这一卡此刻的标题」和「解析出的 bvid」一起记下来，
        //   人工核对 bvid 对应的视频标题是否与卡片标题一致（验证不串卡）。
        if (bindProbe <= 40) {
            val cardTitle = SponsorThumbScan.mainTitleOf(itemView)
            Logger.i(
                "sponsor",
                "bind-title pos=$position bvid=${bvid ?: "null"} " +
                    "title=${cardTitle?.take(24) ?: "-"}",
            )
        }
        // ★ 取成不可变局部量：bvid 是 var 且被上面的 lambda 捕获，Kotlin 无法 smart cast。
        val resolved = bvid
        if (resolved.isNullOrEmpty()) {
            // ★ 2026-11-04 诊断：
            //   绑定拿不到 bvid 时**会走这一支把标签清掉**。先数一下这一支到底多常发生
            //   —— 它才是「滑一下标签就没了」的头号嫌疑（清掉之后要等滚动停下才补）。
            if (bindClearProbe < 40) {
                bindClearProbe++
                Logger.i(
                    "sponsor",
                    "bind CLEAR pos=$position src=$src item=${item != null} force=$fromBind",
                )
            }
            // ★★★ 2026-11-04
            //   这里原本是「清掉标签就 return」，靠 120ms 后的滚动重扫补回来，
            //   于是屏幕上出现「滑一下标签消失 → 一百多毫秒后才回来」的闪烁。
            //
            //   ⇒ 清掉旧标签（必须清，否则新视频挂着上一条的分类 = 乱标）之后，
            //     **对这一张卡**排一次布局后的即时重解析：只走一张卡、下一帧就出结果，
            //     不必等整屏重扫。
            // ★★★ 2026-11-05 改（一直没修好）。
            //
            // 旧版在这里**立刻** `apply(null)` 把角标清掉 —— 而绑定事件在快速滑动时
            // 一秒几十次，清掉之后要等下一帧解析 + 下一轮重扫才补回来
            // ⇒ 屏幕上就是「滑一下全空、停下才回来」。
            //
            // ⇒ 现在**先不清**：排一帧后解析，解析出来就直接换成新分类（角标一直亮着）；
            //   只有解析确实失败才清。
            itemView.post {
                runCatching {
                    val bv = SponsorThumbScan.resolveCardBvid(itemView, false)
                    SponsorThumbScan.writeCardCache(itemView, bv)
                    if (!bv.isNullOrEmpty()) {
                        SponsorThumbScan.labelCard(itemView, bv, position)
                    } else {
                        ThumbnailLabel.apply(itemView, null, force = true)
                        scheduleRescan()
                    }
                }
            }
            return
        }

        // ---- ③ 分类 ----
        //
        // ★★★ 2026-11-03 修。
        //
        // 原来只在 `allowFetch=true`（即 bind 时）触发拉取。但首屏 bind 时数据面
        // 还没到 ⇒ bvid=null ⇒ 根本没触发拉取；滚动重扫 `allowFetch=false` ⇒ 也不拉。
        // ⇒ 后面的卡片**从来没被查询过**（不是慢，是没查）。
        //
        // 现在：只要拿到了 bvid 且缓存里没有，就**一律触发拉取**（内部有 inFlight
        // 去重 + 6 线程池 + 前缀块命中，不会重复请求），滚动时也能补上。
        val category = VideoLabelCache.cachedOnly(resolved) ?: VideoLabelCache.labelOf(resolved)
        ThumbnailLabel.apply(
            itemView, category,
            alignToCover = item != null,
            force = fromBind,          // ★ bind 时强制重贴，绝不复用旧标签
        )
    }


    /** 「绑定拿不到 bvid ⇒ 清标签」的次数（诊断，2026-11-04）。 */
    @Volatile
    private var bindClearProbe = 0


    // 2026-12-30 审核修复（P2-2）：空间页数据面 / 重扫子系统整体搬到 SponsorSpaceArchive.kt
    // （internal object SponsorSpaceArchive）。以下为原入口的薄委托，调用方不变。
    private fun installSpaceFeedObserver(xp: IHookBridge, cl: ClassLoader): Boolean =
        SponsorSpaceArchive.installSpaceFeedObserver(xp, cl)


    private fun bvidFromItemStrict(item: Any): String? = SponsorSpaceArchive.bvidFromItemStrict(item)


    private fun installSpaceArchiveData(xp: IHookBridge, cl: ClassLoader) =
        SponsorSpaceArchive.installSpaceArchiveData(xp, cl)


    internal fun scheduleRescan() = SponsorSpaceArchive.scheduleRescan()


    /** position≥20 的 holder 深度 dump 计数。 */
    @Volatile
    private var deepDumpProbe = 0


    /**
     * holder → bvid 的缓存（弱引用，随 holder 回收自动清理）。
     *
     * `onBindViewHolder` 每次绑定都会覆盖它，所以不会读到上一条视频的 bvid。
     */
    private val holderBvid = java.util.WeakHashMap<Any, String>()


    /**
     * 从 ViewHolder 的字段里找「这张卡的数据对象」。
     *
     * 真机 dump 证据：ViewHolder 持有卡数据
     * （首页 banner holder `i:V8Banner`、`LargeCoverSingleV9Card` holder `i:c`）。
     *
     * 判据（任一）：
     * - 有 `goto` / `cardGoto` 字段 ⇒ 首页/热门卡（`LargeCoverSingleV9Item` 等）；
     * - 有 `bvid` 字段 ⇒ 空间页卡（`BiliSpaceVideo`，**直接带 bvid，无需换算**）。
     */
    private fun dataItemOfHolder(holder: Any?): Any? {
        holder ?: return null
        var c: Class<*>? = holder.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (f.type.isPrimitive || f.type == String::class.java) continue
                if (List::class.java.isAssignableFrom(f.type) ||
                    Map::class.java.isAssignableFrom(f.type)
                ) continue
                val v = runCatching { f.isAccessible = true; f.get(holder) }.getOrNull() ?: continue
                if (looksLikeCardData(v)) return v
            }
            c = c.superclass
        }
        return null
    }


    /**
     * 对象（含父类）是否有 `goto`/`cardGoto`/`bvid` 字段 —— 卡数据类的特征。
     *
     * ★ 2026-11-04 性能：`declaredFields` 是**每次调用都新建数组**的重操作，
     * 而这个判据在卡片子树里对每个非 String 的 tag 都会问一次（滚动时每卡每轮）。
     * 同一个数据类的答案永远一样 ⇒ 按 `Class` 记住结论，之后只是查表。
     */
    private val cardDataClassCache = java.util.concurrent.ConcurrentHashMap<Class<*>, Boolean>()


    internal fun looksLikeCardData(o: Any): Boolean =
        cardDataClassCache.getOrPut(o.javaClass) {
            var c: Class<*>? = o.javaClass
            var hit = false
            while (c != null && c != Any::class.java) {
                for (f in c.declaredFields) {
                    when (f.name) {
                        "goto", "cardGoto", "card_goto", "bvid" -> {
                            hit = true
                            break
                        }
                    }
                }
                if (hit) break
                // 9.20 的卡片（zyh2 等）字段私有且混淆：改看 getter/接口方法。
                if (c.declaredMethods.any {
                        it.parameterCount == 0 && (it.name == "getArgs" || it.name == "getCardGoto" || it.name == "getGoTo")
                    }
                ) {
                    hit = true
                    break
                }
                c = c.superclass
            }
            hit
        }


    /** 诊断：dump 一个对象（含父类）的字段类型与值。 */
    internal fun dumpObjFields(tag: String, obj: Any?, depth: Int) {
        obj ?: return
        val sb = StringBuilder()
        var c: Class<*>? = obj.javaClass
        var d = 0
        while (c != null && c != Any::class.java && d <= depth) {
            for (f in c.declaredFields) {
                val v = runCatching { f.isAccessible = true; f.get(obj) }.getOrNull()
                val desc = when (v) {
                    null -> "null"
                    is String -> "S('${v.take(30)}')"
                    is Number, is Boolean -> v.toString()
                    is List<*> -> "List(n=${v.size})"
                    is Map<*, *> -> "Map(n=${v.size})"
                    else -> v.javaClass.simpleName
                }
                sb.append(f.name).append(':').append(desc).append(" | ")
                if (sb.length > 500) break
            }
            c = c.superclass
            d++
        }
        Logger.i("sponsor", "$tag fields: ${sb.toString().take(500)}")
    }



    /**
     * 首页/热门 Adapter 实现类。
     *
     * ★ 2026-11-03 真机实证：首页主列表的 adapter 是
     * `com.bilibili.pegasus.promo.index.i`（`list scan` 日志直接打出类名）。
     * 其余按 dexsql 查到的候选一起挂（挂不上的静默跳过）。
     */
    private val ADAPTER_CLASSES = listOf(
        // ★ 2026-11-28 9.20 首页主 RecyclerView 的 adapter（真机：`rv ad=boy1`）。
        "boy1",
        "n6y1", // 9.21: getItemCount/onBindViewHolder use the same b list.
        "com.bilibili.pegasus.promo.index.i",
        "com.bilibili.pegasus.promo.index.ConvergeContentFragment\$c",
        "com.bilibili.pegasus.promo.converge.c",
        "com.bilibili.pegasus.card.x\$b\$a",
        "com.bilibili.pegasus.fakepegasus.a",
        "com.bilibili.pegasus.fakepegasus.c",
        "com.bilibili.pegasus.category.i",
        "com.bilibili.pegasus.verticaltab.VerticalTabAdapter",
        "com.bilibili.pegasus.verticaltab.cards.g\$c",
        "com.bilibili.pegasus.channelv3.feed.a",
        // ★ 2026-11-03 空间页投稿列表（dexsql 实证）—— 让空间页也走「绑定面」，
        //   而不是靠 onLayout + 标题匹配（滑动时会漂）。
        "com.bilibili.app.authorspace.ui.pages.AuthorVideosFragmentV2\$j",
        // ★★★ 2026-11-03 **真机 dump 实证：空间页真正的 adapter 是它**
        //   （`rv adapter=tv.danmaku.bili.widget.section.adapter.b`）。
        //   之前没挂它 ⇒ 滚动进屏幕的新卡片**从不触发 onBindViewHolder**
        //   ⇒ 20 张卡只有首屏 9 张有标签，后面 11 张永远没有。
        "tv.danmaku.bili.widget.section.adapter.b",
    )


    /**
     * **首页缩略图标签**（2026-11-01）：两处 hook。
     *
     * 1. **数据面**：`BrpcRespConverterKt.a(List)` —— 首页卡从这里出来，顺手按顺序记 `(bvid, title)`。
     *    这条链 `HomeFeedFilterFeature` 已经在用了，说明锚点在 7.4.0 成立。
     * 2. **视图面**：`RecyclerView.Adapter.onBindViewHolder(VH, Int)` —— 拿到 position + itemView，
     *    用 position 查上一步的顺序表，校验通过后画角标。
     *
     * 两处都是**只读旁听**（`proceed()` 之后处理，绝不改返回值），
     * 所以就算锚点猜错最坏结果也只是「没有角标」，不会影响首页加载。
     */
    internal fun installThumbnailLabels(xp: IHookBridge, cl: ClassLoader, currentHost: Boolean = false) {
        //   没有这一层，每次进 App 都要重新拉（单次 ~1s），用户滚动比网络快
        //   ⇒ 标签回来时卡片已滚出屏幕 ⇒ 体感「后面的视频永远没标记」。
        runCatching { VideoLabelCache.install() }
            .onFailure { Logger.w("sponsor", "label cache install: ${it.javaClass.simpleName}") }
        // ★ 2026-11-02：数据面更新后主动重扫（数据比视图晚到，见 HomeFeedLabels 注释）
        HomeFeedLabels.onFeedUpdated = { scheduleRescan() }
        VideoLabelCache.onLabelsChanged = ::scheduleRescan
        // ---- ① 数据面：首页卡顺序表 ----
        //
        // ★★ 2026-11-02 真机实证：原来只钩 `BrpcRespConverterKt.a(List)`
        //   **一次都没触发**（日志里 `thumb label data armed=true` 之后永远没有
        //   `home feed cards=…`）。而 roam 功能的日志证明了真实链路：
        //   ```
        //   roam: feed_convert first call: com.bilibili.okretro.GeneralResponse
        //         via com.bilibili.pegasus.api.b0
        //   ```
        //   ⇒ 首页卡是 `pegasus.api.*` 的 `convert(Object)` 返回的**信封**
        //   （`GeneralResponse.data` → `.items`），不是 `BrpcRespConverterKt`。
        //   现在改成钩这同一批 parser（与 `HomeFeedConvertFeature` 同一锚点，
        //   那边已验证在位），从信封里取 items 记顺序表。
        val newFeed = SponsorFeedIngest.installPegasusResponseHook(xp, cl)
        val oldFeed = !newFeed && SponsorFeedIngest.installPegasusFeedData(xp, cl)
        val dataOk = newFeed || oldFeed
        Logger.i("sponsor", "thumb label data armed=$dataOk")

        // ①b 热门页数据面（2026-11-02，------------
        //
        // 真机实测：点「热门」后 `pegasus.api.b0` **不再触发**
        // （`home texts` 里出现了 `当前热门`/`排行榜`，但 `home feed n=` 没有新增）
        // ⇒ 热门页走的是另一套 API。dexsql 实证：
        //   `PopularMoss.index(PopularResultReq) → PopularReply.items : List<Card>`
        // 所以钩 `PopularMoss.index` 两个重载（单参返回 / 双参异步），从回包取 items。
        val hotOk = SponsorFeedIngest.installPopularData(xp, cl)
        Logger.i("sponsor", "thumb label hot data armed=$hotOk")

        // ①c 关注页 / 动态流（2026-11-02，------------
        //
        // 关注页是**动态流**（`DynamicMoss.dynAll` / `dynVideo`），卡片是
        // `DynamicItem` → `modules[].MdlDynArchive`。
        // 与其猜具体是哪个 Reply，不如**钩模型自身**：
        // `MdlDynArchive.getBvid()` —— UI 渲染视频卡一定会读它，
        // 读到就顺手把「本篇标题 → bvid」记进自学习缓存（`rememberTitle`）。
        // 这样关注页、以及任何走动态流的页面都自动覆盖。
        if (currentHost) SponsorFeedIngest.install921FollowingData(xp, cl)
        // 2026-12-13：关注页真正的数据面在 `/x/v2/feed`（上面那条钩的是动态页 protobuf）。
        runCatching { SponsorFeedIngest.installFollowingFeed(xp, cl) }
            .onFailure { Logger.w("sponsor", "following feed install: ${it.javaClass.simpleName}") }
        val dynOk = runCatching {
            val cls = Class.forName(DYN_ARCHIVE, false, cl)
            val cover = cls.getDeclaredMethod("getCoverLeftText1")
            val bvidField = cls.getDeclaredField("bvid_").apply { isAccessible = true }
            val aidField = cls.getDeclaredField("avid_").apply { isAccessible = true }
            val titleField = cls.getDeclaredField("title_").apply { isAccessible = true }
            val models = java.util.WeakHashMap<Any, String>()
            xp.hook(cover)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 4, "sponsor.thumb_label(dyn.cover)"))
                .intercept { chain ->
                    val original = chain.proceed()
                    if (!HomeFeedLabels.enabled()) return@intercept original
                    val model = chain.thisObject ?: return@intercept original
                    runCatching {
                        val bvid = (bvidField.get(model) as? String)?.takeIf(BvConverter::looksLikeBvid)
                            ?: BvConverter.toBvid(aidField.getLong(model)) ?: return@runCatching original
                        // Reflection reads fields directly; no getTitle/getBvid hook recursion.
                        val remember = synchronized(models) { models.put(model, bvid) != bvid }
                        if (remember) {
                            (titleField.get(model) as? String)?.takeIf { it.isNotBlank() }
                                ?.let { HomeFeedLabels.rememberTitle(it, bvid) }
                        }
                        val category = VideoLabelCache.labelOf(bvid, ::scheduleRescan)
                        SponsorCategory.of(category.orEmpty())?.label ?: original
                    }.getOrDefault(original)
                }
            true
        }.onFailure { Logger.d("sponsor", "dyn cover hook: ${it.javaClass.simpleName}") }.getOrDefault(false)
        Logger.i("sponsor", "thumb label dyn cover armed=$dynOk")
        val spaceModelOk = runCatching { SponsorFeedIngest.installSpaceModelLabel(xp, cl) }.getOrDefault(false)
        Logger.i("sponsor", "thumb label space model armed=$spaceModelOk")
        val spaceListOk = runCatching { SponsorFeedIngest.installSpaceListHook(xp, cl) }.getOrDefault(false)
        Logger.i("sponsor", "thumb label space list model armed=$spaceListOk")
        if (currentHost) runCatching { installSpaceFeedObserver(xp, cl) }
            .onFailure { Logger.w("sponsor", "space archive observer: ${it.javaClass.simpleName}") }
        if (!currentHost) runCatching { SpaceHttpTags.install(xp, cl) }
            .onFailure { Logger.d("sponsor", "space http tags install: ${it.javaClass.simpleName}") }
        runCatching { HiloSpaceCards.install(xp, cl) }
            .onFailure { Logger.d("sponsor", "hilo space cards install: ${it.javaClass.simpleName}") }
        runCatching { SponsorHistory.install(xp, cl) }
            .onFailure { Logger.d("sponsor", "history observer install: ${it.javaClass.simpleName}") }
        runCatching {
            if (currentHost) Sponsor921SpaceView.install(xp, cl) else SpaceWebLabels.install(xp, cl)
        }.onFailure { Logger.d("sponsor", "space web labels install: ${it.javaClass.simpleName}") }

        // ①e 搜索页数据面（----------------
        //
        // 搜索结果的卡片 View **不带任何 tag**（真机探针实证 `SEARCH TAG OBJ none`），
        // 所以空间页那条「View tag → 数据对象」的路在搜索页走不通。
        // ⇒ 钩 `SearchMoss#searchAll/searchByType`（与去广告的搜索净化同一批锚点），
        //   从回包里把 (标题, bvid) 登记进「标题 → bvid」累积缓存，
        //   视图侧再用 `resolveBvidByTexts` 按标题反查。
        // 9.24 搜索页同样走 SearchMoss#searchAll/searchByType（异步版仍在），
        // 不能再因 currentHost 跳过——否则搜索页封面标签没有标题→bvid 数据源。
        val searchOk = SponsorSearchLabels.installSearchLabelData(xp, cl)
        Logger.i("sponsor", "thumb label search data armed=$searchOk")

        // ---- ①d 首页/热门 Adapter 绑定面（2026-11-03，最可靠的 bvid 来源）--------
        //
        // ★★ 真机实证：数据面（`b0.convert` 的 items）与**屏幕当前渲染的卡片**
        //   经常是两批不同数据（预取/上一页）⇒ 标题匹配大面积 miss。
        //
        // 而 `Adapter.onBindViewHolder(VH, position)` 的参数里：
        // - `position` 就是 items 的下标
        // - `holder.itemView` 就是那张卡的 View
        // ⇒ 两者**同时**拿到，位置对齐天然正确，不需要任何标题猜测。
        //
        // dexsql 已查出 25 个实现类；这里按「类名含 pegasus 且重写了 onBindViewHolder」
        // 逐个挂（纯旁听，proceed 之后处理，绝不改返回值）。
        val bindOk = installAdapterBinds(xp, cl)
        Logger.i("sponsor", "thumb label adapter bind armed=$bindOk")

        // ---- ② 视图面：**主动扫 RecyclerView 的可见子项**（不 hook onBindViewHolder）----
        //
        // ★★ 2026-11-01 真机实测：`RecyclerView$Adapter.onBindViewHolder` 是**抽象方法**，
        //   `xp.hook(m)` 直接抛 `IllegalArgumentException`（日志
        //   `thumb label view hook skipped: IllegalArgumentException`），
        //   所以上一版的封面标签从没生效过。
        //
        // 改成**主动扫描**：`HomeFeedLabels` 里有「按顺序的 (bvid,title) 表」，
        // 只要在首页那一刻把屏幕上所有 `RecyclerView` 的可见子项按 adapter position 对一遍，
        // 就能确定哪张卡对应哪个 bvid —— 不需要 hook 任何绑定方法。
        //
        // 触发时机：宿主 `View.onAttachedToWindow` 太底层，改用**窗口布局监听**：
        // 由 `SponsorUi` 的 layout listener（它已经在跑）在首页时回调这里。
        Logger.i("sponsor", "thumb label: view side uses on-demand scan (no bind hook)")
        SponsorThumbScan.thumbScanArmed = true

        // ③ 空间页数据面（2026-11-02，「做广告恰饭视频封面标记，
        //      现在覆盖 up 主用户空间页面」）------------------------------------
        //
        // 空间页的**优势**：`BiliSpaceVideo.getBvid()` 直接给 bvid，不需要 aid 换算
        // （首页那边得靠 `BvConverter`，新式 bvid 还会算错）。
        //
        // 锚点：`com.bapis.bilibili.app.space.v1.SpaceMoss.archive(ArchiveReq)ArchiveReply`
        // （dexsql 实证：单参版有返回值；另有双参版走 MossResponseHandler）。
        runCatching { installSpaceArchiveData(xp, cl) }
            .onFailure { Logger.w("sponsor", "space archive hook: ${it.javaClass.simpleName}") }
    }


    /**
     * 给 `MossResponseHandler` 套代理：`onNext` / `onResponse` 里偷看回包再转发。
     *
     * 与 `ViewMoss.view` 那边同一套做法（`java.lang.reflect.Proxy` + 用原对象接口）。
     */

    /** 搜索页 holder 探针计数（一次性；扫描侧用）。 */
    @Volatile
    private var searchHolderProbe = 0


}
