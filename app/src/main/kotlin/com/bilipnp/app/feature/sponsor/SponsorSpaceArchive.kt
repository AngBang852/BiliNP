package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 空间页数据面 + 缩略图扫描子系统（2026-12-30 审核修复 P2-2：从 SponsorFeature.kt 整体搬出，
 * 约 1000 行 / 38 个成员）。
 *
 * 内容：空间页投稿列表 observer（okhttp 观察）、`SpaceMoss.archive` 数据面、`bvidFromItemStrict` /
 * `bvidOfCard` 解析、RecyclerView 重扫调度（`scheduleRescan` / `rescanSpace` / `seenRecyclers`）等。
 * 与原 SponsorFeature 的边界只有两处外部状态：`SponsorFeature.currentHost921` 与
 * `SponsorFeature.playbackMain`（已显式限定）。SponsorFeature 保留同名薄委托，调用方不变。
 */
internal object SponsorSpaceArchive {

    /** 登记一个触发过 onLayout 的 RecyclerView（供 [knownRecyclers] 重扫用）。 */
    internal fun trackRecycler(rv: android.view.View) {
        synchronized(seenRecyclers) { seenRecyclers.add(rv) }
    }

    /**
     * **从 okhttp 响应里采集空间页投稿列表**（翻页也能拿到）。
     *
     * ★★★ 2026-11-04 决定性修复。
     *
     * 真机铁证：`bind-title pos=190 bvid=null` —— 这个 UP 有 **190+ 条**投稿，
     * 而 `Ps` / `Cs` 钩子只给**第一页 20 条**，第 21 条起全都没有 bvid。
     *
     * 走本模块已有的 okhttp 汇聚点（`PlayerUniteFix.OKHTTP_INTERCEPTOR`），
     * **只看不改**：命中 `/x/space/wbi/arc/search` 或 `/x/space/arc/search`
     * 时解析 `data.list.vlist[]`，把 `bvid` + `title` 追加进空间页索引。
     */
    internal fun installSpaceFeedObserver(xp: IHookBridge, cl: ClassLoader): Boolean {
        if (spaceFeedObserved) return spaceFeedObserved
        val ok = runCatching {
            val out = OkHttpJsonRewrite.armObserve(
                xp = xp,
                cl = cl,
                feature = HookRegistry.FEATURE_SPONSOR,
                site = 11,
                sig = "sponsor.space_feed_observer",
                on = true,
                path = "/x/space/arc/search",
                tag = "space feed",
                isTarget = { p ->
                    p != null && (
                        p.contains("/x/space/wbi/arc/search") ||
                            p.contains("/x/space/arc/search")
                        )
                },
                observe = { _, text -> onSpaceSearchJson(text) },
            )
            out.armed
        }.getOrElse {
            Logger.w("sponsor", "space feed obs: ${it.javaClass.simpleName}")
            false
        }
        spaceFeedObserved = ok
        Logger.i("sponsor", "space feed observer armed=$ok")
        return ok
    }

    /** 空间页投稿列表观察开关已尝试。 */
    @Volatile
    private var spaceFeedObserved = false

    /**
     * 解析 `/x/space/arc/search` 的响应：`data.list.vlist[]` → `(bvid, title)`。
     *
     * 该接口返回**当前页**（`ps` 条），翻页时会被反复调用
     * ⇒ 用 [HomeFeedLabels.appendSpace] **累加**，列表因此能覆盖全部投稿。
     */
    internal fun observe921SpaceJson(text: String?) {
        if (SponsorFeature.currentHost921 && HomeFeedLabels.enabled()) onSpaceSearchJson(text)
    }

    internal fun onSpaceSearchJson(text: String?) {
        text ?: return
        if (text.length < 32) return
        runCatching {
            val root = org.json.JSONObject(text)
            val data = root.optJSONObject("data") ?: root
            val cards = Sponsor921CoverPolicy.spaceCards(data)
            if (cards.isEmpty()) return@runCatching
            val page = data.optJSONObject("page")
            val pn = page?.optInt("pn", -1) ?: -1
            Logger.i("sponsor", "space search page pn=$pn n=${cards.size}")
            HomeFeedLabels.appendSpace(cards)
            SponsorFeedIngest.prefetchLabels(cards)
        }.onFailure { Logger.d("sponsor", "space search json: ${it.javaClass.simpleName}") }
    }

    /** 卡数据对象的 `goto`（诊断用）。 */
    private fun itemGoto(item: Any?): String {
        item ?: return "-"
        return runCatching {
            (CompatReflect.getField(item, "cardGoto") as? String)
                ?: (CompatReflect.getField(item, "goTo") as? String) ?: "-"
        }.getOrDefault("-")
    }

    /**
     * **严格**从卡数据对象取 bvid —— 插件思路：只认卡片自己带的 ID，不做任何推断。
     *
     * 优先级：
     * 1. `goto` 必须是视频类（`av` / `video`），否则**直接返回 null**（直播/广告/番剧不标）；
     * 2. `uri` 里的 `BV…` 或 `/video/<aid>`（`bilibili://video/123` 或 `https://.../BVxxx`）；
     * 3. `param` 是纯数字 aid（视频卡常见形态）；
     * 4. `args.aid`。
     *
     * 任何一步拿到的 aid 都用 [BvConverter] 换算（该算法已用 150 条真实数据校验）。
     */
    // ★ 2026-12-15 性能：这几个常量原来每次 bind 都在函数里重新创建
    //   （`Regex("""^\d{4,}$""")` 每次编译正则、`listOf(...)` 每次分配列表）。
    //   真机 LSPosed 计量：`n6y1#onBindViewHolder {sponsor.4}` 两个钩子合计
    //   **6.3ms + 2.7ms / 卡**，是首页滚动掉帧的最大单点。
    private val AID_PARAM_RE = Regex("""^\d{4,}$""")
    private val URI_FIELDS = arrayOf("uri", "stringUriCache", "clickUrl", "shareUrl", "param")
    private val AID_URI_FIELDS = arrayOf("uri", "stringUriCache", "clickUrl")

