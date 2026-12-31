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
 * 「美化」页的子页（2026-11-09 / 11-10）。
 *
 * ```
 * 导入主题     → PAGE_THEME_IMPORT   粘贴框 + 确定 / 选文件
 * 本地装扮库   → PAGE_SKIN_LIB       搜索 + 刷新按钮 + 分页 + 点条目进详情
 * 装扮详情     → PAGE_SKIN_DETAIL_PREFIX+id   全部部件，逐项应用/保存
 * ```
 */
internal object BeautySubMenus {






    // 2026-12-31 审核修复（P2-2）：收藏集卡面子系统整体搬到 BeautyDcard.kt，下面为入边名字的薄委托。
    private const val PAGE_SIZE = BeautyDcard.PAGE_SIZE

    private fun refresh() = BeautyDcard.refresh()

    private fun previewMedia(ctx: Context, title: String, stillUrl: String, motionUrl: String) =
        BeautyDcard.previewMedia(ctx, title, stillUrl, motionUrl)

    private fun resolveHostActivity(ctx: Context?): android.app.Activity? = BeautyDcard.resolveHostActivity(ctx)

    private fun purgeSkinQueryOnce() = BeautyDcard.purgeSkinQueryOnce()

    private fun pagerRow(ctx: Context, key: String, page: Int, pages: Int, onJump: (Int) -> Unit): UiNode =
        BeautyDcard.pagerRow(ctx, key, page, pages, onJump)

    private fun saveOne(ctx: Context, name: String, urls: List<String>) = BeautyDcard.saveOne(ctx, name, urls)

    fun digitalCardHome(ctx: Context): List<UiNode> = BeautyDcard.digitalCardHome(ctx)

    fun digitalCardAct(ctx: Context, actId: Long, lotteryId: Long): List<UiNode> =
        BeautyDcard.digitalCardAct(ctx, actId, lotteryId)


    private fun fetchBytes(url: String, timeoutMs: Int = 10_000, maxBytes: Long = BeautySplash.MAX_IMAGE_BYTES): ByteArray? =
        BeautySplash.fetchBytes(url, timeoutMs, maxBytes)

    private fun fileNameOf(url: String): String = BeautySplash.fileNameOf(url)

    private fun splashEntries(): List<BeautySplash.SplashEntry> = BeautySplash.splashEntries()

    private fun saveSplashEntries(list: List<BeautySplash.SplashEntry>) = BeautySplash.saveSplashEntries(list)

    fun splashHome(ctx: Context, cl: ClassLoader): List<UiNode> = BeautySplash.splashHome(ctx, cl)


    // 2026-12-31 审核修复（P2-2）：单品装扮首页子系统整体搬到 BeautyItemHome.kt，下面为入边名字的薄委托 / 别名。
    private val CAT_LABEL: Map<String, String> = BeautyItemHome.CAT_LABEL
    fun itemHome(ctx: Context, cat: String): List<UiNode> = BeautyItemHome.itemHome(ctx, cat)


    // 2026-12-31 审核修复（P2-2）：皮肤详情子系统整体搬到 BeautySkinDetail.kt，下面为入边名字的薄委托 / 别名。
    private val APPLY_CATS: Set<String> = BeautySkinDetail.APPLY_CATS
    private val SAVE_CATS: Set<String> = BeautySkinDetail.SAVE_CATS
    private fun badIdSet(): MutableSet<Long> = BeautySkinDetail.badIdSet()

    private fun categoryEntries(
        ctx: Context, id: Long, cat: String, arr: org.json.JSONArray, detailName: String,
    ): List<BeautySkinDetail.Entry> = BeautySkinDetail.categoryEntries(ctx, id, cat, arr, detailName)

    private fun readDetail(ctx: Context, id: Long): String = BeautySkinDetail.readDetail(ctx, id)

    fun skinDetail(ctx: Context, cl: ClassLoader, id: Long): List<UiNode> =
        BeautySkinDetail.skinDetail(ctx, cl, id)


