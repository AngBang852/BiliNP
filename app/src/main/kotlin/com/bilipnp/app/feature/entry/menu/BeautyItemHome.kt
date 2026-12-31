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
 * 「美化 → 单品装扮首页」子系统（2026-12-31 审核修复 P2-2：从 BeautySubMenus.kt 整体搬出，
 * 21 个成员 / 约 690 行）。
 *
 * 内容：itemHome 页面、applySavedItem、ensureLocalThumb、pickLocalAsSpaceBg（本地图选空间背景）、
 * resolveHostActivity / toWebUrl / sameLocalSrc、hasMotionRecord / motionFileExists、migrateOnce、
 * REQ_SPACE_LOCAL，以及从 BeautySkinDetail / BeautySkinHome 转发的 refresh / fetchBytes /
 * applySpaceBgNow / previewMedia / confirmDelete / CAT_LABEL / MAX_IMAGE_BYTES 别名。
 * 原 BeautySubMenus 保留入边名字的薄委托 / 别名（见其文件头）。
 */
internal object BeautyItemHome {

    internal val CAT_LABEL: Map<String, String> = BeautySkinDetail.CAT_LABEL

    internal const val MAX_IMAGE_BYTES = BeautySkinDetail.MAX_IMAGE_BYTES

    internal fun refresh() = BeautySkinDetail.refresh()


    internal fun fetchBytes(url: String, timeoutMs: Int = 10_000, maxBytes: Long = MAX_IMAGE_BYTES): ByteArray? =
        BeautySkinDetail.fetchBytes(url, timeoutMs, maxBytes)


    internal fun applySpaceBgNow(ctx: Context, url: String, name: String = "", anim: String = ""): String =
        BeautySkinDetail.applySpaceBgNow(ctx, url, name, anim)


    private fun canonCat(cat: String): String = BeautySkinDetail.canonCat(cat)


    private fun catList(cat: String): List<org.json.JSONObject> = BeautySkinDetail.catList(cat)


    private fun saveCatList(cat: String, list: List<org.json.JSONObject>) =
        BeautySkinDetail.saveCatList(cat, list)


    internal fun previewMedia(ctx: Context, title: String, stillUrl: String, motionUrl: String) =
        BeautySkinHome.previewMedia(ctx, title, stillUrl, motionUrl)


    internal fun confirmDelete(ctx: Context, what: String, onDone: (Boolean) -> Unit) =
        BeautySkinHome.confirmDelete(ctx, what, onDone)


    /** 迁移只允许一个线程执行（2026-11-16 并发覆盖事故）。 */
    private val migrateOnce = java.util.concurrent.atomic.AtomicBoolean(false)


