package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Bg
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.roam.GarbColorOverride
import com.bilipnp.app.feature.roam.GarbCrawler
import com.bilipnp.app.feature.roam.PendantFeature
import com.bilipnp.app.feature.roam.SkinAssets
import com.bilipnp.app.feature.roam.SkinIndex
import com.bilipnp.app.feature.roam.SkinLibraryStore
import com.bilipnp.app.feature.roam.SkinMall
import com.bilipnp.app.feature.roam.DCardLibraryStore
import com.bilipnp.app.feature.roam.ThemeApplyFeature
import com.bilipnp.app.feature.roam.ThemeImportPolicy
import com.bilipnp.app.feature.roam.ThemeRepoAction
import com.bilipnp.app.feature.roam.sync.SyncEngine
import com.bilipnp.app.ui.nativeui.PatchWaveView
import com.bilipnp.app.ui.nativeui.SyncPanel
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 「美化 → 收藏集卡面」子系统（2026-12-31 审核修复 P2-2：从 BeautySubMenus.kt 整体搬出，
 * 28 个成员 / 约 520 行）。
 *
 * 内容：digitalCardHome / digitalCardAct 页面、previewCard / promptImageTarget / applyImageAsSpaceBg、
 * saveOne、dcFetchActs / dcFetchCards、dcCards / dcInflight / dcPage / dcActs / dcOffset / dcNextPage /
 * dcHasMore / dcardQuery、K_DCARD_QUERY / K_DCARD_QUERY_MEM、pagerRow / promptPage / PAGE_SIZE /
 * purgeSkinQueryOnce / skinQueryPurged，以及转发到 BeautySplash / BeautyItemHome 的
 * refresh / previewMedia / resolveHostActivity / applySpaceBgNow / applyImageAsSplash 别名。
 * 原 BeautySubMenus 保留入边名字的薄委托（见其文件头）。
 */
internal object BeautyDcard {

    // 2026-12-31 审核修复（P2-2）：启动图子系统整体搬到 BeautySplash.kt，下面为入边名字的薄委托。
    internal fun refresh() = BeautySplash.refresh()


    internal fun previewMedia(ctx: Context, title: String, stillUrl: String, motionUrl: String) =
        BeautySplash.previewMedia(ctx, title, stillUrl, motionUrl)


    private fun applyImageAsSplash(ctx: Context, url: String, name: String = "", source: String = "", anim: String = "") =
        BeautySplash.applyImageAsSplash(ctx, url, name, source, anim)


    private fun applySpaceBgNow(ctx: Context, url: String, name: String = "", anim: String = ""): String =
        BeautyItemHome.applySpaceBgNow(ctx, url, name, anim)


    internal fun resolveHostActivity(ctx: Context?): android.app.Activity? = BeautyItemHome.resolveHostActivity(ctx)


    /**
     * 把一组图片存进相册。
     * ★ 2026-11-17 00:30 已按反编译结果**原样恢复**（BeautySubMenus.java:4964-5016）：
     *   `urls.mapIndexed { i, s -> "${i}_${s.substringAfterLast('/')}" to s }`
     *   → `SkinAssets.saveImagesToGallery(ctx, name, files)` → toast「已保存 N 张到相册」
     */
    internal fun saveOne(ctx: Context, name: String, urls: List<String>) {
        if (urls.isEmpty()) {
            MenuKit.toast(ctx, "没有可保存的内容")
            return
        }
        Bg.io {
            var n = 0
            var videos = 0
            runCatching {
                // 2026-12-05：按扩展名分流 —— mp4 进相册视频库，其余走图片库。
                //   之前一律当图片存，动图卡只存下了 card_img。
                val images = ArrayList<Pair<String, String>>()
                for ((i, s) in urls.withIndex()) {
                    val base = s.substringBefore('?').split("/").last()
                    if (base.endsWith(".mp4", true) || base.endsWith(".m4v", true)) {
                        if (com.bilipnp.app.feature.roam.SkinAssets
                                .saveVideoToGallery(ctx, name, s)
                        ) {
                            videos++
                        }
                    } else {
                        images.add((i.toString() + "_" + base) to s)
                    }
                }
                if (images.isNotEmpty()) {
                    n = com.bilipnp.app.feature.roam.SkinAssets
                        .saveImagesToGallery(ctx, name, images)
                }
            }
            val text = buildString {
                if (videos > 0) append("动图 ").append(videos).append(" 个已存到相册视频")
                if (n > 0) {
                    if (isNotEmpty()) append("，")
                    append("图片 ").append(n).append(" 张已存到相册")
                }
                if (isEmpty()) append("保存失败（签名可能已过期，重开这个收藏集再试）")
            }
            runCatching { MenuKit.toast(ctx, text) }
            com.bilipnp.app.core.util.Logger.i(
                "entry",
                "saveOne name=" + name + " need=" + urls.size + " img=" + n + " video=" + videos,
            )
        }
    }


