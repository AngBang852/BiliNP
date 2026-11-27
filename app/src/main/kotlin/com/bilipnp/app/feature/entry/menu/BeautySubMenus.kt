package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.roam.GarbColorOverride
import com.bilipnp.app.feature.roam.GarbCrawler
import com.bilipnp.app.feature.roam.PendantFeature
import com.bilipnp.app.feature.roam.SkinAssets
import com.bilipnp.app.feature.roam.SkinIndex
import com.bilipnp.app.feature.roam.SkinMall
import com.bilipnp.app.feature.roam.ThemeApplyFeature
import com.bilipnp.app.feature.roam.ThemeImportPolicy
import com.bilipnp.app.feature.roam.ThemeRepo
import com.bilipnp.app.feature.roam.ThemeRepoAction
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 「美化」页的子页（2026-11-09 / 11-10）。
 *
 * ```
 * 导入主题     → PAGE_THEME_IMPORT   粘贴框 + 确定 / 选文件
 * 历史主题仓库 → PAGE_THEME_REPO     进页面即拉列表
 * 本地装扮库   → PAGE_SKIN_LIB       搜索 + 刷新按钮 + 分页 + 点条目进详情
 * 装扮详情     → PAGE_SKIN_DETAIL_PREFIX+id   全部部件，逐项应用/保存
 * ```
 */
internal object BeautySubMenus {

    /** 子页重绘钩子（异步任务完成后刷新）。 */
    @Volatile var hook: (() -> Unit)? = null

    private fun refresh() {
        // 2026-11-10：**合并短时间内的多次刷新**。
        // 用户报「一直跳动」：异步任务（抓详情 / 拉列表 / 应用主题）常常在几十毫秒内
        // 连着触发好几次 refresh，每次都整页重建 → 卡片弹簧动画重播、滚动位置回弹，
        // 视觉上就是"页面在跳"。这里合成一次，120ms 内只重建一回。
        runCatching {
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            main.removeCallbacks(refreshRunnable)
            main.postDelayed(refreshRunnable, 120)
        }.onFailure {
            // 极端情况（没有 Looper）：退回同步刷新，功能优先
            doRefresh()
        }
    }

    private val refreshRunnable = Runnable { doRefresh() }

    private fun doRefresh() {
        // 2026-11-10：WebUI 页必须让宿主重取节点，否则翻页要退出重进
        runCatching {
            com.bilipnp.app.ui.webui.MenuBridge.current?.onRefreshRequested?.invoke()
        }
        runCatching { hook?.invoke() }
    }