    fun skinHome(ctx: Context, cl: ClassLoader): List<UiNode> = BeautySkinHome.skinHome(ctx, cl)


    /** 子页重绘钩子（异步任务完成后刷新）。 */
    @Volatile var hook: (() -> Unit)? = null

    /**
     * 「我的主题」子页（2026-11-10）：按项目分入口。
     *
     * 每个项目一行，右侧是该项目自己的总开关（暂时放在子页里，见 todo）。
     */
    fun myTheme(ctx: Context, cl: ClassLoader): List<UiNode> = listOf(
        //   这一行原本在摘要位显示当前主题名（`皮肤 xxx` / `未应用`），一并去掉。
        //   当前生效的是哪套，进「皮肤」子页看圆点就够了。
        UiNode.Nav("主题皮肤", "beauty:my:skin", "", MenuKit.PAGE_SKIN_HOME),
        UiNode.Nav("启动图", "beauty:my:splash", "", MenuKit.PAGE_SPLASH_HOME),
        UiNode.Nav("头像挂件", "beauty:my:pendant", "", MenuKit.PAGE_ITEM_PREFIX + "pendant"),
        UiNode.Nav("空间头图", "beauty:my:space_bg", "", MenuKit.PAGE_ITEM_PREFIX + "space_bg"),
        //   9.21 私信是纯 Compose，dex 里 `IMInputView$k#a(List,boolean,boolean)`
        //   **只有接口自身、零实现类**（DexKit 全 dex 扫描实证），
        //   任何"点表情直接发出去"的实现路径都不存在 ⇒ 整个入口下线。
        //   要恢复：取消本行注释，并恢复 Module.kt 里对应的 install。
        // UiNode.Nav("表情", "beauty:my:emoji", "", MenuKit.PAGE_ITEM_PREFIX + "emoji"),
        //   动态卡片不再提供应用入口；本地装扮库仍可按「动态卡片」筛选，
        //   装扮详情仍可把卡面保存到相册。
        // UiNode.Nav("动态卡片", "beauty:my:card", "", MenuKit.PAGE_ITEM_PREFIX + "card"),
        //   四项都不再提供应用入口；本地装扮库仍可按这四项筛选，装扮详情保留「保存」。
        // UiNode.Nav("评论背景", "beauty:my:comment_bg", "", MenuKit.PAGE_ITEM_PREFIX + "comment_bg"),
        // UiNode.Nav("点赞效果", "beauty:my:thumbup", "", MenuKit.PAGE_ITEM_PREFIX + "thumbup"),
        // UiNode.Nav("加载动画", "beauty:my:loading", "", MenuKit.PAGE_ITEM_PREFIX + "loading"),
        // UiNode.Nav("进度条", "beauty:my:play_icon", "", MenuKit.PAGE_ITEM_PREFIX + "play_icon"),
    )

    /** 本地表情页一次最多渲染多少行。 */
    private const val MAX_ROWS = 60

    private fun splashList(): List<String> = splashEntries().map { it.url }

    private fun saveSplashList(list: List<String>) {
        val old = splashEntries().associateBy { it.url }
        saveSplashEntries(list.map { old[it] ?: BeautySplash.SplashEntry(it, fileNameOf(it), "") })
    }

    /** 粘贴框内容存在这个键里（确定按钮读它）。 */
    const val K_IMPORT_TEXT = "roam.import_text"

