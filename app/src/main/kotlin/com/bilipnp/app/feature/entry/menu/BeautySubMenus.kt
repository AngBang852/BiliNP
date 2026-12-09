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
import com.bilipnp.app.feature.roam.SkinLibraryStore
import com.bilipnp.app.feature.roam.SkinMall
import com.bilipnp.app.feature.roam.DCardLibraryStore
import com.bilipnp.app.feature.roam.ThemeApplyFeature
import com.bilipnp.app.feature.roam.ThemeImportPolicy
import com.bilipnp.app.feature.roam.ThemeRepoAction
import com.bilipnp.app.feature.roam.sync.SyncEngine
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
        val px = { v: Int -> com.bilipnp.app.ui.nativeui.NativeUi.px(ctx, v) }
        // ★ 2026-12-06 用户两轮反馈：
        //   ① 「删除框位置不对，没有和文字对齐、挨着」——带 text 的 CheckBox 在宿主主题下
        //      按钮/文字基线各走各的，再加 48px 左内边距，看起来勾选框缩在左边、文字很远；
        //   ② 「删除框和文字都没和上面的标题对齐」——对话框内容面板的左右内边距与标题
        //      不是同一个值，固定 padding 对不齐。
        //   现在：CheckBox(无文字) + TextView 横向行，垂直居中、6dp 间距；对话框 show 之后
        //   用标题（android.R.id.alertTitle）的窗口 X 与行的窗口 X 求差，整体 translationX
        //   对齐 —— 不依赖具体主题的 padding 数值。
        val check = android.widget.CheckBox(
            com.bilipnp.app.ui.nativeui.UiTheme.controlContext(ctx),
        ).apply {
            text = ""
            minimumWidth = px(24)
            minimumHeight = px(24)
            buttonTintList = com.bilipnp.app.ui.nativeui.FeatureOverview.checkedColors(ctx)
        }
        val label = android.widget.TextView(ctx).apply {
            text = "彻底删除本地文件"
            textSize = 14f
            setTextColor(com.bilipnp.app.ui.nativeui.UiTheme.text(ctx))
        }
        val box = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = px(48)
            setPadding(0, px(4), 0, 0)
            addView(check, android.widget.LinearLayout.LayoutParams(px(24), px(24)))
            addView(
                label,
                android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = px(6) },
            )
            setOnClickListener { check.performClick() }
        }
        // 2026-11-12 用户：「点删除没反应」——弹框本身可能失败（ctx 不是 Activity /
        // 主题不兼容），原来被 runCatching 吞掉，什么都不发生。
        // 现在：弹不出来就按「只从列表移除」直接执行，保证删除一定生效。
        val shown = runCatching {
            val dialog = android.app.AlertDialog.Builder(ctx, host)
                .setTitle("删除「$what」")
                .setView(box)
                .setPositiveButton("删除") { _, _ -> onDone(check.isChecked) }
                .setNegativeButton("取消", null)
                .create()
            dialog.setOnShowListener {
                // 布局完成后再对齐：标题的左缘（窗口坐标）− 行的左缘 = 需要平移的距离。
                box.post {
                    runCatching {
                        // AlertDialog 的标题 id 是 framework 内部的 `alertTitle`（不在
                        // android.R.id 里），运行时按名字查；查不到再退回公开的 android.R.id.title。
                        val res = ctx.resources
                        val titleId = res.getIdentifier("alertTitle", "id", "android")
                            .takeIf { it != 0 } ?: android.R.id.title
                        val title = dialog.findViewById<android.view.View>(titleId)
                        if (title != null && title.width > 0) {
                            val t = IntArray(2); title.getLocationInWindow(t)
                            val b = IntArray(2); box.getLocationInWindow(b)
                            val delta = t[0] - b[0]
                            if (delta != 0) box.translationX = delta.toFloat()
                        }
                    }
                }
            }
            dialog.show()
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
        // ★★ 2026-12-07 用户：「我开关关了怎么还替换头图呢？」——**根因**：
        //   这一行对 `space_bg` 写的是通用键 `roam.on.space_bg`，而功能读的是
        //   `roam.space_bg_local_on`，两键互不相干 ⇒ 关开关不生效。
        //   现在 `space_bg` 的开关**同时写两个键**（页面键 + 功能键），
        //   保证关掉即停、打开即用。
        val onKey = when (cat) {
            "pendant" -> PendantFeature.K_PENDANT_ON
            "space_bg" -> com.bilipnp.app.feature.roam.SpaceCoverOverride.K_ON
            else -> com.bilipnp.app.feature.roam.LocalGarbAssets.ifGarbCat(cat)
        }
        // ★★ 2026-12-07 用户：「评论背景页的启用评论背景实现」——
        //   这行原来 `read` 只读功能键、`write` 只写功能键，于是：
        //   ① 本地键不存在而历史键 `roam.on.comment_bg=true` 时，界面显示「关」、
        //      `LocalGarbAssets.isOn()` 却回落到 true ⇒ 看着关了其实还在替换；
        //   ② 关掉后 `roam.on.<cat>` 仍留着 true，深浅两份键各说各话。
        //   现在：`read` 走 `isOn()`（它优先认显式本地键），`write` 两键同写。
        val garbCat = com.bilipnp.app.feature.roam.LocalGarbAssets.isCat(
            com.bilipnp.app.feature.roam.LocalGarbAssets.canonCat(cat),
        )
        nodes.add(
            UiNode.Switch(
                title = "启用" + label,
                key = "roam.on." + cat,
                summary = when (cat) {
                    "comment_bg" -> "只替换自己评论的卡片背景，别人的评论不受影响"
                    "card" -> "只替换自己的动态卡片"
                    else -> ""
                },
                read = {
                    if (garbCat) com.bilipnp.app.feature.roam.LocalGarbAssets.isOn(cat)
                    else Prefs.bool(onKey)
                },
                write = {
                    Prefs.putLocal(onKey, it)
                    // 页面键与功能键同步：关掉就是真停，不会被人读错
                    if (garbCat) Prefs.putLocal("roam.on." + cat, it)
                    // space_bg 专用键
                    if (cat == "space_bg") {
                        Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_PAGE_ON, it)
                    }
                },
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
        // ★ 2026-12-08 用户：「评论背景还是没变」——
        //   **根因**：模块里那个编号是随机占位（`roam.space_cover_number`），
        //   和真实卡片编号（如 `101139`）对不上，卡面映射永远不命中。
        //   这里给评论背景单独一个「卡片编号」：填你自己评论卡片上的数字即可
        //   （留空 = 沿用空间头图那个编号）。
        if (cat == "comment_bg") {
            nodes.add(
                UiNode.Text(
                    title = "卡片编号",
                    key = "beauty:comment_bg_number",
                    summary = "填你自己评论卡片上的数字（如 101139），用于只替换自己那张卡",
                    hint = "101139",
                    enabledKey = null,
                    lines = 1,
                    read = { Prefs.string(com.bilipnp.app.feature.roam.CommentBgLocalHook.K_CARD_NUMBER) },
                    write = {
                        Prefs.putLocal(
                            com.bilipnp.app.feature.roam.CommentBgLocalHook.K_CARD_NUMBER,
                            it.trim(),
                        )
                    },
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
        // ★ 2026-12-08 用户：「启用表情下面不用出现当前表情了」——
        //   表情页只保留「启用表情」开关 + 本地表情包列表，不再显示「当前表情」缩略图。
        if (cat != "emoji") {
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
                    // ★ 2026-12-07 用户：「点缩略图要能一样显示大图」——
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
        // ★ 2026-12-07 用户：「把里面的头图下拉全屏删了，这个不要了不做全屏了」——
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
                            // ★★ 2026-12-07 用户：「空间头图是点应用后弹对话框选静图还是动图，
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
                                            Thread {
                                                val msg = applySpaceBgNow(
                                                    ctx, url, name, recAnim,
                                                )
                                                MenuKit.toast(ctx, msg)
                                                refresh()
                                            }.apply { isDaemon = true }.start()
                                        }
                                    },
                                )
                                add(
                                    UiNode.Buttons.Item(label = "应用静图") {
                                        Thread {
                                            val msg = applySpaceBgNow(ctx, url, name, "")
                                            MenuKit.toast(ctx, msg)
                                            refresh()
                                        }.apply { isDaemon = true }.start()
                                    },
                                )
                            } else if (cat == "emoji") {
                                // ★ 2026-12-08 用户：「应用按钮点击就把表情包加入到表情界面，
                                //   应用按钮就变成已应用，再次点击已应用按钮就变成应用，
                                //   加入表情界面的表情包就去掉」。
                                //   已应用 = 本地表情库里有这个包名的整组。
                                val appliedPacks = com.bilipnp.app.feature.roam.LocalEmotes
                                    .packs().map { it.first }.toSet()
                                val isApplied = name in appliedPacks
                                add(
                                    UiNode.Buttons.Item(
                                        label = if (isApplied) "已应用" else "应用",
                                    ) {
                                        if (isApplied) {
                                            com.bilipnp.app.feature.roam.LocalEmotes
                                                .removePack(name)
                                            if (Prefs.string("roam.emoji_applied_pack") == name) {
                                                Prefs.putLocal("roam.emoji_applied_pack", "")
                                            }
                                            MenuKit.toast(ctx, "已取消应用「" + name + "」")
                                            refresh()
                                        } else {
                                            applySavedItem(ctx, cat, name, url, entry.optString("thumb"))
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
                    val saved = com.bilipnp.app.feature.roam.LocalEmotes.remember(
                        pack.first, pack.second.map { it.url }, pack.second.map { it.name },
                    )
                    Prefs.putLocal("roam.emoji_applied_pack", pack.first)
                    MenuKit.toast(
                        ctx,
                        if (saved) "已应用「" + pack.first + "」到本地表情面板"
                        else "本地表情存储已满，未能保存（可先清空部分表情）",
                    )
                } else if (url.startsWith("http")) {
                    val saved = com.bilipnp.app.feature.roam.LocalEmotes.remember(
                        name, listOf(url), listOf(name),
                    )
                    Prefs.putLocal("roam.emoji_applied_pack", name)
                    MenuKit.toast(
                        ctx,
                        if (saved) "已应用「" + name + "」（只有 1 张图）"
                        else "本地表情存储已满，未能保存（可先清空部分表情）",
                    )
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
                // 空间头图必须落成本地文件（SpaceCoverOverride 只认本地文件）
                val rec = catList("space_bg").firstOrNull { it.optString("url") == url }
                // ★★ 2026-12-07 用户：「应用后，空间头图显示的都一样」——**根因**：
                //   旧记录的 `anim` 全指向共享的 `space_bg.motion.mp4`，应用任何一条
                //   都会把同一份视频写成"当前生效" ⇒ 头图永远是同一个。
                //   现在只认记录自己的 `src/<hash>.mp4`；文件不在就不带动图（静图应用）。
                val anim = rec?.optString("anim").orEmpty()
                    .takeIf { motionFileExists(it) }.orEmpty()
                MenuKit.toast(ctx, applySpaceBgNow(ctx, url, name, anim))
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
            // ★★★ 2026-12-07 用户：「评论背景缩略图都显示不全」——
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
            //
            // ★★★ 2026-12-06 用户：「头像挂件页显示的缩略图现在是一长条根本显示不全」——
            //   这里原来**永远**输出 160×90 横条画布：头像挂件是方图，被塞进横条后
            //   再由 UI 的 48×48 `CENTER_CROP` 二次裁切，两头就没了。
            //   现在按裁切后的真实宽高比选画布：横条素材（评论背景 972×162 / 卡片 438×132）
            //   仍用 160×90；方图素材（头像挂件 / 皮肤 / 表情）用 96×96，两者都**完整装入不裁切**。
            val cw = right - left + 1
            val ch = bottom - top + 1
            // ★★★ 2026-12-08 用户：「评论背景的缩略图还是太宽了，看看头像挂件缩略图对齐一下」——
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
            // ★★★ 12:40 用户：「被裁切显示不全」—— 这里用 maxOf 是「放大到盖满再裁」，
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
            // ★★★ 2026-12-07 用户：「缩略图都显示不全」——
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
            MenuKit.toast(ctx, "没有可保存的内容")
            return
        }
        Thread {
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
        }.apply { isDaemon = true }.start()
    }

    private fun rememberCat(
        cat: String,
        name: String,
        url: String,
        source: String = "",
        thumb: String = "",
        anim: String = "",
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
        // ★★ 2026-12-07 用户：「明明应用的是动图，点开缩略图显示的是静图」——**根因**：
        //   这里原来遇到同 url 记录就 `return`，于是**重新应用同一张动图时
        //   `anim` 永远不会被更新**，记录里留着的还是旧的共享路径（已被忽略）⇒ 静图。
        //   改成：已存在就**更新** thumb/anim/name，而不是直接返回。
        val idx = list.indexOfFirst { it.optString("url") == target }
        if (idx >= 0) {
            val rec = list[idx]
            if (thumb.isNotBlank()) rec.put("thumb", thumb)
            if (anim.isNotBlank()) rec.put("anim", anim)
            if (name.isNotBlank()) rec.put("name", name)
            if (source.isNotBlank()) rec.put("source", source)
            saveCatList(canon, list)
            return
        }
        val rec = org.json.JSONObject().put("name", name).put("url", target).put("source", source)
        if (thumb.isNotBlank()) rec.put("thumb", thumb)   // 缩略图（小尺寸 data URL）
        if (anim.isNotBlank()) rec.put("anim", anim)      // 动图（空间头图的本地 mp4）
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
                    // 2026-12-05 用户：「缩略图可点开显示全图」；动图卡优先播视频
                    preview = { previewCard(ctx, c) },
                    items = listOf(
                        // 2026-11-11 用户：「每个卡片的应用启动图和空间头图也是放在应用按钮里选择」
                        UiNode.Buttons.Item(label = "应用") {
                            // 2026-11-12 用户：「启动图显示的收藏集卡片来源要显示收藏集的名字」
                            //   ⇒ name = 卡名，source = 收藏集名
                            // 2026-12-06：动图卡把签名 mp4 一起传下去，应用菜单里才有
                            //   「启动图（动图）/（静图）」二选一。
                            promptImageTarget(ctx, c.image, c.name, act.name, c.animation)
                        },
                        UiNode.Buttons.Item(label = "保存") {
                            // 2026-12-05 用户：「动图保存应该同时保存静图和动图，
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
     * 用户反馈：「点缩略图看大图必须要全屏么」——不要全屏。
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
     * 大图预览：**静图与动图共用一套框**（2026-12-06 用户：
     * 「我的主题启动图页点缩略图应该要能和收藏集一样显示大图来看包括静图动图」）。
     *
     * - `motionUrl` 空 → 静态大图（[showImageIn] 异步解码，支持 data:/file:///http）；
     * - `motionUrl` 非空 → [compactDialog] 里放 `VideoView` 循环播放，静音；
     *   播不了（签名过期 / CDN 拒绝）退回 [stillUrl] 并提示重开收藏集刷新签名。
     *
     * @param title 预览框顶部标题（卡名 / 启动图名）
     * @param stillUrl 静图地址（动图的首帧也走这里兜底）
     */
    private fun previewMedia(ctx: Context, title: String, stillUrl: String, motionUrl: String) {
        val still = stillUrl.ifBlank { motionUrl }
        if (motionUrl.isBlank()) {
            // 静态图也用同一个紧凑框，视觉与动图一致（旧 previewImage 是系统 AlertDialog）
            val act0 = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
            if (act0 == null) {
                previewImage(ctx, still)
                return
            }
            act0.runOnUiThread {
                runCatching {
                    val dlg = compactDialog(act0, title)
                    dlg.show()
                    showImageIn(dlg, still)
                }.onFailure { previewImage(ctx, still) }
            }
            return
        }
        val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx) ?: run {
            previewImage(ctx, still)
            return
        }
        act.runOnUiThread {
            runCatching {
                val dlg = compactDialog(act, title)
                val vv = android.widget.VideoView(act)
                dlg.body.addView(vv, android.widget.FrameLayout.LayoutParams(-1, -1))
                var fellBack = false
                vv.setOnPreparedListener { mp ->
                    mp.isLooping = true
                    mp.setVolume(0f, 0f)
                    vv.start()
                }
                vv.setOnErrorListener { _, what, _ ->
                    Logger.w("roam", "preview video error what=$what")
                    if (!fellBack) {
                        fellBack = true
                        MenuKit.toast(ctx, "动图播放失败，已切换到首帧（可重开收藏集刷新签名）")
                        showImageIn(dlg, still)
                    }
                    true
                }
                vv.setVideoURI(android.net.Uri.parse(motionUrl))
                dlg.show()
                vv.start()
            }.onFailure {
                previewImage(ctx, still)
            }
        }
    }

    // ---- 紧凑预览框（2026-12-05） --------------------------------------------

    /** 预览框：高度封顶、圆角、跟随界面风格，不是全屏。 */
    private class CompactDialog(
        val dialog: android.app.Dialog,
        val body: android.widget.FrameLayout,
    ) {
        fun show() = dialog.show()
        fun dismiss() = runCatching { dialog.dismiss() }
    }

    private fun compactDialog(act: android.app.Activity, title: String): CompactDialog {
        val dm = act.resources.displayMetrics
        val maxH = (dm.heightPixels * 0.62f).toInt()
        val maxW = (dm.widthPixels * 0.9f).toInt()

        val dialog = android.app.Dialog(act, com.bilipnp.app.core.util.dialogThemeOf(act))
        val root = android.widget.LinearLayout(act).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val pad = (12 * dm.density).toInt()
            setPadding(pad, pad, pad, pad)
            background = com.bilipnp.app.ui.nativeui.UiTheme.pill(
                act, com.bilipnp.app.ui.nativeui.UiTheme.container(act), 0,
            )
        }
        if (title.isNotBlank()) {
            root.addView(
                com.bilipnp.app.ui.nativeui.NativeUi.text(
                    act, title,
                    com.bilipnp.app.ui.nativeui.XmarkTheme.FS_SM,
                    com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                ).apply { setPadding(0, 0, 0, (8 * dm.density).toInt()) },
            )
        }
        // 高度封顶：超过 62% 屏高就裁到 62%，保持宽高比由 scaleType 处理
        val body = object : android.widget.FrameLayout(act) {
            override fun onMeasure(w: Int, h: Int) {
                super.onMeasure(
                    w,
                    android.view.View.MeasureSpec.makeMeasureSpec(maxH, android.view.View.MeasureSpec.AT_MOST),
                )
            }
        }
        root.addView(body, android.widget.LinearLayout.LayoutParams(-1, -2))
        val close = com.bilipnp.app.ui.nativeui.NativeUi.text(
            act, "关闭",
            com.bilipnp.app.ui.nativeui.XmarkTheme.FS_SM,
            com.bilipnp.app.ui.nativeui.NativeUi.Tone.ACCENT, bold = true,
        ).apply {
            gravity = android.view.Gravity.END
            val p = (10 * dm.density).toInt()
            setPadding(p, p, 0, 0)
            isClickable = true
            setOnClickListener { runCatching { dialog.dismiss() } }
        }
        root.addView(close)
        dialog.setContentView(root)
        dialog.window?.setLayout(maxW, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.window?.setGravity(android.view.Gravity.CENTER)
        return CompactDialog(dialog, body)
    }

    /** 在预览框里放一张静态图（异步解码）。 */
    private fun showImageIn(dlg: CompactDialog, url: String) {
        if (url.isBlank()) return
        val act = dlg.dialog.context
        dlg.body.removeAllViews()
        val iv = android.widget.ImageView(act).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
        }
        dlg.body.addView(iv, android.widget.FrameLayout.LayoutParams(-1, -2))
        Thread {
            val bmp = runCatching {
                val bytes: ByteArray = if (url.startsWith("data:")) {
                    android.util.Base64.decode(
                        url.substringAfter(",", ""), android.util.Base64.DEFAULT,
                    )
                } else {
                    java.net.URL(url).openStream().use { it.readBytes() }
                }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching { iv.setImageBitmap(bmp) }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * 这条记录**原本是不是动图**（只看有没有 `anim` 字段，不看文件在不在）。
     *
     * 2026-12-07 用户：「空间头图列表里明明应用的是动图，点开缩略图怎么显示的是静图」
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

    /**
     * 「应用到哪里？」—— 启动图 / 空间头图（2026-11-11，2026-11-12 带上名称与来源）。
     *
     * ★ 2026-12-06 用户：「收藏集里动图应用时应该要能选择是应用动图还是静图」——
     *   动图卡的应用菜单从两项变成三项：
     *   `启动图（动图）` / `启动图（静图）` / `空间头图`。选「静图」时**同时清掉**
     *   动图标记与 `image.mp4`，否则换了静图启动页还在播上一张的动图。
     *
     * @param name 启动图列表里显示的名字（卡面 = 卡名）
     * @param source 来源（2026-11-12 用户：「来源要显示收藏集的名字」）——收藏集名 / 「本地文件」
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
        // ★ 2026-12-07 用户：「收藏集里应用，动图应用到空间头图要能选择是应用动图还是静图」——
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
     * 任意图片 → 启动页（模块自己的启动图替换）。
     *
     * ★ 2026-11-12 用户：「收藏集卡面应用到启动页还是不显示」——**根因找到了**：
     *   `SplashFeature.localSplashBitmap()` 只认 `data:image` / `file://` / `local` 三种，
     *   直接写 http URL 会落到 `else -> null`，永远没图。
     *   ⇒ 这里**先把图下载到本地**（`splash/image.img`），再写 `local` 哨兵，
     *   符合 2026-11-08 v4 的存储契约。
     *
     * ★ 2026-12-06 用户：「动图应用启动图后，启动时显示的是静图不是动图」——
     *   加了 `anim` 参数：动图卡除了首帧 `image.img`，还把签名 mp4 下到
     *   `splash/image.mp4` 并打开 `roam.splash_image_motion`；覆盖层用
     *   `TextureView + MediaPlayer` 播它。**静图始终保留**（首帧兜底 / 窗口背景 /
     *   列表缩略图），mp4 下载失败就自动退回静图，不会出现黑屏。
     *
     * @param anim 动图（签名 mp4）地址；空 = 只应用静图，同时**清掉**旧的动图标记
     *   （否则换回静图后启动页还在播上一张的动图）
     */
    private fun applyImageAsSplash(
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
        Thread {
            // ★ 2026-11-12：必须写到**宿主**的外部目录 —— SplashFeature 读取时用的是
            //   `Prefs.appContext`（宿主 tv.danmaku.bili），菜单里的 ctx 可能是模块自己，
            //   写到模块目录就读不到（真机日志：`ext=[logo.img] int=[]`）。
            val host = com.bilipnp.app.core.config.Prefs.appContext ?: ctx
            val dir = (host.getExternalFilesDir(null) ?: host.filesDir).let {
                java.io.File(it, "splash").apply { mkdirs() }
            }
            val stillFile = java.io.File(dir, com.bilipnp.app.feature.roam.SplashFeature.STILL_FILE)
            val motionFile = java.io.File(dir, com.bilipnp.app.feature.roam.SplashFeature.MOTION_FILE)

            val stillOk = runCatching {
                val bytes = fetchBytes(url, 10_000) ?: return@runCatching false
                stillFile.writeBytes(bytes)
                stillFile.length() > 0L
            }.getOrDefault(false)
            if (!stillOk) {
                MenuKit.toast(ctx, "启动图下载失败，没写入")
                return@Thread
            }

            // ---- 动图：下载 mp4；失败就删掉旧文件并回落静图 ----
            var motionOk = false
            if (anim.isNotBlank()) {
                motionOk = runCatching {
                    val bytes = fetchBytes(anim, 60_000) ?: return@runCatching false
                    // 少于 4KB 基本是错误页 / 空壳，别当视频写进去
                    if (bytes.size < 4096) return@runCatching false
                    motionFile.writeBytes(bytes)
                    motionFile.length() > 4096L
                }.getOrDefault(false)
            }
            if (!motionOk) runCatching { motionFile.delete() }

            Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_URL, "local")
            Prefs.putLocal(Prefs.K_ROAM_SPLASH_IMAGE_ON, true)
            Prefs.putLocal(Prefs.K_ROAM_SPLASH_MOTION, motionOk)
            Prefs.putLocal(K_SPLASH_CUR_NAME, name)
            Prefs.putLocal(K_SPLASH_CUR_SOURCE, source)
            // 记录里**始终**保留 anim（哪怕这次下载失败）：这张卡本来就是动图，
            // 保留下来列表才会继续显示「应用动图 / 应用静图」两个按钮，
            // 重开收藏集后 `promptImageTarget` 会用新签名覆盖它，一次自愈。
            rememberSplash(url, name = name, source = source, anim = anim)
            Logger.i(
                "entry",
                "splash apply still=" + stillFile.length() + "B motion=" + motionOk +
                    (if (motionOk) " " + motionFile.length() + "B" else ""),
            )
            MenuKit.toast(
                ctx,
                when {
                    motionOk -> "已应用动图到启动页（下次冷启动生效）"
                    anim.isNotBlank() -> "动图下载失败（签名可能已过期），已应用静图；重开收藏集再试"
                    else -> "已应用到启动页（下次冷启动生效）"
                },
            )
            refresh()
        }.apply { isDaemon = true }.start()
    }

    /**
     * 取字节：`data:` / `file://` / http(s) 三种都能读（2026-12-06 抽出来给动图复用）。
     *
     * http 带 UA + Referer，与「保存到相册」同一套头 —— 裸 `openStream()` 会被
     * `i0.hdslb.com` / `upos-*` 的部分路径拒掉。
     *
     * @return null = 读失败（非 2xx / 网络异常 / 空 body）
     */
    private fun fetchBytes(url: String, timeoutMs: Int = 10_000): ByteArray? = runCatching {
        when {
            url.startsWith("data:") ->
                android.util.Base64.decode(url.substringAfter(',', ""), android.util.Base64.DEFAULT)
            url.startsWith("file://") ->
                java.io.File(url.removePrefix("file://")).readBytes()
            else -> {
                val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    setRequestProperty("Referer", "https://www.bilibili.com/")
                }
                try {
                    if (conn.responseCode !in 200..299) return null
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    conn.disconnect()
                }
            }
        }
    }.getOrNull()

    /**
     * 任意图片 → 空间头图：合成一个 `space_bg` 部件写进当前主题（宿主自己渲染）。
     *
     * 卡面是**竖版**（1242×1863），横图槽位也用同一张 —— 宿主会自己裁，
     * 至少比留空强；用户要的是「能应用」。
     */
    private fun applyImageAsSpaceBg(ctx: Context, url: String, name: String = "", anim: String = "") {
        Thread {
            val msg = applySpaceBgNow(ctx, url, name, anim)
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
    private fun applySpaceBgNow(ctx: Context, url: String, name: String = "", anim: String = ""): String {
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

        // ★ 2026-12-07：动图（收藏集的签名 mp4）下到 `space_bg.motion.mp4`。
        //   下失败就清掉旧动图标记，回落静图（避免换了静图还在播上一张）。
        val motionFile = java.io.File(dir, "space_bg.motion.mp4")
        var motionOk = false
        if (anim.isNotBlank()) {
            motionOk = runCatching {
                // ★ 2026-12-07：收藏集的签名 mp4 动辄上百 MB（实测 115MB），
                //   原来 20s 超时经常下不完 ⇒ motionOk=false ⇒ 应用后是静图。
                //   这里给 90s，并按"文件是否真的写出"判定。
                val bytes = fetchBytes(anim, 90_000) ?: return@runCatching false
                if (bytes.isEmpty()) return@runCatching false
                motionFile.writeBytes(bytes)
                motionFile.length() > 0L
            }.getOrDefault(false)
        }
        // ★★ 2026-12-07 用户：「点每一个缩略图显示的大图都是一样的」——**根因**：
        //   记录里的 `anim` 全都指向同一个 `space_bg.motion.mp4`（"当前生效"那份，
        //   每次应用都被覆盖），所以点任何一条都播同一个视频。
        //   这里给每条记录各存一份**独立的动图源文件**（按内容 hash 命名），
        //   记录指向自己那份；应用某条时再复制成 space_bg.motion.mp4。
        var motionRecordPath = ""
        if (motionOk) {
            motionRecordPath = runCatching {
                val bytes = motionFile.readBytes()
                val srcDir = java.io.File(dir, "src").apply { mkdirs() }
                val h = java.security.MessageDigest.getInstance("SHA-1")
                    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    .take(16) + ".mp4"
                val f = java.io.File(srcDir, h)
                if (!f.exists() || f.length() == 0L) f.writeBytes(bytes)
                "file://" + f.absolutePath
            }.getOrDefault("")
        }
        if (motionOk) {
            Prefs.putLocal(
                com.bilipnp.app.feature.roam.SpaceCoverOverride.K_MOTION_FILE,
                motionFile.absolutePath,
            )
            Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_MOTION_ON, true)
        } else {
            Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_MOTION_ON, false)
            runCatching { motionFile.delete() }
        }

        Prefs.putLocal(
            com.bilipnp.app.feature.roam.SpaceCoverOverride.K_FILE,
            target.absolutePath,
        )
        Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_ON, true)
        // ★ 2026-12-07：页面开关键也要一起打开 —— `switchOn()` 要求两个键都为真，
        //   否则「应用」之后功能仍然不生效（用户会以为应用没反应）。
        Prefs.putLocal(com.bilipnp.app.feature.roam.SpaceCoverOverride.K_PAGE_ON, true)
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
        rememberCat(
            "space_bg", name.ifBlank { "本地空间头图" }, recordPath, "本地文件", thumbData,
            anim = motionRecordPath,
        )
        Logger.i("entry", "space_bg local applied bytes=" + target.length() + " motion=" + motionOk)
        return when {
            motionOk -> "已应用为本地空间头图（动图，只有你自己看得到）"
            anim.isNotBlank() -> "动图下载失败（签名可能已过期），已应用静图；重开收藏集再试"
            else -> "已应用为本地空间头图（只有你自己看得到）"
        }
    }

    // ---- 收藏集（典藏卡）缓存与抓取 -------------------------------------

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
            if (list.isNotEmpty()) DCardLibraryStore.writeCards(ctx, act.actId, list)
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

    /**
     * 「皮肤」子页（2026-12-06 重排：对齐启动图页）。
     *
     * 用户原话：「做我的主题里的皮肤页的项目的缩略图显示，皮肤页改成和启动页一样的
     * 下面显示列表有应用有删除，上面显示当前应用的皮肤。」
     *
     * 布局：
     * 1. 顶部开关（启用自制主题）；
     * 2. **当前应用的皮肤**：缩略图 + 名字（没有可显示的主题时不占位）；
     * 3. **列表放最下面**：每套皮肤一行缩略图 + 名字 + 「应用」「删除」两个按钮。
     *
     * 缩略图取值：`GarbImageKeys.cover("skin", properties)`，优先 `image_preview`，
     * 其次 `image_cover`、`head_bg`（与装扮详情页同一套口径）。
     */
    fun skinHome(ctx: Context, cl: ClassLoader): List<UiNode> {
        val nodes = ArrayList<UiNode>()
        nodes.add(UiNode.Switch(
            title = "启用自制主题",
            key = Prefs.K_ROAM_SKIN,
            summary = "",
            read = { Prefs.bool(Prefs.K_ROAM_SKIN) },
            write = { Prefs.putLocal(Prefs.K_ROAM_SKIN, it) },
        ))
        // ★ 2026-12-06：历史条目自愈 —— 修复前从「装扮库 → 皮肤」应用的记录
        //   名字是空的（显示成 `装扮#63784`）、JSON 是 Garb 形态（取不到缩略图）。
        //   走后台线程（要解析几 MB 的本地索引），改完由 hook 触发一次重绘。
        runCatching { com.bilipnp.app.feature.roam.ThemeLibrary.upgradeAsync(ctx) }
        val items = com.bilipnp.app.feature.roam.ThemeLibrary.items()
        val currentName = runCatching {
            com.bilipnp.app.feature.roam.ThemeLibrary.currentName(ctx)
        }.getOrDefault("")
        // ---- 导入主题入口（2026-12-06 从美化页顶层移进来；放在当前皮肤上面）----
        nodes.add(
            UiNode.Nav(
                title = "导入主题",
                key = "beauty:skin_import",
                summary = "粘贴或选文件导入，导入后到「我的主题」里切换",
                pageId = MenuKit.PAGE_THEME_IMPORT,
            ),
        )
        // ---- 当前应用的皮肤 ----
        val currentThumb = currentSkinThumb(ctx, items, currentName)
        if (currentThumb.second.isNotBlank() || currentName.isNotBlank()) {
            nodes.add(
                UiNode.Thumb(
                    title = "当前皮肤",
                    key = "beauty:skin_current",
                    summary = currentName.ifBlank { "未命名" },
                    url = currentThumb.second,
                    items = emptyList(),
                ),
            )
        }
        // ---- 下面：本地主题列表 ----
        if (items.isEmpty()) {
            nodes.add(UiNode.Note("本地还没有保存的主题"))
        } else {
            nodes.add(UiNode.Note("本地主题库（" + items.size + "）"))
            for (item in items) {
                nodes.add(
                    UiNode.Thumb(
                        title = item.name,
                        key = "beauty:skin_row:" + item.name.hashCode(),
                        summary = if (item.name == currentName) "当前应用" else "",
                        // ★ 2026-12-06：优先用入库时算好的 thumb（Garb 形态也能取到图），
                        //   再退回按 JSON 现算。
                        url = item.thumb.ifBlank { skinThumbOf(item.json) },
                        items = listOf(
                            UiNode.Buttons.Item(label = "应用") { applySkin(ctx, item) },
                            UiNode.Buttons.Item(label = "删除", danger = true) {
                                deleteSkin(ctx, item.name)
                            },
                        ),
                    ),
                )
            }
        }
        return nodes
    }

    /** 应用一套本地主题（下载资源 → 写 theme_json / garb）。 */
    private fun applySkin(ctx: Context, item: com.bilipnp.app.feature.roam.ThemeLibrary.Item) {
        MenuKit.toast(ctx, "正在应用「" + item.name + "」…")
        // ★ 2026-12-06：历史条目里有「Garb 形态」的记录（没有 properties），
        //   ThemeApplyFeature.apply 对它只会回一句「既没有 package_url 也没有 properties」。
        //   这类条目按 id 走本地索引 / 联网抓详情重放，别让列表里的「应用」变成死按钮。
        val hasProps = runCatching {
            val root = org.json.JSONObject(item.json)
            val eq = root.optJSONObject("user_equip") ?: root
            eq.optJSONObject("properties") != null || eq.optJSONObject("data") != null
        }.getOrDefault(false)
        if (!hasProps && item.id > 0L) {
            Thread {
                val msg = com.bilipnp.app.feature.roam.ThemeRepoAction
                    .applyById(ctx, item.id, item.name)
                MenuKit.toast(ctx, msg)
                refresh()
            }.apply { isDaemon = true }.start()
            return
        }
        // ThemeApplyFeature.apply 自带后台线程，完成回调里再提示真实结果；
        // 旧实现用外层 Thread 包住，提示会在下载开始时就提前弹出（假“已应用”）。
        com.bilipnp.app.feature.roam.ThemeApplyFeature.apply(ctx, item.json) { msg ->
            MenuKit.toast(ctx, msg)
            refresh()
        }
    }

    /**
     * 从一份主题 JSON 里取皮肤缩略图。
     *
     * `ThemeLibrary` 存的是规范化后的 `{"user_equip":{...}}`，`properties` 可能在
     * `user_equip` 下，也可能直接是裸装扮对象；都兼容。
     *
     * ★ 2026-12-06：统一交给 `ThemeThumb` —— 它还认得**Garb 形态**
     *   （`headBgPath` 等），而这里原来只找 `properties`，
     *   从「装扮库 → 皮肤」应用后回存的记录因此恒为灰块。
     */
    private fun skinThumbOf(json: String): String =
        runCatching { com.bilipnp.app.feature.roam.ThemeThumb.of(json) }.getOrDefault("")

    /**
     * 当前生效皮肤的缩略图（名字 + URL）。
     *
     * 先按名字在主题库里找；找不到再读当前生效的 garb JSON（`roam.theme_garb`）
     * 里的头图字段 —— 从「本地装扮库」应用的主题不会进 `roam.theme_json`，
     * 但 `ThemeLibrary.currentName(ctx)` 能拿到它的名字。
     */
    private fun currentSkinThumb(
        ctx: Context,
        items: List<com.bilipnp.app.feature.roam.ThemeLibrary.Item>,
        currentName: String,
    ): Pair<String, String> {
        val matched = items.firstOrNull { it.name == currentName }
        if (matched != null) {
            val url = matched.thumb.ifBlank { skinThumbOf(matched.json) }
            if (url.isNotBlank()) return currentName to url
        }
        // 从「本地装扮库」应用的主题不进主题库清单时，直接读当前生效的 Garb JSON。
        // ★ 2026-12-06：交给 ThemeThumb —— 它同时认 properties 与 Garb 两种形态。
        val garbRaw = Prefs.string(com.bilipnp.app.feature.roam.ThemeApplyFeature.K_ROAM_THEME_GARB)
        val url = runCatching {
            com.bilipnp.app.feature.roam.ThemeThumb.of(garbRaw)
        }.getOrDefault("")
        return currentName to url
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

    /**
     * 一条启动图记录（2026-11-12：从纯 URL 升级成带名字与来源）。
     *
     * 2026-12-06 再加 [anim]：收藏集动图卡应用成启动图后，`url` 只是**静图**（列表缩略图
     * 与兜底画面），真正的启动图是签名 mp4。签名约 2 小时过期，所以这里存原地址，
     * 点「应用」时重新下载；过期就退回静图并提示重开收藏集。
     */
    private data class SplashEntry(
        val url: String,
        val name: String,
        val source: String,
        val anim: String = "",
    ) {
        /** 这条记录是不是动图（能播才叫动图）。 */
        val motion: Boolean get() = anim.isNotBlank()
    }

    /**
     * 读启动图列表。
     *
     * 兼容三种格式：纯字符串数组（最旧）/ `{url,name,source}`（2026-11-12）/
     * `{url,name,source,anim}`（2026-12-06 动图）。旧记录没有名字就用 URL 文件名兜底。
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
                        o.optString("anim"),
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
                org.json.JSONObject()
                    .put("url", e.url)
                    .put("name", e.name)
                    .put("source", e.source)
                    .put("anim", e.anim),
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
     * @param anim 动图（签名 mp4）地址；空 = 静图。同一个 `url` 再次记录时**以新值为准**
     *   （动图卡重开收藏集后签名会刷新，旧签名已经不能播）。
     */
    private fun rememberSplash(
        url: String,
        name: String = "",
        source: String = "",
        anim: String = "",
    ) {
        if (url.isBlank()) return
        val list = splashEntries().toMutableList()
        list.removeAll { it.url == url }
        list.add(0, SplashEntry(url, name.ifBlank { fileNameOf(url) }, source, anim))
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
            val splashDir = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).let {
                java.io.File(it, "splash")
            }
            val stillFile = java.io.File(splashDir, com.bilipnp.app.feature.roam.SplashFeature.STILL_FILE)
            val motionFile = java.io.File(splashDir, com.bilipnp.app.feature.roam.SplashFeature.MOTION_FILE)
            val previewUrl = when {
                curRaw == "local" && stillFile.isFile -> "file://" + stillFile.absolutePath
                else -> curRaw
            }
            // ★ 2026-12-06：当前启动图如果是动图，点缩略图要能看动图（用户第 3 条）。
            val motionNow = Prefs.bool(Prefs.K_ROAM_SPLASH_MOTION) && motionFile.isFile &&
                motionFile.length() > 0L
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
                if (motionNow) {
                    if (isNotEmpty()) append(" · ")
                    append("动图")
                }
            }
            nodes.add(
                UiNode.Thumb(
                    title = "当前启动图",
                    key = "beauty:splash_current",
                    summary = sub,
                    url = previewUrl,
                    preview = {
                        previewMedia(
                            ctx,
                            if (curName.isNotBlank()) curName else "当前启动图",
                            previewUrl,
                            if (motionNow) "file://" + motionFile.absolutePath else "",
                        )
                    },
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
                // 动图记录给两个应用按钮，静图记录只有一个（2026-12-06 用户第 1 条）。
                val applyItems = ArrayList<UiNode.Buttons.Item>(2)
                applyItems.add(
                    UiNode.Buttons.Item(label = if (e.motion) "应用动图" else "应用") {
                        // ★★ 2026-12-06 真机根因（用户：「启动图替换不生效」）：
                        //   这里原来直接把 **http URL** 写进 `roam.splash_image_url`，
                        //   而 `SplashFeature.localSplashBitmap()` 只解 `data:` / `file://`
                        //   / `local` 三种形态 —— 于是启动图恒为空，
                        //   日志实证：`splash: local image src=https://i0.h ok=false`。
                        //   改成走 applyImageAsSplash：先下到 `splash/image.img` 再写 `local`。
                        // 动图记录把签名 mp4 一起带下去；签名过期会自动退回静图并提示。
                        applyImageAsSplash(ctx, e.url, e.name, e.source, e.anim)
                    },
                )
                if (e.motion) {
                    applyItems.add(
                        UiNode.Buttons.Item(label = "应用静图") {
                            applyImageAsSplash(ctx, e.url, e.name, e.source)
                        },
                    )
                }
                applyItems.add(
                    UiNode.Buttons.Item(label = "删除", danger = true) {
                        confirmDelete(ctx, e.name) {
                            saveSplashEntries(splashEntries().filterNot { it.url == e.url })
                            MenuKit.toast(ctx, "已移除")
                            refresh()
                        }
                    },
                )
                nodes.add(
                    UiNode.Thumb(
                        title = e.name,
                        key = "beauty:splash_row:" + e.url.hashCode(),
                        summary = if (e.motion) {
                            if (e.source.isBlank()) "动图" else e.source + " · 动图"
                        } else {
                            e.source
                        },
                        url = e.url,
                        // 2026-12-06 用户：「点缩略图应该要能和收藏集一样显示大图来看包括静图动图」
                        preview = { previewMedia(ctx, e.name, e.url, e.anim) },
                        items = applyItems,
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
        // 2026-12-05 用户：「导入主题的输入框重写优化下，要可以拖动高度」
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

    // ---- 本地装扮库 -------------------------------------------------------

    /** 每页显示多少套（2026-11-10 加分页）。 */
    private const val PAGE_SIZE = 20

    /** 搜索框节点 key（内存搜索词专用，见 [skinQuery]）。 */
    private const val K_SKINLIB_QUERY_MEM = "beauty:skinlib_query_mem"

    /** 收藏集搜索框节点 key（同样只放内存）。 */
    private const val K_DCARD_QUERY_MEM = "beauty:dcard_query_mem"

    /** 收藏集搜索词（内存，不落盘）。 */
    @Volatile private var dcardQuery: String = ""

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
                // 2026-12-04 用户：「按钮下面的在线什么本地那一行字就不要显示排序、筛选了」。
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
            // 成功失败都刷新：失败时页面要从「正在加载」切到「抓取失败 + 重新抓取」。
            // 不会无限循环——fetchDetailOnce 遇到 detailFailed 里的 id 直接返回 false。
            refresh()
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
    /**
     * 翻页条（2026-12-04 重做，见 [UiNode.Pager]）。
     *
     * 原来这里是 `UiNode.Buttons` 塞五个等宽胶囊（`⏮ ◀ 1/205 ▶ ⏭`）：
     * 页码和箭头一样宽、边界不置灰、页码点了只能弹一句「共 N 个」。
     * 现在交给 [UiNode.Pager] 渲染成「四个自绘箭头 + 中间可点页码」，
     * 点页码直接弹数字输入框跳页。
     */
    private fun pagerRow(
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
    private fun promptPage(ctx: Context, page: Int, pages: Int, onJump: (Int) -> Unit) {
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
                        // ★★ 2026-12-06（用户：「我的主题里出现只有编号没有缩略图的条目」）：
                        //   这里原来传空名字给 applyFromProps，然后再拿 Garb JSON 以
                        //   `装扮#<id>` 为名**存第二次**。applyFromProps 内部已经
                        //   saveToLibrary（带真名 + user_equip 形态，缩略图可算），
                        //   这次二次入库只会造出一条「名字是编号、JSON 是 Garb 形态、
                        //   取不到 properties 所以没有缩略图」的重复条目。
                        //   现在名字由 applyFromProps 自己补全，这里不再重复入库。
                        ThemeApplyFeature.applyFromProps(ctx, id, "", props) { }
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