    internal fun bvidFromItemStrict(item: Any): String? {
        // 9.20 新卡片（zyh2 等）字段私有：先走 getter（getBvid / getArgs().getAid()）
        SponsorThumbScan.directBvidOf(item)?.takeIf { it.isNotBlank() }?.let { return it }
        val goTo = itemGoto(item)
        // ⓪ 空间页卡（`BiliSpaceVideo`）：**直接带 `bvid` 字段**，无需换算
        runCatching { CompatReflect.getField(item, "bvid") as? String }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { return it }
        // ① uri 里现成的 BV 号（最可靠，等于插件的 href 属性）
        for (name in URI_FIELDS) {
            val s = runCatching { CompatReflect.getField(item, name) as? String }.getOrNull()
                ?: continue
            SponsorUtil.BVID_IN_VIEW.find(s)?.let { return it.value }
        }
        // ② 只处理视频类卡片（空间页卡没有 goto 字段，走 ⓪ 已返回）
        if (goTo != "av" && goTo != "video" && goTo != "-") return null
        if (goTo == "-") return null
        // ③ uri / param / args.aid 里的 aid
        val candidates = ArrayList<Long>(4)
        for (name in AID_URI_FIELDS) {
            val s = runCatching { CompatReflect.getField(item, name) as? String }.getOrNull()
                ?: continue
            SponsorUtil.AID_IN_URI.find(s)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { candidates.add(it) }
        }
        runCatching { CompatReflect.getField(item, "param") as? String }.getOrNull()
            ?.takeIf { it.matches(AID_PARAM_RE) }
            ?.toLongOrNull()?.let { candidates.add(it) }
        runCatching {
            CompatReflect.getField(item, "args")
                ?.let { CompatReflect.getField(it, "aid") as? Number }?.toLong()
        }.getOrNull()?.takeIf { it > 0L }?.let { candidates.add(it) }

        for (aid in candidates) {
            com.bilipnp.app.core.util.BvConverter.toBvid(aid)?.let { return it }
        }
        // 9.20：字段私有 + 混淆，改走 getter（getArgs().getAid() / getParam() / getUri()）
        return bvidOfCard(item).takeIf { it.isNotEmpty() }
    }

