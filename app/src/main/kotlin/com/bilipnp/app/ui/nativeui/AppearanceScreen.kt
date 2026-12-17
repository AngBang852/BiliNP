package com.bilipnp.app.ui.nativeui

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.BuildConfig
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.update.UpdateCenter
import com.bilipnp.app.core.update.UpdateInstaller
import com.bilipnp.app.feature.roam.SubtitleStylePolicy
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Native settings. Configuration callbacks request their respective user flows, never a direct restore/clear. */
internal class AppearanceScreen(
    private val ctx: Context,
    private val onVisualChange: () -> Unit,
    private val onExportConfig: (() -> Unit)? = null,
    private val onImportConfig: (() -> Unit)? = null,
    private val onClearConfig: (() -> Unit)? = null,
    statusInset: Int = 0,
    private val sharedActions: Boolean = true,
) {
    private val page = NativeUi.page(ctx, UiTheme.DOCK_HEIGHT + 40)
    val scroll: ScrollView = page.first
    private val column = page.second
    private val root = FadeHeaderScaffold(ctx, scroll, scroll, header(), statusInset)
    private fun header() = FeatureOverview.header(ctx, "设置", "", null, sharedActions)
    private val rows = SettingsRows(ctx)
    private val hosted = ctx.packageName == HOST_PACKAGE
    private val hostVersion: String? by lazy { currentHostVersion() }
    private var popup: AnchoredLogMenu? = null
    private var status: TextView? = null
    private var closed = false
    private var previewing = false

    /**
     * 「更新」区块（2026-12-17）。
     *
     * 单独一个 holder：检查是异步的，结论回来时只重建这一块 —— 整页 `render()` 会重置滚动位置，
     * 用户正看到「关于」时不该被拽回页首。
     *
     * 只在模块 App（`hosted == false`）显示：宿主进程里自动联网既多一次外发请求，
     * 也会让 B 站的风控把模块的相关请求一并看得更清楚，代价不值。
     */
    private val updateHolder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private var lastUpdate: UpdateCenter.State? = null
    private var awaitingManual = false
    private var lastVersionLine: String? = null
    private val updateListener: (UpdateCenter.State) -> Unit = { s ->
        lastUpdate = s
        if (!closed) {
            if (awaitingManual && s.phase != UpdateCenter.Phase.CHECKING) {
                awaitingManual = false
                val msg = when (s.phase) {
                    UpdateCenter.Phase.AVAILABLE -> "发现新版本 ${s.update?.versionName.orEmpty()}"
                    UpdateCenter.Phase.UPTODATE -> "已是最新"
                    UpdateCenter.Phase.FAILED -> "检查失败：${s.message.ifBlank { "更新源不可达" }}"
                    else -> ""
                }
                if (msg.isNotEmpty()) {
                    android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            val line = versionLineText(s)
            if (line != lastVersionLine) {
                // 版本行文字变了（出现新版本 / 忽略后回落）：整页重绘并保持滚动位置。
                lastVersionLine = line
                repaint("settings:check-update")
            } else {
                rebuildUpdate()
            }
        }
    }

    /** 版本副标题：当前版本；有新版时在版本号后面接「→ 新版」。 */
    private fun versionLineText(s: UpdateCenter.State = UpdateCenter.current(ctx)): String {
        val base = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        val u = s.update
        return if (u != null && com.bilipnp.app.core.update.UpdateFeed.isNewer(u.versionCode, BuildConfig.VERSION_CODE)) {
            "$base → ${u.versionName}"
        } else {
            base
        }
    }

    /** 应用内下载安装（模块 App 自身）的进度回调：只重建更新区。 */
    private val installerListener: (UpdateInstaller.State) -> Unit = {
        if (!closed) rebuildUpdate()
    }

    /** 关于卡片行：summary 非空就渲染小字；openUrl 非空整行可点（Telegram/GitHub 行不显示小字链接）。 */
    private fun linkRow(symbol: String, title: String, summary: String, openUrl: String?): View {
        val row = rows.infoWithIcon(symbol, title, if (openUrl.isNullOrEmpty()) summary else "")
        if (openUrl.isNullOrEmpty()) return row
        row.isClickable = true; row.isFocusable = true
        row.foreground = UiTheme.rowRipple(ctx)
        row.contentDescription = "$title $openUrl"
        row.setOnClickListener {
            runCatching {
                ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(openUrl)))
            }.onFailure {
                android.widget.Toast.makeText(ctx, "打开链接失败：${it.javaClass.simpleName}", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        return row
    }

    init {
        column.setPadding(column.paddingLeft, 0, column.paddingRight, column.paddingBottom)
    }

    fun build(): FadeHeaderScaffold { render(); return root }

    fun close() {
        if (closed) return
        closed = true
        UpdateCenter.removeListener(updateListener)
        UpdateInstaller.removeListener(installerListener)
        popup?.dismiss(); popup = null
        if (previewing) UiPrefs.save()
        status = null; column.removeAllViews(); root.removeAllViews()
    }

    fun updateStatus() {
        val label = if (previewing) "预览中 · 松手保存" else ""
        status?.let {
            if (it.text != label) it.text = label
            it.visibility = if (previewing) View.VISIBLE else View.GONE
        }
    }

    private fun repaint(focusKey: String) {
        if (closed) return
        val y = scroll.scrollY
        popup?.dismiss(); popup = null
        onVisualChange()
        root.replaceHeader(header())
        render()
        scroll.post {
            if (!closed && scroll.isAttachedToWindow) {
                if (!root.isInTouchMode) root.findViewWithTag<View>(focusKey)?.requestFocus()
                scroll.scrollTo(0, y)
            }
        }
    }

    private fun render() {
        if (closed) return
        status = null; column.removeAllViews()
        root.setBackgroundColor(UiTheme.sheet(ctx))

        val v = UiPrefs.values
        val dock = StyleOptions.dockMode(ctx)
        val ui = mutableListOf<View>()
        ui += choice("ui-style", "style", "界面风格", "切换模块的页面和控件样式", StyleOptions.uiStyle(ctx), UI_STYLES) { StyleOptions.setUiStyle(ctx, it) }
        ui += choice("theme", "mode", "主题模式", "选择模块的明暗外观", v.theme, THEMES, UiPrefs::setThemeMode)
        val accentKey = "settings:accent"
        val accent = UiPrefs.ACCENTS.getOrNull(v.accent)?.first ?: "自定义"
        ui += rows.choice(accentKey, "color", "主题色", accent, "用于选中项和界面控件") { anchor ->
            options(anchor, UiPrefs.ACCENTS.map { it.first } + "自定义", v.accent) { i ->
                if (i == UiTokens.ACCENT_CUSTOM_INDEX) chooseCustomColor()
                else if (i != v.accent) { UiPrefs.setAccentIndex(i); repaint(accentKey) }
            }
        }
        if (ValueAnimator.areAnimatorsEnabled()) {
            ui += rows.toggle("settings:motion", "motion", "界面动效", "切换页面或移动底栏选中项时播放动画", v.motion) {
                if (!closed) { UiPrefs.setMotionOn(it); repaint("settings:motion") }
            }
        }
        // Route style affects push/pop only; the standalone app has no nested feature routes.
        if (hosted && UiPrefs.motionOn()) {
            ui += choice("page-motion", "transition", "页面过渡动效", "进入或返回功能子页时的动画", StyleOptions.pageMotion(ctx), PAGE_STYLES) { StyleOptions.setPageMotion(ctx, it) }
        }
        // ★★ 2026-12-04 修（审核 P1-54）：这一项原来**被误包进上面的 `if` 里** ——
        //   独立 App（`hosted == false`）或关掉「界面动效」时，「预测性返回手势」整项消失。
        ui += rows.toggle("settings:predictive-back", "back", "预测性返回手势", "返回时使用系统预测性动画", StyleOptions.predictiveBack(ctx)) { on ->
            StyleOptions.setPredictiveBack(ctx, on); repaint("settings:predictive-back")
        }
        ui += choice("dock-mode", "dock", "底部导航栏模式", "底栏的显示效果", dock, DOCK_STYLES) { StyleOptions.setDockMode(ctx, it) }
        ui += slider("font", "type", "字体大小", "在系统字号基础上缩放模块文字", 85..140, "%", v.fontPercent) { a, n -> a.copy(fontPercent = n) }
        rows.section(column, "界面", ui)

        renderConfig()
        renderUpdateSection()
        // The liquid-glass values stay at their defaults. The optical trio used to be exposed here,
        // but the final design treats the dock as one fixed material instead of user-tuned sliders.

        val about = mutableListOf<View>()
        // ★ 2026-12-14 「Git 项目改名 GitHub，Telegram 频道改名 Telegram，
        //   两个的小字链接不要显示，三个条目前面加图标显示」。
        //   infoWithIcon = 强制显示左侧图标 + 不渲染 summary 小字；
        //   链接行的打开目标放在 contentDescription 与 click 里。
        // 「检查更新」与版本同一行（右侧），不再单独占一个「更新」区块。
        // 有新版时版本行显示「当前 → 新版」（见 versionLineText）。
        val versionLine = versionLineText()
        lastVersionLine = versionLine
        about += rows.link(
            "settings:check-update", "module",
            "版本",
            versionLine,
            "检查更新",
        ) {
            if (!closed) {
                awaitingManual = true
                UpdateCenter.checkNow(ctx)
            }
        }
        about += linkRow("telegram", "Telegram", "https://t.me/BiliNP_APP", "https://t.me/BiliNP_APP")
        about += linkRow("git", "GitHub", "https://github.com/AngBang852/BiliNP", "https://github.com/AngBang852/BiliNP")
        rows.section(column, "关于", about)
        status = NativeUi.text(ctx, "", 13f, NativeUi.Tone.MUTED).apply {
            setPaddingRelative(NativeUi.px(ctx, 16), NativeUi.px(ctx, 14), NativeUi.px(ctx, 12), 0)
            column.addView(this)
        }
        updateStatus()
    }

    private fun renderConfig() {
        val entries = mutableListOf<View>()
        fun action(key: String, title: String, summary: String, request: (() -> Unit)?) {
            if (request != null) entries += rows.command("settings:$key", key, title, summary) {
                if (!closed) request()
            }
        }
        // 导出、导入、清空三个动作各自负责确认或文件选择界面。
        // 回调结束前不关闭当前页面。
        action("export", "导出配置", "将模块设置保存到文件", onExportConfig)
        action("import", "导入配置", "从备份文件恢复模块设置", onImportConfig)
        action("clear", "清空配置", "确认后将模块设置恢复为默认值", onClearConfig)
        rows.section(column, "配置", entries)

        // 2026-12-16：调试模式总闸。只在宿主内模块菜单（hosted）显示 —— 独立 App 进程
        // 不初始化宿主 Prefs，写不到宿主 SP（宿主读的是宿主自己的 bilipnp SP）。
        // 一个开关管：DEBUG 日志 / HookMeter / ArtHookBridge 计时 / 诊断探针 / 启动运行信息。
        if (hosted) {
            val debug = mutableListOf<View>()
            debug += rows.toggle(
                "settings:debug-mode", "log", "调试模式",
                "输出DEBUG详细日志并启用计量与诊断探针",
                Prefs.bool(Prefs.K_MAINT_DEBUG),
            ) { on ->
                if (!closed) Prefs.putLocal(Prefs.K_MAINT_DEBUG, on)
            }
            rows.section(column, "调试", debug)
        }
    }

    /**
     * 更新区块：先把 holder 挂进页面，再填内容。
     *
     * `hosted`（宿主内菜单）整块不显示 —— 检查逻辑在模块 App 进程里跑，
     * 宿主内只保留「检查更新」跳转入口（见 RootMenu），不重复做一套联网与解析。
     */
    private fun renderUpdateSection() {
        // 宿主内菜单（hosted）与模块 App 都显示：宿主进程的 UpdateCenter 有独立 SP，
        // 手动「检查更新」在宿主进程里联网；自动检查由 NoticePopupFeature 在宿主启动时做。
        lastUpdate = lastUpdate ?: UpdateCenter.current(ctx)
        column.addView(updateHolder, LinearLayout.LayoutParams(-1, -2))
        rebuildUpdate()
        UpdateCenter.addListener(updateListener)
        if (!hosted) UpdateInstaller.addListener(installerListener)
    }

    /**
     * 只重建「更新」这一块（检查完成/忽略版本后由 listener 触发）。
     *
     * 不做整页 `render()`：那会把 ScrollView 的滚动位置重置，用户正在看「关于」时会被拽回页首。
     */
    private fun rebuildUpdate() {
        if (closed) return
        updateHolder.removeAllViews()
        val s = lastUpdate ?: UpdateCenter.current(ctx).also { lastUpdate = it }
        val entries = mutableListOf<View>()
        val update = s.update
        if (s.hasUpdate && update != null) {
            val detail = listOfNotNull(
                update.publishedAt.takeIf { it.isNotEmpty() },
                "当前 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            ).joinToString(" · ")
            entries += rows.infoWithIcon("download", "新版本 ${update.versionName}", detail)
            // 更新内容合成**一块文本**：逐条拆行在 Material 风格下会变成一串独立小卡，
            // 一条一个背景，看着像十几项设置；整块文本才是「一段更新日志」该有的样子。
            val body = (listOf(update.notes) + update.changes.map { "· $it" })
                .filter { it.isNotBlank() }
                .joinToString("\n")
            if (body.isNotEmpty()) {
                entries += NativeUi.text(ctx, body, 13f, NativeUi.Tone.MUTED).apply {
                    setPadding(NativeUi.px(ctx, 4), NativeUi.px(ctx, 6), NativeUi.px(ctx, 4), NativeUi.px(ctx, 6))
                }
            }
            update.download?.sha256?.takeIf { it.isNotEmpty() }?.let {
                // 只露前 16 位：完整摘要由下载页给出，这里够「一眼认出是不是同一个包」。
                entries += NativeUi.note(ctx, "SHA-256 ${it.take(16)}…")
            }
            val buttons = NativeUi.row(ctx)
            if (hosted) {
                // 宿主内没有模块 App 的 FileProvider：下载交给浏览器 / 频道页。
                buttons.addView(
                    NativeUi.button(ctx, "前往下载", true) { UpdateCenter.openDownload(ctx) },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            } else {
                val inst = UpdateInstaller.state()
                val label = when (inst.phase) {
                    UpdateInstaller.Phase.DOWNLOADING -> "下载中 ${inst.progress.coerceAtLeast(0)}%"
                    UpdateInstaller.Phase.VERIFYING -> "校验中…"
                    UpdateInstaller.Phase.READY -> "安装"
                    UpdateInstaller.Phase.FAILED -> "重试下载"
                    UpdateInstaller.Phase.IDLE -> "下载并安装"
                }
                buttons.addView(
                    NativeUi.button(ctx, label, true) {
                        when (inst.phase) {
                            UpdateInstaller.Phase.READY -> {
                                val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
                                if (act != null) UpdateInstaller.install(act)
                            }
                            UpdateInstaller.Phase.DOWNLOADING, UpdateInstaller.Phase.VERIFYING -> {}
                            else -> UpdateInstaller.start(ctx)
                        }
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
            buttons.addView(
                NativeUi.button(ctx, "忽略此版本", false) {
                    if (!hosted) UpdateInstaller.cancel()
                    UpdateCenter.ignore(ctx)
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = NativeUi.px(ctx, 8)
                },
            )
            entries += buttons
            if (!hosted) {
                val inst = UpdateInstaller.state()
                if (inst.phase == UpdateInstaller.Phase.FAILED || inst.phase == UpdateInstaller.Phase.READY) {
                    entries += NativeUi.note(ctx, inst.message)
                }
            }
        }
        if (entries.isNotEmpty()) rows.section(updateHolder, "更新", entries)
    }

    @Suppress("DEPRECATION")
    private fun currentHostVersion(): String? {
        if (!hosted) return null
        return runCatching {
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            info.versionName?.takeIf { it.isNotBlank() }?.let { "$it ($code)" } ?: "版本号 $code"
        }.getOrNull()
    }

    private fun choice(key: String, icon: String, title: String, detail: String, current: String,
                       items: List<Pair<String, String>>, change: (String) -> Unit): View {
        val tag = "settings:$key"
        val selected = items.indexOfFirst { it.first == current }.coerceAtLeast(0)
        return rows.choice(tag, icon, title, items[selected].second, detail) { anchor ->
            options(anchor, items.map { it.second }, selected) { i ->
                if (i != selected) { change(items[i].first); repaint(tag) }
            }
        }
    }

    private fun slider(key: String, icon: String, title: String, detail: String, limits: IntRange, unit: String,
                       value: Int, set: (AppearanceValues, Int) -> AppearanceValues): View =
        rows.slider("settings:$key", icon, title, detail, limits, unit, value, change = { n, commit ->
            if (!closed) {
                UiPrefs.update(persist = commit) { set(it, n) }; previewing = !commit
                if (key == "font") NativeUi.refreshText(root)
                onVisualChange(); updateStatus()
            }
        }, released = {
            if (!closed) { previewing = false; UiPrefs.save(); updateStatus() }
        })

    private fun options(anchor: View, names: List<String>, selected: Int, pick: (Int) -> Unit) {
        if (closed || !anchor.isAttachedToWindow) return
        popup?.dismiss()
        // Same measured, theme-aware anchored component as the log filters: width follows the
        // longest actual option instead of PopupMenu's platform minimum.
        val menu = AnchoredLogMenu(ctx)
        val items = names.mapIndexed { i, label ->
            AnchoredLogMenu.Item(label, selected = i == selected, click = {
                if (!closed) { menu.dismiss(); if (i != selected) pick(i) }
            })
        }
        menu.showOptions(anchor, "settings", items)
        popup = menu
    }

    private fun chooseCustomColor() {
        val color = UiPrefs.values.customAccent.takeIf { it != 0 } ?: UiPrefs.accentColor()
        ColorWheelDialog.show(UiTheme.controlContext(ctx), String.format(Locale.ROOT, "#%08X", color), title = "自定义主题色") { hex ->
            if (!closed) SubtitleStylePolicy.parseColor(hex)?.let { UiPrefs.setCustomAccent(it); repaint("settings:accent") }
        }
    }

    private companion object {
        val UI_STYLES = listOf(StyleOptions.MATERIAL to "Material", StyleOptions.MIUIX to "MIUIX")
        val THEMES = listOf(UiPrefs.THEME_SYSTEM to "跟随系统", UiPrefs.THEME_LIGHT to "浅色模式", UiPrefs.THEME_DARK to "深色模式")
        val PAGE_STYLES = listOf(StyleOptions.AOSP to "AOSP", StyleOptions.MIUIX to "MIUIX")
        val DOCK_STYLES = listOf(StyleOptions.GLASS to "液态玻璃", StyleOptions.DOCKED to "贴底", StyleOptions.HIDDEN to "隐藏")
    }
}