        /** 单个美化项的子页（皮肤/启动图有专门页，其余走这里）。 */
    fun itemHome(ctx: Context, cat: String): List<UiNode> {
        // ★ 2026-12-11：动态卡片应用功能已整体下线，menu 入口也已删除。
        //   这里留一道兜底，防止旧的页面路由再把卡片页拉起来。
        if (cat == "card") {
            return listOf(
                UiNode.Note(
                    "动态卡片应用功能已下线；可在「装扮索引」按动态卡片筛选，" +
                        "或在装扮详情里把卡面保存到相册。",
                ),
            )
        }
        //   四项应用功能下线，只保留「本地装扮库筛选 + 装扮详情保存」。
        if (cat == "comment_bg" || cat == "card_bg" || cat == "thumbup" ||
            cat == "loading" || cat == "play_icon"
        ) {
            return listOf(
                UiNode.Note(
                    (CAT_LABEL[cat] ?: cat) + "应用功能已下线；" +
                        "可在「装扮索引」按该部件筛选，或在装扮详情里保存到相册。",
                ),
            )
        }
        // ★ 20:37 一次性迁移：历史上 `card` / `comment_bg` 归并，用户的记录全在 `roam.list.card`。
        // ★ 21:20 一次性迁移（v3 强制重跑）：历史上三者归并，用户记录全在 `roam.list.card`。
        //   注意：这里每一步都单独 runCatching 并打日志 —— 之前整块被一个大 runCatching 包住，
        //   一旦 Prefs 还没就绪就抛异常，整个迁移被静默吞掉（日志里连 migrate 都没有）。
        val migDone = runCatching { Prefs.bool("roam.migrated.card_split.v6") }.getOrDefault(false)
        com.bilipnp.app.core.util.Logger.i(
            "entry", "migrate probe: done=" + migDone + " cat=" + cat,
        )
        // ★★★ 21:50 **列表 2→1→0 的真因：三个线程并发进 itemHome**
        //   （日志里 pid 相同、tid 26021/26024/26025），它们同时读到 done=false，
        //   于是**三个线程都跑迁移**：各自 catList→saveCatList，互相覆盖，
        //   最后落盘的是某个线程读到的中间态（0 条）。
        //   这里用 compareAndSet 保证只有一个线程真正执行迁移。
        if (!migDone && migrateOnce.compareAndSet(false, true)) {
            val oldList = runCatching { catList("card") }.getOrDefault(emptyList())
            val cbList = runCatching { catList("comment_bg") }.getOrDefault(emptyList())
            com.bilipnp.app.core.util.Logger.i(
                "entry",
                "migrate check: card=" + oldList.size + " comment_bg=" + cbList.size +
                    " rawCard.len=" + Prefs.string("roam.list.card").length,
            )
            if (oldList.isNotEmpty() && cbList.isEmpty()) {
                runCatching { saveCatList("comment_bg", oldList) }
                    .onSuccess {
                        com.bilipnp.app.core.util.Logger.i(
                            "entry", "migrated card -> comment_bg: " + oldList.size,
                        )
                    }
                    .onFailure {
                        com.bilipnp.app.core.util.Logger.w(
                            "entry", "migrate save failed " + it.javaClass.simpleName,
                        )
                    }
            }
            runCatching { Prefs.putLocal("roam.migrated.card_split.v6", true) }
        }
        Logger.d("ui", "itemHome cat=" + cat)
        val label = CAT_LABEL[cat] ?: cat
        val nodes = ArrayList<UiNode>()
        // 2026-11-10：一行式开关行在 WebUI 上还没跑通，开关先放子页第一行
        // ★ 2026-11-13：挂件有两个开关键（页面写 `roam.on.pendant`、功能读
        //   `roam.pendant_on`），以前各写各的 → 开关是假的。这里统一读写功能真正认的键；
        //   `key` 仍用页面寻址键（WebUI 靠它找节点调 read/write）。
        // **根因**：
        //   这一行对 `space_bg` 写的是通用键 `roam.on.space_bg`，而功能读的是
        //   `roam.space_bg_local_on`，两键互不相干 ⇒ 关开关不生效。
        //   现在 `space_bg` 的开关**同时写两个键**（页面键 + 功能键），
        //   保证关掉即停、打开即用。
        val onKey = when (cat) {
            "pendant" -> PendantFeature.K_PENDANT_ON
            "space_bg" -> com.bilipnp.app.feature.roam.SpaceCoverOverride.K_ON
            else -> "roam.on." + cat
        }
        nodes.add(
            UiNode.Switch(
                title = "启用" + label,
                key = "roam.on." + cat,
                summary = "",
                read = {
                    Prefs.bool(onKey)
                },
                write = {
                    Prefs.putLocal(onKey, it)
                    // 页面键与功能键同步：关掉就是真停，不会被人读错
                    Prefs.putLocal("roam.on." + cat, it)
                    // space_bg 专用键
                    if (cat == "space_bg") {
                        Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_PAGE_ON, it)
                    }
                },
            ),
        )
        val current = when (cat) {
            "pendant" -> Prefs.string(PendantFeature.K_PENDANT_URL)
            "space_bg" -> Prefs.string("roam.space_bg_thumb")
                .ifBlank { Prefs.string("roam.space_bg_url") }
            "emoji" -> Prefs.string("roam.emoji_pack_url")
            else -> ""
        }
        // ★★★ 2026-11-17 02:30 **「没有当前应用显示的（预览图）名称」根因**：
        //   原来用 `current`（已经是 data URL）去和列表里的 url 比 —— 列表存的是**官方 http 地址**，
        //   两者永远不相等 ⇒ curEntry 恒为 null ⇒ 名称/来源都拼不出来，只剩"已开启"。
        //   改成用该分类自己记录的 **src（官方地址）** 匹配；再退一步取列表最新一条。
        val curList = catList(canonCat(cat))
        val curSrc = Prefs.string("roam.local." + canonCat(cat) + ".src")
        val curEntry = curList.firstOrNull { sameLocalSrc(it.optString("url"), curSrc) }
            ?: curList.firstOrNull()
        //   表情页只保留「启用表情」开关 + 本地表情包列表，不再显示「当前表情」缩略图。
        if (cat != "emoji") {
            if (current.isNotBlank() || curEntry != null) {
            // ★ 2026-11-22：状态必须读功能真正认的键（`roam.local.<cat>.on`）。
            //   原来读 `roam.on.<cat>`，而开关写的是 local 键 ⇒ 永远显示「开关未开」。
            val onNow = Prefs.bool("roam.on." + cat)
            val sub = buildString {
                curEntry?.optString("name")?.takeIf { it.isNotBlank() }?.let { append(it) }
                curEntry?.optString("source")?.takeIf { it.isNotBlank() }?.let {
                    if (isNotEmpty()) append(" · ")
                    append(it)
                }
                if (isNotEmpty()) append(" · ")
                append(if (onNow) "已开启" else "开关未开")
                if (isEmpty()) append("未设置")
            }
            nodes.add(
                UiNode.Thumb(
                    title = "当前" + label,
                    key = "beauty:item_current:" + cat,
                    wide = false,
                    summary = sub,
                    // 旧记录可能是协议相对的 `//host/…`，WebUI 的 <img> 解析不了，统一补全。
                    // 本地装扮的 current 已经是按分类生成好的 data URL，不能再进
                    // ensureLocalThumb（那一步会把它再裁成 160×90，宽图就变形了）。
                    url = if (current.startsWith("data:")) current
                    else ensureLocalThumb(ctx, com.bilipnp.app.feature.roam.GarbImageKeys.normalize(current)),
                    //   空间头图的当前项接 previewMedia：静图看大图、动图（本地 mp4）循环播放。
                    preview = if (cat == "space_bg") {
                        val motion = com.bilipnp.app.feature.roam.SpaceCoverOverride.localMotionFile()
                        val fn: () -> Unit = {
                            previewMedia(
                                ctx,
                                "当前" + label,
                                current,
                                motion?.let { "file://" + it.absolutePath }.orEmpty(),
                            )
                        }
                        fn
                    } else null,
                    items = emptyList(),
                ),
            )
        } else {
            nodes.add(UiNode.Note("当前" + label + "：未设置"))
        }
        }
        //   「头图下拉全屏」开关已删除，SpaceCoverImageHook 里的下拉/全屏代码也一并移除。
        //   只保留「装扮名称编号」两项。
        if (cat == "space_bg") {
            val hook = com.bilipnp.app.feature.roam.SpaceCoverImageHook
            nodes.add(
                UiNode.Switch(
                    title = "关闭装扮名称编号",
                    key = "beauty:space_name_off",
                    summary = "应用粉丝装扮后，隐藏头图上的「装扮名 + NO.编号」",
                    read = { Prefs.bool(hook.K_NAME_OFF) },
                    write = {
                        Prefs.putLocal(hook.K_NAME_OFF, it)
                        if (it) Prefs.putLocal(hook.K_NAME_CUSTOM, false)
                    },
                ),
            )
            nodes.add(
                UiNode.Switch(
                    title = "增加装扮名称编号",
                    key = "beauty:space_name_custom",
                    summary = "给普通头图加上自定义的装扮名与编号（与上一项互斥）",
                    read = { Prefs.bool(hook.K_NAME_CUSTOM) },
                    write = {
                        Prefs.putLocal(hook.K_NAME_CUSTOM, it)
                        if (it) Prefs.putLocal(hook.K_NAME_OFF, false)
                    },
                ),
            )
            nodes.add(
                UiNode.Buttons(
                    title = "",
                    key = "beauty:space_local_pick",
                    summary = "",
                    items = listOf(
                        UiNode.Buttons.Item(label = "选本地图片") {
                            pickLocalAsSpaceBg(ctx)
                        },
                    ),
                ),
            )
            nodes.add(
                UiNode.Text(
                    title = "装扮名称",
                    key = "beauty:space_name",
                    summary = "显示在头图上的名称（留空则用当前头图来源名）",
                    hint = catList("space_bg").firstOrNull()?.optString("name")
                        ?.takeIf { it.isNotBlank() } ?: "装扮名称",
                    enabledKey = null,
                    lines = 1,
                    read = { Prefs.string(hook.K_NAME) },
                    write = { Prefs.putLocal(hook.K_NAME, it) },
                ),
            )
            nodes.add(
                UiNode.Text(
                    title = "装扮编号",
                    key = "beauty:space_number",
                    summary = "显示在头图上的编号",
                    hint = "NO.101139",
                    enabledKey = null,
                    lines = 1,
                    read = { Prefs.string(hook.K_NUMBER) },
                    write = { Prefs.putLocal(hook.K_NUMBER, it) },
                ),
            )
        }
        val saved = catList(canonCat(cat))
        com.bilipnp.app.core.util.Logger.i(
            "entry",
            "itemHome cat=" + cat + " canon=" + canonCat(cat) +
                " list=" + catList(canonCat(cat)).size,
        )
        if (saved.isEmpty()) {
            nodes.add(UiNode.Note("本地还没有保存的" + label))
        } else {
            nodes.add(UiNode.Note("本地" + label + "（" + saved.size + "）"))
            for ((i, entry) in saved.withIndex()) {
                val url = entry.optString("url")
                val name = entry.optString("name").ifBlank { label + " " + (i + 1) }
                val source = entry.optString("source")
                // 2026-11-12：「列表名称和来源」⇒ 副标题显示来源
                nodes.add(
                    UiNode.Thumb(
                        title = name,
                        key = "beauty:item:" + cat + ":" + i,
                        wide = false,
                        summary = source,
                        // 本地图片记录的 url 是 file://（页面加载不了），有 thumb 就优先用它
                        // ★★ 04:12
                        //   我上一版把所有列表项都指向了「当前生效」那张缩略图（viewUrl），
                        //   于是每一行都是同一张。列表项必须用**它自己记录里的 url**。
                        // ★★★ 07:02 诊断实锤：列表项 url 只有 105/79 字符 = `file://…` 路径，
                        //   而 WebView 里 `allowFileAccess=false` ⇒ **永远加载不出来**。
                        //   这就是"缩略图太小/空白"的最终答案（不是尺寸问题！）。
                        //   统一转成虚拟域名（WebUiHost 已能读 garb-local 目录）。
                        url = ensureLocalThumb(ctx, toWebUrl(
                            entry.optString("thumb").ifBlank {
                                com.bilipnp.app.feature.roam.GarbImageKeys
                                    .normalize(url)
                            },
                        )),
                        // ★ 2026-12-07：空间头图列表项也能点开看大图。
                        //   **用记录自己的源文件（`url`，file://…/src/xxx.img）**，
                        //   不要用 `thumb` —— 那是 256px 缩略图，放大就是糊的。
                        //   动图：只有文件真的在才播，否则退回静图（不播错的视频）。
                        preview = if (cat == "space_bg") {
                            val fn: () -> Unit = {
                                previewMedia(
                                    ctx,
                                    name,
                                    url,
                                    entry.optString("anim")
                                        .takeIf { motionFileExists(it) }.orEmpty(),
                                )
                            }
                            fn
                        } else null,
                        items = buildList {
                            // ★★ 2026-12-07 「空间头图是点应用后弹对话框选静图还是动图，
                            //   启动图页又是直接分开点。能不能统一？」
                            //   ⇒ 统一成**启动图页那套**：动图记录直接给两个按钮
                            //   「应用动图 / 应用静图」，不再弹对话框。
                            val recAnim = entry.optString("anim")
                            if (cat == "space_bg" && hasMotionRecord(recAnim)) {
                                add(
                                    UiNode.Buttons.Item(label = "应用动图") {
                                        if (!motionFileExists(recAnim)) {
                                            MenuKit.toast(
                                                ctx,
                                                "这条记录的动图文件已不在，请回收藏集重新应用一次",
                                            )
                                        } else {
                                            Bg.io {
                                                val msg = applySpaceBgNow(
                                                    ctx, url, name, recAnim,
                                                )
                                                MenuKit.toast(ctx, msg)
                                                refresh()
                                            }
                                        }
                                    },
                                )
                                add(
                                    UiNode.Buttons.Item(label = "应用静图") {
                                        Bg.io {
                                            val msg = applySpaceBgNow(ctx, url, name, "")
                                            MenuKit.toast(ctx, msg)
                                            refresh()
                                        }
                                    },
                                )
                            } else {
                                add(
                                    UiNode.Buttons.Item(label = "应用") {
                                        applySavedItem(ctx, cat, name, url, entry.optString("thumb"))
                                    },
                                )
                            }
                            add(
                                UiNode.Buttons.Item(label = "删除", danger = true) {
                                    confirmDelete(ctx, name) { _ ->
                                        // ★★ 2026-12-04 修（审核 P1-61）：原来用**渲染时捕获的下标 `i`**
                                        //   去 `list.removeAt(i)`。而 `rememberCat` / `applyLocalGarb`
                                        //   会 `add(0, …)` 置顶插入 —— 渲染之后只要应用过新条目，
                                        //   同一个下标就指向**另一条记录**，删掉的是别人的主题。
                                        //   改成按 url 精确匹配（重复 url 一并清掉更安全）。
                                        val list = catList(canonCat(cat)).toMutableList()
                                        val removed = list.removeAll { it.optString("url") == url }
                                        saveCatList(canonCat(cat), list)
                                        MenuKit.toast(ctx, if (removed) "已移除" else "这条已不在列表里")
                                        refresh()
                                    }
                                },
                            )
                        },
                    ),
                )
            }
        }
        Logger.d("ui", "itemHome nodes=" + nodes.size + " types=" + nodes.joinToString("|") { it.javaClass.simpleName })
        return nodes
    }


    /**
     * 应用「我的主题 → 某部件」里的一条本地记录（2026-11-11）。
     *
     *   表情包光写 `roam.emoji_pack_url` 宿主是不认的，必须同时把
     *   `suit_items.emoji_package` 写进当前主题（那一份才是宿主表情面板的数据源）。
     *   这里从本地表情库按包名/封面 URL 把整套表情还原成 `item_emoji_list` 再写。
     */
    private fun applySavedItem(ctx: Context, cat: String, name: String, url: String, thumb: String = "") {
        Bg.io {
            // ★ 2026-12-09 表情「应用」已整体下线（9.21 发不出去），这里直接拒绝。
            if (cat == "emoji" || cat == "emoji_package") {
                MenuKit.toast(ctx, "表情只支持保存到本地，不支持应用")
                return@io
            }
            // ★ 2026-12-11 动态卡片「应用」已整体下线，只保留装扮库筛选与保存到本地。
            if (cat == "card") {
                MenuKit.toast(ctx, "动态卡片只支持保存到本地，不支持应用")
                return@io
            }
            // ★ 2026-11-13：挂件的功能开关是 `roam.pendant_on`（PendantFeature 只认它），
            //   旧代码统一写 `roam.on.<cat>`，于是「应用」写完开关仍是关的 → 挂件不变。
            if (cat == "pendant") {
                // 旧记录可能存的是协议相对地址（`//i0.hdslb.com/…`），先归一化再写
                val target = com.bilipnp.app.feature.roam.GarbImageKeys.normalize(url)
                // `/bfs/face/…` = 所有套装共用的默认头像，是旧版本误当挂件图写进来的
                if (!target.startsWith("http") || target.contains("/bfs/face/")) {
                    MenuKit.toast(ctx, "这条是旧版记录的默认头像，请回装扮详情重新应用一次")
                    refresh()
                    return@io
                }
                Prefs.putLocal(PendantFeature.K_PENDANT_URL, target)
                Prefs.putLocal(PendantFeature.K_PENDANT_ON, true)
            } else if (cat == "space_bg") {
                // 空间头图必须落成本地文件（SpaceCoverOverride 只认本地文件）
                val rec = catList("space_bg").firstOrNull { it.optString("url") == url }
                // **根因**：
                //   旧记录的 `anim` 全指向共享的 `space_bg.motion.mp4`，应用任何一条
                //   都会把同一份视频写成"当前生效" ⇒ 头图永远是同一个。
                //   现在只认记录自己的 `src/<hash>.mp4`；文件不在就不带动图（静图应用）。
                val anim = rec?.optString("anim").orEmpty()
                    .takeIf { motionFileExists(it) }.orEmpty()
                MenuKit.toast(ctx, applySpaceBgNow(ctx, url, name, anim))
                refresh()
                return@io
            } else if (cat == "comment_bg" || cat == "card_bg" || cat == "thumbup" ||
                cat == "loading" || cat == "play_icon"
            ) {
                //   这四项只保留「本地装扮库筛选 + 装扮详情保存」，不再应用。
                MenuKit.toast(
                    ctx,
                    (CAT_LABEL[cat] ?: cat) + "只支持保存到本地，不支持应用",
                )
                return@io
            } else {
                Prefs.putLocal("roam." + cat + "_url", url)
                Prefs.putLocal("roam.on." + cat, true)
            }
            MenuKit.toast(ctx, "已应用「" + name + "」")
            refresh()
        }
    }


    /** 2026-11-13：空间头图页「选本地图片」——相册选图直接设为本地空间头图。 */
    private const val REQ_SPACE_LOCAL = com.bilipnp.app.ui.nativeui.LocalImagePicker.CODE_SPACE_BG


    private fun pickLocalAsSpaceBg(ctx: Context) {
        val act = resolveHostActivity(ctx)
        if (act == null) {
            MenuKit.toast(ctx, "当前界面不可用，重进设置页再试")
            return
        }
        val ok = com.bilipnp.app.ui.nativeui.LocalImagePicker.request(
            act,
            REQ_SPACE_LOCAL,
            onPicked = { picked ->
                if (picked == null) {
                    MenuKit.toast(ctx, "没选图片")
                    return@request
                }
                Bg.io {
                    // ★ 不要自动写 `roam.space_cover_name`（之前写了「本地图片」，
                    //   导致之后应用收藏集图时名称还显示「本地图片」）。
                    //   名称统一由 `prepareGarb()` 回落到当前头图记录名。
                    val name = "本地图片"
                    val msg = applySpaceBgNow(ctx, picked.url, name)
                    MenuKit.toast(ctx, msg)
                    refresh()
                }
            },
            onFailure = { msg -> MenuKit.toast(ctx, msg) },
        )
        if (!ok) MenuKit.toast(ctx, "打不开图片选择器")
    }


    /** 从任意 Context 里找出承载菜单的 Activity。 */
    internal fun resolveHostActivity(ctx: Context?): android.app.Activity? {
        var c = ctx
        var depth = 0
        while (c != null && depth < 8) {
            if (c is android.app.Activity) return c
            c = (c as? android.content.ContextWrapper)?.baseContext
            depth++
        }
        return null
    }


    /** `file://…/garb-local/x.img` → 虚拟域名（WebView 才能加载）。 */
    private fun toWebUrl(u: String): String {
        if (!u.startsWith("file://")) return u
        val path = u.removePrefix("file://")
        val name2 = path.substringAfterLast('/')
        if (name2.isBlank()) return u
        return "https://appassets.androidplatform.net/local/garb-local/" + name2
    }

    /**
     * ★★★ 2026-11-16 07:52 **最终解法**：
     *   探针证明 `<img>` 请求确实到了 `WebImageProxy`（img.txt 有 REQ），
     *   但 `download()` 里的同步 HTTP 会把 WebView 的加载线程卡住，
     *   结果既没有 OK 也没有 FAIL —— 图永远不出现。
     *   所以：**在后台线程先把图下到本地**，url 改成虚拟域名，
     *   WebView 只需读本地文件，不再发网络请求。
     *   （nodes() 本来就跑在 WebUiHost 的后台线程池里，同步下载 2 张 25KB 图没问题。）
     */
    /**
     * **当前生效的本地装扮预览**（2026-11-22）。
     *
     * 顺序：`roam.local.<cat>.view`（裁好透明的宽图 data URL）→ 自己槽位原图 →
     * 旧版 `roam.<cat>_url`。**绝不回落到别的分类**（历史上评论背景页因此显示动态卡片图）。
     */

    /**
     * 记录里的 url 和 `.src` 是否同一张官方图（允许 query/@ 后缀差异）。
     */
    private fun sameLocalSrc(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val x = com.bilipnp.app.feature.roam.GarbImageKeys.normalize(a)
        val y = com.bilipnp.app.feature.roam.GarbImageKeys.normalize(b)
        return x == y || x.substringAfterLast('/') == y.substringAfterLast('/')
    }


    private fun ensureLocalThumb(ctx: Context, url: String): String {
        // ★★★ 2026-11-16 11:00
        //   素材是 972×162 的卡图，**图案只占中间一块，四周是透明像素**；
        //   object-fit:cover 只裁「超出框的部分」，对「图内的透明」无效。
        //   所以必须在这里真的把透明裁掉：http 先下载、data URL 先解码，
        //   统一做「四周透明包围盒裁切」，再重新编码成 PNG data URL。
        val raw: ByteArray = when {
            url.startsWith("http") -> {
                val dir = java.io.File(ctx.filesDir, "garb-thumb").apply { mkdirs() }
                val f = java.io.File(dir, Integer.toHexString(url.hashCode()) + ".raw2")
                if (f.isFile && f.length() > 0L && f.length() <= MAX_IMAGE_BYTES) {
                    f.inputStream().use {
                        com.bilipnp.app.core.util.SafeIo.readBytesCapped(it, MAX_IMAGE_BYTES)
                    }
                } else runCatching {
                    val bytes = fetchBytes(url, 8_000, MAX_IMAGE_BYTES) ?: return@runCatching null
                    if (bytes.isNotEmpty()) f.writeBytes(bytes)
                    bytes
                }.getOrNull()
            }
            // ★★★ 2026-11-17 02:15 **「没有当前预览图」的最后一环**：
            //   这个函数只认 http / data:，而 current 的兜底传的是 `file://…`
            //   ⇒ 被原样返回 ⇒ WebView（allowFileAccess=false）加载不了 ⇒ 那一行空白。
            //   现在把 `file://` 也读成字节，走同一套"裁空白 + 转 data URL"。
            url.startsWith("file://") -> runCatching {
                java.io.File(url.removePrefix("file://")).inputStream().use {
                    com.bilipnp.app.core.util.SafeIo.readBytesCapped(it, MAX_IMAGE_BYTES)
                }
            }.getOrNull()
            url.startsWith("data:") -> runCatching {
                val encoded = url.substringAfter("base64,")
                if (encoded.length.toLong() > MAX_IMAGE_BYTES * 4L / 3L + 16L) return@runCatching null
                val decoded = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                if (decoded.size.toLong() > MAX_IMAGE_BYTES) return@runCatching null
                decoded
            }.getOrNull()
            else -> null
        } ?: return url

        val cropped = runCatching {
            val decoded = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
                ?: return@runCatching null
            //   `loading_frame_url` 是**雪碧图/帧条**（宽高比极大），整条塞进缩略图必然糊。
            //   宽高比 > 4 的一律只取**第一帧方形**再走后面的透明裁切。
            //   阈值 4 把**评论背景 972×162（6:1）也当成帧条**，只截了最左边的
            //   162×162 方块：那块通常是透明留白（图案在右侧编号左边），
            //   于是缩略图要么空白、要么只剩图案的一角。
            //   真正的帧条宽高比远大于 8，这里把阈值提到 8，评论背景/动态卡片不再被切。
            val bmp = if (decoded.height > 0 && decoded.width > decoded.height * 8) {
                val sq = android.graphics.Bitmap.createBitmap(
                    decoded, 0, 0, decoded.height, decoded.height,
                )
                if (sq !== decoded) decoded.recycle()
                sq
            } else decoded
            // 「有内容」判定：既不是透明，也不是近黑（素材常是黑底 + 图案）
            fun isContent(c: Int): Boolean {
                if (android.graphics.Color.alpha(c) <= 8) return false
                val lum = (android.graphics.Color.red(c) + android.graphics.Color.green(c) + android.graphics.Color.blue(c)) / 3
                return lum > 48   // 11:44 黑底通常是 #1A1A1A(lum≈26)，阈值提到 48 才能裁掉
            }
            val w = bmp.width
            val h = bmp.height
            fun colHas(x: Int): Boolean {
                var y = 0
                while (y < h) {
                    // ★ 11:37 —— 素材其实是**黑底 + 图案**（不是透明底），
                    //   只按 alpha 判会把整张黑底都当成内容 ⇒ 裁不掉、图里一圈黑。
                    //   所以「透明」和「近黑」都算空白。
                    if (isContent(bmp.getPixel(x, y))) return true
                    y += 2
                }
                return false
            }
            fun rowHas(y: Int): Boolean {
                var x = 0
                while (x < w) {
                    // ★ 11:37 —— 素材其实是**黑底 + 图案**（不是透明底），
                    //   只按 alpha 判会把整张黑底都当成内容 ⇒ 裁不掉、图里一圈黑。
                    //   所以「透明」和「近黑」都算空白。
                    if (isContent(bmp.getPixel(x, y))) return true
                    x += 2
                }
                return false
            }
            var left = -1; var right = -1; var top = -1; var bottom = -1
            for (x in 0 until w) { if (colHas(x)) { if (left < 0) left = x; right = x } }
            for (y in 0 until h) { if (rowHas(y)) { if (top < 0) top = y; bottom = y } }
            if (left < 0 || right <= left || top < 0 || bottom <= top) {
                bmp.recycle()
                return@runCatching null
            }
            // ★★★ 11:50 用户反复「太大 / 黑背景」—— CSS 那层怎么改都不稳（!important 互相压）。
            //   釜底抽薪：**直接把图缩放到目标像素**，图片本身就这么大，CSS 只负责显示，
            //   不再依赖 .row-thumb / .row-thumb-wide 的尺寸规则。
            //
            //   这里原来**永远**输出 160×90 横条画布：头像挂件是方图，被塞进横条后
            //   再由 UI 的 48×48 `CENTER_CROP` 二次裁切，两头就没了。
            //   现在按裁切后的真实宽高比选画布：横条素材（评论背景 972×162 / 卡片 438×132）
            //   仍用 160×90；方图素材（头像挂件 / 皮肤 / 表情）用 96×96，两者都**完整装入不裁切**。
            val cw = right - left + 1
            val ch = bottom - top + 1
            //   **根因**：评论背景素材是 972×162（6:1），整条塞进 48dp 方框后
            //   只剩一根细横线（48×8），看着就是"一条太宽的东西"，跟头像挂件的方图完全不像。
            //   改法：**横条素材取内容中心的方形裁切**（边长 = 内容高度），
            //   输出 96×96 方图 —— 与头像挂件同尺寸同形状，图案清晰可见；
            //   要看完整卡片仍可点缩略图开大图（`preview`）。
            val wideContent = cw.toFloat() / ch >= 1.5f
            val srcL: Int
            val srcT: Int
            val srcW: Int
            val srcH: Int
            if (wideContent) {
                val side = ch
                val cx = left + cw / 2
                srcL = (cx - side / 2).coerceIn(left, right - side + 1)
                srcT = top
                srcW = side
                srcH = side
            } else {
                srcL = left; srcT = top; srcW = cw; srcH = ch
            }
            val boxW = 96
            val boxH = 96
            // ★★★ 12:40 —— 这里用 maxOf 是「放大到盖满再裁」，
            //   所以图案两头被切掉（CSS 改 contain 也救不回来，因为图本身已经被裁了）。
            //   改成 minOf：整张图**完整装进**画布并居中，绝不裁切。
            val scale = minOf(boxW.toFloat() / srcW, boxH.toFloat() / srcH)
            val sw = (srcW * scale).toInt().coerceIn(1, boxW)
            val sh = (srcH * scale).toInt().coerceIn(1, boxH)
            val cropped0 = android.graphics.Bitmap.createBitmap(
                bmp, srcL, srcT, srcW, srcH,
            )
            val small = android.graphics.Bitmap.createScaledBitmap(cropped0, sw, sh, true)
            // ★ 防自回收：Android 的 `createBitmap` / `createScaledBitmap` 在
            //   「裁剪范围 = 整张图」「目标尺寸 = 原尺寸」时会**直接返回源对象**，
            //   无脑 recycle 会把马上要返回的那张图也回收掉（表现为缩略图空白）。
            if (cropped0 !== small && cropped0 !== bmp) cropped0.recycle()
            //   原来还要再画一张固定 160×90（或 96×96）的**带透明边**画布，
            //   横条素材只占画布中间一条，UI 再按框缩放时图案被压得很小、还容易裁。
            //   现在**画布贴着内容走**（sw×sh），ImageView 用 FIT_CENTER 就能把图案放到最大
            //   且完整显示。
            if (bmp !== small) bmp.recycle()
            small
        }.getOrNull() ?: return url

        return runCatching {
            val bos = java.io.ByteArrayOutputStream()
            cropped.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
            cropped.recycle()
            "data:image/png;base64," + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
        }.getOrDefault(url)
    }

    /** 2026-11-10：把细分归到「我的主题」里的那一项，保证记录能对上。 */

    /**
     * 这条记录**原本是不是动图**（只看有没有 `anim` 字段，不看文件在不在）。
     *
     * 「要和启动图页一样列表要能选择应用动图还是静图」——
     * 之前用「文件存在」判定，旧记录指向的共享 mp4 被删掉后就被当成静图，
     * 于是既不播动图、也不弹二选一。现在按**字段**判定：只要记录里写过 anim，
     * 就认为它是动图记录，列表照常给「动图 / 静图」两个选项。
     */
    private fun hasMotionRecord(anim: String): Boolean = anim.isNotBlank()


    /** 记录的动图文件是否还在（不在时应用要提示重新下载）。 */
    private fun motionFileExists(anim: String): Boolean {
        if (anim.isBlank()) return false
        val f = java.io.File(anim.removePrefix("file://"))
        return f.isFile && f.length() > 0L
    }


}