    /** 图片预览框（2026-11-10）：支持 http 与 data: base64。 */
    internal fun previewImage(ctx: Context, url: String) {
        if (url.isBlank()) {
            MenuKit.toast(ctx, "没有可预览的图片")
            return
        }
        val iv = android.widget.ImageView(ctx).apply {
            adjustViewBounds = true
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(24, 24, 24, 24)
        }
        val dialog = android.app.AlertDialog.Builder(
            ctx, com.bilipnp.app.core.util.dialogThemeOf(ctx),
        )
            .setTitle("预览")
            .setView(iv)
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()
        Thread {
            val bmp = runCatching {
                val bytes: ByteArray = if (url.startsWith("data:")) {
                    val b64 = url.substringAfter(",", "")
                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                } else {
                    java.net.URL(url).openStream().use { it.readBytes() }
                }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    iv.setImageBitmap(bmp)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 删除确认框（2026-11-10）：带「彻底删除本地文件」勾选框。
     *
     * 勾上 → 连同本地文件一起删；不勾 → 只从列表移除。
     */
    /** 迁移只允许一个线程执行（2026-11-16 并发覆盖事故）。 */
    private val migrateOnce = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun confirmDelete(ctx: Context, what: String, onDone: (Boolean) -> Unit) {
        val host = com.bilipnp.app.core.util.dialogThemeOf(ctx)
        val check = android.widget.CheckBox(ctx).apply {
            text = "彻底删除本地文件"
            setPadding(48, 24, 48, 0)
        }
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(check)
        }
        // 2026-11-12 用户：「点删除没反应」——弹框本身可能失败（ctx 不是 Activity /
        // 主题不兼容），原来被 runCatching 吞掉，什么都不发生。
        // 现在：弹不出来就按「只从列表移除」直接执行，保证删除一定生效。
        val shown = runCatching {
            android.app.AlertDialog.Builder(ctx, host)
                .setTitle("删除「$what」")
                .setView(box)
                .setPositiveButton("删除") { _, _ -> onDone(check.isChecked) }
                .setNegativeButton("取消", null)
                .show()
            true
        }.getOrDefault(false)
        if (!shown) onDone(false)
    }

    /**
     * 「我的主题」子页（2026-11-10）：按项目分入口。
     *
     * 每个项目一行，右侧是该项目自己的总开关（暂时放在子页里，见 todo）。
     */
    fun myTheme(ctx: Context, cl: ClassLoader): List<UiNode> = listOf(
        // ★ 2026-11-10 用户：「美化页里我的主题下面不需要显示什么皮肤」——
        //   这一行原本在摘要位显示当前主题名（`皮肤 xxx` / `未应用`），一并去掉。
        //   当前生效的是哪套，进「皮肤」子页看圆点就够了。
        UiNode.Nav("皮肤", "beauty:my:skin", "", MenuKit.PAGE_SKIN_HOME),
        UiNode.Nav("启动图", "beauty:my:splash", "", MenuKit.PAGE_SPLASH_HOME),
        UiNode.Nav("头像挂件", "beauty:my:pendant", "", MenuKit.PAGE_ITEM_PREFIX + "pendant"),
        UiNode.Nav("空间头图", "beauty:my:space_bg", "", MenuKit.PAGE_ITEM_PREFIX + "space_bg"),
        UiNode.Nav("评论背景", "beauty:my:comment_bg", "", MenuKit.PAGE_ITEM_PREFIX + "comment_bg"),
        UiNode.Nav("表情", "beauty:my:emoji", "", MenuKit.PAGE_ITEM_PREFIX + "emoji"),
        UiNode.Nav("动态卡片", "beauty:my:card", "", MenuKit.PAGE_ITEM_PREFIX + "card"),
        UiNode.Nav("点赞效果", "beauty:my:thumbup", "", MenuKit.PAGE_ITEM_PREFIX + "thumbup"),
        UiNode.Nav("加载动画", "beauty:my:loading", "", MenuKit.PAGE_ITEM_PREFIX + "loading"),
        UiNode.Nav("进度条", "beauty:my:play_icon", "", MenuKit.PAGE_ITEM_PREFIX + "play_icon"),
    )

        /** 单个美化项的子页（皮肤/启动图有专门页，其余走这里）。 */
    fun itemHome(ctx: Context, cat: String): List<UiNode> {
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
        android.util.Log.i("BiliNP-DIAG", "itemHome cat=" + cat)
        val label = CAT_LABEL[cat] ?: cat
        val nodes = ArrayList<UiNode>()
        // 2026-11-10：一行式开关行在 WebUI 上还没跑通，开关先放子页第一行
        // ★ 2026-11-13：挂件有两个开关键（页面写 `roam.on.pendant`、功能读
        //   `roam.pendant_on`），以前各写各的 → 开关是假的。这里统一读写功能真正认的键；
        //   `key` 仍用页面寻址键（WebUI 靠它找节点调 read/write）。
        val onKey = if (cat == "pendant") PendantFeature.K_PENDANT_ON else com.bilipnp.app.feature.roam.LocalGarbAssets.ifGarbCat(cat)
        nodes.add(
            UiNode.Switch(
                title = "启用" + label,
                key = "roam.on." + cat,
                summary = "",
                read = { Prefs.bool(onKey) },
                write = { Prefs.putLocal(onKey, it) },
            ),
        )
        // ★ 2026-11-23：评论背景 / 动态卡片都有「启用皮肤编号」——
        //   值取自空间头图那个编号（`roam.space_cover_number`），由宿主按官方 Fan 画。
        if (cat == "comment_bg" || cat == "card") {
            val badgeKey = if (cat == "card") {
                com.bilipnp.app.feature.roam.DynamicCardLocalHook.K_BADGE
            } else {
                com.bilipnp.app.feature.roam.CommentBgLocalHook.K_BADGE
            }
            nodes.add(
                UiNode.Switch(
                    title = "启用皮肤编号",
                    key = "roam.local." + cat + ".badge",
                    summary = "",
                    read = { Prefs.bool(badgeKey) },
                    write = { Prefs.putLocal(badgeKey, it) },
                ),
            )
        }
        val current = when (cat) {
            "pendant" -> Prefs.string(PendantFeature.K_PENDANT_URL)
            "space_bg" -> Prefs.string("roam.space_bg_thumb")
                .ifBlank { Prefs.string("roam.space_bg_url") }
            "emoji" -> Prefs.string("roam.emoji_pack_url")
            // ★ 2026-11-22：所有本地装扮分类统一走自己的预览。
            //   以前 card 写死读 `roam.local.card.square`、comment_bg 读不到自己的
            //   `.view` 就回落到历史共享键 —— 结果「应用了但当前预览不换」。
            else -> if (com.bilipnp.app.feature.roam.LocalGarbAssets.isCat(canonCat(cat))) {
                currentGarbPreview(ctx, canonCat(cat))
            } else {
                when (cat) {
                    "play_icon" -> Prefs.string("roam.play_icon_url")
                    else -> ""
                }
            }
        }
        // 2026-11-12 用户：「空间头图 / 头像挂件也要和启动图页一样：当前预览 + 列表名称来源」
        // ★★★ 2026-11-17 02:30 **「没有当前应用显示的（预览图）名称」根因**：
        //   原来用 `current`（已经是 data URL）去和列表里的 url 比 —— 列表存的是**官方 http 地址**，
        //   两者永远不相等 ⇒ curEntry 恒为 null ⇒ 名称/来源都拼不出来，只剩"已开启"。
        //   改成用该分类自己记录的 **src（官方地址）** 匹配；再退一步取列表最新一条。
        val curList = catList(canonCat(cat))
        val curSrc = Prefs.string("roam.local." + canonCat(cat) + ".src")
        val curEntry = curList.firstOrNull { sameLocalSrc(it.optString("url"), curSrc) }
            ?: curList.firstOrNull()
        if (current.isNotBlank() || curEntry != null) {
            // ★ 2026-11-22：状态必须读功能真正认的键（`roam.local.<cat>.on`）。
            //   原来读 `roam.on.<cat>`，而开关写的是 local 键 ⇒ 永远显示「开关未开」。
            val onNow = if (com.bilipnp.app.feature.roam.LocalGarbAssets.isCat(canonCat(cat))) {
                com.bilipnp.app.feature.roam.LocalGarbAssets.isOn(cat)
            } else {
                Prefs.bool("roam.on." + cat)
            }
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
                    wide = com.bilipnp.app.feature.roam.LocalGarbAssets.isCat(com.bilipnp.app.feature.roam.LocalGarbAssets.canonCat(cat)),
                    summary = sub,
                    // 旧记录可能是协议相对的 `//host/…`，WebUI 的 <img> 解析不了，统一补全。
                    // 本地装扮的 current 已经是按分类生成好的 data URL，不能再进
                    // ensureLocalThumb（那一步会把它再裁成 160×90，宽图就变形了）。
                    url = if (current.startsWith("data:")) current
                    else ensureLocalThumb(ctx, com.bilipnp.app.feature.roam.GarbImageKeys.normalize(current)),
                    items = emptyList(),
                ),
            )
        } else {
            nodes.add(UiNode.Note("当前" + label + "：未设置"))
        }
        // ★ 2026-11-13 用户三项需求（只对「空间头图」子页）：
        //   1) 普通头图也能下拉全屏（宿主要求 gagrb != null，见 SpaceCoverImageHook#enablePull）
        //   2) 关闭装扮名称编号 / 3) 自定义装扮名称编号（两者互斥，可同时关闭）
        if (cat == "space_bg") {
            val hook = com.bilipnp.app.feature.roam.SpaceCoverImageHook
            nodes.add(
                UiNode.Switch(
                    title = "头图下拉全屏",
                    key = "beauty:space_pull",
                    summary = "没买粉丝头图装扮时，普通头图也能下拉全屏",
                    read = { Prefs.bool(hook.K_PULL) },
                    write = { Prefs.putLocal(hook.K_PULL, it) },
                ),
            )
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
                    // 用户：「修改框里的名称默认也不是图片的名称，收藏集图片是有名称的用这个默认名称」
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
                // 2026-11-11 用户：「不要预览按钮，应该直接显示预览缩略图」
                // 2026-11-12：「列表名称和来源」⇒ 副标题显示来源
                nodes.add(
                    UiNode.Thumb(
                        title = name,
                        key = "beauty:item:" + cat + ":" + i,
                        wide = com.bilipnp.app.feature.roam.LocalGarbAssets.isCat(com.bilipnp.app.feature.roam.LocalGarbAssets.canonCat(cat)),
                        summary = source,
                        // 本地图片记录的 url 是 file://（页面加载不了），有 thumb 就优先用它
                        // ★★ 04:12 用户：「不同主题怎么都显示的一样图案」——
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
                        items = listOf(
                            UiNode.Buttons.Item(label = "应用") {
                                applySavedItem(ctx, cat, name, url, entry.optString("thumb"))
                            },
                            UiNode.Buttons.Item(label = "删除", danger = true) {
                                confirmDelete(ctx, name) { _ ->
                                    val list = catList(canonCat(cat)).toMutableList()
                                    if (i in list.indices) list.removeAt(i)
                                    saveCatList(canonCat(cat), list)
                                    MenuKit.toast(ctx, "已移除")
                                    refresh()
                                }
                            },
                        ),
                    ),
                )
            }
        }
        android.util.Log.i("BiliNP-DIAG", "itemHome nodes=" + nodes.size + " types=" + nodes.joinToString("|") { it.javaClass.simpleName })
        return nodes
    }

    /**
     * 应用「我的主题 → 某部件」里的一条本地记录（2026-11-11）。
     *
     * ★ 用户：「表情里面表情包点应用，表情列表里没有」——
     *   表情包光写 `roam.emoji_pack_url` 宿主是不认的，必须同时把
     *   `suit_items.emoji_package` 写进当前主题（那一份才是宿主表情面板的数据源）。
     *   这里从本地表情库按包名/封面 URL 把整套表情还原成 `item_emoji_list` 再写。
     */
    private fun applySavedItem(ctx: Context, cat: String, name: String, url: String, thumb: String = "") {
        Thread {
            if (cat == "emoji") {
                // ★ 2026-11-12 定案：表情包「应用」= 用我们的面板，不碰官方接口。
                //   优先用这条记录里存的**整套** urls（见 saveEmojiPackRecord），
                //   否则再按包名/封面 URL 去本地库找，最后才退化成单张。
                val rec = catList("emoji").firstOrNull { it.optString("name") == name }
                val recUrls = rec?.optJSONArray("urls")
                val recNames = rec?.optJSONArray("names")
                com.bilipnp.app.core.util.Logger.i(
                    "entry",
                    "emoji apply(saved): name=$name recUrls=" + (recUrls?.length() ?: -1),
                )
                val urls = ArrayList<String>()
                val names = ArrayList<String>()
                if (recUrls != null) {
                    for (i in 0 until recUrls.length()) {
                        val u = recUrls.optString(i)
                        if (u.isNotBlank()) {
                            urls.add(u)
                            names.add(recNames?.optString(i).orEmpty().ifBlank { "表情 " + (i + 1) })
                        }
                    }
                }
                if (urls.isNotEmpty()) {
                    com.bilipnp.app.feature.roam.LocalEmotes
                        .remember(name, urls, names)
                    Prefs.putLocal("roam.emoji_applied_pack", name)
                    MenuKit.toast(ctx, "已应用「" + name + "」· " + urls.size + " 个表情")
                    refresh()
                    return@Thread
                }
                val packs = com.bilipnp.app.feature.roam.LocalEmotes.packs()
                val pack = packs.firstOrNull { it.first == name }
                    ?: packs.firstOrNull { it.second.any { item -> item.url == url } }
                if (pack != null) {
                    com.bilipnp.app.feature.roam.LocalEmotes.remember(
                        pack.first, pack.second.map { it.url }, pack.second.map { it.name },
                    )
                    Prefs.putLocal("roam.emoji_applied_pack", pack.first)
                    MenuKit.toast(ctx, "已应用「" + pack.first + "」到本地表情面板")
                } else if (url.startsWith("http")) {
                    com.bilipnp.app.feature.roam.LocalEmotes.remember(
                        name, listOf(url), listOf(name),
                    )
                    Prefs.putLocal("roam.emoji_applied_pack", name)
                    MenuKit.toast(ctx, "已应用「" + name + "」（只有 1 张图）")
                } else {
                    MenuKit.toast(ctx, "这条记录没有图片地址")
                }
                refresh()
                return@Thread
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
                    return@Thread
                }
                Prefs.putLocal(PendantFeature.K_PENDANT_URL, target)
                Prefs.putLocal(PendantFeature.K_PENDANT_ON, true)
            } else if (cat == "space_bg") {
                // 空间头图必须落成本地文件（SpaceCoverOverride 只认 file://）
                MenuKit.toast(ctx, applySpaceBgNow(ctx, url, name))
                refresh()
                return@Thread
            } else if (com.bilipnp.app.feature.roam.LocalGarbAssets.isCat(canonCat(cat))) {
                // ★ 2026-11-23：旧记录只有缩略图/预览图。按名字回查 suit detail，
                //   拿到原始 item（card.image / card_bg.image / thumbup 的 .bin）再应用。
                if (cat == "thumbup" || cat == "card" || cat == "comment_bg") {
                    val catalogMsg = applyCatalogItem(ctx, cat, name)
                    if (catalogMsg != null && catalogMsg.startsWith("已应用")) {
                        MenuKit.toast(ctx, catalogMsg)
                        refresh()
                        return@Thread
                    }
                }
                // ★ 2026-11-22：这里原来只写 `roam.<cat>_url` + `roam.on.<cat>` ——
                //   既没把图落进本地槽位，也没写 `roam.local.<cat>.on`（功能真正读的键）
                //   ⇒「应用其他卡片没有更换」「实际评论背景/动态卡片不替换」。
                //   现在统一走 LocalGarbAssets.apply：下载原图 + 写 src/开关 + 生成预览。
                val canon = canonCat(cat)
                val msg = com.bilipnp.app.feature.roam.LocalGarbAssets
                    .apply(ctx, canon, url, name, label = CAT_LABEL[cat], previewUrl = thumb.ifBlank { null })
                if (!msg.startsWith("已应用")) {
                    MenuKit.toast(ctx, msg)
                    refresh()
                    return@Thread
                }
                // 旧记录可能缺 thumb，这里只补名字，不重复插入
                val list = catList(canon).toMutableList()
                val idx = list.indexOfFirst { it.optString("url") == url }
                if (idx >= 0) {
                    list[idx].put("name", name)
                    saveCatList(canon, list)
                }
            } else {
                Prefs.putLocal("roam." + cat + "_url", url)
                Prefs.putLocal("roam.on." + cat, true)
            }
            MenuKit.toast(ctx, "已应用「" + name + "」")
            refresh()
        }.apply { isDaemon = true }.start()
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
                Thread {
                    // ★ 不要自动写 `roam.space_cover_name`（之前写了「本地图片」，
                    //   导致之后应用收藏集图时名称还显示「本地图片」）。
                    //   名称统一由 `prepareGarb()` 回落到当前头图记录名。
                    val name = "本地图片"
                    val msg = applySpaceBgNow(ctx, picked.url, name)
                    MenuKit.toast(ctx, msg)
                    refresh()
                }.apply { isDaemon = true }.start()
            },
            onFailure = { msg -> MenuKit.toast(ctx, msg) },
        )
        if (!ok) MenuKit.toast(ctx, "打不开图片选择器")
    }

    /** 从任意 Context 里找出承载菜单的 Activity。 */
    private fun resolveHostActivity(ctx: Context?): android.app.Activity? {
        var c = ctx
        var depth = 0
        while (c != null && depth < 8) {
            if (c is android.app.Activity) return c
            c = (c as? android.content.ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    /**
     * **本地应用五类部件**（2026-11-14 用户：「评论背景/动态卡片/点赞效果/加载动画/进度条
     * 这几个功能，和头像挂件页一样，本地实现就行」）。
     *
     * 两步：
     * 1. 写进 `suit_items` + `user_equip`（让宿主**确实会去请求那个官方 URL**）；
     * 2. 记下这个官方 URL，并把图落盘 —— `LocalGarbImageHook` 在
     *    `ImageRequestBuilder#url` 上精确命中它时换成本地文件。
     */
    private fun applyLocalGarb(
        ctx: Context,
        cat: String,
        props: org.json.JSONObject,
        item: org.json.JSONObject,
        /** 写宿主 `suit_items` 用的分类（comment_bg 实际对应 B 站的 card_bg）。 */
        suitCat: String = cat,
    ): String {
        val keys = com.bilipnp.app.feature.roam.GarbImageKeys
        // ★ 2026-11-22：**实际替换用原图，列表预览才用方图**。
        //   原来 `cover()` 拿的是 `*_preview_small`（360×360），下载进槽位后
        //   动态卡片页请求 `card.image`（180×102）/ 评论背景请求 `card_bg.image`（972×162）
        //   与 `.src` 永远对不上 ⇒「应用了但实际不替换」。
        val all = keys.images(cat, props)
        val main = all.firstOrNull()
        val preview = keys.cover(cat, props)
        val remote = (main ?: preview).ifBlank { keys.normalize(props.optString("image")) }
        if (!remote.startsWith("http")) {
            return "这套没有可用的「" + (CAT_LABEL[cat] ?: cat) + "」图片"
        }
        // 1) 让宿主去请求这个官方地址
        runCatching { applySuitItem(ctx, suitCat, item) }
        // 2) 记录官方地址 + 落盘 + 开开关
        // ★ 20:50 三个分类已拆分：canon 现在就是 cat 自己（不再归并到 card）。
        val canon = canonCat(cat)
        Prefs.putLocal("roam.local." + canon + ".src", remote)
        Prefs.putLocal("roam.local." + cat + ".src", remote)
        val msg = com.bilipnp.app.feature.roam.LocalGarbAssets
            .apply(
                ctx, canon, remote, item.optString("name"),
                label = CAT_LABEL[cat], previewUrl = preview,
                // thumbup 等分类有多个资源（image_ani / image_ani_cut .bin），全部落盘
                extraUrls = all.drop(1),
            )
        Logger.i("entry", "local_garb applied cat=$cat canon=$canon src.len=" + remote.length + " preview.len=" + preview.length)
        // ★★★ 23:20 用户澄清：「**本地装扮库**应用评论背景 → 我的主题页没变化」——
        //   根因：`applyLocalGarb` 只写了 `roam.local.<cat>.src` + 槽位文件，
        //   **从来没往 `roam.list.<cat>` 里加记录**。
        //   而「我的主题 → 评论背景/动态卡片」页读的正是那个列表 ⇒ 永远是空的，
        //   所以既看不到"当前预览图/名称"，也没有记录可点。
        //   这里补上：应用成功后把这一条也记进对应分类的列表（按 url 去重，置顶）。
        runCatching {
            val entry = org.json.JSONObject()
                .put("name", item.optString("name").ifBlank { (CAT_LABEL[cat] ?: cat) })
                .put("url", remote)
            if (preview.isNotBlank() && preview != remote) entry.put("thumb", preview)
            val list = catList(cat).toMutableList()
            if (list.none { it.optString("url") == remote }) {
                list.add(0, entry)
                while (list.size > 30) list.removeAt(list.size - 1)
                saveCatList(cat, list)
                com.bilipnp.app.core.util.Logger.i(
                    "entry", "applyLocalGarb listed cat=" + cat + " size=" + list.size,
                )
            }
        }
        return msg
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

    private fun currentGarbPreview(ctx: Context, cat: String): String {
        val assets = com.bilipnp.app.feature.roam.LocalGarbAssets
        val own = if (assets.isOn(cat)) assets.ensureLocalFile(cat) else assets.localFile(cat)
        if (own != null) {
            val v = assets.viewUrlFor(ctx, cat)
            if (v.isNotBlank()) return v
            return ensureLocalThumb(ctx, "file://" + own.absolutePath)
        }
        val legacy = Prefs.string("roam." + cat + "_url")
        if (legacy.isNotBlank()) return ensureLocalThumb(ctx, legacy)
        // 有些分类只生成过 .square/.view 而原文件键丢了 —— 用预览兜底
        val view = Prefs.string("roam.local." + cat + ".view")
        if (view.isNotBlank()) {
            val f = java.io.File(view)
            if (f.isFile && f.length() > 0L) {
                val b = runCatching { f.readBytes() }.getOrNull()
                if (b != null) {
                    return "data:image/png;base64," +
                        android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
                }
            }
        }
        return ""
    }

    private fun ensureLocalThumb(ctx: Context, url: String): String {
        // ★★★ 2026-11-16 11:00 用户：「缩略图大块空白 / 预览图黑背景」——
        //   素材是 972×162 的卡图，**图案只占中间一块，四周是透明像素**；
        //   object-fit:cover 只裁「超出框的部分」，对「图内的透明」无效。
        //   所以必须在这里真的把透明裁掉：http 先下载、data URL 先解码，
        //   统一做「四周透明包围盒裁切」，再重新编码成 PNG data URL。
        val raw: ByteArray = when {
            url.startsWith("http") -> {
                val dir = java.io.File(ctx.filesDir, "garb-thumb").apply { mkdirs() }
                val f = java.io.File(dir, Integer.toHexString(url.hashCode()) + ".raw2")
                if (f.isFile && f.length() > 0L) f.readBytes()
                else runCatching {
                    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 8000
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                        setRequestProperty("Referer", "https://www.bilibili.com/")
                    }
                    if (conn.responseCode !in 200..299) null
                    else conn.inputStream.use { it.readBytes() }.also { if (it.isNotEmpty()) f.writeBytes(it) }
                }.getOrNull()
            }
            // ★★★ 2026-11-17 02:15 **「没有当前预览图」的最后一环**：
            //   这个函数只认 http / data:，而 current 的兜底传的是 `file://…`
            //   ⇒ 被原样返回 ⇒ WebView（allowFileAccess=false）加载不了 ⇒ 那一行空白。
            //   现在把 `file://` 也读成字节，走同一套"裁空白 + 转 data URL"。
            url.startsWith("file://") -> runCatching {
                java.io.File(url.removePrefix("file://")).readBytes()
            }.getOrNull()
            url.startsWith("data:") -> runCatching {
                android.util.Base64.decode(url.substringAfter("base64,"), android.util.Base64.DEFAULT)
            }.getOrNull()
            else -> null
        } ?: return url

        val cropped = runCatching {
            val decoded = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
                ?: return@runCatching null
            // ★ 2026-11-24 用户：「加载动画缩略图是一长串图，看不清」——
            //   `loading_frame_url` 是**雪碧图/帧条**（宽高比极大），整条塞进缩略图必然糊。
            //   宽高比 > 4 的一律只取**第一帧方形**再走后面的透明裁切。
            val bmp = if (decoded.height > 0 && decoded.width > decoded.height * 4) {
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
                    // ★ 11:37 用户：「背景是黑色」—— 素材其实是**黑底 + 图案**（不是透明底），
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
                    // ★ 11:37 用户：「背景是黑色」—— 素材其实是**黑底 + 图案**（不是透明底），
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
            val boxW = 160
            val boxH = 90
            // ★★★ 12:40 用户：「被裁切显示不全」—— 这里用 maxOf 是「放大到盖满再裁」，
            //   所以图案两头被切掉（CSS 改 contain 也救不回来，因为图本身已经被裁了）。
            //   改成 minOf：整张图**完整装进** 160×90 画布并居中，绝不裁切。
            val scale = minOf(boxW.toFloat() / (right - left + 1), boxH.toFloat() / (bottom - top + 1))
            val sw = ((right - left + 1) * scale).toInt().coerceIn(1, boxW)
            val sh = ((bottom - top + 1) * scale).toInt().coerceIn(1, boxH)
            val cropped0 = android.graphics.Bitmap.createBitmap(
                bmp, left, top, right - left + 1, bottom - top + 1,
            )
            val small = android.graphics.Bitmap.createScaledBitmap(cropped0, sw, sh, true)
            if (cropped0 !== small) cropped0.recycle()
            val out = android.graphics.Bitmap.createBitmap(boxW, boxH, android.graphics.Bitmap.Config.ARGB_8888)
            android.graphics.Canvas(out).drawBitmap(
                small, (boxW - sw) / 2f, (boxH - sh) / 2f, null,
            )
            small.recycle()
            bmp.recycle()
            out
        }.getOrNull() ?: return url

        return runCatching {
            val bos = java.io.ByteArrayOutputStream()
            cropped.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
            cropped.recycle()
            "data:image/png;base64," + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
        }.getOrDefault(url)
    }

    /** 2026-11-10：把细分归到「我的主题」里的那一项，保证记录能对上。 */
    /** 2026-11-10：把细分归到「我的主题」里的那一项，保证记录能对上。 */
    private fun canonCat(cat: String): String = when (cat) {
        "emoji_package" -> "emoji"
        // ★★★ 19:59 **「应用动态卡片窜到评论背景」的真正根因就在这一份 canonCat**：
        //   13:44 我只改了 LocalGarbAssets 里那份，菜单页这份仍然把 card_bg / comment_bg
        //   归并成 `card` ⇒ 三个页面读写同一个 `roam.list.card` 与同一个文件槽，
        //   应用任意一个都会覆盖另外两个。现在三个分类彻底独立。
        // ★★★ 2026-11-17 01:45 **「本地装扮库应用评论背景 → 菜单页看不到」的最终答案**：
        //   B 站套装里「评论背景」这个键就叫 **card_bg**（CAT_LABEL 里 card_bg 与 comment_bg
        //   的中文名都是"评论背景"），而菜单页读的是 comment_bg ⇒ 永远对不上。
        //   现在把 comment_bg 归一化到 card_bg：两边读写同一份列表与同一个文件槽。
        //   注意 `card`（动态卡片）保持独立，不受影响。
        // ★ 2026-11-17 03:00 **撤销 01:48 的归一化**：它导致「应用评论背景跑到动态卡片页」。
        //   B 站套装里只有一个 card 键，无法从数据区分这两个页面 ⇒ 只能靠"在哪个页面点应用"区分。
        //   所以 comment_bg 与 card_bg 必须**各自独立**；取图时借用 card 的字段即可（见 GarbImageKeys.cover）。
        else -> cat
    }
    /** 分类本地列表：`roam.list.<cat>` = [{name,url}]。 */
    private fun catList(cat: String): List<org.json.JSONObject> {
        val raw = Prefs.string("roam.list." + cat)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<org.json.JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(it) }
        }
        return out
    }

    private fun saveCatList(cat: String, list: List<org.json.JSONObject>) {
        com.bilipnp.app.core.util.Logger.i(
            "entry", "saveCatList cat=" + cat + " size=" + list.size,
        )
        val arr = org.json.JSONArray()
        list.forEach { arr.put(it) }
        Prefs.putLocal("roam.list." + cat, arr.toString())
    }

    /**
     * 把**整套**表情记进 `roam.list.emoji`（含全部 URL + 名字）。
     *
     * ★ 2026-11-12 用户：「表情应用到表情面板就只显示一张缩略图」。
     *   根因：这条记录以前只存了封面 `url` 一张，于是「我的主题 → 表情包 → 应用」
     *   只能还原出 1 个表情。现在把整套 `urls` / `names` 一起存下来。
     */
    private fun saveEmojiPackRecord(packName: String, urls: List<String>, names: List<String>) {
        if (urls.isEmpty()) return
        val list = catList("emoji").toMutableList()
        list.removeAll { it.optString("name") == packName }
        val urlArr = org.json.JSONArray()
        urls.forEach { urlArr.put(it) }
        val nameArr = org.json.JSONArray()
        names.forEach { nameArr.put(it) }
        list.add(
            0,
            org.json.JSONObject()
                .put("name", packName)
                .put("url", urls.first())
                .put("urls", urlArr)
                .put("names", nameArr),
        )
        while (list.size > 30) list.removeAt(list.size - 1)
        saveCatList("emoji", list)
    }

    /** 应用某个部件时顺手记进本地列表（2026-11-12 加 source）。 */
    // ★ 2026-11-16 23:58 恢复：23:45 的一次错误编辑把这份定义整段删掉了，
    //   导致 CAT_LABEL / APPLY_CATS / SAVE_CATS / applySuitItem 全部丢失、项目编译不过。
    //   下面按 APK 反编译结果原样恢复（jadx 输出可对照）。
    private val CAT_LABEL = mapOf(
        "skin" to "主题皮肤",
        "pendant" to "头像框",
        "space_bg" to "空间背景",
        "emoji_package" to "表情包",
        "emoji" to "表情",
        "card" to "动态卡片",
        "card_bg" to "评论背景",
        "comment_bg" to "评论背景",
        "thumbup" to "点赞效果",
        "loading" to "加载动画",
        "play_icon" to "进度条",
    )

    private val APPLY_CATS = setOf(
        "skin", "pendant", "loading", "space_bg", "play_icon",
        "emoji_package", "emoji", "thumbup", "card", "card_bg",
    )

    private val SAVE_CATS = setOf("emoji_package", "emoji", "card", "card_bg", "space_bg", "skin")

    /**
     * 把这一项写进宿主当前主题的 suit_items（让官方 UI 也认）。
     *
     * ⚠ 2026-11-17 00:30：这段代码在 23:45 被误删，从 APK 反编译**取不回原实现** ——
     *   jadx 输出里 `applySuitItem` 已经被编译器**内联**（只有调用点 1040，没有方法体）。
     *   所以这里保留为尽力而为的空操作：
     *   · 本地替换不依赖它（走 LocalGarbAssets + 各 hook）
     *   · 调用点本来就有 runCatching
     *   · 唯一损失是"官方 UI 也认这次装扮"这一步（原本也只对少数分类有效）
     */
    /**
     * 把这一项写进宿主当前装扮的 `suit_items`（2026-11-17 00:52 按原功能实现）。
     *
     * 原实现（23:45 误删）在 APK 里被编译器**内联**，取不回源码；
     * 但它依赖的底层函数都还在，按职责等价重建：
     *   ① 写 `theme_garb.suit_items[cat]` —— 这是"用户最后应用了什么"的权威记录，
     *      重启后 [ThemeApplyFeature.mergeSuitItemsFromGarb] 靠它把部件合并回 user_equip；
     *   ② 调 [ThemeApplyFeature.writeSuitItem] 同步进 `theme_json.user_equip.suit_items`，
     *      并打开换肤开关 —— 宿主读"分部件"读的正是这一份。
     * 只写其中一份的话，就会出现"应用成功但重启回原版 / 看着没生效"。
     */
    private fun applySuitItem(ctx: Context, cat: String, item: org.json.JSONObject) {
        runCatching {
            val raw = Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB)
            val root = runCatching { org.json.JSONObject(raw.ifBlank { "{}" }) }
                .getOrDefault(org.json.JSONObject())
            val suit = root.optJSONObject("suit_items")
                ?: org.json.JSONObject().also { root.put("suit_items", it) }
            // 深拷贝：JSONObject 是引用类型，直接 put 会让两份配置互相牵动
            suit.put(cat, org.json.JSONArray().put(org.json.JSONObject(item.toString())))
            Prefs.putLocal(ThemeApplyFeature.K_ROAM_THEME_GARB, root.toString())
            com.bilipnp.app.core.util.Logger.i(
                "entry", "applySuitItem garb cat=" + cat + " name=" + item.optString("name"),
            )
        }.onFailure {
            com.bilipnp.app.core.util.Logger.w(
                "entry", "applySuitItem garb failed " + it.javaClass.simpleName,
            )
        }
        // ② 同步到 theme_json（宿主读分部件的来源），失败不影响本地替换
        runCatching {
            com.bilipnp.app.feature.roam.ThemeApplyFeature
                .writeSuitItem(cat, item)
        }
    }

    /**
     * 把一组图片存进相册。
     * ★ 2026-11-17 00:30 已按反编译结果**原样恢复**（BeautySubMenus.java:4964-5016）：
     *   `urls.mapIndexed { i, s -> "${i}_${s.substringAfterLast('/')}" to s }`
     *   → `SkinAssets.saveImagesToGallery(ctx, name, files)` → toast「已保存 N 张到相册」
     */
    private fun saveOne(ctx: Context, name: String, urls: List<String>) {
        if (urls.isEmpty()) {
            MenuKit.toast(ctx, "没有可保存的图片")
            return
        }
        Thread {
            val n = runCatching {
                // 用 47('/' 的码点) 取文件名，避开引号嵌套
                val files = urls.mapIndexed { i, s ->
                    (i.toString() + "_" + s.split("/").last()) to s
                }
                com.bilipnp.app.feature.roam.SkinAssets
                    .saveImagesToGallery(ctx, name, files)
            }.getOrDefault(0)
            runCatching { MenuKit.toast(ctx, "已保存 " + n + " 张到相册") }
            com.bilipnp.app.core.util.Logger.i(
                "entry", "saveOne name=" + name + " need=" + urls.size + " saved=" + n,
            )
        }.apply { isDaemon = true }.start()
    }

    private fun rememberCat(
        cat: String,
        name: String,
        url: String,
        source: String = "",
        thumb: String = "",
    ) {
        if (url.isBlank()) return
        val canon = canonCat(cat)
        com.bilipnp.app.core.util.Logger.i(
            "entry", "applySaved cat=" + cat + " canon=" + canon + " name=" + name,
        )
        // 2026-11-13：统一存归一化后的地址（`//host/…` → `https://host/…`），
        // 否则旧记录点「应用」还是会把协议相对地址写回功能键，挂件依旧不显示。
        val target = com.bilipnp.app.feature.roam.GarbImageKeys.normalize(url)
        val list = catList(canon).toMutableList()
        if (list.any { it.optString("url") == target }) return
        val rec = org.json.JSONObject().put("name", name).put("url", target).put("source", source)
        if (thumb.isNotBlank()) rec.put("thumb", thumb)   // 缩略图（小尺寸 data URL）
        list.add(0, rec)
        while (list.size > 30) list.removeAt(list.size - 1)
        saveCatList(canon, list)
    }

    // ---- 皮肤 -------------------------------------------------------------

    /**
     * 「皮肤」子页（2026-11-10）：总开关 + 当前应用 + 本地已保存主题列表。
     */
    /**
     * 「收藏集卡面」首页（2026-11-11 用户：
     * 「收藏集卡面里一样做成翻页的。要全量数据库，要有刷新目录可以拉取新的收藏集入库。
     *   要有搜索框。其实就是和本地装扮库一样」）。
     *
     * ⇒ 与「本地装扮库」同构：搜索框 + 搜索/刷新目录按钮 + 排序 + 翻页 + 条目列表。
     * 数据落 [com.bilipnp.app.feature.roam.DigitalCardIndex]（文件库，可增量刷新）。
     */
    fun digitalCardHome(ctx: Context): List<UiNode> {
        val idx = com.bilipnp.app.feature.roam.DigitalCardIndex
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
        nodes.add(
            UiNode.MenuButtons(
                title = "",
                key = "beauty:dcards_menu",
                items = listOf(
                    UiNode.MenuButtons.Item(
                        label = "刷新目录",
                        current = "",
                        options = emptyList(),
                        onPick = { dcRefreshCatalog(ctx) },
                    ),
                    UiNode.MenuButtons.Item(
                        label = "排序",
                        current = com.bilipnp.app.feature.roam.CatalogSort
                            .labelOf(Prefs.int(Prefs.K_DCARD_SORT, 0)),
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
        if (dcRefreshing) {
            nodes.add(UiNode.Note("正在拉取全量收藏集目录…（可继续浏览，完成会自动刷新）"))
        }
        val all = idx.all(ctx)
        if (all.isEmpty()) {
            nodes.add(UiNode.Note("目录还是空的。点上面的「刷新目录」拉取全量收藏集。"))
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

        val at = idx.lastRefresh(ctx)
        val atText = if (at <= 0L) "从未刷新" else {
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US)
                .format(java.util.Date(at))
        }
        nodes.add(
            UiNode.Note(
                "目录 " + all.size + " 个收藏集 · 上次刷新 " + atText +
                    " · 排序 " + com.bilipnp.app.feature.roam.CatalogSort
                    .labelOf(Prefs.int(Prefs.K_DCARD_SORT, 0)),
            ),
        )
        nodes.add(
            pagerRow(
                key = "beauty:dcards_pager",
                page = page,
                pages = pages,
                onJump = { target ->
                    dcPage = target
                    MenuKit.toast(ctx, "第 " + (target + 1) + " 页")
                    refresh()
                },
                onInfo = { MenuKit.toast(ctx, "共 " + filtered.size + " 个收藏集") },
            ),
        )
        val slice = filtered.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        if (slice.isEmpty()) {
            nodes.add(UiNode.Note("没有匹配的收藏集"))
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
     * 接口是「pn + 游标」双参数分页（见 [com.bilipnp.app.feature.roam.DigitalCard.acts]），
     * 这里顺着游标一路翻到 `has_more=0`，每 20 页合并入库一次，避免一次性占内存。
     */
    private fun dcRefreshCatalog(ctx: Context) {
        if (dcRefreshing) {
            MenuKit.toast(ctx, "已经在刷新了")
            return
        }
        dcRefreshing = true
        MenuKit.toast(ctx, "开始拉取全量收藏集目录…")
        Thread {
            val idx = com.bilipnp.app.feature.roam.DigitalCardIndex
            val dc = com.bilipnp.app.feature.roam.DigitalCard
            var offset = ""
            var page = 1
            var total = 0
            var guard = 0
            try {
                while (guard < 400) {
                    guard++
                    val batch = runCatching { dc.acts(pages = 20, startPage = page, startOffset = offset) }
                        .getOrNull() ?: break
                    if (batch.items.isEmpty()) break
                    total += idx.merge(ctx, idx.entriesOf(batch.items))
                    offset = batch.nextOffset
                    page = batch.nextPage
                    if (!batch.hasMore || offset.isBlank()) break
                }
                idx.markRefreshed(ctx)
                Logger.i("entry", "dcard catalog refresh pages=$page added=$total")
                MenuKit.toast(ctx, "收藏集目录已更新：新增 $total 个（共 " + idx.count(ctx) + " 个）")
            } finally {
                dcRefreshing = false
                refresh()
            }
        }.apply { isDaemon = true }.start()
    }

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
        val cards = dcCards[actId]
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
                    summary = c.rarity.ifBlank { act.name },
                    url = c.image,
                    items = listOf(
                        // 2026-11-11 用户：「每个卡片的应用启动图和空间头图也是放在应用按钮里选择」
                        UiNode.Buttons.Item(label = "应用") {
                            // 2026-11-12 用户：「启动图显示的收藏集卡片来源要显示收藏集的名字」
                            //   ⇒ name = 卡名，source = 收藏集名
                            promptImageTarget(ctx, c.image, c.name, act.name)
                        },
                        UiNode.Buttons.Item(label = "保存") {
                            saveOne(ctx, "收藏集_" + c.name, listOf(c.image))
                        },
                    ),
                ),
            )
        }
        return nodes
    }

    /**
     * 「应用到哪里？」—— 启动图 / 空间头图（2026-11-11，2026-11-12 带上名称与来源）。
     *
     * @param name 启动图列表里显示的名字（卡面 = 卡名）
     * @param source 来源（2026-11-12 用户：「来源要显示收藏集的名字」）——收藏集名 / 「本地文件」
     */
    private fun promptImageTarget(
        ctx: Context,
        url: String,
        name: String = "",
        source: String = "",
    ) {
        if (url.isBlank()) {
            MenuKit.toast(ctx, "这张图没有可用地址")
            return
        }
        val show = {
            runCatching {
                android.app.AlertDialog.Builder(
                    ctx, com.bilipnp.app.core.util.dialogThemeOf(ctx),
                )
                    .setTitle("应用到哪里？")
                    .setItems(arrayOf("启动图", "空间头图")) { _, which ->
                        if (which == 0) applyImageAsSplash(ctx, url, name, source)
                        else applyImageAsSpaceBg(ctx, url, name)
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) show()
        else android.os.Handler(android.os.Looper.getMainLooper()).post { show() }
    }

    /**
     * 任意图片 → 启动页（模块自己的启动图替换）。
     *
     * ★ 2026-11-12 用户：「收藏集卡面应用到启动页还是不显示」——**根因找到了**：
     *   `SplashFeature.localSplashBitmap()` 只认 `data:image` / `file://` / `local` 三种，
     *   直接写 http URL 会落到 `else -> null`，永远没图。
     *   ⇒ 这里**先把图下载到本地**（`splash/image.img`），再写 `local` 哨兵，
     *   符合 2026-11-08 v4 的存储契约。
     */
    private fun applyImageAsSplash(
        ctx: Context,
        url: String,
        name: String = "",
        source: String = "",
    ) {
        if (url.isBlank()) {
            MenuKit.toast(ctx, "这张图没有可用地址")
            return
        }
        Thread {
            val local = runCatching {
                // ★ 2026-11-12：必须写到**宿主**的外部目录 —— SplashFeature 读取时用的是
                //   `Prefs.appContext`（宿主 tv.danmaku.bili），菜单里的 ctx 可能是模块自己，
                //   写到模块目录就读不到（真机日志：`ext=[logo.img] int=[]`）。
                val host = com.bilipnp.app.core.config.Prefs.appContext ?: ctx
                val dir = (host.getExternalFilesDir(null) ?: host.filesDir).let {
                    java.io.File(it, "splash").apply { mkdirs() }
                }
                val target = java.io.File(dir, "image.img")
                val bytes: ByteArray = if (url.startsWith("data:")) {
                    android.util.Base64.decode(url.substringAfter(',', ""), android.util.Base64.DEFAULT)
                } else {
                    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 10000
                        readTimeout = 10000
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                        setRequestProperty("Referer", "https://www.bilibili.com/")
                    }
                    try {
                        if (conn.responseCode !in 200..299) throw IllegalStateException("http ${conn.responseCode}")
                        conn.inputStream.use { it.readBytes() }
                    } finally {
                        conn.disconnect()
                    }
                }
                target.writeBytes(bytes)
                target
            }.getOrNull()
            if (local == null) {
                MenuKit.toast(ctx, "启动图下载失败，没写入")
                return@Thread
            }
            Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, "local")
            Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, true)
            Prefs.putLocal(K_SPLASH_CUR_NAME, name)
            Prefs.putLocal(K_SPLASH_CUR_SOURCE, source)
            rememberSplash(url, name = name, source = source)
            MenuKit.toast(ctx, "已应用到启动页（下次冷启动生效）")
            refresh()
        }.apply { isDaemon = true }.start()
    }

    /**
     * 任意图片 → 空间头图：合成一个 `space_bg` 部件写进当前主题（宿主自己渲染）。
     *
     * 卡面是**竖版**（1242×1863），横图槽位也用同一张 —— 宿主会自己裁，
     * 至少比留空强；用户要的是「能应用」。
     */
    private fun applyImageAsSpaceBg(ctx: Context, url: String, name: String = "") {
        Thread {
            val msg = applySpaceBgNow(ctx, url, name)
            MenuKit.toast(ctx, msg.toString())
            refresh()
        }.apply { isDaemon = true }.start()
    }

    /**
     * 同步执行「图 → 本地空间头图」，返回给人看的消息。
     *
     * 2026-11-13：装扮详情的「空间背景 → 应用」原来只写 `suit_items.space_bg`
     * + `roam.space_bg_url`，**没有下载本地文件、也没开 [SpaceCoverOverride]** ——
     * 服务端字段本地写进去不渲染，所以「应用不生效」。现在两条入口共用这一份实现。
     */
    private fun applySpaceBgNow(ctx: Context, url: String, name: String = ""): String {
        if (url.isBlank()) return "这张图没有可用地址"
        val host = Prefs.appContext ?: ctx
        val dir = (host.getExternalFilesDir(null) ?: host.filesDir).let {
            java.io.File(it, "space").apply { mkdirs() }
        }
        val target = java.io.File(dir, "space_bg.img")
        val ok = runCatching {
            val bytes: ByteArray = when {
                url.startsWith("data:") ->
                    android.util.Base64.decode(url.substringAfter(',', ""), android.util.Base64.DEFAULT)
                url.startsWith("file://") ->
                    java.io.File(url.removePrefix("file://")).readBytes()
                else -> {
                    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                        connectTimeout = 10000
                        readTimeout = 10000
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                        setRequestProperty("Referer", "https://www.bilibili.com/")
                    }
                    try {
                        if (conn.responseCode !in 200..299) throw IllegalStateException("http ${conn.responseCode}")
                        conn.inputStream.use { it.readBytes() }
                    } finally {
                        conn.disconnect()
                    }
                }
            }
            target.writeBytes(bytes)
            target.length() > 0
        }.getOrDefault(false)
        if (!ok) return "空间头图下载失败，没写入"

        Prefs.putLocal(
            com.bilipnp.app.feature.roam.SpaceCoverOverride.K_FILE,
            target.absolutePath,
        )
        Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_ON, true)
        Prefs.putLocal("roam.space_bg_url", "file://" + target.absolutePath)
        // 记录"最近一次应用的头图名称"——名称显示用它，而不是列表第一条
        Prefs.putLocal(
            com.bilipnp.app.feature.roam.SpaceCoverImageHook.K_APPLIED_NAME,
            name.ifBlank { "本地空间头图" },
        )
        // ★ 2026-11-13 用户：「空间头图预览图没显示出来」——
        //   `file://` 在 WebUI（about:blank 页面）里加载不了，这里额外生成一张
        //   256px 的 data URL 给页面缩略图用（原图 3MB 直接 base64 会拖死 WebView）。
        var thumbData = ""
        runCatching {
            val bmp = android.graphics.BitmapFactory.decodeFile(target.absolutePath)
                ?: return@runCatching
            val side = 256
            val scale = side.toFloat() / maxOf(bmp.width, bmp.height)
            val small = android.graphics.Bitmap.createScaledBitmap(
                bmp,
                (bmp.width * scale).toInt().coerceAtLeast(1),
                (bmp.height * scale).toInt().coerceAtLeast(1),
                true,
            )
            val bos = java.io.ByteArrayOutputStream()
            small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, bos)
            if (small !== bmp) small.recycle()
            bmp.recycle()
            val b64 = android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP)
            thumbData = "data:image/jpeg;base64," + b64
            Prefs.putLocal("roam.space_bg_thumb", thumbData)
        }
        // ★ 2026-11-13：记录里**不能**都指向 `space/space_bg.img` —— 那是"当前生效"
        //   那一份，每次应用都会覆盖它，于是列表里点旧记录「应用」看到的是最后一张图
        //   （用户：「头图列表应用怎么不生效了」）。这里给每个来源各存一份 src 文件，
        //   记录指向自己那份；应用某条记录时再把它复制成 space_bg.img。
        val recordPath = runCatching {
            val bytes = if (url.startsWith("file://")) {
                java.io.File(url.removePrefix("file://")).readBytes()
            } else target.readBytes()
            val srcDir = java.io.File(dir, "src").apply { mkdirs() }
            val name0 = java.security.MessageDigest.getInstance("SHA-1")
                .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                .take(16) + ".img"
            val f = java.io.File(srcDir, name0)
            if (!f.exists() || f.length() == 0L) f.writeBytes(bytes)
            "file://" + f.absolutePath
        }.getOrDefault("file://" + target.absolutePath)
        rememberCat("space_bg", name.ifBlank { "本地空间头图" }, recordPath, "本地文件", thumbData)
        Logger.i("entry", "space_bg local applied bytes=" + target.length())
        return "已应用为本地空间头图（只有你自己看得到）"
    }

    // ---- 收藏集（典藏卡）缓存与抓取 -------------------------------------

    /** 收藏集搜索词。 */
    private const val K_DCARD_QUERY = "roam.dcard_query"

    /** 收藏集列表当前页（0 起）。 */
    @Volatile private var dcPage = 0

    /** 是否正在全量刷新目录（防重复点击）。 */
    @Volatile private var dcRefreshing = false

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
        Thread {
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
                return@Thread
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
        }.apply { isDaemon = true }.start()
    }

    private fun dcFetchCards(
        ctx: Context,
        act: com.bilipnp.app.feature.roam.DigitalCardPolicy.Act,
    ) {
        val key = "cards:" + act.actId
        if (!dcInflight.add(key)) return
        Thread {
            val list = runCatching {
                com.bilipnp.app.feature.roam.DigitalCard.cards(act)
            }.getOrDefault(emptyList())
            dcCards[act.actId] = list
            dcInflight.remove(key)
            Logger.i("entry", "dcard act=" + act.actId + " cards=" + list.size)
            refresh()
        }.apply { isDaemon = true }.start()
    }

    /**
     * 「本地表情」页（2026-11-11 用户：
     * 「如果从官方的表情列表发不出去，那其实完全可以做一个我们的本地表情列表直接当图片发送出去？」）。
     *
     * 这里的表情来自装扮自带的 `item_emoji_list`（在装扮详情 → 表情包里点过「保存」就会存进来）。
     * 每张可以再存一次到相册；存好之后在评论区/私信里用**宿主自带的图片按钮**选它，
     * 就是「当图片发出去」—— 绕开表情包的服务端「是否拥有」校验。
     */
    fun localEmotes(ctx: Context): List<UiNode> {
        val all = com.bilipnp.app.feature.roam.LocalEmotes.all()
        if (all.isEmpty()) {
            return listOf(
                UiNode.Note(
                    "还没有本地表情。去「本地装扮库 → 任意装扮 → 表情包 → 保存」，" +
                        "那一整套表情会自动收进这里。",
                ),
            )
        }
        val nodes = ArrayList<UiNode>()
        nodes.add(
            UiNode.Note(
                "共 " + all.size + " 张。点「保存」进相册，回复时用图片按钮选它即可当图片发送（不受表情包购买限制）。",
            ),
        )
        // 一次最多铺 [MAX_ROWS] 行：几百个 Thumb 会把页面拖慢
        val shown = all.take(MAX_ROWS)
        for (item in shown) {
            nodes.add(
                UiNode.Thumb(
                    title = item.name,
                    key = "beauty:emote:" + item.url,
                    summary = item.pack,
                    url = item.url,
                    items = listOf(
                        UiNode.Buttons.Item(label = "保存") {
                            saveOne(ctx, "表情_" + item.name, listOf(item.url))
                        },
                    ),
                ),
            )
        }
        if (all.size > shown.size) {
            nodes.add(UiNode.Note("只列出前 " + shown.size + " 张，其余已省略。"))
        }
        nodes.add(
            UiNode.Action(title = "清空本地表情", key = "beauty:emote_clear", summary = "") {
                com.bilipnp.app.feature.roam.LocalEmotes.clear()
                MenuKit.toast(ctx, "已清空")
                refresh()
            },
        )
        return nodes
    }

    /** 本地表情页一次最多渲染多少行。 */
    private const val MAX_ROWS = 60

    fun skinHome(ctx: Context, cl: ClassLoader): List<UiNode> {
        val nodes = ArrayList<UiNode>()
        nodes.add(UiNode.Switch(
            title = "启用自制主题",
            key = Prefs.K_ROAM_SKIN,
            summary = "",
            read = { Prefs.bool(Prefs.K_ROAM_SKIN) },
            write = { Prefs.putLocal(Prefs.K_ROAM_SKIN, it) },
        ))
        // 2026-11-10 用户：「皮肤页里面不需要显示什么当前：什么皮肤这个」——
        // 当前生效的主题已经由圆点亮着表达，这一行纯冗余，删掉。
        val items = com.bilipnp.app.feature.roam.ThemeLibrary.items()
        if (items.isEmpty()) {
            nodes.add(UiNode.Note("本地还没有保存的主题"))
        } else {
            // 2026-11-10 用户：「每一项皮肤改成圆点应用不要预览、应用，删除按钮放在和皮肤名一行在名字后面」。
            // ⇒ 一项一行：名字 + 删除（尾随按钮）+ 圆点。点整行/圆点即应用，不再有「预览」「应用」按钮。
            nodes.add(
                UiNode.Radio(
                    title = "",
                    key = "beauty:skin_radio",
                    summary = "",
                    options = items.map { it.name to it.name },
                    optionAction = { name ->
                        UiNode.Buttons.Item(label = "删除", danger = true) {
                            deleteSkin(ctx, name)
                        }
                    },
                    read = {
                        com.bilipnp.app.feature.roam.ThemeLibrary.currentName(ctx)
                    },
                    write = { name ->
                        val target = items.firstOrNull { it.name == name }
                        if (target != null) {
                            MenuKit.toast(ctx, "正在应用「" + name + "」…")
                            Thread {
                                val msg: String = runCatching {
                                    com.bilipnp.app.feature.roam.ThemeApplyFeature
                                        .apply(ctx, target.json) { }
                                    "已应用「" + name + "」"
                                }.getOrDefault("应用失败")
                                MenuKit.toast(ctx, msg)
                                refresh()
                            }.apply { isDaemon = true }.start()
                        }
                    },
                ),
            )
        }
        return nodes
    }

    /** 删除一条本地主题（2026-11-10：从列表里点名字后面的「删除」）。 */
    private fun deleteSkin(ctx: Context, name: String) {
        val show = {
            confirmDelete(ctx, name) { delFiles ->
                val ok = runCatching {
                    com.bilipnp.app.feature.roam.ThemeLibrary.delete(name)
                }.getOrDefault(false)
                MenuKit.toast(
                    ctx,
                    if (!ok) "删除失败"
                    else if (delFiles) "已彻底删除「" + name + "」"
                    else "已从列表移除",
                )
                refresh()
            }
        }
        // WebUI 的桥回调不一定在主线程 —— 弹框必须先回主线程。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) show()
        else android.os.Handler(android.os.Looper.getMainLooper()).post { show() }
    }

    // ---- 启动图 -----------------------------------------------------------

    /** 本地启动图库（2026-11-10）：选过的图都记下来，可随时切回。 */
    private const val K_SPLASH_LIST = "roam.splash_images"

    /** 一条启动图记录（2026-11-12：从纯 URL 升级成带名字与来源）。 */
    private data class SplashEntry(val url: String, val name: String, val source: String)

    /**
     * 读启动图列表。
     *
     * 兼容旧格式（纯字符串数组）与新格式（`{url,name,source}`）：
     * 旧记录没有名字，就用 URL 的文件名兜底。
     */
    private fun splashEntries(): List<SplashEntry> {
        val raw = Prefs.string(K_SPLASH_LIST)
        if (raw.isBlank()) return emptyList()
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<SplashEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
            if (o != null) {
                val u = o.optString("url")
                if (u.isBlank()) continue
                out.add(
                    SplashEntry(
                        u,
                        o.optString("name").ifBlank { fileNameOf(u) },
                        o.optString("source"),
                    ),
                )
            } else {
                val u = arr.optString(i, "")
                if (u.isNotBlank()) out.add(SplashEntry(u, fileNameOf(u), ""))
            }
        }
        return out
    }

    private fun fileNameOf(url: String): String {
        if (url.startsWith("data:")) return "本地图片"
        val n = url.substringBefore('?').substringAfterLast('/')
        return n.ifBlank { "启动图" }
    }

    private fun saveSplashEntries(list: List<SplashEntry>) {
        val arr = org.json.JSONArray()
        for (e in list) {
            arr.put(
                org.json.JSONObject().put("url", e.url).put("name", e.name).put("source", e.source),
            )
        }
        Prefs.putLocal(K_SPLASH_LIST, arr.toString())
    }

    private fun splashList(): List<String> = splashEntries().map { it.url }

    private fun saveSplashList(list: List<String>) {
        val old = splashEntries().associateBy { it.url }
        saveSplashEntries(list.map { old[it] ?: SplashEntry(it, fileNameOf(it), "") })
    }

    /**
     * 记一条启动图。
     *
     * @param name 显示名（本地图给文件名，卡面给卡名）
     * @param source 来源（「本地文件 · 路径」/「主题 · 名称」/「收藏集 · 名称」）
     */
    private fun rememberSplash(url: String, name: String = "", source: String = "") {
        if (url.isBlank()) return
        val list = splashEntries().toMutableList()
        list.removeAll { it.url == url }
        list.add(0, SplashEntry(url, name.ifBlank { fileNameOf(url) }, source))
        while (list.size > 30) list.removeAt(list.size - 1)
        saveSplashEntries(list)
    }

    /** 「当前启动图」行的 key。 */
    private const val K_SPLASH_CUR_NAME = "roam.splash_cur_name"
    private const val K_SPLASH_CUR_SOURCE = "roam.splash_cur_source"

    /**
     * 「启动图」子页（2026-11-12 重排）。
     *
     * 用户要求：
     * - 「选择本地图片」「选择 Logo 图片」改成**按钮放一行**；
     * - 启动图列表直接给**预览缩略图**，不要「预览」按钮；
     * - 标题不用「启动图 1/2」，直接显示**文件名**（本地图=本地文件名，卡面=原名称）；
     * - 每行还要显示**来源**（本地文件地址 / 主题名 / 收藏集名）；
     * - 列表放到**最下面**；开关类不再分两张卡片。
     */
    fun splashHome(ctx: Context, cl: ClassLoader): List<UiNode> {
        val nodes = ArrayList<UiNode>()
        nodes.add(
            UiNode.Switch(
                title = "替换启动图",
                key = Prefs.K_ROAM_SPLASH_IMAGE_ON,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_IMAGE_ON) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, it) },
            ),
        )
        nodes.add(
            UiNode.Switch(
                title = "替换启动 Logo",
                key = Prefs.K_ROAM_SPLASH_LOGO_ON,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_LOGO_ON) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_LOGO_ON, it) },
            ),
        )
        // 两个「选择」并排一行
        nodes.add(
            UiNode.Buttons(
                title = "",
                key = "beauty:splash_pick_row",
                summary = "",
                items = listOf(
                    UiNode.Buttons.Item(label = "选择本地图片") {
                        // 2026-11-12：直接弹系统图库；**取消时不写任何记录**
                        com.bilipnp.app.feature.roam.SplashAction
                            .promptImageDirect(ctx) { ok, msg ->
                                if (ok) {
                                    val url = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL)
                                    Prefs.putLocal(K_SPLASH_CUR_NAME, fileNameOf(url))
                                    Prefs.putLocal(K_SPLASH_CUR_SOURCE, "本地文件")
                                    rememberSplash(url, source = "本地文件")
                                }
                                MenuKit.toast(ctx, msg)
                                refresh()
                            }
                    },
                    UiNode.Buttons.Item(label = "选择 Logo 图片") {
                        com.bilipnp.app.feature.roam.SplashAction.promptLogo(ctx) { msg ->
                            MenuKit.toast(ctx, msg)
                            refresh()
                        }
                    },
                ),
            ),
        )
        nodes.add(
            UiNode.Switch(
                title = "强制满屏启动图",
                key = Prefs.K_ROAM_SPLASH_FORCE_FULL,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_FORCE_FULL) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_FORCE_FULL, it) },
            ),
        )
        nodes.add(
            UiNode.Switch(
                title = "开屏页背景色跟随深色模式",
                key = Prefs.K_ROAM_SPLASH_DARK_BG,
                summary = "",
                read = { Prefs.bool(Prefs.K_ROAM_SPLASH_DARK_BG) },
                write = { Prefs.putLocal(Prefs.K_ROAM_SPLASH_DARK_BG, it) },
            ),
        )
        // 2026-11-12 用户：「还是没有当前启动图这几个字」——
        //   标题固定写「当前启动图」，名称与来源放副标题，两者都不会再被空值吃掉。
        val curRaw = Prefs.string(Prefs.K_ROAM_SPLASH_IMAGE_URL)
        if (curRaw.isNotBlank()) {
            val localFile = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).let {
                java.io.File(java.io.File(it, "splash"), "image.img")
            }
            val previewUrl = when {
                curRaw == "local" && localFile.isFile -> "file://" + localFile.absolutePath
                else -> curRaw
            }
            val curName = Prefs.string(K_SPLASH_CUR_NAME)
                .ifBlank { splashEntries().firstOrNull { it.url != "local" }?.name.orEmpty() }
            val curSource = Prefs.string(K_SPLASH_CUR_SOURCE)
            // 2026-11-12 用户：「当前启动图不需要显示已开启三个字」
            val sub = buildString {
                if (curName.isNotBlank()) append(curName)
                if (curSource.isNotBlank()) {
                    if (isNotEmpty()) append(" · ")
                    append(curSource)
                }
            }
            nodes.add(
                UiNode.Thumb(
                    title = "当前启动图",
                    key = "beauty:splash_current",
                    summary = sub,
                    url = previewUrl,
                    items = emptyList(),
                ),
            )
        }
        // ---- 列表放最下面 ----
        val saved = splashEntries()
        if (saved.isEmpty()) {
            nodes.add(UiNode.Note("本地还没有保存的启动图"))
        } else {
            nodes.add(UiNode.Note("本地启动图库（" + saved.size + "）"))
            for (e in saved) {
                nodes.add(
                    UiNode.Thumb(
                        title = e.name,
                        key = "beauty:splash_row:" + e.url.hashCode(),
                        summary = e.source,
                        url = e.url,
                        items = listOf(
                            UiNode.Buttons.Item(label = "应用") {
                                Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, e.url)
                                Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, true)
                                MenuKit.toast(ctx, "已应用「" + e.name + "」")
                                refresh()
                            },
                            UiNode.Buttons.Item(label = "删除", danger = true) {
                                confirmDelete(ctx, e.name) {
                                    saveSplashEntries(splashEntries().filterNot { it.url == e.url })
                                    MenuKit.toast(ctx, "已移除")
                                    refresh()
                                }
                            },
                        ),
                    ),
                )
            }
            // 2026-11-12 用户：「清空本地启动图库选项就不要了」⇒ 删除该按钮
        }
        return nodes
    }

    // ---- 导入主题 ---------------------------------------------------------

    /** 粘贴框内容存在这个键里（确定按钮读它）。 */
    const val K_IMPORT_TEXT = "roam.import_text"

    fun importTheme(ctx: Context, cl: ClassLoader): List<UiNode> = listOf(
        UiNode.Text(
            title = "主题 JSON",
            key = K_IMPORT_TEXT,
            summary = "",
            hint = ThemeImportPolicy.HINT,
            enabledKey = null,
            lines = 6,
            read = { Prefs.string(K_IMPORT_TEXT) },
            write = { Prefs.putLocal(K_IMPORT_TEXT, it) },
        ),
        // 2026-11-10 用户：把「操作」两个字去掉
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
            ),
        ),
        UiNode.Note("导入后到「我的主题」里切换"),
    )

    // ---- 历史主题仓库 -----------------------------------------------------

    fun themeRepo(ctx: Context, cl: ClassLoader): List<UiNode> {
        val names = GarbColorOverride.repoNames()
        // 2026-11-10 用户：点进去就应该显示列表 —— 空列表时自动拉一次
        // ★ 2026-11-10 修「一直跳动」：拉取失败时 `names` 仍为空，旧写法会：
        //   拉 → 失败 → 置 false → refresh → 又是空 → 再拉 …… 无限循环。
        //   现在失败也记一个标记，本次进页面不再自动重试（要重试走「重新拉取列表」按钮）。
        if (names.isEmpty() &&
            !Prefs.bool("roam.repo_loading") &&
            !Prefs.bool("roam.repo_auto_failed")
        ) {
            Prefs.putLocal("roam.repo_loading", true)
            Thread {
                val list = runCatching { ThemeRepo.list() }.getOrDefault(emptyList())
                GarbColorOverride.saveRepoNames(list)
                Prefs.putLocal("roam.repo_loading", false)
                if (list.isEmpty()) {
                    Prefs.putLocal("roam.repo_auto_failed", true)
                    Logger.w("entry", "repo auto list empty -> stop auto retry")
                }
                Logger.i("entry", "repo auto list=" + list.size)
                if (list.isNotEmpty()) refresh()
            }.apply { isDaemon = true }.start()
        }

        val q = Prefs.string(K_REPO_QUERY).trim()
        val filtered = if (q.isEmpty()) names else names.filter { it.contains(q, true) }

        val nodes = ArrayList<UiNode>()
        // 搜索框 + 紧挨着的「搜索」按钮（2026-11-24）
        nodes.add(
            UiNode.SearchBox(
                title = "",
                key = K_REPO_QUERY,
                hint = "输入主题名关键词，留空列出全部",
                read = { Prefs.string(K_REPO_QUERY) },
                write = { Prefs.putLocal(K_REPO_QUERY, it) },
                onSearch = {
                    repoPage = 0
                    refresh()
                },
            ),
        )
        nodes.add(
            UiNode.MenuButtons(
                title = "",
                key = "beauty:repo_menu",
                items = listOf(
                    UiNode.MenuButtons.Item(
                        label = "重新拉取列表",
                        current = "",
                        options = emptyList(),
                        onPick = {
                            MenuKit.toast(ctx, "正在拉取…")
                            Prefs.putLocal("roam.repo_auto_failed", false)
                            Thread {
                                val list = runCatching { ThemeRepo.list() }.getOrDefault(emptyList())
                                GarbColorOverride.saveRepoNames(list)
                                Logger.i("entry", "repo list=" + list.size)
                                refresh()
                                MenuKit.toast(ctx, "拉到 " + list.size + " 个主题")
                            }.apply { isDaemon = true }.start()
                        },
                    ),
                ),
            ),
        )
        val pages = ((filtered.size + REPO_PAGE_SIZE - 1) / REPO_PAGE_SIZE).coerceAtLeast(1)
        var page = repoPage
        if (page !in 0 until pages) page = 0

        nodes.add(
            pagerRow(
                key = "beauty:repo_pager",
                page = page,
                pages = pages,
                onJump = { target ->
                    repoPage = target
                    MenuKit.toast(ctx, "第 " + (target + 1) + " 页")
                    refresh()
                },
                onInfo = { MenuKit.toast(ctx, "共 " + filtered.size + " 个主题") },
            ),
        )

        if (filtered.isEmpty()) {
            nodes.add(UiNode.Note("正在读取主题列表…"))
        } else {
            for (name in filtered.drop(page * REPO_PAGE_SIZE).take(REPO_PAGE_SIZE)) {
                nodes.add(
                    UiNode.Action(title = name, key = "beauty:repo:" + name, summary = "") {
                        MenuKit.toast(ctx, "正在下载「$name」…")
                        Thread {
                            MenuKit.toast(ctx, ThemeRepoAction.applyFromRepo(ctx, name))
                        }.apply { isDaemon = true }.start()
                    },
                )
            }
        }
        return nodes
    }

    // ---- 本地装扮库 -------------------------------------------------------

    /** 每页显示多少套（2026-11-10 加分页）。 */
    private const val PAGE_SIZE = 20

    /** 搜索框节点 key（内存搜索词专用，见 [skinQuery]）。 */
    private const val K_SKINLIB_QUERY_MEM = "beauty:skinlib_query_mem"

    /** 收藏集搜索框节点 key（同样只放内存）。 */
    private const val K_DCARD_QUERY_MEM = "beauty:dcard_query_mem"

    /** 收藏集搜索词（内存，不落盘）。 */
    @Volatile private var dcardQuery: String = ""

    /** 历史主题仓库：每页条数 / 页码 / 搜索词。 */
    private const val REPO_PAGE_SIZE = 20
    @Volatile private var repoPage = 0
    private const val K_REPO_QUERY = "roam.repo_query"

    /** 当前页码（0 起）—— 放内存里，避免被配置白名单/类型问题卡住。 */
    @Volatile private var skinPage = 0

    /**
     * 搜索词**只放内存**（2026-11-11 用户：
     * 「看了只有两页是搜索框有文字，这个应该自动清除啊」）。
     *
     * 早先存在 `roam.skinlib_query` 里，于是上次搜过的词会一直留着 ——
     * 下次进「本地装扮库」只看到几条，看起来像"库只剩两页了"。
     * 现在改进程内变量：重启宿主 / 重开菜单就是全量列表。
     */
    @Volatile private var skinQuery: String = ""

    /** 一次性把历史遗留的持久化搜索词清掉（只跑一次）。 */
    private var skinQueryPurged = false
    private fun purgeSkinQueryOnce() {
        if (skinQueryPurged) return
        skinQueryPurged = true
        if (Prefs.string(GarbColorOverride.K_SKINLIB_QUERY).isNotBlank()) {
            Prefs.putLocal(GarbColorOverride.K_SKINLIB_QUERY, "")
        }
        if (Prefs.string(K_DCARD_QUERY).isNotBlank()) {
            Prefs.putLocal(K_DCARD_QUERY, "")
        }
    }

    /** 本地装扮库的完整 id 列表（排序后），供「索引本页」按页取用。 */
    private fun skinLibIds(ctx: Context): List<Long> {
        val all = LinkedHashMap<Long, String>()
        for (item in SkinIndex.all(ctx)) all[item.id] = item.name
        for (e in SkinMall.cached()) if (!all.containsKey(e.id)) all[e.id] = e.name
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
        Thread {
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
        }.apply { isDaemon = true }.start()
    }

    /** 逐套抓详情并写进部件索引，返回本次新索引的数量。 */
    private fun indexSuits(ctx: Context, ids: List<Long>): Int {
        var n = 0
        for (id in ids) {
            if (PartIndex.partsOf(ctx, id).isNotBlank()) continue
            val d = com.bilipnp.app.feature.roam.GarbCrawler.fetchDetail(id) ?: continue
            PartIndex.record(ctx, id, d.toString())
            n++
            runCatching { Thread.sleep(120) }
        }
        return n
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
        // 刷新目录 / 排序 / 筛选：并排一行
        nodes.add(
            UiNode.MenuButtons(
                title = "",
                key = "beauty:skinlib_menu",
                items = listOf(
                    UiNode.MenuButtons.Item(
                        label = "刷新目录",
                        current = "",
                        options = emptyList(),
                        onPick = {
                            MenuKit.toast(ctx, "正在拉取在线目录（约 1 分钟）…")
                            Thread {
                                val before = SkinMall.count()
                                val got = SkinMall.fetchCatalog(200)
                                SkinMall.merge(got)
                                val after = SkinMall.count()
                                Logger.i("entry", "skinlib fetch got=" + got.size + " before=$before after=$after")
                                refresh()
                                MenuKit.toast(ctx, "本次拉到 " + got.size + " 条，新增 " + (after - before) + " 套（总计 " + after + "）")
                            }.apply { isDaemon = true }.start()
                        },
                    ),
                    UiNode.MenuButtons.Item(
                        label = "排序",
                        current = com.bilipnp.app.feature.roam.CatalogSort
                            .labelOf(Prefs.int(Prefs.K_SKINLIB_SORT, 0)),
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
                        current = partLabel,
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
                nodes.add(
            UiNode.Note(
                "在线 " + SkinMall.count() + " 套 · 本地 " + SkinIndex.count(ctx) + " 套" +
                    (if (q.isEmpty()) "" else " · 搜索「$q」") +
                    " · 排序 " + com.bilipnp.app.feature.roam.CatalogSort
                    .labelOf(Prefs.int(Prefs.K_SKINLIB_SORT, 0)) +
                    " · 筛选 " + partLabel +
                    (if (partKey.isEmpty()) "" else "（已索引 " + PartIndex.indexedCount(ctx) + " 套" +
                        (if (indexingAll) "，索引中…" else "") + "）"),
            ),
        )

        val all = LinkedHashMap<Long, String>()
        for (item in SkinIndex.all(ctx)) all[item.id] = item.name
        for (e in SkinMall.cached()) if (!all.containsKey(e.id)) all[e.id] = e.name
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
                key = "beauty:skinlib_pager",
                page = page,
                pages = pages,
                onJump = { target ->
                    skinPage = target
                    MenuKit.toast(ctx, "第 " + (target + 1) + " 页")
                    refresh()
                },
                onInfo = { MenuKit.toast(ctx, "共 " + filtered.size + " 套") },
            ),
        )

        val slice = filtered.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        if (slice.isEmpty()) {
            nodes.add(UiNode.Note("没有匹配的装扮"))
        } else {
            for ((id, name) in slice) {
                // 2026-11-10 用户：点条目不再直接应用，进详情子页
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
     * 详情缓存（2026-11-10 第二轮重做）：**每套一个文件**。
     *
     * 用户：「有些主题点开一是显示加载，重新加载和返回上一页还一直跳动」。
     *
     * 根因有两条，都出在旧实现「所有详情塞进一个 Prefs 字符串」：
     * 1. `suit/detail` 一份响应 ~38KB，`Prefs` 单值上限 256KB ⇒ **缓存到第 7 套左右就写不进去了**
     *    （`putLocal` 静默丢弃），这套主题此后永远「正在加载」；
     * 2. 加载失败/没写进去时，`skinDetail` 每次渲染都开一个新线程重抓，抓完又 `refresh()`
     *    → 页面重绘 → 还是空 → 再抓……**无限循环**，表现就是一直闪、一直在跳。
     *
     * 现在：
     * - 缓存落到 `files/bilipnp/detail/<id>.json`（无大小上限，一次写一个文件）；
     * - 每套最多抓一次（[detailInflight]），失败记进 [detailFailed]，
     *   页面显示「抓取失败 + 重新抓取」而不是自动重试；
     * - 只在**真的抓到**时才 `refresh()`。
     */
    private fun detailDir(ctx: Context): java.io.File =
        java.io.File(ctx.filesDir, "bilipnp/detail")

    private fun detailFile(ctx: Context, id: Long): java.io.File =
        java.io.File(detailDir(ctx), "$id.json")

    private fun readDetail(ctx: Context, id: Long): String {
        val f = detailFile(ctx, id)
        if (!f.isFile || f.length() == 0L) {
            // 兼容旧版：早期把详情存在 Prefs 里，读一次就迁移过来
            val legacy = readLegacyDetail(id)
            if (legacy.isNotBlank()) {
                runCatching { writeDetail(ctx, id, legacy) }
                return legacy
            }
            return ""
        }
        return runCatching { f.readText() }.getOrDefault("")
    }

    private fun writeDetail(ctx: Context, id: Long, json: String) {
        runCatching {
            val dir = detailDir(ctx)
            dir.mkdirs()
            val f = detailFile(ctx, id)
            f.writeText(json)
            // 顺便把超过 20 套的旧文件清掉，避免无限增长
            val files = dir.listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
            files.drop(20).forEach { runCatching { it.delete() } }
            // 顺手把「这套包含哪些部件」记进索引，供本地装扮库筛选
            runCatching { PartIndex.record(ctx, id, json) }
        }.onFailure { Logger.w("entry", "detail cache write failed " + it.javaClass.simpleName) }
    }

    private fun clearDetail(ctx: Context, id: Long) {
        runCatching { detailFile(ctx, id).delete() }
        runCatching { clearLegacyDetail(id) }
    }

    /** 旧版缓存（单键 JSON），只用于一次性迁移。 */
    private const val K_DETAIL_CACHE = "roam.detail_cache"

    private fun readLegacyDetail(id: Long): String {
        val raw = Prefs.string(K_DETAIL_CACHE)
        if (raw.isBlank()) return ""
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return ""
        return obj.optString(id.toString())
    }

    private fun clearLegacyDetail(id: Long) {
        val raw = Prefs.string(K_DETAIL_CACHE)
        if (raw.isBlank()) return
        val obj = runCatching { org.json.JSONObject(raw) }.getOrNull() ?: return
        runCatching { obj.remove(id.toString()) }
        Prefs.putLocal(K_DETAIL_CACHE, obj.toString())
    }

    /** 正在抓取的 id（防重复线程）。 */
    private val detailInflight = java.util.Collections.synchronizedSet(HashSet<Long>())

    /** 抓取失败过的 id（不再自动重试，等用户点「重新抓取」）。 */
    private val detailFailed = java.util.Collections.synchronizedSet(HashSet<Long>())

    /**
     * 后台抓一次详情；成功才刷新页面。
     *
     * @return true = 这次真的起了抓取（调用方照常显示「正在加载」）；
     *         false = 已在抓 / 已失败过（调用方显示失败页或继续等）
     */
    /** 详情接口确认“没有内容”的 id（持久化），列表里不再展示。 */
    private fun badIdSet(): MutableSet<Long> =
        Prefs.string("roam.skinlib.badids").split(',')
            .mapNotNull { it.trim().toLongOrNull() }.toMutableSet()

    private fun markBadId(id: Long) {
        val s = badIdSet()
        if (s.add(id)) Prefs.putLocal("roam.skinlib.badids", s.joinToString(","))
    }

    private fun fetchDetailOnce(ctx: Context, id: Long): Boolean {
        if (id in detailInflight || id in detailFailed) return false
        detailInflight.add(id)
        Thread {
            val detail = runCatching { GarbCrawler.fetchDetail(id) }.getOrNull()
            // 有 suit_items 或顶层 properties 才算有内容；否则标记为坏条目
            val hasContent = detail != null && (
                detail.optJSONObject("suit_items") != null ||
                    detail.optJSONObject("properties") != null ||
                    detail.optJSONObject("data")?.optJSONObject("suit_items") != null
                )
            val ok = hasContent
            Logger.i("entry", "detail fetch id=$id ok=$ok len=" + (detail?.toString()?.length ?: -1))
            if (ok) {
                writeDetail(ctx, id, detail.toString())
                detailFailed.remove(id)
            } else {
                detailFailed.add(id)
                markBadId(id)
            }
            detailInflight.remove(id)
            // ★ 只有抓到才刷新；失败不刷新（否则「刷新 → 还是空 → 再抓」无限循环）
            if (ok) refresh()
        }.apply { isDaemon = true }.start()
        return true
    }

    /**
     * 装扮详情（2026-11-10 改版）：**每个部件分类一行**，右侧显示数量，点进去才是具体条目。
     *
     * 用户原话：「装扮库里点开皮肤应该改成显示收藏集、卡面背景、表情包等等这些条目
     * 多张的不单独一个个显示，应该点进去再显示有几个并显示缩略图和应用和保存按钮，
     * 外面就不要应用和保存按钮了」。
     *
     * ⇒ 本页只做**分类索引**（不再有应用/保存按钮），条目在 [skinCat] 里。
     */
    fun skinDetail(ctx: Context, cl: ClassLoader, id: Long): List<UiNode> {
        if (id <= 0L) return listOf(UiNode.Note("装扮 id 无效"))
        val cached = readDetail(ctx, id)
        if (cached.isBlank()) {
            val started = fetchDetailOnce(ctx, id)
            val reload = UiNode.Action(
                title = "重新抓取", key = "beauty:detail_reload", summary = "",
            ) {
                detailFailed.remove(id)
                fetchDetailOnce(ctx, id)
                refresh()
            }
            return if (started) {
                listOf(UiNode.Note("正在加载 #$id 的详情…"), reload)
            } else {
                listOf(
                    UiNode.Note("这套装扮的详情没抓到（网络或接口问题）。点下面重新抓取，不会自动重试。"),
                    reload,
                )
            }
        }

        val detail = runCatching { org.json.JSONObject(cached) }.getOrNull()
            ?: return listOf(UiNode.Note("详情解析失败"))

        val nodes = ArrayList<UiNode>()
        val policy = com.bilipnp.app.feature.roam.GarbDetailPolicy
        val name = policy.nameOf(detail).ifBlank { "装扮 #$id" }
        nodes.add(UiNode.Note(name))

        // ★ 2026-11-10 用户：「有些没有数据是真的官方下架了么？」
        //   实测详情接口只有三种形态（见 GarbDetailPolicy 的 KDoc）：
        //   ① 套装（有 suit_items）② 单品（顶层 properties 就是皮肤）③ 空壳（真没数据）。
        //   旧代码只认 ①，②③ 一律报「suit_items 缺失」，所以看起来"全是没数据"。
        val suit = policy.suitItemsOf(detail)?.takeIf { it.length() > 0 }
            ?: policy.singleAsSuit(detail)
        if (suit == null) {
            nodes.add(UiNode.Note(policy.reason(detail)))
            nodes.add(
                UiNode.Buttons(
                    title = "",
                    key = "beauty:detail_dead",
                    summary = "",
                    items = listOf(
                        UiNode.Buttons.Item(label = "重新抓取") {
                            clearDetail(ctx, id)
                            detailFailed.remove(id)
                            fetchDetailOnce(ctx, id)
                            refresh()
                        },
                        UiNode.Buttons.Item(label = "返回上一页", danger = false) {
                            // 交给页面自己的返回（WebUI 会把这条当成动作，这里只是提示）
                            MenuKit.toast(ctx, "点顶部的「返回上一页」回列表")
                        },
                    ),
                ),
            )
            return nodes
        }
        if (policy.classify(detail) == com.bilipnp.app.feature.roam.GarbDetailPolicy.Kind.SINGLE) {
            nodes.add(
                UiNode.Note(
                    "这是「单品」装扮（没有分部件），皮肤数据直接可用；下面按分类列出。",
                ),
            )
        }
        for (cat in suit.keys()) {
            val arr = suit.optJSONArray(cat) ?: continue
            if (arr.length() == 0) continue
            val label = CAT_LABEL[cat] ?: cat
            // 2026-11-10：数量必须和分类页里的条目数**完全一致**，否则用户点进去
            // 看到 8 条、外面写 16 个。统一走 categoryEntries() 数。
            val count = categoryEntries(ctx, id, cat, arr, "").size
            val tags = ArrayList<String>()
            if (cat in APPLY_CATS) tags.add("可应用")
            if (cat in SAVE_CATS) tags.add("可保存")
            nodes.add(
                UiNode.Nav(
                    title = label,
                    key = "beauty:detail_cat:" + cat,
                    summary = count.toString() + " 个" +
                        (if (tags.isEmpty()) "" else " · " + tags.joinToString("/")),
                    pageId = MenuKit.PAGE_SKIN_CAT_PREFIX + id + ":" + cat,
                ),
            )
        }
        nodes.add(
            UiNode.Action(title = "重新抓取详情", key = "beauty:detail_reload2", summary = "") {
                clearDetail(ctx, id)
                detailFailed.remove(id)
                fetchDetailOnce(ctx, id)
                refresh()
            },
        )
        return nodes
    }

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
                        // ★ 2026-11-12 用户：「保存是下载到相册」——
                        //   保存**只管下载**，不进本地表情库、不算「已应用」。
                        //   （表情入库 / 上表情面板的唯一入口是「应用」。）
                    },
                ),
            )
        }
        if (nodes.isEmpty()) nodes.add(UiNode.Note("这一套没有该部件"))
        return nodes
    }

    /** 缩略图行（2026-11-10）：有图给缩略图，没图也保留一行文字 + 按钮。 */
    private fun thumbRow(
        ctx: Context,
        title: String,
        url: String,
        canApply: Boolean,
        canSave: Boolean,
        onApply: () -> Unit,
        onSave: () -> Unit,
    ): UiNode {
        val items = ArrayList<UiNode.Buttons.Item>()
        if (canApply) items.add(UiNode.Buttons.Item(label = "应用") { onApply() })
        if (canSave) items.add(UiNode.Buttons.Item(label = "保存") { onSave() })
        val tags = ArrayList<String>()
        if (canApply) tags.add("可应用")
        if (canSave) tags.add("可保存")
        return UiNode.Thumb(
            title = title,
            key = "beauty:cat_thumb:" + title,
            summary = tags.joinToString("/"),
            url = url,
            items = items,
        )
    }

    /**
     * 翻页行（2026-11-10 用户：首页 / 上一页 / 页码 / 下一页 / 末页，用图形按钮省空间）。
     *
     * 标签用符号：⏮ ◀ ▮N/M▮ ▶ ⏭ —— 一行放下，不占地方。
     */
    private fun pagerRow(
        key: String,
        page: Int,
        pages: Int,
        onJump: (Int) -> Unit,
        onInfo: () -> Unit,
    ): UiNode = UiNode.Buttons(
        title = "",
        key = key,
        summary = "",
        items = listOf(
            UiNode.Buttons.Item(label = "⏮") { if (page > 0) onJump(0) },
            UiNode.Buttons.Item(label = "◀") { if (page > 0) onJump(page - 1) },
            UiNode.Buttons.Item(label = (page + 1).toString() + "/" + pages) { onInfo() },
            UiNode.Buttons.Item(label = "▶") { if (page < pages - 1) onJump(page + 1) },
            UiNode.Buttons.Item(label = "⏭") { if (page < pages - 1) onJump(pages - 1) },
        ),
    )

    /**
     * 每类部件的**缩略图优先键** —— 已抽到 [com.bilipnp.app.feature.roam.GarbImageKeys]。
     *
     * 为什么必须这样（2026-11-10 用户：「收藏集卡面显示的缩略图不对……卡面背景也是感觉
     * 不太对。空间背景显示的第一张感觉不太对」）：
     * `suit/detail` 的 properties 里混着 `image_preview_small`（小预览）和
     * `fan_no_image`（粉丝牌图标），`JSONObject` 键序不保证，按"所有 http 图"收就会抓错。
     * 现在按分类的明确优先顺序取第一张，空间背景按横/竖「组」拆。
     */
    private fun collectUrls(cat: String, props: org.json.JSONObject): List<String> =
        com.bilipnp.app.feature.roam.GarbImageKeys.images(cat, props)

    /** 空间背景：第 index 组（0 起）的横/竖图。 */
    private fun spaceBgPair(props: org.json.JSONObject, index: Int): Pair<String, String> =
        com.bilipnp.app.feature.roam.GarbImageKeys.spacePairs(props)
            .getOrNull(index) ?: ("" to "")

    /** 这套空间背景有几组。 */
    private fun spaceBgCount(props: org.json.JSONObject): Int =
        com.bilipnp.app.feature.roam.GarbImageKeys.spacePairs(props).size

    /** 一个「可展示条目」：标题 + 缩略图 + 应用/保存要用的载荷。 */
    private class Entry(
        val title: String,
        val thumb: String,
        val saveUrls: List<String>,
        val onApply: () -> Unit,
    )

    /**
     * 把一个部件分类拆成**可见条目**（2026-11-10）。
     *
     * - `space_bg`：一组横+竖图算一条（最多 8 条），缩略图用横图；
     * - 其它分类：一个 item 算一条，缩略图按 [CAT_IMAGE_KEYS] 挑。
     */
    private fun categoryEntries(
        ctx: Context,
        id: Long,
        cat: String,
        arr: org.json.JSONArray,
        detailName: String,
    ): List<Entry> {
        val label = CAT_LABEL[cat] ?: cat
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val props = item.optJSONObject("properties") ?: continue
            val itemName = item.optString("name").trim().ifBlank { label }
            // 显示名：一套装扮里同类部件往往同名，带序号才分得清
            val nameWithIndex =
                if (arr.length() > 1) itemName + " " + (i + 1) + "/" + arr.length() else itemName
            if (cat == "space_bg") {
                val n = spaceBgCount(props)
                for (k in 0 until n) {
                    val (land, port) = spaceBgPair(props, k)
                    val urls = listOf(land, port).filter { it.startsWith("http") }
                    out.add(
                        Entry(
                            title = nameWithIndex + " · 第 " + (k + 1) + "/" + n + " 组",
                            thumb = land,
                            saveUrls = urls,
                            onApply = { applyOne(ctx, id, cat, props, item, k) },
                        ),
                    )
                }
                continue
            }
            val urls = collectUrls(cat, props)
            // 2026-11-11 用户：「表情包点保存都只有一张保存，应该是有一套的表情包啊？」
            //   emoji_package 的 properties 里有 `item_emoji_list`（整包 20 张），
            //   旧实现只存了包封面 `image` 一张。
            val saveUrls = if (cat == "emoji_package") {
                val pack = com.bilipnp.app.feature.roam.GarbImageKeys
                    .emojiPackImages(props)
                if (pack.isNotEmpty()) pack else urls
            } else {
                urls
            }
            val emoteCount =
                if (cat == "emoji_package") saveUrls.size else 0
            out.add(
                Entry(
                    title = if (emoteCount > 0) nameWithIndex + " · " + emoteCount + " 个表情" else nameWithIndex,
                    // 缩略图用「展示用方图」，保存仍用原图（两者键不同，见 GarbImageKeys）
                    thumb = com.bilipnp.app.feature.roam.GarbImageKeys
                        .cover(cat, props),
                    saveUrls = saveUrls,
                    onApply = { applyOne(ctx, id, cat, props, item, 0) },
                ),
            )
        }
        return out
    }

    private fun applyOne(
        ctx: Context,
        id: Long,
        cat: String,
        props: org.json.JSONObject,
        item: org.json.JSONObject,
        imageIndex: Int,
    ) {
        Thread {
            val msg = runCatching {
                when (cat) {
                    "skin" -> {
                        ThemeApplyFeature.applyFromProps(ctx, id, "", props) { }
                        // 2026-11-10 用户：「应用上肯定是保存本地啊」——应用即入库
                        runCatching {
                            val garbNow = Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB)
                            if (garbNow.isNotBlank()) {
                                com.bilipnp.app.feature.roam.ThemeLibrary
                                    .save(garbNow, "装扮#" + id)
                            }
                        }
                        "已应用并保存到本地"
                    }
                    "pendant" -> {
                        // 2026-11-13：原来只认 image_avatar / garb_avatar，挂件 properties
                        // 若用别的键（image / image_preview）就拿不到 url → 写空值 →
                        // 功能永远 enabled=false，表现就是「点了应用没变化」。
                        // 现在按 GarbImageKeys 的挂件优先键取（宽松判定，不卡扩展名）。
                        val keys = com.bilipnp.app.feature.roam.GarbImageKeys
                        val url = keys.normalize(
                            keys.cover("pendant", props)
                                .ifBlank { props.optString("image_enhance") }
                                .ifBlank { props.optString("image") }
                                .ifBlank { props.optString("garb_avatar") }
                                .ifBlank { props.optString("image_avatar") },
                        )
                        if (!url.startsWith("http") || url.contains("/bfs/face/")) {
                            "这套没有可用的挂件图（properties 里只有默认头像占位）"
                        } else {
                            Prefs.putLocal(PendantFeature.K_PENDANT_URL, url)
                            Prefs.putLocal(PendantFeature.K_PENDANT_ON, true)
                            rememberCat(
                                "pendant",
                                item.optString("name").ifBlank { "头像挂件" },
                                url,
                            )
                            Logger.i("entry", "pendant applied img=" + url.take(110))
                            "已应用头像框（重启哔哩哔哩生效）"
                        }
                    }
                    "loading" -> applyLocalGarb(ctx, "loading", props, item)
                    "comment_bg" -> applyLocalGarb(ctx, "comment_bg", props, item)
                    "play_icon" -> applyLocalGarb(ctx, "play_icon", props, item)
                    "thumbup" -> applyLocalGarb(ctx, "thumbup", props, item)
                    "space_bg" -> {
                        // 2026-11-10：写进当前主题的 suit_items，由宿主自己渲染
                        // 2026-11-12：同时记本地列表（名称 + 来源 = 装扮名），
                        //   页面顶部「当前空间头图」行才有东西可显示。
                        // ★ 2026-11-13：**服务端字段本地写不渲染**（要大会员），
                        //   「应用不生效」就是这条路径只写了 suit_items。现在必须
                        //   走本地文件 + SpaceCoverOverride（只自己可见）。
                        val land = props.optString("image${imageIndex + 1}_landscape")
                            .ifBlank { props.optString("image${imageIndex + 1}_portrait") }
                        applySpaceBgNow(
                            ctx,
                            land,
                            item.optString("name").ifBlank { "空间头图" } +
                                " 第 " + (imageIndex + 1) + " 张",
                        )
                    }
                    "emoji_package", "emoji" -> {
                        // ★ 2026-11-12 用户定案：「官方表情列表发不了表情，用我们的表情列表替代」
                        //   ⇒ **应用 = 收进模块自己的表情面板**（长按输入框表情按钮呼出的那个），
                        //   不再碰官方 `/x/emote/*` 接口，也不再往 suit_items 里塞。
                        // 2026-11-12 用户：「应用上显示只有1张缩略图」——
                        //   先按 properties（item_emoji_list）取整套；取不到再按 item 的
                        //   `items[]` 逐张取；都没有才退到封面。
                        val packName = item.optString("name").ifBlank { "表情包" }
                        val keys = com.bilipnp.app.feature.roam.GarbImageKeys
                        val urls = keys.emojiPackImagesOfItem(item).ifEmpty { collectUrls(cat, props) }
                        val names = keys.emojiPackNamesOfItem(item)
                        com.bilipnp.app.core.util.Logger.i(
                            "entry", "emoji apply: pack=$packName urls=${urls.size} names=${names.size}",
                        )
                        if (urls.isEmpty()) {
                            "这个表情包没有可用图片"
                        } else {
                            com.bilipnp.app.feature.roam.LocalEmotes
                                .remember(packName, urls, names)
                            // 2026-11-12 用户：「应用到表情面板就只显示一张缩略图」——
                            //   本地表情库要存**整套**；同时把整套 URL 记进
                            //   `roam.list.emoji`，这样「我的主题 → 表情包 → 应用」能原样还原。
                            saveEmojiPackRecord(packName, urls, names)
                            Prefs.putLocal("roam.emoji_applied_pack", packName)
                            MenuKit.toast(ctx, "已应用「$packName」到本地表情面板（长按输入框表情按钮）")
                            "已应用「" + packName + "」· " + urls.size + " 个表情"
                        }
                    }
                    "card" -> {
                        // 动态卡片页 / 收藏集 card 分类：直接应用为动态卡片。
                        // ★ 2026-11-22：原实现 `askCardTarget()` 里 `AlertDialog.show()` 是异步的，
                        //   返回时 pick 永远还是默认 "card" ——「评论背景」那个选择根本来不及生效。
                        //   现在按分类直达：card = 动态卡片，card_bg = 评论背景。
                        applyLocalGarb(ctx, "card", props, item)
                    }
                    "card_bg" -> {
                        // B 站套装里 card_bg 就是「评论背景」（972×162 横带）
                        applyLocalGarbAs(ctx, "comment_bg", props, item, "card_bg")
                    }
                    else -> "「" + (CAT_LABEL[cat] ?: cat) + "」暂不支持应用"
                }
            }.getOrDefault("应用失败")
            MenuKit.toast(ctx, msg.toString())
        }.apply { isDaemon = true }.start()
    }

    /** 卡面图 → 启动页（走模块自己的启动图替换）。 */
    @Suppress("unused")
    private fun applyCardAsSplash(ctx: Context, url: String): String {
        Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, url)
        Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, true)
        rememberSplash(url)
        return "已应用到启动页"
    }

    /**
     * 同一套装里 `card` 常有两个 item：
     * - 粉丝卡（名字带「粉丝」，`image` 438×132，带 `image_preview_small`）——
     *   右侧图案 + 左侧背景一直延伸到编号下面，就是官方带编号样式；
     * - 普通卡（`image` 180×102，只有一小块徽标）。
     * 名字对不上时优先选粉丝卡，避免应用成「只有缩略图」的普通卡。
     */
    private fun pickWidestItem(arr: org.json.JSONArray): org.json.JSONObject? {
        val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        return items.firstOrNull { it.optString("name").contains("粉丝") }
            ?: items.firstOrNull {
                it.optJSONObject("properties")?.optString("image_preview_small").orEmpty().isNotBlank()
            }
            ?: items.firstOrNull()
    }

    /** 按指定分类应用（复用 applyLocalGarb，只是换 canon 分类）。 */
    private fun applyLocalGarbAs(
        ctx: Context,
        cat: String,
        props: org.json.JSONObject,
        item: org.json.JSONObject,
        suitCat: String,
    ): String = applyLocalGarb(ctx, cat, props, item, suitCat)

    /**
     * 旧记录只有缩略图，按名字回查 `suit/detail` 拿原始 item 再应用。
     * card → `card.image`（438×132 带背景）；comment_bg → `card_bg.image`（972×162）；
     * thumbup → preview + image_ani(.bin) 全量。
     */
    private fun applyCatalogItem(ctx: Context, cat: String, name: String): String? {
        return runCatching {
            val key = if (cat == "comment_bg") "card_bg" else cat
            val all = com.bilipnp.app.feature.roam.SkinMall.cached()
            val hit = all.firstOrNull { it.name == name }
            val idx = com.bilipnp.app.feature.roam.SkinIndex.all(ctx)
            val id = hit?.id
                ?: idx.firstOrNull { it.name == name }?.id
                ?: idx.firstOrNull { it.name.contains(name) || name.contains(it.name) }?.id
            com.bilipnp.app.core.util.Logger.i(
                "entry",
                "catalog lookup cat=$cat name=$name size=${all.size} idx=${idx.size} " +
                    "hit=${hit?.id} id=$id sample=${all.take(3).joinToString("|") { it.name }}",
            )
            if (id == null) return@runCatching null
            val detail = com.bilipnp.app.feature.roam.GarbCrawler
                .fetchDetail(id)
            com.bilipnp.app.core.util.Logger.i(
                "entry", "catalog detail id=$id got=${detail != null}",
            )
            if (detail == null) return@runCatching null
            val arr = detail.optJSONObject("suit_items")?.optJSONArray(key)
                ?: return@runCatching null
            val item = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .firstOrNull { it.optString("name").ifBlank { name } == name }
                ?: pickWidestItem(arr)
                ?: arr.optJSONObject(0) ?: return@runCatching null
            val props = item.optJSONObject("properties") ?: return@runCatching null
            com.bilipnp.app.core.util.Logger.i(
                "entry",
                "catalog apply cat=$cat name=$name id=$id item=${item.optString("name")} " +
                    "image.len=${props.optString("image").length}",
            )
            if (cat == "comment_bg") {
                applyLocalGarbAs(ctx, "comment_bg", props, item, key)
            } else {
                applyLocalGarb(ctx, cat, props, item, key)
            }
        }.getOrNull()
    }
}
