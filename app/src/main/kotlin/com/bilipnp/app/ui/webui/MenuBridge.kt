package com.bilipnp.app.ui.webui

import android.content.Context
import android.os.Build
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.BottomBarAction
import com.bilipnp.app.feature.roam.BottomBarFeature
import com.bilipnp.app.feature.roam.BottomBarPolicy
import com.bilipnp.app.feature.roam.HomeTabAction
import com.bilipnp.app.feature.roam.HomeTabPolicy
import com.bilipnp.app.feature.roam.MineHideAction
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.ModuleInfo
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.UiNode
import com.bilipnp.app.ui.nativeui.UiPrefs
import com.bilipnp.app.ui.nativeui.WallpaperAssets
import org.json.JSONArray
import org.json.JSONObject
import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream

/**
 * WebUI 的数据与写操作实现。
 *
 * 网页只负责显示与交互，所有真实数据都从这里来：
 *
 * | 网页调用 | 这里做什么 |
 * | --- | --- |
 * | `status` | 装钩点统计 + 模块/宿主版本 + 设备/进程信息 + 各功能状态 |
 * | `nodes` | 用 `NativeScreen.begin()/end()` 收集 [UiNode] 树，转成 JSON |
 * | `log` / `clearLog` | 读/清模块日志文件 |
 * | `appearance` | 外观参数全表 + 强调色列表（设置页用） |
 * | `write` / `cycle` | 开关、档位、动作、外观参数的写回 |
 * | `wallpaper` | 内置壁纸 → data URL |
 */