    /**
     * 空间页「投稿视频」列表数据面。
     *
     * 把每条 `BiliSpaceVideo` 的 `(bvid, title)` 记进 [HomeFeedLabels] 的**空间页**分区，
     * 视图层扫到空间页的 RecyclerView 时按 position 对齐。
     */
    internal fun installSpaceArchiveData(xp: IHookBridge, cl: ClassLoader) {
        val sig = "sponsor.thumb_label(SpaceMoss.archive)"
        var armed = 0
        // ★★★ 2026-11-02 前几版都没拿到数据（`space feed cards` 一行都没有）：
        //   `SpaceMoss.archive` 的单参/双参版都没触发。
        //   ⇒ 改为 hook **`ArchiveReply.getItemList()`** —— 宿主**一定**会调它
        //   （列表要渲染就必须取 item），不管请求走哪条路。
        //   这是「读数据的地方」而不是「发请求的地方」，命中率高得多。
        runCatching {
            val reply = Class.forName(SPACE_ARCHIVE_REPLY, false, cl)
            val m = reply.getDeclaredMethod("getItemList")
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#getItemList"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val list = r as? List<*> ?: return@runCatching
                        if (list.isEmpty()) return@runCatching
                        HomeFeedLabels.updateSpace(cardsOfSpace(list))
                    }
                    r
                }
            armed++
        }.onFailure { Logger.d("sponsor", "ArchiveReply hook: ${it.javaClass.simpleName}") }

        // 同时保留 SpaceMoss.archive 两个重载（双保险）
        runCatching {
            val moss = Class.forName(SPACE_MOSS, false, cl)
            val req = Class.forName(SPACE_ARCHIVE_REQ, false, cl)
            for (m in moss.declaredMethods) {
                if (m.name != "archive") continue
                if (m.parameterCount != 1) continue
                if (m.parameterTypes[0] != req) continue
                if (m.returnType == Void.TYPE) continue
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig/1"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { takeSpaceReply(r) }
                        r
                    }
                armed++
            }
        }.onFailure { Logger.d("sponsor", "SpaceMoss hook: ${it.javaClass.simpleName}") }

        Logger.i("sponsor", "thumb label space data armed=${armed > 0} ($armed hook)")

        // ★★★ 2026-11-02 再退一步：**直接 hook `BiliSpaceVideo.getBvid()`**。
        //
        // 前几条路（SpaceMoss.archive 两个重载、ArchiveReply.getItemList）都没触发，
        // 说明空间页 7.4.0 走的可能不是 `space/v1` 那套 API
        // （fragment 是 `AuthorVideosFragmentV2`）。
        //
        // 但只要**卡片上有 bvid**，UI 就一定会在某处读它 ——
        // 无论是 `BiliSpaceVideo.getBvid()` 还是别的对象，把它们都 hook 上，
        // 读到的 bvid **按出现顺序**记下来，视图层按 position 对齐。
        val gbOk = runCatching {
            val cls = Class.forName(SPACE_VIDEO_CLASS, false, cl)
            val m = cls.getDeclaredMethod("getBvid")
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#BiliSpaceVideo.getBvid"))
                .intercept { chain ->
                    val r = chain.proceed()
                    runCatching {
                        val b = r as? String
                        if (!b.isNullOrBlank()) {
                            spaceBvidSeen++
                            Logger.d("sponsor", "space getBvid -> ${b.take(12)} (#$spaceBvidSeen)")
                        }
                    }
                    r
                }
            true
        }.getOrElse {
            Logger.d("sponsor", "BiliSpaceVideo.getBvid hook: ${it.javaClass.simpleName}")
            false
        }
        Logger.i("sponsor", "thumb label space getBvid armed=$gbOk")

        // ★★ 2026-11-02 dexsql 实证：空间页 UI 层真正用的模型是
        //   `com.bilibili.app.authorspace.util.a$b` / `a$c`（两者都有 `getBvid()`），
        //   而不是 protobuf 的 `BiliSpaceVideo`。⇒ 一起 hook。
        var uiArmed = 0
        for (clsName in listOf(
            "com.bilibili.app.authorspace.util.a\$b",
            "com.bilibili.app.authorspace.util.a\$c",
        )) {
            runCatching {
                val cls = Class.forName(clsName, false, cl)
                val m = cls.getDeclaredMethod("getBvid")
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#${cls.simpleName}.getBvid"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching {
                            val b = r as? String
                            if (!b.isNullOrBlank()) {
                                spaceBvidSeen++
                                Logger.d("sponsor", "space ui getBvid -> ${b.take(12)} (#$spaceBvidSeen)")
                            }
                        }
                        r
                    }
                uiArmed++
            }.onFailure { Logger.d("sponsor", "$clsName hook: ${it.javaClass.simpleName}") }
        }
        Logger.i("sponsor", "thumb label space ui getBvid armed=$uiArmed")

        // ★★★ 2026-11-02 **正确锚点**（dexsql 实证）：
        // `AuthorVideosFragmentV2` 的卡片绑定方法：
        //   `ls(RecyclerView$ViewHolder, p0, BiliSpaceVideo)V`
        //   `ms(RecyclerView$ViewHolder, p0, BiliSpaceVideo)V`
        // 参数里**同时有** ViewHolder（→ `itemView`）和 `BiliSpaceVideo`（→ `getBvid()`），
        // 一次调用就能把「这张卡 = 这个 bvid」对上，不需要任何数据面缓存。
        val bindOk = runCatching {
            val frag = Class.forName(SPACE_FRAGMENT, false, cl)
            var n = 0
            // ★ 宽松匹配：只按**类名字符串**判断，不比较 Class 身份
            //   （`armed=0` 说明 `pts[2] != videoCls` —— 两个类加载器下的同名类不相等）。
            for (m in frag.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size != 3) continue
                if (!pts[2].name.endsWith("BiliSpaceVideo")) continue
                if (!pts[0].name.contains("ViewHolder")) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#${m.name}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val holder = chain.args.getOrNull(0)
                                val video = chain.args.getOrNull(2)
                                val bvid = (CompatReflect.callMethod(video!!, "getBvid") as? String)
                                    ?: return@runCatching
                                if (bvid.isBlank()) return@runCatching
                                val itemView = CompatReflect.getField(holder!!, "itemView")
                                    as? android.view.View ?: return@runCatching
                                val category = VideoLabelCache.labelOf(bvid) { }
                                ThumbnailLabel.apply(itemView, category)
                                spaceBindProbe++
                                if (spaceBindProbe <= 6) {
                                    Logger.i(
                                        "sponsor",
                                        "space bind ${m.name} bvid=${bvid.take(12)} " +
                                            "cat=${category ?: "-"}",
                                    )
                                }
                            }
                            r
                        }
                    n++
                }.onFailure { Logger.d("sponsor", "${m.name} hook: ${it.javaClass.simpleName}") }
            }
            n
        }.getOrElse {
            Logger.d("sponsor", "space bind hook: ${it.javaClass.simpleName}")
            0
        }
        Logger.i("sponsor", "thumb label space bind armed=$bindOk")

        // ★★ 2026-11-02：`ls`/`ms` armed 却从不触发 ⇒ 实际走的是
        //   `ks(RecyclerView$ViewHolder, p0, items/b)`（第三个参数是 item 包装类）。
        //   hook 它，从第三个参数里挖 bvid，itemView 直接贴标签。
        val ksOk = runCatching {
            val frag = Class.forName(SPACE_FRAGMENT, false, cl)
            var n = 0
            for (m in frag.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size != 3) continue
                if (!pts[0].name.contains("ViewHolder")) continue
                if (pts[2].name.endsWith("BiliSpaceVideo")) continue   // 上面已处理
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#k:${m.name}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val holder = chain.args.getOrNull(0)
                                val payload = chain.args.getOrNull(2)
                                val itemView = CompatReflect.getField(holder!!, "itemView")
                                    as? android.view.View ?: return@runCatching
                                var bvid = SponsorUtil.digBvid(payload, 0)
                                if (bvid == null) {
                                    // 退路：ViewHolder 自己的字段里找
                                    bvid = SponsorUtil.digBvid(holder, 1)
                                }
                                spaceKsProbe++
                                if (spaceKsProbe <= 4) {
                                    Logger.i(
                                        "sponsor",
                                        "space ks ${m.name} payload=${payload?.javaClass?.simpleName} " +
                                            "bvid=${bvid?.take(12) ?: "null"}",
                                    )
                                }
                                val found = bvid
                                if (found != null) {
                                    val category = VideoLabelCache.labelOf(found) { }
                                    ThumbnailLabel.apply(itemView, category)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space ks armed=$ksOk")

        // ★★★ 2026-11-02 **最终锚点**：hook 具体 Adapter 实现类的
        //   `onBindViewHolder(VH, int)`。
        //
        // 之前不走这条是因为 `RecyclerView$Adapter.onBindViewHolder` 是**抽象方法**
        // 不能 hook（真机实证 IllegalArgumentException）。但**实现类**（空间页是 `b`）
        // 重写了它 —— 那是具体方法，可以 hook，参数里有 holder 和 position，
        // `holder.itemView` 就是要贴标签的卡片。
        //
        // bvid 来源：`adapter` 的字段 `c`/`d`（Map）里可能有；拿不到就用标题反查。
        val bindVhOk = runCatching {
            val adapterBase = Class.forName("androidx.recyclerview.widget.RecyclerView\$Adapter", false, cl)
            val holderCls = Class.forName("androidx.recyclerview.widget.RecyclerView\$ViewHolder", false, cl)
            // 编译期已知的实现类候选（空间页列表适配器是 `b`，外壳里字段 a 也是 Adapter）
            var n = 0
            for (clsName in SPACE_ADAPTER_CLASSES) {
                val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
                if (!adapterBase.isAssignableFrom(cls)) continue
                val m = runCatching {
                    cls.getDeclaredMethod(
                        "onBindViewHolder", holderCls, Integer.TYPE,
                    )
                }.getOrNull() ?: continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#bind:${cls.simpleName}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val holder = chain.args.getOrNull(0)
                                val pos = (chain.args.getOrNull(1) as? Number)?.toInt() ?: return@runCatching
                                val itemView = CompatReflect.getField(holder!!, "itemView")
                                    as? android.view.View ?: return@runCatching
                                // ① 从 adapter 自身的 List/Map 字段里按 position 找 bvid
                                if (!HomeFeedLabels.enabled()) return@runCatching
                                var bvid = itemView.tag?.let(SponsorThumbScan::directBvidOf)?.takeIf { it.isNotEmpty() }
                                    ?: digBvidFromAdapter(chain.thisObject, pos)
                                // ② 退路：卡片标题反查
                                if (bvid == null) bvid = HomeFeedLabels.bvidByTitle(SponsorThumbScan.mainTitleOf(itemView))
                                // ③ 再退路：ViewHolder 内挖
                                if (bvid == null) bvid = SponsorUtil.digBvid(holder, 1)
                                if (spaceBindVhProbe <= 4) {
                                    spaceBindVhProbe++
                                    Logger.i(
                                        "sponsor",
                                        "space bindVH ${cls.simpleName} pos=$pos " +
                                            "bvid=${bvid?.take(12) ?: "null"}",
                                    )
                                }
                                val found = bvid
                                if (found != null) {
                                    val category = VideoLabelCache.labelOf(found) { }
                                    ThumbnailLabel.apply(itemView, category)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space bindVH armed=$bindVhOk")

        // ★★★ 2026-11-02 dexsql 实证的**数据面正确锚点**：
        //   `AuthorVideosFragmentV2.Cs(BiliSpaceVideoListV2)Ljava/util/List;`
        //   `AuthorVideosFragmentV2.Ps(BiliSpaceVideoListV2)Ljava/util/List;`
        //   这两个方法把服务端回包**转成列表**，返回值就是卡片数据源。
        //   hook 它们，从返回的 List 里逐条挖 bvid，写进空间页顺序表。
        val csOk = runCatching {
            val frag = Class.forName(SPACE_FRAGMENT, false, cl)
            var n = 0
            // ★★★ 2026-11-03 **翻页修复**。
            //
            // 真机实证：`space list Ps` 只触发 **1 次**（n=20），但列表能滚到 pos=145
            // ⇒ 第 2 页起的数据**不经过 `Ps`**。
            //
            // dexsql 实证同一批方法里还有：
            // - `Os()Ljava/util/List;`（**无参**，返回 List）—— fragment 的**当前累计列表**
            // - `Cs(fragment, BiliSpaceVideoListV2)Ljava/util/List;`（**双参**，静态版）
            //
            // ⇒ 三种签名都挂：单参 `Ps`、无参 `Os`、双参 `Cs`。
            //   `Os()` 每次被调用都返回**完整列表**，翻页后自然包含第二页。
            for (m in frag.declaredMethods) {
                val pts = m.parameterTypes
                if (!List::class.java.isAssignableFrom(m.returnType)) continue
                val isTarget = when {
                    pts.isEmpty() && m.name == "Os" -> true
                    pts.size == 1 && pts[0].name.endsWith("BiliSpaceVideoListV2") -> true
                    pts.size == 2 && pts[1].name.endsWith("BiliSpaceVideoListV2") -> true
                    else -> false
                }
                if (!isTarget) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(HookRegistry.makeId(HookRegistry.FEATURE_SPONSOR, 8, "$sig#list:${m.name}"))
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val list = r as? List<*> ?: return@runCatching
                                if (list.isEmpty()) return@runCatching
                                val cards = ArrayList<HomeFeedLabels.FeedCard>(list.size)
                                for (e in list) {
                                    val bvid = SponsorUtil.digBvid(e, 0).orEmpty()
                                    val title = SponsorUtil.digTitle(e).orEmpty()
                                    cards.add(HomeFeedLabels.FeedCard(bvid, title))
                                }
                                val hit = cards.count { it.bvid.isNotEmpty() }
                                Logger.d(
                                    "sponsor",
                                    "space list ${m.name} n=${list.size} bvidHit=$hit",
                                )
                                if (hit > 0) {
                                    HomeFeedLabels.updateSpace(cards)
                                    SponsorFeedIngest.prefetchLabels(cards)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space list armed=$csOk")

        // ★★★ 2026-11-03 **翻页数据面**。
        //
        // 真机 + dexsql 实证：
        // - 第一页走 `BiliSpaceVideoListV2`（`Ps`/`Cs`，只触发 1 次，n=20）；
        // - **第二页起走 `BiliSpaceVideoList`**（带游标 `next:J`），
        //   由 `AuthorHeadArchiveListFragment$b.a(...)` /
        //   `AuthorSpaceVideoListFragment$d.a(...)` **作为参数**接收
        //   （`Lcom/bilibili/app/authorspace/api/BiliSpaceVideoList;` →
        //    `videos:Ljava/util/List;`）。
        //
        // ⇒ 钩这些方法，从**参数**里读 `videos` 列表。这样翻多少次页都能覆盖。
        val pageHookOk = runCatching {
            var n = 0
            for (clsName in SPACE_PAGE_CLASSES) {
                val cls = runCatching { Class.forName(clsName, false, cl) }.getOrNull() ?: continue
                for (m in cls.declaredMethods) {
                    val pts = m.parameterTypes
                    if (pts.size != 1) continue
                    if (!pts[0].name.endsWith("BiliSpaceVideoList")) continue
                    runCatching {
                        xp.hook(m)
                            .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                            .setId(
                                HookRegistry.makeId(
                                    HookRegistry.FEATURE_SPONSOR, 8,
                                    "space-page:${cls.simpleName}.${m.name}",
                                ),
                            )
                            .intercept { chain ->
                                val r = chain.proceed()
                                runCatching {
                                    val resp = chain.args.getOrNull(0) ?: return@runCatching
                                    val videos =
                                        CompatReflect.getField(resp, "videos") as? List<*>
                                            ?: return@runCatching
                                    if (videos.isEmpty()) return@runCatching
                                    val cards = ArrayList<HomeFeedLabels.FeedCard>(videos.size)
                                    for (e in videos) {
                                        cards.add(
                                            HomeFeedLabels.FeedCard(
                                                SponsorUtil.digBvid(e, 0).orEmpty(),
                                                SponsorUtil.digTitle(e).orEmpty(),
                                            ),
                                        )
                                    }
                                    val hit = cards.count { it.bvid.isNotEmpty() }
                                    Logger.i(
                                        "sponsor",
                                        "space page+ ${cls.simpleName}.${m.name} " +
                                            "n=${videos.size} bvidHit=$hit",
                                    )
                                    if (hit > 0) {
                                        // ★ **追加**而不是替换：翻页要保留前面的
                                        HomeFeedLabels.appendSpace(cards)
                                        SponsorFeedIngest.prefetchLabels(cards)
                                    }
                                }
                                r
                            }
                        n++
                    }.getOrElse { }
                }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space page+ armed=$pageHookOk")

        // ★★★ 2026-11-03 **决定性修复**。
        //
        // dexsql 实证 `tv.danmaku.bili.widget.section.adapter.b` 上有：
        // ```
        // N0(Landroid/view/View;Ljava/lang/Object;)V
        // P0(Landroid/view/View;Ljava/lang/Object;)V
        // ```
        // **View + 数据对象一起传进来** —— 这才是插件的等价物
        // （插件：`thumbnail.querySelector('a[href]')` 拿到 href + 卡元素）。
        //
        // 优点：
        // 1. 不需要猜 position（不会错位贴错卡）；
        // 2. 不依赖数据面有没有第二页（每条绑定都带自己的数据对象）；
        // 3. 每次绑定都会调用 ⇒ 翻页、复用、刷新全覆盖。
        val viewDataOk = runCatching {
            val cls = Class.forName(SPACE_SECTION_ADAPTER, false, cl)
            var n = 0
            for (m in cls.declaredMethods) {
                val pts = m.parameterTypes
                if (pts.size != 2) continue
                if (pts[0] != android.view.View::class.java) continue
                if (pts[1] != Any::class.java && pts[1] != Object::class.java) continue
                runCatching {
                    xp.hook(m)
                        .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                        .setId(
                            HookRegistry.makeId(
                                HookRegistry.FEATURE_SPONSOR, 8,
                                "space-viewdata:${m.name}",
                            ),
                        )
                        .intercept { chain ->
                            val r = chain.proceed()
                            runCatching {
                                val v = chain.args.getOrNull(0) as? android.view.View
                                val data = chain.args.getOrNull(1)
                                if (v != null && data != null && data !is String) {
                                    onCardViewBound(v, data)
                                }
                            }
                            r
                        }
                    n++
                }.getOrElse { }
            }
            n
        }.getOrElse { 0 }
        Logger.i("sponsor", "thumb label space viewData armed=$viewDataOk")

        // ★ 2026-11-04：从 okhttp 抓空间页投稿分页（覆盖第 2 页起）
        runCatching { installSpaceFeedObserver(xp, cl) }
            .onFailure { Logger.w("sponsor", "space feed obs: ${it.javaClass.simpleName}") }
    }

    /** 空间页 section 适配器（dexsql 实测）。 */
    private const val SPACE_SECTION_ADAPTER = "tv.danmaku.bili.widget.section.adapter.b"

    /**
     * **插件等价入口**：手上同时有「卡片的 View」和「这条的数据对象」。
     *
     * 这是最可靠的贴标签时机 —— 不需要猜 position、不需要查标题表、
     * 不依赖数据面有没有翻页数据。
     */
    private fun onCardViewBound(v: android.view.View, data: Any) {
        if (!HomeFeedLabels.enabled()) return
        val bvid = bvidFromItemStrict(data) ?: SponsorUtil.digBvid(data, 0)?.takeIf { it.isNotEmpty() }
        if (bvid.isNullOrEmpty()) {
            // 不是视频卡（banner/直播/广告）⇒ 清掉可能残留的标签
            ThumbnailLabel.apply(v, null)
            return
        }
        var category = VideoLabelCache.cachedOnly(bvid)
        if (category == null) {
            VideoLabelCache.labelOf(bvid) { scheduleRescan() }
        }
        ThumbnailLabel.apply(v, category, alignToCover = true, force = true)

        if (viewDataProbe <= 12) {
            viewDataProbe++
            Logger.i(
                "sponsor",
                "viewData bvid=$bvid cat=${category ?: "-"} " +
                    "data=${data.javaClass.simpleName}",
            )
        }
    }

    /** viewData 诊断计数。 */
    @Volatile
    private var viewDataProbe = 0

    /** 空间页「第二页起」的回调类（dexsql 实证接收 `BiliSpaceVideoList`）。 */
    private val SPACE_PAGE_CLASSES = listOf(
        "com.bilibili.app.authorspace.ui.AuthorHeadArchiveListFragment\$b",
        "com.bilibili.app.authorspace.ui.pages.AuthorSpaceVideoListFragment\$d",
        "com.bilibili.app.authorspace.ui.pages.AuthorSeasonVideoFragment\$h",
        "com.bilibili.app.authorspace.ui.pages.AuthorSeriesVideosFragment\$a",
    )

    /** bindVH 诊断计数。 */
    @Volatile
    private var spaceBindVhProbe = 0

    /**
     * 标签数据异步就绪后**重新扫一遍**（2026-11-02）。
     *
     * `VideoLabelCache.labelOf` 首次调用必然返回 null（它在后台拉数据），
     * 而空间页/首页的扫描是「布局驱动」的 —— 拉取完成后不会再有布局
     * ⇒ 标签永远出不来（真机实证：数据面/视图面都对上了，屏幕上就是没有角标）。
     *
     * 这里在数据就绪后主动再扫一次。
     */
    internal fun scheduleRescan() {
        // ★ 2026-12-14 性能：数据回来往往正好撞上切 tab/翻页动画，
        //   把这次数据事件记为「页面切换」，让 SponsorThumbScan 的滚动扫描推迟 400ms。
        com.bilipnp.app.feature.sponsor.SponsorThumbScan.markPageSwitch()
        // ★★★ 2026-11-04 性能。
        //
        // 旧版每个前缀块/每条分类回来都 `post` 一次全量重扫 —— 一次搜索会回 20 条分类，
        // 那就是 20 次「扫全部可见卡 × 每卡遍历子树」，全在主线程。
        //
        // ⇒ 改成**尾部节流**：第一次调用排一次 120ms 后的重扫，窗口内的后续调用直接并进去。
        //   效果：一串分类回来只扫 1~2 次，且不会像「100ms 合并」那样把最后一波吞掉
        //   （尾部触发 = 数据到齐后再扫一次）。
        if (!rescanPending.compareAndSet(false, true)) return
        SponsorFeature.playbackMain.postDelayed({
            rescanPending.set(false)
            runCatching {
                // ★ 2026-11-04 诊断：
                //   这一支有三个静默 return（无 decor / 无 Activity / 不在列表页），
                //   之前完全不打日志 ⇒ 热门页标签不出来时无法判断是不是死在这里。
                val decor = SponsorUi.currentDecorOrNull()
                val act = SponsorThumbScan.currentActivityName()
                if (rescanDiagProbe < 30) {
                    rescanDiagProbe++
                    Logger.i(
                        "sponsor",
                        "rescan fire decor=${decor != null} act=${act?.substringAfterLast('.') ?: "null"} " +
                            "listed=${act != null && act in SponsorThumbScan.LIST_ACTIVITIES}",
                    )
                }
                if (decor == null) return@runCatching
                if (act == null || act !in SponsorThumbScan.LIST_ACTIVITIES) return@runCatching
                if (act == "com.bilibili.app.authorspace.local.LocalAuthorSpaceActivity") Sponsor921SpaceView.refresh(decor)
                rescanSpace(decor)
            }.onFailure { Logger.d("sponsor", "rescan: ${it.javaClass.simpleName}") }
        }, RESCAN_THROTTLE_MS)
    }

    /** 重扫诊断计数（2026-11-04，前 30 次）。 */
    @Volatile
    private var rescanDiagProbe = 0

    /** 重扫尾部节流窗口（毫秒）。 */
    private const val RESCAN_THROTTLE_MS = 120L

    /** 是否已排了一次尾部重扫。 */
    private val rescanPending = AtomicBoolean()

    /** 空间页重新贴一遍标签（数据已就绪时调用）。 */
    /**
     * 重扫当前页面上的列表（数据/分类就绪后调用）。
     *
     * ★★★ 2026-11-03 性能，99th 121ms）。
     *
     * 旧版**遍历整个 decor 树**（几百个 View）再筛 `RecyclerView`，
     * 而且筛出来后用的是旧 `annotateThumb/annotateHomeThumb`（各含一次树遍历）
     * ⇒ 一次重扫要遍历树几百次。
     *
     * 现在：**只扫登记过的 RecyclerView**（`onLayout` 时登记），
     * 且复用 `SponsorThumbScan.rescanThisRecycler` 的便宜路径（holder 缓存 + `apply` 快速路径）。
     */
    private fun rescanSpace(decor: android.view.View) {
        val rvs = ArrayList<android.view.View>(knownRecyclers())
        // ★★ 2026-12-13 根因修复，诊断日志一条都没有）：
        //   `seenRecyclers` 只记录**触发过我们 onLayout 钩子**的 RecyclerView。
        //   9.21 首页主列表的 RV 若是子类重写 `onLayout`，就永远进不了这个集合 ——
        //   于是 `rvs` 里只剩别的空 RV（`childCount == 0`），`rescanThisRecycler` 直接 return，
        //   表现就是「rescan fire 有、scan 日志一条没有、角标一个不贴」。
        //   这里补一次从 decor 起的 DFS：把挂在窗口上的 RV 都找出来。
        val anyWithKids = rvs.any {
            runCatching { SponsorThumbScan.RvAccess.childCount(it) }.getOrDefault(0) > 0
        }
        if (!anyWithKids) collectRecyclers(decor, rvs, 0)
        if (rescanProbe < 400) {
            rescanProbe++
            Logger.i("sponsor", "rescan rvs=${rvs.size} decor=${decor.javaClass.simpleName}")
        }
        if (rvs.isEmpty()) return
        for (rv in rvs) {
            runCatching { SponsorThumbScan.rescanThisRecycler(rv) }
        }
    }

    /** 从根 View 深度优先找出所有挂在窗口上的 RecyclerView（最多 12 个、深度 24）。 */
    private fun collectRecyclers(
        v: android.view.View?,
        out: MutableList<android.view.View>,
        depth: Int,
    ) {
        if (v == null || depth > 24 || out.size >= 12) return
        if (v is androidx.recyclerview.widget.RecyclerView) {
            if (v.isAttachedToWindow && out.none { it === v }) out.add(v)
            return
        }
        if (v is android.view.ViewGroup) {
            val n = minOf(v.childCount, 64)
            for (i in 0 until n) collectRecyclers(v.getChildAt(i), out, depth + 1)
        }
    }

    /** 重扫诊断计数。 */
    @Volatile
    private var rescanProbe = 0

    /** 已见过的 RecyclerView（弱引用，随页面销毁自动清理）。 */
    private val seenRecyclers =
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.view.View, Boolean>())

    /**
     * 已登记的 RecyclerView —— **只返回当前还挂在窗口上的**。
     *
     * ★ 2026-11-04 性能：搜索页一次扫描里 `rvs=4`，但真正显示卡片的只有 1 个；
     * 另外 3 个是上个页面/别处的列表，它们的子 View 仍然存活 ⇒ 每轮重扫都白扫一遍
     * （每个子 View 还要反查 holder + 遍历子树）。加了 attach 过滤后，这类空转直接消失。
     */
    private fun knownRecyclers(): List<android.view.View> =
        synchronized(seenRecyclers) {
            seenRecyclers.filter { runCatching { it.isAttachedToWindow }.getOrDefault(false) }
        }

    /** 空间页列表适配器实现类（dexsql + 真机 dump 实证）。 */
    private val SPACE_ADAPTER_CLASSES = listOf(
        "com.bilibili.app.authorspace.ui.pages.AuthorSpaceVideoListFragment\$e",
        "com.bilibili.app.authorspace.ui.pages.AuthorVideosFragmentV2\$b",
        "b",
    )

    /** 从 adapter 的 List/Map 字段里按 position 取 bvid。 */
    private fun digBvidFromAdapter(adapter: Any?, position: Int): String? {
        adapter ?: return null
        val cls = adapter.javaClass
        // List 字段
        for (f in cls.declaredFields) {
            if (List::class.java.isAssignableFrom(f.type)) {
                val list = runCatching { f.isAccessible = true; f.get(adapter) as? List<*> }
                    .getOrNull() ?: continue
                if (position in list.indices) SponsorUtil.digBvid(list[position], 0)?.let { return it }
            }
            if (Map::class.java.isAssignableFrom(f.type)) {
                val map = runCatching { f.isAccessible = true; f.get(adapter) as? Map<*, *> }
                    .getOrNull() ?: continue
                SponsorUtil.digBvid(map[position], 0)?.let { return it }
                for (v in map.values) {
                    SponsorUtil.digBvid(v, 1)?.let { return it }
                }
            }
        }
        // 方法兜底
        for (name in listOf("getItem", "getData", "getItemData")) {
            runCatching { cls.getMethod(name, Integer.TYPE).invoke(adapter, position) }
                .getOrNull()?.let { SponsorUtil.digBvid(it, 0)?.let { b -> return b } }
        }
        return null
    }

    /** ks 命中次数。 */
    @Volatile
    private var spaceKsProbe = 0


    /** 空间页绑定命中次数（诊断）。 */
    @Volatile
    private var spaceBindProbe = 0

    private const val SPACE_FRAGMENT =
        "com.bilibili.app.authorspace.ui.pages.AuthorVideosFragmentV2"

    /** 空间页读到过多少次 bvid（诊断）。 */
    @Volatile
    private var spaceBvidSeen = 0

    private const val SPACE_VIDEO_CLASS = "com.bapis.bilibili.app.space.v1.BiliSpaceVideo"

    private const val SPACE_ARCHIVE_REPLY = "com.bapis.bilibili.app.space.v1.ArchiveReply"

    /** 从 `ArchiveReply` 抽 `(bvid, title)` 并写入空间页顺序表。 */
    private fun takeSpaceReply(reply: Any?) {
        reply ?: return
        val items = CompatReflect.callMethod(reply, "getItemList") as? List<*> ?: return
        if (items.isEmpty()) return
        HomeFeedLabels.updateSpace(cardsOfSpace(items))
    }

    /** 空间页 `BiliSpaceVideo` → `(bvid, title)`（**bvid 直接可取**，不用换算）。 */
    private fun cardsOfSpace(items: List<*>): List<HomeFeedLabels.FeedCard> {
        val out = ArrayList<HomeFeedLabels.FeedCard>(items.size)
        for (item in items) {
            if (item == null) continue
            val bvid = runCatching {
                CompatReflect.callMethod(item, "getBvid") as? String
            }.getOrNull().orEmpty()
            val title = runCatching {
                CompatReflect.callMethod(item, "getTitle") as? String
            }.getOrNull().orEmpty()
            out.add(HomeFeedLabels.FeedCard(bvid, title))
        }
        return out
    }

    private const val SPACE_MOSS = "com.bapis.bilibili.app.space.v1.SpaceMoss"
    private const val SPACE_ARCHIVE_REQ = "com.bapis.bilibili.app.space.v1.ArchiveReq"

    /**
     * 一张首页卡 → BVID。三条路依次试：
     * 1. 卡上有 `bvid` 字段（部分版式有）；
     * 2. `args.aid`（首页卡的**标准位置**，7.4.0 实测存在）→ `BvConverter.toBvid`；
     * 3. 卡上有 `aid` 字段 → 同上。
     *
     * 都没有就返回空串 —— [HomeFeedLabels.bvidAt] 会自动跳过这条。
     */
    /**
     * 首页卡对象 → bvid。
     *
     * ★★ 2026-11-03 修。
     *
     * 真机实证链：
     * 1. `args.aid` 读出来是 **0**（直播卡/banner 卡确实没 aid，视频卡也没读到）；
     * 2. 原来用 `args.aid` 换算 → bvid 是 `BV1Nx4P1r7HX` 这种 **B 站返回 -404** 的假号
     *    ⇒ 查不到分类 ⇒ 永远没有标签。
     * 3. `BvConverter` 本身是对的（用真实 API 对照过：aid=883362563 → BV1fK4y1t7hj ✅）。
     *
     * 真正的 aid 在 **`param`** 里（视频卡的 `param` 就是 aid 的十进制字符串，
     * 直播卡的 `param` 是 roomId）。所以：
     * - **先看 `goto`**，只处理 `av` / `video` 卡（跳过 banner / live / bangumi）；
     * - 从 `param` / `id` / `uri` 里取 aid，再换算。
     */
    internal fun bvidOfCard(item: Any): String {
        // 9.20 的卡片（如 `zyh2`）字段全是 private + 混淆短名，必须优先走 getter；
        // 老版本字段名可直接读，这里两路都试。
        fun str(n: String): String {
            val direct = runCatching { CompatReflect.getField(item, n) }.getOrNull()?.toString()
            if (!direct.isNullOrEmpty()) return direct
            val getter = "get" + n.replaceFirstChar { it.uppercaseChar() }
            return runCatching { CompatReflect.callMethod(item, getter) }.getOrNull()?.toString().orEmpty()
        }

        val goTo = str("cardGoto").ifEmpty { str("goTo") }
        // ① 字段里现成的 BV 号（极少数卡带）
        for (name in listOf("bvid", "stringUriCache", "clickUrl", "shareUrl", "uri", "param")) {
            SponsorUtil.BVID_IN_VIEW.find(str(name))?.let { return it.value }
        }
        // ② uri 里的 aid（`bilibili://video/12345` / `aid=12345`）
        for (name in AID_URI_FIELDS) {
            val s = str(name)
            if (s.isEmpty()) continue
            val aid = SponsorUtil.AID_IN_URI.find(s)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: continue
            com.bilipnp.app.core.util.BvConverter.toBvid(aid)?.let { return it }
        }
        // ③ `param` / `id` 是**纯数字 aid**（视频卡的常见形态）
        //    ⚠ 只在 goto 是视频时才认，否则直播卡的 roomId 会被算成假 bvid
        if (goTo == "av" || goTo == "video" || goTo.isEmpty()) {
            for (name in listOf("param", "id")) {
                val s = str(name)
                if (!s.matches(AID_PARAM_RE)) continue
                com.bilipnp.app.core.util.BvConverter.toBvid(s.toLong())
                    ?.let { return it }
            }
        }
        // ④ 兜底：args.aid（9.20：`getArgs()` → `getAid()`）
        val aid = runCatching {
            val args = CompatReflect.callMethod(item, "getArgs")
                ?: CompatReflect.getField(item, "args")
            val fromArgs = args?.let {
                (CompatReflect.callMethod(it, "getAid") ?: CompatReflect.getField(it, "aid")) as? Number
            }?.toLong()
            fromArgs ?: (CompatReflect.getField(item, "aid") as? Number)?.toLong()
        }.getOrNull() ?: 0L
        return com.bilipnp.app.core.util.BvConverter.toBvid(aid).orEmpty()
    }

}