    fun importTheme(ctx: Context, cl: ClassLoader): List<UiNode> = listOf(
        // ⇒ 换成可拖动高度的多行输入框，粘贴长 JSON 时能自己把框拉大。
        UiNode.TextArea(
            title = "主题 JSON",
            key = K_IMPORT_TEXT,
            summary = "拖动右下角可调整高度",
            hint = ThemeImportPolicy.HINT,
            enabledKey = null,
            lines = 6,
            minLines = 3,
            maxLines = 20,
            read = { Prefs.string(K_IMPORT_TEXT) },
            write = { Prefs.putLocal(K_IMPORT_TEXT, it) },
        ),
        // 2026-11-10 把「操作」两个字去掉
        UiNode.Buttons(
            title = "",
            key = "beauty:import_actions",
            summary = "",
            noDividerTop = true,
            items = listOf(
                UiNode.Buttons.Item(label = ThemeImportPolicy.BUTTON_OK) {
                    val r = ThemeImportPolicy.apply(Prefs.string(K_IMPORT_TEXT))
                    Logger.i("entry", "import theme -> " + r.length)
                    MenuKit.toast(ctx, r)
                    refresh()
                },
                UiNode.Buttons.Item(label = "选文件") {
                    ThemeRepoAction.promptImportFile(ctx) { msg ->
                        MenuKit.toast(ctx, msg)
                        refresh()
                    }
                },
                // 2026-12-25：纯本地路径 —— 选一份装扮 zip，解压即用，不联网。
                UiNode.Buttons.Item(label = "导入 zip") {
                    ThemeRepoAction.promptImportZip(ctx) { msg ->
                        MenuKit.toast(ctx, msg)
                        refresh()
                    }
                },
            ),
        ),
        UiNode.Note("导入后到「本地装扮」里切换"),
    )

    // ---- 本地装扮库 -------------------------------------------------------

    /** 搜索框节点 key（内存搜索词专用，见 [skinQuery]）。 */
    private const val K_SKINLIB_QUERY_MEM = "beauty:skinlib_query_mem"

    /** 当前页码（0 起）—— 放内存里，避免被配置白名单/类型问题卡住。 */
    @Volatile private var skinPage = 0

    /**
     * 搜索词**只放内存**（2026-11-11
     * 「看了只有两页是搜索框有文字，这个应该自动清除啊」）。
     *
     * 早先存在 `roam.skinlib_query` 里，于是上次搜过的词会一直留着 ——
     * 下次进「本地装扮库」只看到几条，看起来像"库只剩两页了"。
     * 现在改进程内变量：重启宿主 / 重开菜单就是全量列表。
     */
    @Volatile private var skinQuery: String = ""

    /** 本地装扮库的完整 id 列表（排序后），供「索引本页」按页取用。 */
    private fun skinLibIds(ctx: Context): List<Long> {
        val all = LinkedHashMap<Long, String>()
        for (e in SkinLibraryStore.all(ctx)) all[e.id] = e.name
        if (all.isEmpty()) {
            for (item in SkinIndex.all(ctx)) all[item.id] = item.name
            for (e in SkinMall.cached()) if (!all.containsKey(e.id)) all[e.id] = e.name
        }
        val sortVal = com.bilipnp.app.feature.roam.CatalogSort.valueOf(
            Prefs.int(Prefs.K_SKINLIB_SORT, 0),
        )
        return com.bilipnp.app.feature.roam.CatalogSort
            .sort(all.entries.toList(), sortVal, { it.key }, { it.value })
            .map { it.key }
            .filter { it !in badIdSet() }
    }

    /** 弹一个单选列表对话框（下拉替代品）。 */
    private fun chooseDialog(ctx: Context, title: String, labels: Array<String>, onPick: (Int) -> Unit) {
        val act = resolveHostActivity(ctx)
        if (act == null) {
            MenuKit.toast(ctx, "当前界面不可用，重进设置页再试")
            return
        }
        act.runOnUiThread {
            runCatching {
                android.app.AlertDialog.Builder(act)
                    .setTitle(title)
                    .setItems(labels) { _, which -> onPick(which) }
                    .show()
            }.onFailure { MenuKit.toast(ctx, "弹窗失败：" + it.javaClass.simpleName) }
        }
    }

    /** 是否正在全量索引（避免重复启动）。 */
    @Volatile
    private var indexingAll = false