    /**
     * 「收藏集卡面」首页（2026-11-11
     * 「收藏集卡面里一样做成翻页的。要全量数据库，要有刷新目录可以拉取新的收藏集入库。
     *   要有搜索框。其实就是和本地装扮库一样」）。
     *
     * ⇒ 与「本地装扮库」同构：搜索框 + 搜索/刷新目录按钮 + 排序 + 翻页 + 条目列表。
     * 数据落 [com.bilipnp.app.feature.roam.DigitalCardIndex]（文件库，可增量刷新）。
     */
    fun digitalCardHome(ctx: Context): List<UiNode> {
        purgeSkinQueryOnce()
        val q = dcardQuery.trim()
        val nodes = ArrayList<UiNode>()
        // 搜索框 + 紧挨着的「搜索」按钮（2026-11-24）
        nodes.add(
            UiNode.SearchBox(
                title = "",
                key = K_DCARD_QUERY_MEM,
                hint = "输入收藏集名关键词，留空列出全部",
                read = { dcardQuery },
                write = { dcardQuery = it },
                onSearch = {
                    dcPage = 0
                    refresh()
                },
            ),
        )
                // 拉取数据 / 排序：并排一行（按钮布局不动，只换下拉面板）
        nodes.add(
            UiNode.MenuButtons(
                title = "",
                key = "beauty:dcards_menu",
                items = listOf(
                    UiNode.MenuButtons.Item(
                        label = "拉取数据",
                        current = "",
                        options = emptyList(),
                        onPick = { SyncPanel.confirmAndStart(ctx, "dcard") },
                    ),
                    UiNode.MenuButtons.Item(
                        label = "排序",
                        onlyValue = true,
                        current = Prefs.int(Prefs.K_DCARD_SORT, 0).toString(),
                        options = com.bilipnp.app.feature.roam.CatalogSort.LABELS
                            .mapIndexed { i, s -> i.toString() to s },
                        onPick = { v ->
                            Prefs.putLocal(Prefs.K_DCARD_SORT, v.toIntOrNull() ?: 0)
                            dcPage = 0
                            refresh()
                        },
                    ),
                ),
            ),
        )
        SyncPanel.maybePromptRestore(ctx, "dcard")
        val snap = SyncEngine.snapshot()
        if (snap.active && snap.kind == "dcard") {
            nodes.add(
                UiNode.Note(
                    "正在拉取收藏集：" + snap.phase.label + " " + snap.percent + "%（可继续浏览，完成会自动刷新）",
                    inCard = true,
                ),
            )
        }
        val all = DCardLibraryStore.all(ctx).filter { it.visible }
        if (all.isEmpty()) {
            nodes.add(UiNode.Note("目录还是空的。点上面的「拉取数据」拉取全量收藏集。", inCard = true))
            return nodes
        }
        val sortVal = com.bilipnp.app.feature.roam.CatalogSort.valueOf(
            Prefs.int(Prefs.K_DCARD_SORT, 0),
        )
        val sorted = com.bilipnp.app.feature.roam.CatalogSort.sort(
            all, sortVal, { it.id }, { it.name },
        )
        val filtered = if (q.isEmpty()) sorted else sorted.filter { it.name.contains(q, true) }
        val pages = ((filtered.size + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)
        var page = dcPage
        if (page !in 0 until pages) page = 0
        dcPage = page

        val at = DCardLibraryStore.lastSyncAt(ctx)
        val atText = if (at <= 0L) "从未拉取" else {
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                .format(java.util.Date(at))
        }
        nodes.add(
            UiNode.Note(
                // 2026-12-04：排序改成直接写在按钮上，这行不再重复
                "目录 " + DCardLibraryStore.count(ctx) + " 个 · 可看 " + all.size +
                    " 个 · 上次更新 " + atText,
                inCard = true,
            ),
        )
        nodes.add(
            pagerRow(
                ctx = ctx,
                key = "beauty:dcards_pager",
                page = page,
                pages = pages,
                onJump = { target ->
                    dcPage = target
                    MenuKit.toast(ctx, "第 " + (target + 1) + " 页")
                    refresh()
                },
            ),
        )
        nodes.add(UiNode.Pinned())
        val slice = filtered.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        if (slice.isEmpty()) {
            nodes.add(UiNode.Note("没有匹配的收藏集", inCard = true))
        } else {
            for (e in slice) {
                nodes.add(
                    UiNode.Nav(
                        title = e.name,
                        key = "beauty:dcard:" + e.id,
                        summary = e.sold.ifBlank { "#" + e.id },
                        // 2026-11-11：lotteryId 必须带上，`lottery_id=0` 会 -400
                        pageId = MenuKit.PAGE_DCARD_PREFIX + e.id + ":" + e.lotteryId,
                    ),
                )
            }
        }
        return nodes
    }

    /**
     * 全量刷新收藏集目录（后台）。
     *
     * 2026-12-05：旧的 `while (guard < 400)` 链路已被「拉取数据」取代
     * （[SyncPanel.confirmAndStart] → `DCardSyncJob`），这里不再保留实现。
     */


    /**
     * 单个收藏集的卡面列表（2026-11-11）：
     * 应用按钮里选「启动图 / 空间头图」，另有「保存」。
     */
    fun digitalCardAct(ctx: Context, actId: Long, lotteryId: Long): List<UiNode> {
        val idx = com.bilipnp.app.feature.roam.DigitalCardIndex
        val entry = idx.all(ctx).firstOrNull { it.id == actId }
        val name = entry?.name ?: "收藏集 #$actId"
        val lottery = if (lotteryId > 0L) lotteryId else (entry?.lotteryId ?: 0L)
        val act = dcActs?.firstOrNull { it.actId == actId }
            ?: com.bilipnp.app.feature.roam.DigitalCardPolicy.Act(
                actId, lottery, name, "", "",
            )
        val localCards = DCardLibraryStore.cards(ctx, actId)
        val localAt = DCardLibraryStore.cardsAt(ctx, actId)
        // 旧版卡面文件（v1）没有动图字段：先展示旧图，后台重拉一次升级到 v2
        // 旧版卡面文件没有签名地址；签名约 2 小时过期 → 一并后台重拉
        val staleVideo = localCards.any { it.isVideo && com.bilipnp.app.feature.roam.DigitalCardPolicy.isExpired(it.animation) }
        if (localCards.isNotEmpty() && (DCardLibraryStore.cardsVersion(ctx, actId) < 3 || staleVideo)) {
            dcFetchCards(ctx, act)
        }
        val localFresh = localCards.isNotEmpty() && localAt > 0L &&
            System.currentTimeMillis() - localAt <= DCardLibraryStore.CARDS_TTL_MS
        val cards = when {
            localFresh -> localCards
            dcCards[actId] != null -> dcCards[actId]
            else -> null
        }
        val nodes = ArrayList<UiNode>()
        if (lottery <= 0L) {
            nodes.add(UiNode.Note("这个收藏集没有 lottery_id，打不开卡面（可能已结束）"))
            return nodes
        }
        if (cards == null) {
            dcFetchCards(ctx, act)
            nodes.add(UiNode.Note("正在拉取「" + act.name + "」的卡面…"))
            nodes.add(
                UiNode.Action(title = "重新拉取", key = "beauty:dcard_reload_" + actId, summary = "") {
                    dcCards.remove(actId)
                    dcFetchCards(ctx, act)
                    refresh()
                },
            )
            return nodes
        }
        if (cards.isEmpty()) {
            nodes.add(UiNode.Note("这个活动没有拿到卡面（可能已结束或接口变更）"))
            return nodes
        }
        nodes.add(UiNode.Note("共 " + cards.size + " 张卡面。「应用」里可选启动图 / 空间头图。"))
        for (c in cards) {
            nodes.add(
                UiNode.Thumb(
                    title = c.name,
                    key = "beauty:dcard_" + c.image,
                    summary = (c.rarity.ifBlank { act.name }) + (if (c.isVideo) " · 动图" else ""),
                    url = c.image,
                    // 动图卡优先播视频
                    preview = { previewCard(ctx, c) },
                    items = listOf(
                        UiNode.Buttons.Item(label = "应用") {
                            //   ⇒ name = 卡名，source = 收藏集名
                            // 2026-12-06：动图卡把签名 mp4 一起传下去，应用菜单里才有
                            //   「启动图（动图）/（静图）」二选一。
                            promptImageTarget(ctx, c.image, c.name, act.name, c.animation)
                        },
                        UiNode.Buttons.Item(label = "保存") {
                            // 2026-12-05 「动图保存应该同时保存静图和动图，
                            //   静图保存就只保存静图」。
                            //   ⇒ 动图卡传 [静图, mp4] 两个地址，saveOne 按扩展名分流；
                            //     静态卡只有一个地址，行为不变。
                            val urls = if (c.animation.isNotBlank()) {
                                listOf(c.image, c.animation)
                            } else {
                                listOf(c.image)
                            }
                            saveOne(ctx, "收藏集_" + c.name, urls)
                        },
                    ),
                ),
            )
        }
        return nodes
    }


    /**
     * 卡面预览（2026-12-05 重做）。
     *
     * 不要全屏。
     * 现在统一用 [compactDialog]：宽度铺满内容区、高度封顶在屏幕 62%，
     * 圆角 + 跟随界面风格，图片 `FIT_CENTER` 留边，不再铺满整屏。
     *
     * 动图卡：`item_list[].card_info.video_list` 是**服务端签好**的 mp4 地址
     * （见 `DigitalCardPolicy.VideoCard`），`VideoView` 直接播；
     * 播不了（签名过期 / CDN 拒绝）退回静态首帧并提示重新打开收藏集。
     */
    private fun previewCard(
        ctx: Context,
        c: com.bilipnp.app.feature.roam.DigitalCardPolicy.Card,
    ) {
        Logger.i(
            "roam",
            "dcard preview name=" + c.name + " video=" + c.isVideo +
                " animLen=" + c.animation.length,
        )
        previewMedia(ctx, c.name, c.image, c.animation)
    }


    /**
     * 「应用到哪里？」—— 启动图 / 空间头图（2026-11-11，2026-11-12 带上名称与来源）。
     *
     *   动图卡的应用菜单从两项变成三项：
     *   `启动图（动图）` / `启动图（静图）` / `空间头图`。选「静图」时**同时清掉**
     *   动图标记与 `image.mp4`，否则换了静图启动页还在播上一张的动图。
     *
     * @param name 启动图列表里显示的名字（卡面 = 卡名）
     * @param source 来源（——收藏集名 / 「本地文件」
     * @param anim 动图（签名 mp4）地址；空 = 静图，菜单里不出现「动图」这一项
     */
    private fun promptImageTarget(
        ctx: Context,
        url: String,
        name: String = "",
        source: String = "",
        anim: String = "",
    ) {
        if (url.isBlank()) {
            MenuKit.toast(ctx, "这张图没有可用地址")
            return
        }
        val hasMotion = anim.isNotBlank()
        //   动图卡的应用菜单从三项扩成四项：启动图（动/静）+ 空间头图（动/静）。
        val labels = if (hasMotion) {
            arrayOf("启动图（动图）", "启动图（静图）", "空间头图（动图）", "空间头图（静图）")
        } else {
            arrayOf("启动图", "空间头图")
        }
        val show = {
            runCatching {
                android.app.AlertDialog.Builder(
                    ctx, com.bilipnp.app.core.util.dialogThemeOf(ctx),
                )
                    .setTitle(if (hasMotion) "应用到哪里？（这张是动图）" else "应用到哪里？")
                    .setItems(labels) { _, which ->
                        when {
                            !hasMotion && which == 0 -> applyImageAsSplash(ctx, url, name, source)
                            !hasMotion -> applyImageAsSpaceBg(ctx, url, name)
                            which == 0 -> applyImageAsSplash(ctx, url, name, source, anim)
                            which == 1 -> applyImageAsSplash(ctx, url, name, source)
                            which == 2 -> applyImageAsSpaceBg(ctx, url, name, anim)
                            else -> applyImageAsSpaceBg(ctx, url, name)
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) show()
        else android.os.Handler(android.os.Looper.getMainLooper()).post { show() }
    }


    /**
     * 任意图片 → 空间头图：合成一个 `space_bg` 部件写进当前主题（宿主自己渲染）。
     *
     * 卡面是**竖版**（1242×1863），横图槽位也用同一张 —— 宿主会自己裁，
     * 目标是在选图后能实际应用。
     */
    private fun applyImageAsSpaceBg(ctx: Context, url: String, name: String = "", anim: String = "") {
        Bg.io {
            val msg = applySpaceBgNow(ctx, url, name, anim)
            MenuKit.toast(ctx, msg.toString())
            refresh()
        }
    }


    /** 收藏集搜索词。 */
    private const val K_DCARD_QUERY = "roam.dcard_query"


    /** 收藏集列表当前页（0 起）。 */
    @Volatile private var dcPage = 0


    @Volatile private var dcActs: List<com.bilipnp.app.feature.roam.DigitalCardPolicy.Act>? = null







    /** 上一次批量拉取的游标 / 页码（增量刷新用）。 */
    @Volatile private var dcOffset: String = ""
    @Volatile private var dcNextPage: Int = 1
    @Volatile private var dcHasMore: Boolean = true
    private val dcCards = java.util.concurrent.ConcurrentHashMap<Long, List<com.bilipnp.app.feature.roam.DigitalCardPolicy.Card>>()

    private val dcInflight = java.util.Collections.synchronizedSet(HashSet<String>())


    /**
     * 拉一小批收藏集活动进内存（给「按活动看卡面」用，不是目录库）。
     *
     * @param restart true = 从第一页重来；false = 接着 [dcNextPage] / [dcOffset] 往后
     */
    private fun dcFetchActs(ctx: Context, restart: Boolean, pages: Int = 5) {
        if (!dcInflight.add("acts")) return
        Bg.io {
            val page = runCatching {
                com.bilipnp.app.feature.roam.DigitalCard.acts(
                    pages = pages,
                    startPage = if (restart) 1 else dcNextPage,
                    startOffset = if (restart) "" else dcOffset,
                )
            }.getOrNull()
            if (page == null) {
                dcInflight.remove("acts")
                refresh()
                return@io
            }
            dcActs = if (restart) page.items else {
                val merged = LinkedHashMap<Long, com.bilipnp.app.feature.roam.DigitalCardPolicy.Act>()
                dcActs?.forEach { merged[it.actId] = it }
                page.items.forEach { merged[it.actId] = it }
                merged.values.toList()
            }
            dcNextPage = page.nextPage
            dcOffset = page.nextOffset
            dcHasMore = page.hasMore
            dcInflight.remove("acts")
            Logger.i(
                "entry",
                "dcard acts total=" + (dcActs?.size ?: 0) + " pn=" + dcNextPage +
                    " next=" + dcOffset + " more=" + dcHasMore,
            )
            refresh()
        }
    }


    private fun dcFetchCards(
        ctx: Context,
        act: com.bilipnp.app.feature.roam.DigitalCardPolicy.Act,
    ) {
        val key = "cards:" + act.actId
        if (!dcInflight.add(key)) return
        Bg.io {
            val list = runCatching {
                com.bilipnp.app.feature.roam.DigitalCard.cards(act)
            }.getOrDefault(emptyList())
            dcCards[act.actId] = list
            if (list.isNotEmpty()) DCardLibraryStore.writeCards(ctx, act.actId, list)
            dcInflight.remove(key)
            Logger.i("entry", "dcard act=" + act.actId + " cards=" + list.size)
            refresh()
        }
    }

    // ★ 2026-12-09 「本地表情」页整体删除（表情功能删掉，只保留装扮库里的
    //   筛选 / 查看 / 保存）。原来这里是一个独立页面，列出所有已收进
    //   `LocalEmotes` 的表情并提供「保存到相册」——`LocalEmotes` 已随表情功能一起删掉。


    /** 每页显示多少套（2026-11-10 加分页）。 */
    internal const val PAGE_SIZE = 20


    /** 收藏集搜索框节点 key（同样只放内存）。 */
    private const val K_DCARD_QUERY_MEM = "beauty:dcard_query_mem"


    /** 收藏集搜索词（内存，不落盘）。 */
    @Volatile private var dcardQuery: String = ""


    /** 一次性把历史遗留的持久化搜索词清掉（只跑一次）。 */
    private var skinQueryPurged = false

    internal fun purgeSkinQueryOnce() {
        if (skinQueryPurged) return
        skinQueryPurged = true
        if (Prefs.string(GarbColorOverride.K_SKINLIB_QUERY).isNotBlank()) {
            Prefs.putLocal(GarbColorOverride.K_SKINLIB_QUERY, "")
        }
        if (Prefs.string(K_DCARD_QUERY).isNotBlank()) {
            Prefs.putLocal(K_DCARD_QUERY, "")
        }
    }


    /**
     * 翻页条（2026-12-04 重做，见 [UiNode.Pager]）。
     *
     * 原来这里是 `UiNode.Buttons` 塞五个等宽胶囊（`⏮ ◀ 1/205 ▶ ⏭`）：
     * 页码和箭头一样宽、边界不置灰、页码点了只能弹一句「共 N 个」。
     * 现在交给 [UiNode.Pager] 渲染成「四个自绘箭头 + 中间可点页码」，
     * 点页码直接弹数字输入框跳页。
     */
    internal fun pagerRow(
        ctx: Context,
        key: String,
        page: Int,
        pages: Int,
        onJump: (Int) -> Unit,
    ): UiNode = UiNode.Pager(
        key = key,
        page = page,
        pages = pages,
        onJump = onJump,
        onPick = { promptPage(ctx, page, pages, onJump) },
    )


    /**
     * 「跳到第几页」输入框。
     *
     * 用 `AlertDialog` + 单行 `EditText`：宿主没有可复用的输入控件，
     * 而 `MenuKit.toast` 已经证明在宿主页面上弹系统对话框是稳的
     * （`chooseDialog` 用的是同一套 `resolveHostActivity` 解析）。
     *
     * 输入容错：只认数字，超范围自动夹到 `1..pages`；回车等同「确定」。
     */
    internal fun promptPage(ctx: Context, page: Int, pages: Int, onJump: (Int) -> Unit) {
        val act = resolveHostActivity(ctx)
        if (act == null) {
            MenuKit.toast(ctx, "当前界面不可用，重进设置页再试")
            return
        }
        act.runOnUiThread {
            runCatching {
                val input = android.widget.EditText(act).apply {
                    inputType = android.text.InputType.TYPE_CLASS_NUMBER
                    setText((page + 1).toString())
                    setSelection(text.length)
                    hint = "1 ~ $pages"
                    setSingleLine(true)
                }
                val pad = (16 * act.resources.displayMetrics.density).toInt()
                val box = android.widget.FrameLayout(act).apply {
                    setPadding(pad, pad / 2, pad, 0)
                    addView(input, android.widget.FrameLayout.LayoutParams(-1, -2))
                }
                val dialog = android.app.AlertDialog.Builder(act)
                    .setTitle("跳到第几页（共 $pages 页）")
                    .setView(box)
                    .setPositiveButton("跳转", null)
                    .setNegativeButton("取消", null)
                    .create()
                // setPositiveButton(null) + 手动接管：默认实现会无条件关框，
                // 输入非法时我们想让框留着。
                dialog.setOnShowListener {
                    dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        val n = input.text.toString().trim().toIntOrNull()
                        if (n == null || n < 1 || n > pages) {
                            input.error = "请输入 1 ~ $pages"
                            return@setOnClickListener
                        }
                        dialog.dismiss()
                        onJump(n - 1)
                    }
                }
                input.setOnEditorActionListener { _, action, _ ->
                    if (action == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick()
                        true
                    } else {
                        false
                    }
                }
                dialog.show()
            }.onFailure { MenuKit.toast(ctx, "弹窗失败：" + it.javaClass.simpleName) }
        }
    }
}
