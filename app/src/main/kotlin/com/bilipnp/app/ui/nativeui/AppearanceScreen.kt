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
    /** 手动点版本行检查更新（模块 App 由 SettingsActivity 传入：检查完成后强制弹窗）。 */
    private val onCheckUpdate: (() -> Unit)? = null,
) {
    private val page = NativeUi.page(ctx, UiTheme.DOCK_HEIGHT + 40)
    val scroll: ScrollView = page.first
    private val column = page.second
    private val root = FadeHeaderScaffold(ctx, scroll, scroll, header(), statusInset)
    private fun header() = FeatureOverview.header(ctx, "设置", "", null, sharedActions)
    private val rows = SettingsRows(ctx)
    // ★ 2026-12-21：不能写死 `== HOST_PACKAGE`（tv.danmaku.bili）—— 共存版（tv.danmaku.bil2）
    //   也是宿主内菜单，写死会让「调试」整段消失。判据改成「不是模块自己的包」。
    private val hosted = ctx.packageName != BuildConfig.APPLICATION_ID
    private val hostVersion: String? by lazy { currentHostVersion() }
    private var popup: AnchoredLogMenu? = null
    private var status: TextView? = null
    private var closed = false
    private var previewing = false
    /** 「字体大小」滑杆是否展开（2026-12-24）：默认收起，点行尾数值展开；整页 repaint 后保持当前状态。 */
    private var fontSliderOpen = false

    /**
     * 更新提示（2026-12-17）：设置页**不显示更新卡片**；有新版时用弹窗提示
     * （自动检查发现新版弹一次 / 手动点版本行检查到新版弹窗），版本行显示「当前 → 新版」。
     */
    private var lastUpdate: UpdateCenter.State? = null
    private var awaitingManual = false
    /** 整行点击触发的检查：拿到 AVAILABLE 后直接弹更新弹窗，而不是只 Toast。 */
    private var manualDialogPending = false
    private var lastVersionLine: String? = null
    private val updateListener: (UpdateCenter.State) -> Unit = { s ->
        lastUpdate = s
        if (!closed) {
            if (awaitingManual && s.phase != UpdateCenter.Phase.CHECKING) {
                awaitingManual = false
                val u = s.update
                val showDialog = manualDialogPending && s.phase == UpdateCenter.Phase.AVAILABLE && u != null
                manualDialogPending = false
                if (showDialog) {
                    val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
                    if (act != null) {
                        com.bilipnp.app.feature.notice.NoticePopupFeature.showUpdateNow(act, u!!)
                    } else {
                        android.widget.Toast.makeText(
                            ctx, "发现新版本 ${u!!.versionName}", android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
                } else {
                    val msg = when (s.phase) {
                        UpdateCenter.Phase.AVAILABLE -> "发现新版本 ${s.update?.versionName.orEmpty()}"
                        UpdateCenter.Phase.UPTODATE -> s.message.ifBlank { "已是最新" }
                        UpdateCenter.Phase.FAILED -> "检查失败：${s.message.ifBlank { "更新源不可达" }}"
                        else -> ""
                    }
                    if (msg.isNotEmpty()) {
                        android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
            val line = versionLineText(s)
            if (line != lastVersionLine) {
                lastVersionLine = line
                repaint("settings:check-update")
            }
        }
    }

    /** 版本副标题：当前版本；有新版时在版本号后面接「→ 新版」。 */
    private fun versionLineText(s: UpdateCenter.State = UpdateCenter.current(ctx)): String {
        val base = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        val u = s.update
        return if (s.hasUpdate && u != null && com.bilipnp.app.core.update.UpdateFeed.isNewer(u.versionCode, BuildConfig.VERSION_CODE)) {
            "$base → ${u.versionName}（有新版本）"
        } else {
            base
        }
    }

    /** 应用内下载安装（模块 App 自身）：下载完成自动拉起系统安装器，失败 Toast。 */
    private val installerListener: (UpdateInstaller.State) -> Unit = { st ->
        if (!closed) {
            when (st.phase) {
                UpdateInstaller.Phase.READY -> {
                    val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
                    if (act != null) UpdateInstaller.install(act)
                }
                UpdateInstaller.Phase.FAILED -> android.widget.Toast.makeText(
                    ctx, "更新失败：${st.message}", android.widget.Toast.LENGTH_LONG,
                ).show()
                else -> {}
            }
        }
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
                if (!closed) {
                    UiPrefs.setMotionOn(it)
                    // 2026-12-31 修「开关切换整页闪烁」：只有宿主内菜单才会因动效开关增减「页面过渡动效」行；
                    // 独立 App 里结构不变，开关控件已自绘，不必整页 removeAllViews 重建（会闪）。
                    if (hosted) repaint("settings:motion") else onVisualChange()
                }
            }
        }
        // Route style affects push/pop only; the standalone app has no nested feature routes.
        if (hosted && UiPrefs.motionOn()) {
            ui += choice("page-motion", "transition", "页面过渡动效", "进入或返回功能子页时的动画", StyleOptions.pageMotion(ctx), PAGE_STYLES) { StyleOptions.setPageMotion(ctx, it) }
        }
        // ★★ 2026-12-04 修（审核 P1-54）：这一项原来**被误包进上面的 `if` 里** ——
        //   独立 App（`hosted == false`）或关掉「界面动效」时，「预测性返回手势」整项消失。
        ui += rows.toggle("settings:predictive-back", "back", "预测性返回手势", "返回时使用系统预测性动画", StyleOptions.predictiveBack(ctx)) { on ->
            // 2026-12-31 修「开关切换整页闪烁」：预测性返回只改系统返回动画，不影响本页任何一行/配色，
            // 不需要整页重建（开关控件本身已更新）。
            StyleOptions.setPredictiveBack(ctx, on)
        }
        ui += choice("dock-mode", "dock", "底部导航栏模式", "底栏的显示效果", dock, DOCK_STYLES) { StyleOptions.setDockMode(ctx, it) }
        ui += expandableSlider("font", "type", "字体大小", "在系统字号基础上缩放模块文字", 85..140, "%", v.fontPercent,
            expanded = fontSliderOpen, onToggle = { fontSliderOpen = it }) { a, n -> a.copy(fontPercent = n) }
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
        about += rows.linkSplit(
            "settings:check-update", "module",
            "版本",
            versionLine,
            "检查更新",
            onTail = {
                // 点尾部「检查更新」= 只查更新，结果用 Toast 汇报。
                if (!closed) {
                    manualDialogPending = false
                    awaitingManual = true
                    if (onCheckUpdate != null) onCheckUpdate() else UpdateCenter.checkNow(ctx)
                }
            },
            onRow = {
                // 点整行 = 打开更新弹窗（有新版看内容 + 前往下载；没有就先查一次再弹）。
                if (!closed) {
                    val st = UpdateCenter.current(ctx)
                    val u = st.update
                    if (st.hasUpdate && u != null) {
                        val act = com.bilipnp.app.core.util.HostActivity.resolve(ctx)
                        if (act != null) {
                            com.bilipnp.app.feature.notice.NoticePopupFeature.showUpdateNow(act, u)
                        } else {
                            manualDialogPending = true
                            awaitingManual = true
                            if (onCheckUpdate != null) onCheckUpdate() else UpdateCenter.checkNow(ctx)
                        }
                    } else {
                        manualDialogPending = true
                        awaitingManual = true
                        if (onCheckUpdate != null) onCheckUpdate() else UpdateCenter.checkNow(ctx)
                    }
                }
            },
        )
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
                "输出详细日志与诊断信息",
                Prefs.bool(Prefs.K_MAINT_DEBUG),
            ) { on ->
                if (!closed) Prefs.putLocal(Prefs.K_MAINT_DEBUG, on)
            }
            rows.section(column, "调试", debug)
        }
    }

    /**
     * 更新监听（2026-12-17）：设置页**不显示更新卡片**，有新版用弹窗提示（见 [maybeShowUpdateDialog]）。
     * 宿主内菜单（hosted）与模块 App 都挂：宿主进程的 UpdateCenter 有独立 SP，
     * 手动「检查更新」在宿主进程里联网；自动检查由 NoticePopupFeature 在宿主启动时做。
     */
    private fun renderUpdateSection() {
        lastUpdate = lastUpdate ?: UpdateCenter.current(ctx)
        UpdateCenter.addListener(updateListener)
        if (!hosted) UpdateInstaller.addListener(installerListener)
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

    /** 可展开滑杆（2026-12-24）：「字体大小」平时收起，只显示行尾数值 + 展开箭头，点一下展开拖动条。 */
    private fun expandableSlider(key: String, icon: String, title: String, detail: String, limits: IntRange, unit: String,
                                 value: Int, expanded: Boolean, onToggle: (Boolean) -> Unit,
                                 set: (AppearanceValues, Int) -> AppearanceValues): View =
        rows.expandableSlider("settings:$key", icon, title, detail, limits, unit, value, expanded, onToggle, change = { n, commit ->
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
        menu.showOptions(anchor, "settings", items, expandFromAnchor = true)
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
        val DOCK_STYLES = listOf(
            StyleOptions.GLASS to "液态玻璃",
            StyleOptions.EXPRESSIVE to "Expressive",
            StyleOptions.DOCKED to "贴底",
            StyleOptions.HIDDEN to "隐藏",
        )
    }
}