    /** 后台把**整个目录**的套装逐个抓详情、写入部件索引（可反复调用，已索引的会跳过）。 */
    private fun startIndexAll(ctx: Context) {
        if (indexingAll) return
        indexingAll = true
        Bg.io {
            val ids = skinLibIds(ctx)
            var n = 0
            var done = 0
            for (id in ids) {
                if (PartIndex.partsOf(ctx, id).isNotBlank()) { done++; continue }
                val d = com.bilipnp.app.feature.roam.GarbCrawler.fetchDetail(id) ?: continue
                PartIndex.record(ctx, id, d.toString())
                n++; done++
                if (n % 20 == 0) {
                    Logger.i("entry", "part_index: progress $done/${ids.size}")
                    runCatching { Thread.sleep(60) }
                    runCatching { refresh() }
                }
            }
            indexingAll = false
            Logger.i("entry", "part_index: all done new=$n total=${ids.size}")
            runCatching { refresh() }
            MenuKit.toast(ctx, "部件索引完成：新增 $n 套，共 ${ids.size} 套")
        }
    }

    fun skinLib(ctx: Context, cl: ClassLoader): List<UiNode> {
        purgeSkinQueryOnce()
        val q = skinQuery.trim()
        val nodes = ArrayList<UiNode>()
        val partIdx = Prefs.int("roam.skinlib.part", 0).coerceIn(0, PartIndex.PARTS.size)
        val partKey = if (partIdx == 0) "" else PartIndex.PARTS[partIdx - 1].second
        val partLabel = if (partIdx == 0) "全部" else PartIndex.PARTS[partIdx - 1].first
        // 搜索框 + 紧挨着的「搜索」按钮（2026-11-24）
        nodes.add(
            UiNode.SearchBox(
                title = "",
                key = K_SKINLIB_QUERY_MEM,
                hint = "输入装扮名关键词，留空列出全部",
                read = { skinQuery },
                write = { skinQuery = it },
                onSearch = {
                    skinPage = 0
                    refresh()
                },
            ),
        )
                // 刷新目录 / 排序 / 筛选：并排一行（按钮布局不动，只换下拉面板）
        nodes.add(
            UiNode.MenuButtons(
                title = "",
                key = "beauty:skinlib_menu",
                items = listOf(
                    UiNode.MenuButtons.Item(
                        label = "拉取数据",
                        current = "",
                        options = emptyList(),
                        onPick = { SyncPanel.confirmAndStart(ctx, "skin") },
                    ),
                    UiNode.MenuButtons.Item(
                        label = "排序",
                        onlyValue = true,
                        current = Prefs.int(Prefs.K_SKINLIB_SORT, 0).toString(),
                        options = com.bilipnp.app.feature.roam.CatalogSort.LABELS
                            .mapIndexed { i, s -> i.toString() to s },
                        onPick = { v ->
                            Prefs.putLocal(Prefs.K_SKINLIB_SORT, v.toIntOrNull() ?: 0)
                            skinPage = 0
                            refresh()
                        },
                    ),
                    UiNode.MenuButtons.Item(
                        label = "筛选",
                        onlyValue = true,
                        current = Prefs.int("roam.skinlib.part", 0).toString(),
                        options = (listOf("全部") + PartIndex.PARTS.map { it.first })
                            .mapIndexed { i, s -> i.toString() to s },
                        onPick = { v ->
                            val idx = v.toIntOrNull() ?: 0
                            Prefs.putLocal("roam.skinlib.part", idx)
                            skinPage = 0
                            refresh()
                            if (idx > 0) startIndexAll(ctx)
                        },
                    ),
                ),
            ),
        )
                SyncPanel.maybePromptRestore(ctx, "skin")
        val libAll = SkinLibraryStore.all(ctx)
        val lastAt = SkinLibraryStore.lastSyncAt(ctx)
        val lastText = if (lastAt <= 0L) "从未拉取" else {
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                .format(java.util.Date(lastAt))
        }
        val verified = libAll.count { it.verifiedAt > 0L }
        val syncSnap = SyncEngine.snapshot()
        nodes.add(
            UiNode.Note(
                // 排序/筛选现在直接写在按钮上，这行再重复一遍是噪音；只留数量与搜索词。
                "本地 " + libAll.size + " 套 · 已核验 " + verified + " · 上次更新 " + lastText +
                    (if (syncSnap.active && syncSnap.kind == "skin") " · 拉取中 " + syncSnap.percent + "%" else "") +
                    (if (q.isEmpty()) "" else " · 搜索「$q」") +
                    (if (partKey.isEmpty()) "" else " · 已索引 " + PartIndex.indexedCount(ctx) + " 套" +
                        (if (indexingAll) "（索引中…）" else "")),
                inCard = true,
            ),
        )

        val all = LinkedHashMap<Long, String>()
        for (e in libAll) all[e.id] = e.name
        if (all.isEmpty()) {
            // 新库还没建好（迁移中）时不让页面空白：退回旧双源
            for (item in SkinIndex.all(ctx)) all[item.id] = item.name
            for (e in SkinMall.cached()) if (!all.containsKey(e.id)) all[e.id] = e.name
        }
        val sortVal = com.bilipnp.app.feature.roam.CatalogSort.valueOf(
            Prefs.int(Prefs.K_SKINLIB_SORT, 0),
        )
        val sorted = com.bilipnp.app.feature.roam.CatalogSort.sort(
            all.entries.toList(), sortVal, { it.key }, { it.value },
        )
        val bad = badIdSet()
        val pairs = sorted.map { it.key to it.value }.filter { it.first !in bad }
        val filtered = pairs.filter { (id, name) ->
            (q.isEmpty() || name.contains(q, true)) &&
                (partKey.isEmpty() || PartIndex.has(ctx, id, partKey))
        }
        val pages = ((filtered.size + PAGE_SIZE - 1) / PAGE_SIZE).coerceAtLeast(1)
        var page = skinPage
        if (page !in 0 until pages) page = 0

        nodes.add(
            pagerRow(
                ctx = ctx,
                key = "beauty:skinlib_pager",
                page = page,
                pages = pages,
                onJump = { target ->
                    skinPage = target
                    MenuKit.toast(ctx, "第 " + (target + 1) + " 页")
                    refresh()
                },
            ),
        )
        nodes.add(UiNode.Pinned())
        
        val slice = filtered.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        if (slice.isEmpty()) {
            nodes.add(UiNode.Note("没有匹配的装扮", inCard = true))
        } else {
            for ((id, name) in slice) {
            // 2026-11-10 点条目不再直接应用，进详情子页
                nodes.add(
                    UiNode.Nav(
                        title = name,
                        key = "beauty:skin:$id",
                        summary = "#$id",
                        pageId = MenuKit.PAGE_SKIN_DETAIL_PREFIX + id,
                    ),
                )
            }
        }
        return nodes
    }