internal class MenuBridge(
    private val ctx: Context,
    private val nodesFor: (String) -> List<UiNode>,
    private val onChanged: () -> Unit,
) : WebUiHost.Bridge {

    init { current = this }


    /** 用户点了「本地图片」：由持有 Activity 的一侧打开系统图片选择器。 */
    var onLocalImageRequested: (() -> Unit)? = null

    /** 字幕字体文件选择器（2026-10-31）：由持有 Activity 的一侧打开系统「文件」选择器。 */
    var onLocalFontRequested: (() -> Unit)? = null

    /**
     * 「请页面重取当前子页」（2026-10-31）。
     *
     * `onChanged` 只做外观推送（`pushLensParams`），**不会**让页面重取 nodes。
     * 异步动作（UPOS 测速）跑完要把结果贴回行尾，就必须走这条真正的重取通道。
     * 由 `NativeMenuDialog` 接到 `WebUiHost.pushRefresh()`。
     */
    var onRefreshRequested: (() -> Unit)? = null

    /** 最近一次 `nodes()` 请求的页 id（写回时优先在这一页里找节点）。 */
    private var lastPage: String? = null

    /** 预览图只补生成一次（nodes 在后台线程池里，安全）。 */
    @Volatile
    private var viewGenTried = false

    @Volatile
    private var thumbDbg = 0

    /**
     * **最近访问过的页面**（2026-11-11）。
     *
     * 事故：`findNode` 只查 `lastPage` 三页，而 WebUI 会在后台刷新时把 `lastPage`
     * 覆盖成别的页（例如卡面页刚渲染完，列表页的定时刷新又跑了一次）——
     * 于是「点卡面的『启动图』」找不到节点、静默不执行，用户看到的就是「点了没反应」。
     * 现在保留最近 6 个页面的节点表，写回时逐个查。
     */
    private val recentPages = object : LinkedHashMap<String, List<UiNode>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<UiNode>>?): Boolean =
            size > 6
    }

    /** 单次最多返回多少条日志（2026-11-10：几万条 JSON 过桥会把页面卡死）。 */
    private val LOG_MAX_ENTRIES = 600


    /** 用户点了页头「返回」：由持有 Dialog 的一侧关闭菜单。 */
    var onExitRequested: (() -> Unit)? = null
    var onConfirmRestart: ((() -> Unit) -> Unit)? = null

    fun detach() {
        onLocalImageRequested = null; onLocalFontRequested = null
        onRefreshRequested = null; onExitRequested = null; onConfirmRestart = null
        if (current === this) current = null
        synchronized(recentPages) { recentPages.clear() }
    }

    /**
     * **App 模式**（模块自己的 SettingsActivity 用同一套 WebUI）。
     *
     * 2026-10-29 用户：「模块 App 界面也改成模块设置界面一样，只需要首页、功能页、设置页，
     * 功能页不需要模块的那些功能项先留空」。
     *
     * 置 true 后：
     * - `status()` 里带 `mode:"app"`，页面据此**隐藏日志页签与重启按钮**；
     * - 功能页（`root`）由调用方给一份「留空」的节点表。
     */
    var appMode: Boolean = false

    /** App 模式下由 Activity 提供状态（模块 App 拿不到 HookRegistry 的宿主数据）。 */
    var statusProvider: (() -> JSONObject)? = null

    override fun status(): JSONObject {
        // App 模式：状态由 Activity 提供（模块 App 里 HookRegistry 统计恒为 0，
        // 直接用它会把「已生效」显示成「未激活」）。
        statusProvider?.let { return it.invoke() }
        val (armed, total) = HookRegistry.stats()
        val features = JSONObject()
        mapOf(
            "adblock" to HookRegistry.FEATURE_ADBLOCK,
            "quality" to HookRegistry.FEATURE_QUALITY,
            "roam" to HookRegistry.FEATURE_ROAM,
            "sponsor" to HookRegistry.FEATURE_SPONSOR,
            "compat" to HookRegistry.FEATURE_COMPAT,
            "entry" to HookRegistry.FEATURE_ENTRY,
        ).forEach { (name, feature) ->
            val (a, t) = HookRegistry.statsOf(feature)
            features.put(name, if (t == 0) "未注册" else "$a / $t 装钩点")
        }
        return JSONObject()
            .put("active", armed > 0)
            .put("mode", if (appMode) "app" else "host")
            .put("armed", armed)
            .put("total", total)
            .put("master", runCatching { Prefs.bool(Prefs.K_MASTER) }.getOrDefault(false))
            .put("moduleVersion", ModuleInfo.VERSION)
            .put("hostVersion", hostVersionLabel())
            .put("features", features)
            // ---- 系统信息卡片的六项（顺序即展示顺序） ----
            .put("frameworkVersion", frameworkVersion())
            .put("frameworkApi", frameworkApi())
            .put("buildTime", buildTime())
            .put("deviceModel", com.bilipnp.app.core.framework.SysInfoFields.deviceModel())
            .put("deviceAndroid", com.bilipnp.app.core.framework.SysInfoFields.deviceAndroid())
            .put("deviceAbi", abiLabel())
    }

    /**
     * 框架版本：运行时从 [FrameworkInfo] 读（`Module.onModuleLoaded` 里绑定）。
     *
     * 宿主进程内可用，因为 `XposedModule` 实现了 `XposedInterface`，
     * 上面就有 `getFrameworkName()/getFrameworkVersion()/getApiVersion()`。
     * 读不到时（模块 App 进程）显示「未连接」，而不是假装知道。
     *
     * ★ 2026-10-29：六项字段统一由 [SysInfoFields] 计算 —— 否则模块端与 App 端会跑偏。
     */
    private fun frameworkVersion(): String {
        val info = com.bilipnp.app.core.framework.FrameworkInfo
        if (!info.bound) return com.bilipnp.app.core.framework.SysInfoFields.UNKNOWN
        return com.bilipnp.app.core.framework.SysInfoFields
            .frameworkVersion(info.frameworkName, info.frameworkVersion)
    }

    /** 框架 API 级别（运行时）。 */
    private fun frameworkApi(): String =
        com.bilipnp.app.core.framework.SysInfoFields
            .frameworkApi(com.bilipnp.app.core.framework.FrameworkInfo.apiLevel.toIntOrNull())

    /** 构建时间：模块 APK 的编译时间戳（不是安装时间）。 */
    private fun buildTime(): String =
        com.bilipnp.app.core.framework.SysInfoFields.buildTime(ctx)

    /**
     * 系统架构：**设备**架构 + 位宽（与 App 端同一实现，见 [com.bilipnp.app.core.framework.SysInfoFields.deviceAbi]）。
     *
     * ★ 2026-10-29 用户：「App 端一个显示 64 位，模块端显示 32 位？」
     *   根因：这里原来自己拼 `Build.SUPPORTED_ABIS.first()`（设备的，恒 arm64-v8a）
     *   + `Process.is64Bit()`（进程的）→ 宿主成 `arm64-v8a · 32 位`，自相矛盾。
     *   现在统一走 SysInfoFields，两端输出一致。
     */
    private fun abiLabel(): String =
        com.bilipnp.app.core.framework.SysInfoFields.deviceAbi()



    private fun hostVersionLabel(): String = runCatching {
        @Suppress("DEPRECATION")
        val info = ctx.packageManager.getPackageInfo("tv.danmaku.bili", 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        "${info.versionName} ($code)"
    }.getOrElse { ModuleInfo.HOST_VERSION_LABEL }

    override fun nodes(page: String): JSONObject {
        lastPage = page
        // Do not generate skin thumbnails while opening the feature index. Only pages displaying
        // those assets may warm them. Do not dump node contents/data URLs to storage on navigation.
        if (!viewGenTried && (page.startsWith("beauty") || page.startsWith("skin_") || page.startsWith("item:"))) {
            viewGenTried = true
            for (cat in com.bilipnp.app.feature.roam.LocalGarbAssets.CATS) runCatching {
                com.bilipnp.app.feature.roam.LocalGarbAssets.viewFile(ctx, cat)
            }
        }
        // ★ 2026-10-31：让「异步跑完后要重绘」的行能拉页面重绘。
        //   目前只有 UPOS 测速用（点一下 → 后台跑 → 结果贴到行尾），
        //   `UiNode.Action.run` 拿不到 onChanged，所以走这个静态钩子。
        com.bilipnp.app.feature.entry.menu.UposRefresh.hook = {
            onRefreshRequested?.invoke()
        }
        // ★ 2026-11-04：服务器连接页（启停/探活）同样要走重绘
        com.bilipnp.app.feature.entry.menu.SponsorServerMenuRefresh.hook = {
            onRefreshRequested?.invoke()
        }
        // ★ 2026-11-06：解析线路页（增删改线路）保存后要让页面重取节点
        com.bilipnp.app.feature.entry.menu.UnlockLinesRefresh.hook = {
            onRefreshRequested?.invoke()
        }
        val list = runCatching { nodesFor(page) }.getOrElse {
            Logger.w("webui", "nodes($page) failed: ${it.javaClass.simpleName}")
            listOf(UiNode.Note("页面加载失败：${it.javaClass.simpleName}"))
        }
        val arr = JSONArray()
        for (node in list) arr.put(toJson(node))
        synchronized(recentPages) { recentPages[page] = list }
        android.util.Log.i("BiliNP-WebUI", "nodes($page) -> ${list.size} nodes")
        return JSONObject().put("page", page).put("nodes", arr)
    }

    /**
     * 勾选列表类子页的真实候选（底栏 / 顶部标签 / 我的页）。
     *
     * ★ 2026-10-28：这三页原来在 WebUI 里用 bridge.js 的**演示数据**（写死的 4~6 项），
     * 于是「需要隐藏的项目」项数与真机对不上（用户反馈「项目数量不对」）。
     * 现在统一走这里 —— 与原生对话框**同一份候选来源**：
     * - bottom → [BottomBarFeature.candidates]（运行期捕获 → 宿主 `home_tab_v2.data` 缓存）
     * - top    → [HomeTabPolicy.LABELS]（上游固定 8 项）
     * - mine   → [MineHideAction.candidates]（AccountMine 快照 ∪ 已隐藏标题，排除「哔哩NP」）
     *
     * 每项都带 `checked`，勾选态与 `roam.hide_*` / `roam.mine.hide` 一致（勾选 = 隐藏）。
     */
    override fun pickItems(page: String): JSONObject {
        val out = JSONArray()
        val title: String
        val hint: String
        when (page) {
            "bottom" -> {
                title = BottomBarPolicy.TITLE_HIDE
                val entries = BottomBarFeature.candidates(ctx)
                val hidden = BottomBarPolicy.parseHidden(BottomBarFeature.hiddenRaw()) +
                    BottomBarPolicy.parseHidden(Prefs.string(Prefs.K_ADBLOCK_HOME_TABS))
                for (e in entries) {
                    val label = if (e.name.isNotEmpty()) e.name else e.id
                    out.put(JSONObject().put("title", label)
                        .put("checked", BottomBarPolicy.isHidden(e, hidden)))
                }
                hint = if (entries.isEmpty()) BottomBarPolicy.MSG_NO_CAPTURE
                else "勾选 = 隐藏该项；至少要保留一项底栏"
            }
            "top" -> {
                title = HomeTabPolicy.TITLE
                val hidden = HomeTabPolicy.parse(Prefs.string(HomeTabPolicy.KEY))
                HomeTabPolicy.VALUES.forEachIndexed { i, v ->
                    out.put(JSONObject()
                        .put("title", HomeTabPolicy.LABELS[i].toString())
                        .put("checked", v.toString() in hidden))
                }
                hint = "勾选 = 隐藏该项；一个都不勾 = 全部显示"
            }
            "mine" -> {
                title = MineHideAction.TITLE
                val selected = MineHideAction.selected()
                val list = MineHideAction.candidates()
                for (e in list) {
                    out.put(JSONObject().put("title", e.label).put("checked", e.label in selected))
                }
                hint = if (list.isEmpty()) MineHideAction.MSG_NO_CANDIDATES
                else "勾选 = 隐藏该项；候选里不含「哔哩NP」入口"
            }
            else -> return JSONObject().put("title", "未知列表").put("items", out)
        }
        android.util.Log.i("BiliNP-WebUI", "pickItems($page) -> ${out.length()} items")
        return JSONObject().put("title", title).put("hint", hint).put("items", out)
    }

    /** 勾选结果落库（与原生对话框同一套 save，全勾/全不勾的边界也一致）。 */
    override fun pickWrite(page: String, values: List<String>) {
        val picked = values.toSet()
        when (page) {
            "bottom" -> {
                val entries = BottomBarFeature.candidates(ctx)
                val checked = BooleanArray(entries.size) { i ->
                    val label = if (entries[i].name.isNotEmpty()) entries[i].name else entries[i].id
                    label in picked
                }
                val msg = BottomBarAction.saveHide(checked, entries)
                Logger.i("webui", "pickWrite(bottom): $msg")
            }
            "top" -> {
                val checked = BooleanArray(HomeTabPolicy.VALUES.size) { i ->
                    HomeTabPolicy.LABELS[i].toString() in picked
                }
                val msg = HomeTabAction.save(checked)
                Logger.i("webui", "pickWrite(top): $msg")
            }
            "mine" -> {
                val msg = MineHideAction.save(picked)
                Logger.i("webui", "pickWrite(mine): $msg")
            }
        }
    }

    private fun toJson(node: UiNode): JSONObject = when (node) {
        is UiNode.Link -> JSONObject()
            .put("type", "link").put("title", node.title).put("key", node.key)
            .put("summary", node.summary).put("pageId", node.pageId)
            .put("enabledKey", node.enabledKey)
            .put("value", runCatching { node.readEnabled() }.getOrDefault(false))
        is UiNode.Section -> JSONObject().put("type", "section").put("title", node.title)
        is UiNode.Note -> JSONObject().put("type", "note").put("title", node.title)
        is UiNode.Switch -> JSONObject()
            .put("type", "switch").put("title", node.title).put("key", node.key)
            .put("summary", node.summary).put("value", runCatching { node.read() }.getOrDefault(false))
        is UiNode.Nav -> JSONObject()
            .put("type", "nav").put("title", node.title).put("key", node.key)
            .put("summary", node.summary).put("pageId", node.pageId)
        is UiNode.Action -> JSONObject()
            .put("type", "action").put("title", node.title).put("key", node.key)
            .put("summary", node.summary).put("danger", node.danger)
        is UiNode.Info -> JSONObject()
            .put("type", "info").put("title", node.title).put("key", node.key)
            .put("summary", node.summary)
        is UiNode.Buttons -> {
            // 2026-11-06：WebUI（index.html）补上了 `node.type === 'buttons'` 渲染分支，
            // 这里不再降级成 note —— 降级会让模块 App 端只看到一行文字、点不了，
            // 而宿主内菜单（UiRenderer.buttonsRow）一直是真按钮，两端表现就割裂了。
            //
            // 动作寻址：UiNode 模型里只有 UiNode.Action 有自己的 key，
            // Buttons 的 N 个按钮共用节点 key，所以给每个 item 拼一个
            // `<节点key>#<序号>` 的临时 key 下发；网页点击时 handlers.action(key)
            // 原样回传，`runAction` 按 `#` 切开找到第 i 个 item 执行 ——
            // 复用 UiNode.Action 同一条 findNode 通路，不另造机制。
            val btnItems = JSONArray()
            node.items.forEachIndexed { i, item ->
                btnItems.put(
                    JSONObject()
                        .put("label", item.label)
                        .put("key", node.key + "#" + i)
                        .put("danger", item.danger),
                )
            }
            JSONObject()
                .put("type", "buttons").put("key", node.key)
                .put("title", node.title).put("summary", node.summary)
                .put("items", btnItems)
        }
        is UiNode.Thumb -> {
            val items = JSONArray()
            node.items.forEachIndexed { i, item ->
                items.put(
                    JSONObject()
                        .put("label", item.label)
                        .put("key", node.key + "#" + i)
                        .put("danger", item.danger),
                )
            }
            JSONObject()
                .put("type", "thumb").put("title", node.title).put("key", node.key)
                .put("summary", node.summary).put("url", node.url).put("items", items)
                // ★★ 2026-11-16 02:14 根因：`wide` 从来没序列化过 ——
                //   所以页面永远按默认方框渲染，我在 CSS 里怎么放大都不生效
                //   （用户：「缩略图没变化，改了么」）。
                .put("wide", node.wide)
                .also {
                    // ★ 03:53 诊断：把带缩略图的节点原样打出来（限流 8 条），
                    //   用来确认页面到底收到什么 url / wide —— 之前十几轮都是盲改，
                    //   这次先看清数据再说。
                    if (thumbDbg++ < 8) {
                        Logger.i(
                            "webui",
                            "thumb node: wide=" + node.wide + " url=" +
                                node.url.take(70).replace(":", ".").replace("/", "~"),
                        )
                    }
                }
        }
        is UiNode.Text -> JSONObject()
            .put("type", "text").put("title", node.title).put("key", node.key)
            .put("summary", node.summary).put("hint", node.hint)
            .put("enabledKey", node.enabledKey ?: "")
            .put("lines", node.lines)
            .put("value", runCatching { node.read() }.getOrDefault(""))
            .put("enabled", runCatching { node.readEnabled() }.getOrDefault(true))
        is UiNode.Range -> JSONObject()
            .put("type", "range").put("title", node.title).put("key", node.key)
            .put("summary", node.summary).put("hint", node.hint).put("unit", node.unit)
            .put("enabledKey", node.enabledKey)
            .put("min", runCatching { node.readMin() }.getOrDefault(""))
            .put("max", runCatching { node.readMax() }.getOrDefault(""))
            .put("enabled", runCatching { node.readEnabled() }.getOrDefault(true))
        is UiNode.Slider -> JSONObject()
            .put("type", "slider").put("title", node.title).put("key", node.key)
            .put("summary", node.summary).put("unit", node.unit)
            .put("min", node.min).put("max", node.max).put("step", node.step)
            .put("decimals", node.decimals)
            .put("enabledKey", node.enabledKey ?: "")
            .put("value", runCatching { node.read() }.getOrDefault(node.min))
            .put("enabled", runCatching { node.readEnabled() }.getOrDefault(true))
        is UiNode.Color -> {
            val pal = JSONArray().also { a -> node.palette.forEach { a.put(it) } }
            JSONObject()
                .put("type", "color").put("title", node.title).put("key", node.key)
                .put("summary", node.summary).put("palette", pal)
                .put("enabledKey", node.enabledKey ?: "")
                .put("value", runCatching { node.read() }.getOrDefault(""))
                .put("enabled", runCatching { node.readEnabled() }.getOrDefault(true))
        }
        is UiNode.SubtitlePreview -> {
            val spec = runCatching { node.read() }.getOrDefault(UiNode.PreviewSpec())
            JSONObject()
                .put("type", "subtitlePreview").put("title", node.title).put("key", node.key)
                .put("summary", node.summary)
                .put("sample", node.sample)
                .put("fontSizeSp", spec.fontSizeSp)
                .put("strokeWidth", spec.strokeWidth.toDouble())
                .put("bold", spec.bold)
                .put("fillColor", spec.fillColorArgb?.let { String.format("#%08X", it) } ?: "")
                .put("strokeColor", spec.strokeColorArgb?.let { String.format("#%08X", it) } ?: "")
                .put("removeBackground", spec.removeBackground)
                .put("offsetDp", spec.offsetDp)
                .put("shadow", spec.shadow)
                .put("shadowRadius", spec.shadowRadius.toDouble())
                .put("fontPath", spec.fontPath)
        }
        is UiNode.SearchBox -> {
            JSONObject()
                .put("type", "searchbox")
                .put("title", node.title)
                .put("key", node.key)
                .put("hint", node.hint)
                .put("value", runCatching { node.read() }.getOrDefault(""))
        }
        is UiNode.MenuButtons -> {
            val arr = JSONArray()
            node.items.forEachIndexed { i, item ->
                val opts = JSONArray()
                item.options.forEach { (v, l) ->
                    opts.put(JSONObject().put("value", v).put("label", l))
                }
                arr.put(
                    JSONObject()
                        .put("label", item.label)
                        .put("current", item.current)
                        .put("key", node.key + "#" + i)
                        .put("options", opts),
                )
            }
            JSONObject()
                .put("type", "menubuttons")
                .put("title", node.title)
                .put("key", node.key)
                .put("items", arr)
        }
        is UiNode.Radio -> {
            val opts = JSONArray()
            node.options.forEach { (value, label) ->
                val opt = JSONObject().put("value", value).put("label", label)
                // 2026-11-10 用户：「删除按钮放在和皮肤名一行在名字后面」。
                // 每项可带一个尾随按钮（不发 key：网页只回传 value，原生按 value 现算）。
                val tail = runCatching { node.optionAction?.invoke(value) }.getOrNull()
                if (tail != null) {
                    opt.put(
                        "action",
                        JSONObject().put("label", tail.label).put("danger", tail.danger),
                    )
                }
                opts.put(opt)
            }
            JSONObject()
                .put("type", "radio").put("title", node.title).put("key", node.key)
                .put("summary", node.summary)
                .put("dropdown", node.dropdown)
                .put("value", runCatching { node.read() }.getOrDefault(""))
                .put("options", opts)
        }
        is UiNode.CheckList -> {
            val items = JSONArray()
            runCatching { node.read() }.getOrDefault(emptyList()).forEach { (title, checked) ->
                items.put(JSONObject().put("title", title).put("checked", checked))
            }
            JSONObject()
                .put("type", "checklist").put("title", node.title).put("key", node.key)
                .put("summary", node.summary).put("emptyText", node.emptyText)
                .put("pageId", node.pageId)
                .put("items", items)
        }
        is UiNode.Cycle -> {
            // 2026-10-30 用户：「清晰度的选项呢？」—— 把档位列表也发给页面，
            // 页面就能弹出选择列表，而不是「点 9 次才到 4K」。
            val labels = JSONArray().also { a -> node.labels.forEach { a.put(it) } }
            val values = JSONArray().also { a -> node.values.forEach { a.put(it) } }
            JSONObject()
                .put("type", "cycle").put("title", node.title).put("key", node.key)
                .put("summary", node.summary)
                .put("label", runCatching { node.currentLabel() }.getOrDefault(""))
                .put("value", runCatching { node.read() }.getOrDefault(""))
                .put("options", labels).put("values", values)
        }
    }

    /** 设置页需要的整份外观参数。 */
    override fun appearance(): JSONObject {
        val v = UiPrefs.values
        val accents = JSONArray()
        UiPrefs.ACCENTS.forEach { (name, color) ->
            accents.put(JSONObject().put("name", name)
                .put("color", String.format("#%06X", 0xFFFFFF and color)))
        }
        val custom = if (v.customAccent == 0) "" else String.format("#%06X", 0xFFFFFF and v.customAccent)
        return JSONObject()
            .put("theme", v.theme)
            .put("accent", v.accent)
            .put("accentColor", String.format("#%06X", 0xFFFFFF and UiPrefs.accentColor()))
            .put("customAccent", custom)
            .put("fontPercent", v.fontPercent)
            .put("density", v.density)
            .put("radius", v.radius)
            .put("motion", v.motion)
            .put("blur", v.blur)
            .put("background", v.background)
            .put("bgBlur", v.backgroundBlur)
            .put("bgDim", v.backgroundDim)
            .put("bgZoom", v.backgroundZoom)
            .put("bgSat", v.saturation)
            .put("bgBright", v.brightness)
            .put("refraction", v.refraction)
            .put("edge", v.edge)
            .put("rimWidth", v.rimWidth)
            .put("rimBrightness", v.rimBrightness)
            .put("tint", v.tint)
            .put("accents", accents)
    }

    /**
     * 系统是否深色。
     *
     * ★ 2026-10-29 用户：「点随系统还是浅色模式，系统是深色」。
     *
     * 根因：页面里用 `matchMedia('(prefers-color-scheme: dark)')` 判断 —— 但 WebView 的
     * `prefers-color-scheme` 跟的是 **WebView 自己的**主题（宿主没开 force dark 时恒 light），
     * 不是系统设置。所以「随系统」永远判成浅色。
     * 现在由原生读 `Configuration.UI_MODE_NIGHT_MASK` 告诉页面，页面优先用它。
     */
    override fun systemDark(): Boolean = runCatching {
        val mode = ctx.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }.getOrDefault(false)

    override fun log(): String = runCatching {
        val file = Logger.currentFile() ?: return "（日志未初始化）"
        if (!file.exists()) return "（还没有日志：${file.absolutePath}）"
        val tail = file.readLines().takeLast(400)
        buildString {
            append(file.name).append(" · 末 ").append(tail.size).append(" 行")
            append(" · ").append(file.length() / 1024).append("KB\n")
            append("─".repeat(40)).append('\n')
            tail.forEach { append(it).append('\n') }
        }
    }.getOrElse { "读取日志失败：${it.javaClass.simpleName}" }

    /**
     * 系统 UI 字体栈（CSS `font-family` 值）。
     *
     * ★ 2026-10-29 用户：「用系统字体」→「根本不是系统字体」→「必须显式写出字体名，那我换个手机那不完了么」。
     *
     * 事实（真机取证）：
     * - Android WebView 的 `sans-serif` 在 `/system/etc/fonts.xml` 里**固定映射 Roboto**，
     *   不跟随厂商系统字体；
     * - 三星的系统字体 OneUI Sans 注册的 family 名是 **`sec`**（不是 `OneUI Sans`）；
     * - 各家厂商的 family 名都不一样，CSS 里写死一个必然在别的机器上失效。
     *
     * ⇒ 由**原生按厂商探测**返回合适的栈，页面只用 `var(--font-stack)`：
     * 换手机时这段代码自己给出对应厂商的字体名，页面和 CSS 一个字都不用改；
     * 探测不到就返回 `sans-serif`（那是标准 Android 的默认，仍然能显示）。
     *
     * 返回的字符串**只含白名单里的字体名与通用族**，由本方法拼出，不接受任何外部输入。
     */


    /**
     * 页面用的字体栈。
     *
     * ★ 2026-10-29 用户最终定案：「还是不行，算了直接嵌入用这个字体吧
     *   https://github.com/lxgw/LxgwWenKai」。
     *
     * 走过的弯路（都实测过，记录在此避免重犯）：
     * 1. `sans-serif` → Android 的 `/system/etc/fonts.xml` 硬映射 Roboto，不跟 OEM 字体；
     * 2. 厂商族名（三星 `sec`）→ canvas 量宽度确实不同（`secResolved=true`），
     *    但**中文仍不变** —— 因为 `OneUISans-VF.ttf` 与 `SECCJK-Regular-Extra.ttf`
     *    实测 `CJK=0`，一个中文字形都没有，中文只能落回 Noto；
     * 3. 内嵌系统字体 → 同上，白花 1.8MB。
     *
     * ⇒ 唯一可靠的办法：**自带一套中文字体**（LXGW WenKai 霞鹜文楷），
     *   子集化到 GB2312 6763 字 + ASCII + 界面符号，25.9MB → 3.5MB，
     *   由 `@font-face` 通过 WebViewAssetLoader 加载（不走 bridge 传 base64）。
     */
    override fun fontStack(): String = "'BiliNPSysUI', sans-serif"

    /**
     * 备份 / 恢复 / 恢复默认（设置页「备份与恢复」面板）。
     *
     * 2026-10-29 用户：「备份是要备份模块本身的设置和功能页的设置」——
     * 两块是两套存储：功能页 = [Prefs]（宿主 SP），模块界面 = `UiPrefs`（`bilipnp_ui` SP）。
     */
    override fun backupExport(): String =
        com.bilipnp.app.feature.entry.menu.BackupMenu.doExport(ctx)

    override fun backupImport(): String =
        com.bilipnp.app.feature.entry.menu.BackupMenu.startImportUI(ctx)

    override fun backupReset(): String =
        com.bilipnp.app.feature.entry.menu.BackupMenu.startResetUI(ctx)

    /**
     * 运行日志 —— **结构化返回**，供页面渲染成一条一卡（参照 WeKit 的日志页）。
     *
     * ★ 2026-10-29 用户第一轮：「你看一下 WeKit 的日志页怎么显示日志的，他的日志显示就很直观」。
     *
     * WeKit 的做法：每行写 `yyyy-MM-dd HH:mm:ss.SSS L/TAG callerTag: msg`（L = V/D/I/W/E/A），
     * 页面切成 `{time, level, tag, message}` 四段，**每条一张卡**：级别色块 + tag + 时间 + 等宽正文；
     * 超过 5 行的消息折叠成「前 5 行 + 展开箭头」。
     *
     * ★ 2026-10-29 用户第二轮：
     * 1. 「上面的运行日志今日多少行这些字不要了，在那个位置改成切换日期的，可以看哪一天的日志」
     *    ⇒ 返回 `dates`（日志里**真实存在**的日期，倒序）+ `date`（当前选中），页面渲染成日期选择器；
     * 2. 「最新的在上面，老的日志在下面」⇒ 解析完 **整体倒序**。
     *
     * ★ 2026-11-10 性能重写（用户：「日志页加载速度和流畅度」）：
     * 旧实现一次请求要**扫两遍** 4 个日志文件（`logDates` 一遍取日期、`readLinesOfDate` 再一遍
     * 取正文），日志涨到 2MB×4 时一次就是几十万行正则匹配 —— 真机上点日志页要卡一两秒。
     * 现在：
     * 1. **一遍扫描**同时收「所有日期」和「目标日期的行」；
     * 2. 结果按「文件大小+修改时间」做进程级缓存，重复进页/切回同一日期直接命中；
     * 3. 单次最多返回 [LOG_MAX_ENTRIES] 条（最新的那些），避免把几万条 JSON 塞过桥。
     *
     * @param date 要看的日期（`yyyy-MM-dd`）；空 = 最新一天
     */
    override fun logEntries(kind: String, date: String): JSONObject {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val crash = kind == "crash"
        val out = JSONArray()

        if (crash) {
            // ★ 2026-10-31 用户：「崩溃日志也要有（日期选择）」。
            //   `crash.log` 里每条记录以 `=== yyyy-MM-dd HH:mm:ss · thread=xxx ===` 开头
            //   （见 `Module.installCrashHandler`），所以按这个头切块、按日期过滤。
            val blocks = crashBlocks()
            if (blocks.isEmpty()) {
                return JSONObject().put("title", "崩溃日志")
                    .put("hint", "还没有崩溃记录")
                    .put("dates", JSONArray()).put("date", "").put("entries", out)
            }
            val crashDates = blocks.map { it.first }.distinct().sortedDescending()
            val crashDateArr = JSONArray().also { a -> crashDates.forEach { a.put(it) } }
            val crashTarget = date.ifBlank { crashDates.first() }
            for ((d, time, text) in blocks) {
                if (d != crashTarget) continue
                out.put(
                    JSONObject().put("level", "E").put("tag", "crash")
                        .put("time", time).put("message", text),
                )
            }
            val sizeKb = (Logger.crashFile()?.length() ?: 0L) / 1024
            return JSONObject().put("title", "崩溃日志")
                .put("hint", "${out.length()} 条 · ${sizeKb}KB")
                .put("dates", crashDateArr).put("date", crashTarget).put("entries", out)
                .put("cats", categoryList())
        }

        val scan = scanRunLogs()
        val dates = scan.dates
        val target = date.ifBlank { dates.firstOrNull() ?: "" }
        val dateArr = JSONArray().also { a -> dates.forEach { a.put(it) } }
        val lines = if (target.isBlank()) emptyList() else scan.byDate[target].orEmpty()

        var curLevel: String? = null
        var curTag: String? = null
        var curTime: String? = null
        val msgs = StringBuilder()
        val collected = ArrayList<JSONObject>()
        fun flush() {
            if (curTime == null && msgs.isEmpty()) return
            // ★ 2026-11-10 修「日志页出现 ? 号标识」：
            //   级别为空有两种来源 —— ① 升级前写的老格式行（`tag: msg`，没有级别）；
            //   ② 文件开头的裸续行（前面没有可归属的日志行）。
            //   旧实现一律下发空字符串，页面就画成 `?`，既不好看也看不出所以然。
            //   现在统一标成 `L`（legacy / 无级别），页面渲染成灰色的「旧」。
            val lv = (curLevel ?: "").ifBlank { "L" }
            val cat = com.bilipnp.app.core.util.LogCategory.of(curTag)
            collected.add(JSONObject().put("level", lv)
                .put("tag", curTag ?: "").put("time", curTime ?: "")
                .put("message", msgs.toString().trimEnd())
                .put("cat", cat.key)
                .put("catLabel", cat.label))
            msgs.setLength(0)
        }
        for (line in lines) {
            val m = RUN_LOG_RE.find(line)
            if (m != null) {
                flush()
                val g = m.groupValues
                curLevel = g[1]
                curTime = g[2].substringAfter(' ')   // 只要 `HH:mm:ss.SSS`，日期由选择器表达
                curTag = g[3]
                msgs.append(g[4])
                continue
            }
            // 老格式（升级前写的）：`tag: msg`，没有级别也没有时间。
            // 不认它就会把整段老日志当成一条「续行」折进第一张卡 —— 真机截图里那张
            // 级别 `?`、几百行的大块就是它。
            val legacy = LEGACY_LOG_RE.find(line)
            if (legacy != null) {
                flush()
                curLevel = null
                curTime = null
                curTag = legacy.groupValues[1]
                msgs.append(legacy.groupValues[2])
                continue
            }
            // 真正的续行（堆栈 / 多行消息）：折进上一条
            if (msgs.isNotEmpty()) msgs.append('\n')
            msgs.append(line)
        }
        flush()

        // ★ 最新在上、最老在下；超过上限只取最新的那些
        val from = (collected.size - LOG_MAX_ENTRIES).coerceAtLeast(0)
        for (i in collected.indices.reversed()) {
            if (i < from) break
            out.put(collected[i])
        }

        val hint = if (from > 0) "${out.length()} 条（较早 ${from} 条已省略）" else "${out.length()} 条"
        android.util.Log.i("BiliNP-WebUI",
            "logEntries kind=$kind date=$target entries=${out.length()} lines=${lines.size}" +
                " ms=" + (android.os.SystemClock.elapsedRealtime() - t0))
        return JSONObject().put("title", "运行日志")
            .put("hint", hint)
            .put("dates", dateArr).put("date", target).put("entries", out)
            .put("cats", categoryList())
    }

    /** 分类清单（页面顶部筛选用；key + 显示名 + 颜色）。 */
    private fun categoryList(): JSONArray {
        val arr = JSONArray()
        for (c in com.bilipnp.app.core.util.LogCategory.all) {
            arr.put(
                JSONObject().put("key", c.key).put("label", c.label)
                    .put("color", String.format("#%06X", 0xFFFFFF and c.color)),
            )
        }
        return arr
    }

    /** 一次扫描的结果：所有出现过的日期 + 按日期分组的原始行。 */
    private class LogScan(val dates: List<String>, val byDate: Map<String, List<String>>)

    /**
     * 扫一遍 `bilipnp.log` + 三个轮转文件，**同时**产出日期清单与按日期分组的行。
     *
     * 结果按「四个文件的大小 + 修改时间」缓存（2026-11-10）。日志是**追加写**，
     * 只要这四个数没变，内容就没变 —— 重复进日志页、切回同一日期都是零 I/O。
     */
    private fun scanRunLogs(): LogScan {
        val base = Logger.currentFile() ?: return LogScan(emptyList(), emptyMap())
        val dir = base.parentFile ?: return LogScan(emptyList(), emptyMap())
        // 轮转文件更老，先读它们，保证拼接后仍是「从老到新」（页面最后再整体倒序）
        val files = ArrayList<java.io.File>(4)
        for (i in 3 downTo 1) files.add(java.io.File(dir, "${base.name}.$i"))
        files.add(base)

        val stamp = buildString {
            for (f in files) {
                append(if (f.isFile) f.length() else -1L).append('@')
                append(if (f.isFile) f.lastModified() else 0L).append(';')
            }
        }
        synchronized(logCacheLock) {
            cachedScan?.let { if (cachedScanStamp == stamp) return it }
        }

        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
        val dates = LinkedHashSet<String>()
        val byDate = HashMap<String, MutableList<String>>()
        for (f in files) {
            if (!f.isFile) continue
            runCatching {
                f.bufferedReader().useLines { seq ->
                    seq.forEach { line ->
                        val d = lineDate(line, today)
                        // 无日期的老格式行：只在「看最新一天」时带上，避免污染历史日期
                        val key = d ?: today
                        dates.add(key)
                        byDate.getOrPut(key) { ArrayList() }.add(line)
                    }
                }
            }
        }
        // 老格式行（d == null）按「今天」归类，但只在真正属于今天时才该出现 —— 已在上面并入 today。
        val result = LogScan(dates.sortedDescending(), byDate)
        synchronized(logCacheLock) {
            cachedScan = result
            cachedScanStamp = stamp
        }
        return result
    }

    @Volatile private var cachedScan: LogScan? = null
    @Volatile private var cachedScanStamp: String = ""
    private val logCacheLock = Any()

    /**
     * 把 `crash.log` 切成 `(日期, 时间, 正文)` 块。
     *
     * 每条记录的头由 `Module.installCrashHandler` 写成：
     * `=== 2026-10-31 18:33:38 · thread=main ===`（前置换行）。
     * 取不到头的尾部内容（上一次写到一半）归到「最后一条已知日期」，没有已知日期就丢弃。
     */
    private fun crashBlocks(): List<Triple<String, String, String>> {
        val file = Logger.crashFile() ?: return emptyList()
        if (!file.exists() || file.length() == 0L) return emptyList()
        val text = runCatching { file.readText() }.getOrDefault("")
        if (text.isBlank()) return emptyList()
        val out = ArrayList<Triple<String, String, String>>()
        var curDate: String? = null
        var curTime = ""
        val body = StringBuilder()

        fun flush() {
            val d = curDate ?: return
            if (body.isNotBlank()) out.add(Triple(d, curTime, body.toString().trim()))
            body.setLength(0)
        }

        for (line in text.lines()) {
            val m = CRASH_HEAD_RE.find(line)
            if (m != null) {
                flush()
                curDate = m.groupValues[1]
                curTime = m.groupValues[2].substringAfter(' ')
                val rest = m.groupValues[3]
                body.append(if (rest.isBlank()) line.trim() else rest)
                continue
            }
            if (body.isNotEmpty()) body.append('\n')
            body.append(line)
        }
        flush()
        return out
    }

    /** `=== yyyy-MM-dd HH:mm:ss · thread=xxx ===` 的头。 */
    private val CRASH_HEAD_RE = Regex(
        """^===\s*(\d{4}-\d{2}-\d{2}) (\d{2}:\d{2}:\d{2})\s*·\s*thread=(\S*)\s*===$""",
    )

    /**
     * 日志里**真实存在**的日期，倒序（最新在前）。
     *
     * 为什么不是「最近 N 天」：日志按 2MB 轮转、只留 3 份，能覆盖多少天完全取决于写入量
     * （功能全开时一天就滚掉一份）。**枚举文件里实际出现的日期**比猜一个固定天数诚实 ——
     * 用户看到的就是真能翻到的范围。覆盖 `bilipnp.log` + `.1/.2/.3`，轮转走的老日期也能翻到。
     */
    private fun logDates(kind: String): List<String> {
        val base = (if (kind == "crash") Logger.crashFile() else Logger.currentFile())
            ?: return emptyList()
        val dir = base.parentFile ?: return emptyList()
        val files = ArrayList<java.io.File>()
        files.add(base)
        for (i in 1..3) files.add(java.io.File(dir, "${base.name}.$i"))

        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
        val dates = LinkedHashSet<String>()
        for (f in files) {
            if (!f.isFile) continue
            runCatching {
                f.bufferedReader().useLines { seq ->
                    seq.forEach { line -> lineDate(line, today)?.let { dates.add(it) } }
                }
            }
        }
        return dates.sortedDescending()
    }

    /** 取一行日志的日期（`yyyy-MM-dd`）；取不到返回 null。 */
    private fun lineDate(line: String, today: String): String? {
        // 新格式 `I/2026-10-29 18:27:51.787 tag: msg`
        if (line.length > 12 && line[1] == '/' && line[2].isDigit()) {
            val d = line.substring(2, 12)
            if (d[4] == '-' && d[7] == '-') return d
        }
        // 中间格式 `10-29 04:50:04 tag: msg`（只有 MM-dd，年份按今年补）
        if (line.length > 7 && line[2] == '-' && line[5] == ' ') {
            return today.substring(0, 4) + "-" + line.substring(0, 5)
        }
        return null
    }

    /** 某一天的原始日志行（跨 `bilipnp.log` 与轮转文件，从老到新拼接）。 */
    private fun readLinesOfDate(date: String): List<String> {
        val base = Logger.currentFile() ?: return emptyList()
        val dir = base.parentFile ?: return emptyList()
        val files = ArrayList<java.io.File>()
        // 轮转文件更老，先读它们，保证拼接后仍是「从老到新」（页面最后再整体倒序）
        for (i in 3 downTo 1) files.add(java.io.File(dir, "${base.name}.$i"))
        files.add(base)

        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .format(java.util.Date())
        val out = ArrayList<String>()
        for (f in files) {
            if (!f.isFile) continue
            runCatching {
                f.bufferedReader().useLines { seq ->
                    seq.forEach { line ->
                        val d = lineDate(line, today)
                        // 无日期的老格式行：只在「看最新一天」时带上，避免污染历史日期
                        if (d == date || (d == null && date == today)) out.add(line)
                    }
                }
            }
        }
        return out
    }


    /**
     * 一行日志的正则（与 [com.bilipnp.app.core.util.Logger] 的写法严格对应）：
     * `L/yyyy-MM-dd HH:mm:ss.SSS callerTag: message`
     * 分组：1=级别 2=时间 3=调用方tag 4=正文。
     */
    private val RUN_LOG_RE = Regex(
        """^([VDIWEAF])/(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})\s+(\S+):\s?(.*)$""",
    )

    /**
     * 老格式行：`tag: message`（升级前写的，没有级别与时间）。
     *
     * 只匹配「短标识 + 冒号 + 空格」，避免把堆栈行 `    at a.b.c(...)` 误判成日志行
     * （堆栈行以空格开头，且没有 `xx: ` 这种形状）。
     */
    private val LEGACY_LOG_RE = Regex("""^([A-Za-z_][A-Za-z0-9_]{1,24}): (.*)$""")

    /**
     * 崩溃日志（2026-10-29 用户：「日志页分成两项运行日志和崩溃日志」）。
     *
     * 与 [logEntries] 分开读：崩溃栈是同步写进 `crash.log` 的（见 `Module.installCrashHandler`），
     * 不经过 Logger 的异步队列，所以这里单独取尾部。
     */
    override fun crashLog(): String = runCatching {
        val file = Logger.crashFile() ?: return "（日志未初始化）"
        if (!file.exists() || file.length() == 0L) {
            return "（还没有崩溃记录）\n\n安装后一旦有未捕获异常，会连同线程名、异常栈、\n" +
                "最多 3 层 Caused by 一起写进这里。"
        }
        val tail = file.readLines().takeLast(600)
        buildString {
            append(file.absolutePath).append(" · ").append(file.length() / 1024).append("KB · 末 ")
            append(tail.size).append(" 行\n")
            append("─".repeat(40)).append('\n')
            tail.forEach { append(it).append('\n') }
        }
    }.getOrElse { "读取崩溃日志失败：${it.javaClass.simpleName}" }

    override fun clearLog() {
        runCatching { Logger.currentFile()?.writeText("") }
    }

    override fun clearCrashLog() {
        runCatching { Logger.crashFile()?.writeText("") }
    }

    /**
     * 页头「保存」：把当前日志另存一份到宿主的外部私有目录，返回可读路径。
     *
     * 为什么不写公共 `Download/`：Android 10+ 需要 MediaStore 或 SAF，而这里只是「留个副本
     * 方便用户自己取」，写进 `getExternalFilesDir` 已足够（adb 可取，其他应用读不到，
     * 与 [Logger] 的落盘口径一致）。
     */
    override fun saveLog(kind: String): String = runCatching {
        // 注意括号：`?:` 的优先级比 if 低，不括起来只会兜住 else 分支
        val src = (if (kind == "crash") Logger.crashFile() else Logger.currentFile())
            ?: return "日志未初始化"
        if (!src.exists()) return "还没有日志可保存"
        val dir = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "bilipnp")
        dir.mkdirs()
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val name = if (kind == "crash") "crash-$stamp.log" else "bilipnp-$stamp.log"
        val dst = java.io.File(dir, name)
        src.copyTo(dst, overwrite = true)
        Logger.i("webui", "log saved: ${dst.name} ${dst.length() / 1024}KB")
        dst.absolutePath
    }.getOrElse { "保存失败：${it.javaClass.simpleName}" }

    /**
     * 页头「分享」：把日志**正文**交给系统分享面板。
     *
     * 为什么不走 `FileProvider` 分享文件：本模块跑在宿主进程里，没有自己的
     * `<provider>`（清单里只有 Xposed 的），拿不到可用的 content:// URI。
     * 分享正文（末尾 800 行）已经够用，且不需要任何额外权限。
     */
    override fun shareLog(kind: String) {
        runCatching {
            val src = (if (kind == "crash") Logger.crashFile() else Logger.currentFile())
                ?: return
            if (!src.exists()) {
                android.widget.Toast.makeText(ctx, "还没有日志可分享", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            val body = src.readLines().takeLast(800).joinToString("\n")
            val activity = runCatching {
                var c: android.content.Context? = ctx
                while (c is android.content.ContextWrapper) {
                    if (c is android.app.Activity) return@runCatching c
                    c = c.baseContext
                }
                null
            }.getOrNull()
            if (activity == null) {
                // 没有 Activity 就只落盘，并提示路径
                val path = saveLog(kind)
                android.widget.Toast.makeText(ctx, "已保存到 $path", android.widget.Toast.LENGTH_LONG).show()
                return
            }
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_SUBJECT, src.name)
                putExtra(android.content.Intent.EXTRA_TEXT, body)
            }
            activity.startActivity(android.content.Intent.createChooser(intent, "分享日志"))
        }.onFailure {
            Logger.w("webui", "share log failed: ${it.javaClass.simpleName}")
            android.widget.Toast.makeText(ctx, "分享失败：${it.javaClass.simpleName}",
                android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun write(key: String, type: String, value: Any?) {
        // 2026-11-06 诊断「本地图片点了没反应」：证明 JS 的 write 请求到了原生桥。
        Logger.i("ui", "bridge write: $key ($type)")
        when (type) {
            "switch" -> {
                val b = value as? Boolean ?: return
                // A compound row's enable switch has its own key; never dispatch it as a navigation or value edit.
                val setter = synchronized(recentPages) {
                    recentPages.values.toList().asReversed().asSequence().flatten()
                        .mapNotNull { it.switchFor(key) }.firstOrNull()
                } ?: error("该开关尚未加载，请重新打开当前子页")
                setter(b)
            }
            // 「开关 + 输入框」行的值：直接写配置键（逗号分隔文本，空串 = 清除）
            "text" -> {
                val raw = value as? String ?: ""
                when (val n = findNode(key)) {
                    is UiNode.SearchBox -> n.write(raw)
                    is UiNode.Text -> n.write?.invoke(raw)
                    else -> Unit
                }
            }
            // 搜索框的「搜索」按钮
            "search" -> (findNode(key) as? UiNode.SearchBox)?.onSearch?.invoke()
            // 区间行：{min, max} 两个框 → 拼成 `1-500` 写回，并联动开关
            "range" -> {
                val obj = value as? JSONObject
                val min = obj?.optString("min", "").orEmpty()
                val max = obj?.optString("max", "").orEmpty()
                (findNode(key) as? UiNode.Range)?.write?.invoke(min, max)
            }
            // 单选列表：写回选中的 value
            // 档位选择：按 index 取该节点的 values[i] 写入
            "cycleIndex" -> {
                val i = value as? Int ?: return
                val node = findNode(key) as? UiNode.Cycle ?: return
                val v = node.values.getOrNull(i) ?: return
                node.write(v)
            }
            "radio" -> {
                val v = value as? String ?: return
                (findNode(key) as? UiNode.Radio)?.write?.invoke(v)
            }
            // 并排下拉按钮：key = `<节点key>#<按钮序号>`，value = 选项 value
            "menu" -> {
                val v = value as? String ?: return
                val base = key.substringBeforeLast('#')
                val idx = key.substringAfterLast('#').toIntOrNull() ?: return
                val node = findNode(base) as? UiNode.MenuButtons ?: return
                node.items.getOrNull(idx)?.onPick?.invoke(v)
            }
            // 圆点行的尾随按钮（2026-11-10：删除这类动作）：只执行按钮，不动选中态
            "radioAction" -> {
                val v = value as? String ?: return
                val radio = findNode(key) as? UiNode.Radio ?: return
                val item = radio.optionAction?.invoke(v) ?: return
                runCatching { item.run() }
            }
            // 勾选列表：整份勾选标题集合回写
            "checklist" -> {
                val arr = value as? org.json.JSONArray
                val picked = ArrayList<String>()
                if (arr != null) for (i in 0 until arr.length()) {
                    arr.optString(i, "").takeIf { it.isNotEmpty() }?.let { picked.add(it) }
                }
                (findNode(key) as? UiNode.CheckList)?.write?.invoke(picked)
            }
            // 拖动条：整数进度值 → 节点 write
            "slider" -> {
                val v = (value as? Number)?.toInt() ?: return
                (findNode(key) as? UiNode.Slider)?.write?.invoke(v)
            }
            // 颜色：`#AARRGGBB`
            "color" -> {
                val v = value as? String ?: return
                (findNode(key) as? UiNode.Color)?.write?.invoke(v)
            }
            "action" -> runAction(key)
            "int" -> writeAppearanceInt(key, value as? Int ?: return)
            "bool" -> {
                if (key == "ui.motion") UiPrefs.update { it.copy(motion = value as? Boolean ?: true) }
            }
            "theme" -> UiPrefs.setThemeMode(value as? String ?: "system")
            "accent" -> UiPrefs.setAccentIndex(value as? Int ?: 0)
            "accentColor" -> parseColor(value as? String)?.let { UiPrefs.setCustomAccent(it) }
            "index" -> {
                if (key == "ui.pickBg") {
                    val i = (value as? Int ?: 1).coerceIn(1, 8)
                    UiPrefs.update { it.copy(background = i) }
                    cached = null; cachedKey = null   // 换图必须作废原图缓存
                }
            }
        }
        onChanged()
    }

    /** 外观整型参数（滑杆）。 */
    private fun writeAppearanceInt(key: String, v: Int) {        when (key) {
            "ui.blur" -> UiPrefs.setBlurDp(v)
            "ui.radius" -> UiPrefs.setRadiusDp(v)
            "ui.font" -> UiPrefs.update { it.copy(fontPercent = v.coerceIn(85, 140)) }
            "ui.density" -> UiPrefs.update { it.copy(density = v.coerceIn(80, 130)) }
            "ui.bg.blur" -> UiPrefs.update { it.copy(backgroundBlur = v.coerceIn(0, 24)) }
            "ui.bg.dim" -> UiPrefs.update { it.copy(backgroundDim = v.coerceIn(0, 80)) }
            "ui.bg.zoom" -> UiPrefs.update { it.copy(backgroundZoom = v.coerceIn(100, 180)) }
            "ui.bg.sat" -> UiPrefs.update { it.copy(saturation = v.coerceIn(0, 180)) }
            "ui.bg.bright" -> UiPrefs.update { it.copy(brightness = v.coerceIn(40, 180)) }
            else -> Unit
        }
    }

    private fun runAction(key: String) {
        // 2026-11-06 诊断「本地图片点了没反应」：证明动作分发已进入。
        Logger.i("ui", "runAction: $key")
        when (key) {
            "ui.pickBg" -> UiPrefs.update { it.copy(background = (it.background % 8) + 1) }
            "ui.resetBg" -> {
                // 恢复默认 = 回内置 1 号并**删掉本地背景图**（否则索引虽然回 1，
                // 文件还躺在私有目录里，下次又可能被当成 0 号来源）。
                runCatching { com.bilipnp.app.ui.nativeui.LocalImagePicker.clear(ctx) }
                UiPrefs.update {
                    it.copy(background = 1, backgroundZoom = 100, backgroundDim = 18,
                        backgroundBlur = 0, saturation = 100)
                }
            }
            // 本地图片：交给持有 Activity 的一侧打开系统选择器
            "ui.localBg" -> onLocalImageRequested?.invoke()
            // 字幕字体文件：同上，走系统「文件」选择器（SAF）
            "roam.subtitle_style_typeface" -> onLocalFontRequested?.invoke()
            else -> {
                // 先按普通动作行走（保持既有行为不变）；
                // 找不到再解析「一行多按钮」的 `<节点key>#<序号>`（见 toJson 的 Buttons 分支）：
                // 网页回传的 item key 是临时拼的，findNode 认不出整串，必须切回节点 key + 序号。
                val action = findNode(key) as? UiNode.Action
                if (action != null) {
                    action.run.invoke()
                    return
                }
                val hash = key.lastIndexOf('#')
                if (hash > 0) {
                    val nodeKey = key.substring(0, hash)
                    val index = key.substring(hash + 1).toIntOrNull()
                    if (index != null) {
                        // Buttons 与 Thumb 都是「一个节点带 N 个按钮」的同一种寻址方式
                        val items = when (val n = findNode(nodeKey)) {
                            is UiNode.Buttons -> n.items
                            is UiNode.Thumb -> n.items
                            else -> emptyList()
                        }
                        val item = items.getOrNull(index)
                        if (item != null) {
                            item.run.invoke()
                            return
                        }
                    }
                }
            }
        }
    }

    override fun cycle(key: String): JSONObject {
        val node = findNode(key) as? UiNode.Cycle ?: return JSONObject()
        val next = node.nextValue()
        node.write(next)
        onChanged()
        return JSONObject().put("label", node.currentLabel()).put("value", next)
    }

    override fun lensParam(param: String, value: Int) {
        UiPrefs.update {
            when (param) {
                "strength" -> it.copy(refraction = value)
                "edge" -> it.copy(edge = value)
                "rimW" -> it.copy(rimWidth = value)
                "rimB" -> it.copy(rimBrightness = value)
                "tint" -> it.copy(tint = value)
                else -> it
            }
        }
        onChanged()
    }

    override fun lensParamReset() {
        // 与 AppearanceValues 的默认值一致：26 / 34 / 4 / 15 / 0（Xmark 出厂值）
        UiPrefs.update {
            it.copy(refraction = 26, edge = 34, rimWidth = 4, rimBrightness = 15, tint = 0)
        }
        onChanged()
    }

    override fun resetAppearance() {
        UiPrefs.reset()
        onChanged()
    }

    /** `#RRGGBB` → ARGB int；格式不对返回 null（页面给什么颜色都只是装饰，别崩）。 */
    private fun parseColor(text: String?): Int? {
        val raw = text?.trim()?.removePrefix("#") ?: return null
        if (raw.length != 6) return null
        val rgb = raw.toLongOrNull(16)?.toInt() ?: return null
        return rgb or 0xFF000000.toInt()
    }

    private fun findNode(key: String): UiNode? {
        // ★ 2026-11-11：先查「最近渲染过的几个页面」的**缓存节点表**（不再重新构建页面，
        //   也不再只依赖 lastPage —— 后台刷新会把 lastPage 顶掉，导致点了没反应）。
        synchronized(recentPages) {
            for ((_, list) in recentPages) {
                list.firstOrNull { it.key == key }?.let { return it }
            }
        }
        // 兜底：最近一页 + 三个根页（老路径，节点表还没建立时用）
        val pages = LinkedHashSet<String>()
        lastPage?.let { pages.add(it) }
        pages.addAll(listOf("root", "settings", "home"))
        for (page in pages) {
            val list = runCatching { nodesFor(page) }.getOrNull() ?: continue
            list.firstOrNull { it.key == key }?.let { return it }
        }
        return null
    }

    // Independent enable switches are resolved against rendered nodes by switchFor(), not arbitrary preference keys.

    /**
     * 内置壁纸 → data URL。
     *
     * **尺寸拿满，编码用高质量 JPEG**：
     * ① 资产已经是 2400px 长边（`tools/Compress-Backgrounds.py` 按运行时钳制上限压过），
     *    `WallpaperAssets.decode` 的 `maxEdge` 上限也是 2400 —— 传 2400 正好取到全部像素，
     *    传更大只会被 coerce 掉；
     * ② 编码从 PNG 换成 JPEG q95：同一张 2400px 壁纸，PNG 会产出 10MB 级 data URL，
     *    WebView 解码后还要再占一份，宿主里直接 OOM；JPEG q95 是 ~700KB，肉眼无差
     *    （源文件本来就是 JPEG，PNG 只是把 JPEG 的块效应无损地放大了一遍）。
     */
    /**
     * 壁纸 → data URL。
     *
     * **`background == 0` = 本地图片**（2026-11-06 修「本地图片选完不生效」）：
     * [com.bilipnp.app.ui.nativeui.LocalImagePicker] 把选中图复制到
     * `files/bilipnp/custom_bg.jpg` 并把索引写成 0，这里读到 0 就解码这张文件；
     * 文件不存在（被清数据等）回落内置 1 号。缓存键带文件 mtime ——
     * 用户换图后同一索引也要重编码，不能沿用旧 data URL。
     */
    override fun wallpaper(): String? = synchronized(wallpaperLock) {
        Logger.i("webui", "wallpaper(): bgIndex=" + UiPrefs.values.background + " localExists=" + com.bilipnp.app.ui.nativeui.LocalImagePicker.backgroundFile(ctx).isFile)
        val t0 = android.os.SystemClock.elapsedRealtime()
        val index = UiPrefs.values.background
        val local = com.bilipnp.app.ui.nativeui.LocalImagePicker.backgroundFile(ctx)
        if (index == 0 && local.isFile) {
            // ★★ 2026-11-16 02:01：**不再走 base64 data URL**。
            //   data URL 有几 MB，经 JS 桥传进 WebView 偶发解析失败/超时 ——
            //   用户看到的就是「菜单背景有时不显示」，而且没有任何报错。
            //   改成虚拟域名 https://appassets.androidplatform.net/local/<文件名>，
            //   由 WebUiHost 的 PathHandler 直接读文件流（已加 local/ 分支 + 长缓存）。
            // ★★ 04:17 用户：「模块菜单背景还是没显示」—— 虚拟域名那条路实测没通
            //   （WebViewAssetLoader 只注册 /assets/，我补的拦截没生效）。
            //   **改回最稳的方式**：和内置壁纸完全一样 —— 缩到 1280 宽、JPEG q72、
            //   走 data URL（内置壁纸就靠这个正常显示，约 90KB，过桥没问题）。
            val key2 = "local:${local.lastModified()}"
            cached?.let { if (cachedKey == key2) return it }
            val bmpW = runCatching {
                val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(local.absolutePath, options)
                var sample = 1
                val longest = maxOf(options.outWidth, options.outHeight)
                while (longest / sample > 1600) sample *= 2
                options.inSampleSize = sample
                options.inJustDecodeBounds = false
                android.graphics.BitmapFactory.decodeFile(local.absolutePath, options)
            }.getOrNull() ?: return fallbackWallpaper(index, t0)
            val span = maxOf(bmpW.width, bmpW.height)
            val scaled = if (span > 1280) android.graphics.Bitmap.createScaledBitmap(bmpW,
                (bmpW.width * 1280f / span).toInt().coerceAtLeast(1),
                (bmpW.height * 1280f / span).toInt().coerceAtLeast(1), true) else bmpW
            val bos = ByteArrayOutputStream()
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 72, bos)
            if (scaled !== bmpW) scaled.recycle()
            bmpW.recycle()
            val bytesW = bos.toByteArray()
            val url = "data:image/jpeg;base64," + Base64.encodeToString(bytesW, Base64.NO_WRAP)
            cached = url
            cachedKey = key2
            Logger.i(
                "webui",
                "wallpaper local ${bytesW.size / 1024}KB ms=" +
                    (android.os.SystemClock.elapsedRealtime() - t0),
            )
            return url
        }
        return fallbackWallpaper(index, t0)
    }

    /** 作废壁纸缓存（2026-11-06 本地图片链路：换图后必须重编码，不能沿用旧 data URL）。 */
    fun invalidateWallpaper() {
        synchronized(wallpaperLock) {
            cached = null
            cachedKey = null
        }
    }

    /**
     * **预热壁纸编码**（2026-11-10 流畅度优化）。
     *
     * 真机实测：`wallpaper #8 1562x2400 jpeg=476KB ms=643` —— 解码 + JPEG 编码 + base64
     * 一共 643ms。页面 `boot()` 一加载就会 `bridge.call('wallpaper')`，这 643ms 以前
     * 直接压在首屏路径上（`page finished totalMs=2975` 里占大头）。
     *
     * 现在由持有 Dialog 的一侧在 `WebView` 建好之前先丢到后台线程算一遍，
     * 页面真正来要的时候直接命中 [cached]（`wallpaper()` 的缓存键只看索引/mtime，不变即复用）。
     */
    fun prewarmWallpaper() {
        if (cached != null) return
        Thread({
            runCatching { wallpaper() }
        }, "bilinp-wallpaper-warm").apply { isDaemon = true }.start()
    }

    /** 内置 1..8 → data URL（原 wallpaper 主体；0 号没有本地图时也落到这里）。 */
    private fun fallbackWallpaper(index: Int, t0: Long): String? {
        val safeIndex = if (index in 1..8) index else 1
        val key = "full:$safeIndex"
        cached?.let { if (cachedKey == key) return it }
        // ★ 2026-11-12：不再是「只降质量」——实测 7 次推送会让渲染进程崩掉，
        //   大 data URL 是诱因之一。2400px/q85（476KB）→ **1280px / q72**（约 90KB），
        //   base64 后 ~120KB，对磨砂背景观感基本无损，但过桥和纹理重建便宜一个数量级。
        val bitmap = runCatching { WallpaperAssets.decode(ctx, safeIndex, 1280) }.getOrNull() ?: return null
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 72, out)
        val bytes = out.toByteArray()
        val url = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
        android.util.Log.i("BiliNP-WebUI",
            "wallpaper #$safeIndex ${bitmap.width}x${bitmap.height} jpeg=${bytes.size / 1024}KB" +
                " ms=" + (android.os.SystemClock.elapsedRealtime() - t0))
        cached = url
        cachedKey = key
        return url
    }

    /** 设置页缩略图：只做预览用，可以小。 */
    override fun thumbnails(): org.json.JSONArray {
        // ★ 2026-11-13 用户：「设置页的背景选择内置的背景读取半天读取不出来」。
        //   原来每次调用都重新 decode 8 张内置壁纸（首次还要从模块 APK 里 unzip）
        //   再 base64 —— 进一次外观页就重算一遍。这里加进程内缓存，第二次起是零成本。
        thumbsCache?.let { return it }
        synchronized(thumbCacheLock) {
            thumbsCache?.let { return it }
            val arr = buildThumbnails()
            thumbsCache = arr
            return arr
        }
    }

    @Volatile
    private var thumbsCache: org.json.JSONArray? = null

    private val thumbCacheLock = Any()

    private fun buildThumbnails(): org.json.JSONArray {
        val arr = org.json.JSONArray()
        for (i in 1..8) {
            val small = runCatching { WallpaperAssets.decode(ctx, i, 240) }.getOrNull() ?: continue
            val out = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 82, out)
            arr.put(JSONObject()
                .put("index", i)
                .put("url", "data:image/jpeg;base64," +
                    Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)))
        }
        return arr
    }

    /**
     * 页头「重启」：结束宿主进程。
     *
     * 模块的钩子在每次冷启动时重装，所以「重启」不是跳转，是真的把哔哩哔哩杀掉 —— 
     * 用户自己重新打开即可。延迟 700ms 让页面先把 toast 画出来，否则看不到任何反馈。
     */
    /**
     * 页头「重启」：结束宿主进程并**重新拉起哔哩哔哩**。
     *
     * ★ 2026-10-29 用户：「点重启按钮 b 站关闭了但没重新启动」。
     *
     * 根因：原来只 `killProcess(myPid())` —— 进程死了就没有任何人再启动它。
     * 现在改成「先排好重启 Intent，再杀自己」：
     * 1. `AlarmManager.setExact` 排一个 800ms 后的启动 Intent（`PendingIntent` 由系统持有，
     *    我们进程死了它照样会触发）；
     * 2. 再杀进程。用户看到的是「黑一下 → 哔哩哔哩自己回来了」。
     *
     * 为什么不用 `startActivity` + `finish`：宿主是单 Activity 常驻架构，finish 只是退到桌面，
     * 冷启动钩子也不会重装 —— 用户要的是「重启后钩子重装」，那必须真的换一个进程。
     */
    override fun restartHost() {
        // 只有显式点击并经过应用内二次确认才执行；旧 WebUI 未接回调时也给出确认框。
        val confirm = onConfirmRestart
        if (confirm != null) {
            confirm(::restartConfirmed)
            return
        }
        val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
        if (act == null) {
            android.widget.Toast.makeText(ctx, "当前窗口无法显示重启确认", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(act)
            .setTitle("重启哔哩哔哩")
            .setMessage("要关闭并重新打开哔哩哔哩吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("重新打开") { _, _ -> restartConfirmed() }
            .show()
    }

    private fun restartConfirmed() {
        android.widget.Toast.makeText(ctx, "正在重启哔哩哔哩…", android.widget.Toast.LENGTH_SHORT).show()
        runCatching {
            val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                ?: android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                    addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                    setPackage(ctx.packageName)
                }
            launch.addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                    android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED,
            )
            val options = android.app.ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 35) {
                options.setPendingIntentCreatorBackgroundActivityStartMode(
                    android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                )
            }
            val pending = android.app.PendingIntent.getActivity(
                ctx, 0x4E58, launch,
                android.app.PendingIntent.FLAG_CANCEL_CURRENT or
                    android.app.PendingIntent.FLAG_IMMUTABLE,
                options.toBundle(),
            )
            val am = ctx.getSystemService(android.content.Context.ALARM_SERVICE)
                as? android.app.AlarmManager
            val triggerAt = android.os.SystemClock.elapsedRealtime() + 1_200L
            var scheduled = false
            if (am != null) {
                scheduled = runCatching {
                    if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                        am.setExactAndAllowWhileIdle(
                            android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending,
                        )
                    } else {
                        am.setAndAllowWhileIdle(
                            android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pending,
                        )
                    }
                    true
                }.getOrDefault(false)
            }
            Logger.i("webui", "restart scheduled=$scheduled -> ${ctx.packageName}")
            if (!scheduled) {
                pending.cancel()
                android.widget.Toast.makeText(ctx, "系统未接受重启计划，请手动重新打开", android.widget.Toast.LENGTH_LONG).show()
                return
            }
        }.onFailure {
            Logger.w("webui", "restart schedule failed: ${it.javaClass.simpleName}")
        }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
                .onFailure { Logger.w("webui", "restart kill failed: ${it.javaClass.simpleName}") }
        }, 700L)
    }

    /**
     * 页头「返回」：关掉模块菜单，回到哔哩哔哩。
     *
     * 页面自己不知道它在 Dialog 里，所以由持有 Dialog 的一侧关窗（见 NativeMenuDialog 里
     * 注入的回调）。默认实现什么都不做 —— 浏览器预览时点它没有副作用。
     */
    override fun exitMenu() {
        onExitRequested?.invoke()
    }

    // ★ 2026-11-26：`cached`/`cachedKey` 原来没有 @Volatile，且 `wallpaper()` 没有互斥 ——
    //   真机实测点开模块菜单时 4 个线程同时进 wallpaper()，各自解码+JPEG+base64
    //   （日志里 4 条 `wallpaper #2 ... ms=1500`），叠加宿主本身的内存压力后
    //   WebView GPU 上下文丢失、宿主进程被 SIGSYS 杀掉 → 用户看到「点模块菜单就重启B站」。
    //   修法：字段 volatile + 整个计算过程单飞（synchronized），并发请求只算一次、其余直接复用。
    @Volatile private var cached: String? = null
    @Volatile private var cachedKey: String? = null
    private val wallpaperLock = Any()

    companion object {
        /** 2026-11-10：当前正在用的桥，供模块侧触发「页面重取节点」。 */
        @Volatile var current: MenuBridge? = null
    }
}