    // ---- 装扮详情 ---------------------------------------------------------

    /**
     * 某个部件分类的条目页（2026-11-10）：**缩略图 + 应用 + 保存**。
     *
     * 条目拆分规则见 [categoryEntries]：空间背景按「横+竖一组」算一条，
     * 其它分类一个 item 一条，缩略图按分类的优先键挑（不再乱抓粉丝牌图）。
     */
    fun skinCat(ctx: Context, cl: ClassLoader, id: Long, cat: String): List<UiNode> {
        if (id <= 0L) return listOf(UiNode.Note("装扮 id 无效"))
        val cached = readDetail(ctx, id)
        if (cached.isBlank()) {
            // ★ 这里**不再**自己开线程重抓：分类页是详情页的子页，
            //   重抓应该由详情页统一负责，否则两个页面各抓一份、各自 refresh，
            //   用户看到的就是「一直跳」。只提示回上一页。
            return listOf(
                UiNode.Note("详情还没加载出来，回上一页等它加载完再进"),
            )
        }
        val detail = runCatching { org.json.JSONObject(cached) }.getOrNull()
            ?: return listOf(UiNode.Note("详情解析失败"))
        // 2026-11-10：单品装扮没有 suit_items，用 GarbDetailPolicy 包成同形结构，
        // 这样分类页/应用/保存的逻辑完全复用。
        val policy = com.bilipnp.app.feature.roam.GarbDetailPolicy
        val suit = policy.suitItemsOf(detail)?.takeIf { it.length() > 0 }
            ?: policy.singleAsSuit(detail)
            ?: return listOf(UiNode.Note(policy.reason(detail)))
        val arr = suit.optJSONArray(cat) ?: return listOf(UiNode.Note("这一套没有该部件"))
        val label = CAT_LABEL[cat] ?: cat
        val canApply = cat in APPLY_CATS
        val canSave = cat in SAVE_CATS
        val detailName = policy.nameOf(detail).ifBlank { "#$id" }

        val nodes = ArrayList<UiNode>()
        for (entry in categoryEntries(ctx, id, cat, arr, detailName)) {
            nodes.add(
                thumbRow(
                    ctx, entry.title, entry.thumb,
                    canApply, canSave,
                    onApply = entry.onApply,
                    onSave = {
                        saveOne(ctx, detailName + "_" + label + "_" + entry.title, entry.saveUrls)
                        // 2026-11-11：表情包**顺手存进本地表情库**。
                        // 宿主表情面板发了不出去（服务端按「是否购买」校验），
                        // 但存成图片后可以用宿主自带的发图按钮直接发。
                        //   保存**只管下载**，不进本地表情库、不算「已应用」。
                        //   （表情入库 / 上表情面板的唯一入口是「应用」。）
                    },
                    previewable = cat == "space_bg" || cat == "skin",
                    motion = entry.motion,
                    tag = if (cat == "skin") (if (entry.dynamic) "动态主题" else "静态主题") else "",
                ),
            )
        }
        if (nodes.isEmpty()) nodes.add(UiNode.Note("这一套没有该部件"))
        return nodes
    }

    // ---- 主题皮肤：动态 / 静态判定（2026-12-24） ---------------------------------

    /** 缩略图行（2026-11-10）：有图给缩略图，没图也保留一行文字 + 按钮。
     *  2026-12-24：[previewable] = true 时点缩略图看大图（走 [previewMedia]，与启动图/空间头图页同一套，
     *  含加载动画）；[motion] 非空则预览动图。装扮详情的「空间背景」与「主题皮肤」开这个开关；
     *  [tag] 为附加摘要标签（主题皮肤用「动态主题 / 静态主题」）。 */
    private fun thumbRow(
        ctx: Context,
        title: String,
        url: String,
        canApply: Boolean,
        canSave: Boolean,
        onApply: () -> Unit,
        onSave: () -> Unit,
        previewable: Boolean = false,
        motion: String = "",
        tag: String = "",
    ): UiNode {
        val items = ArrayList<UiNode.Buttons.Item>()
        if (canApply) items.add(UiNode.Buttons.Item(label = "应用") { onApply() })
        if (canSave) items.add(UiNode.Buttons.Item(label = "保存") { onSave() })
        val tags = ArrayList<String>()
        if (canApply) tags.add("可应用")
        if (canSave) tags.add("可保存")
        if (tag.isNotBlank()) tags.add(tag)
        val canPreview = previewable && (url.isNotBlank() || motion.isNotBlank())
        return UiNode.Thumb(
            title = title,
            key = "beauty:cat_thumb:" + title,
            summary = tags.joinToString("/"),
            url = url,
            preview = if (canPreview) ({ previewMedia(ctx, title, url.ifBlank { motion }, motion) }) else null,
            items = items,
        )
    }
}
