package com.bilipnp.app.ui

import android.app.Activity
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.doOnLayout
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.framework.SysInfoFields
import com.bilipnp.app.ui.nativeui.*
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.lang.ref.WeakReference

/** Standalone status App uses the same no-image native theme. Never reads or replaces the host's preferences. */
class SettingsActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var body: SwipePagerFrame
    /** 最近一次预览构建出的页面视图；手势取消时用它判断是否要关闭预览里创建的资源。 */
    private var previewPage: Pair<Tabs.Tab, View>? = null
    private lateinit var dock: DockBar
    private var appearance: AppearanceScreen?=null
    /** 滑动预览时提前构建的设置页；render() 时若目标还是 SETTING 就直接复用它，避免二次 close。 */
    private var previewAppearance: AppearanceScreen?=null
    /** 「版本支持」子页覆盖层（2026-12-15）：盖在整个 Activity 上，返回键/返回按钮关闭。 */
    private lateinit var versionsOverlay: VersionSupportOverlay
    private val bars by lazy { MenuSystemBars(window) }
    private lateinit var motion:NativePageMotion
    private var lastTab:Tabs.Tab?=null
    private var current=Tabs.Tab.HOME

    /** 本次进程内已弹过窗的公告 id（未点「知道了」就关掉时，下次启动会再弹）。 */
    private val shownAnnouncements = mutableSetOf<String>()
    /** 手动点版本行检查：下一次「有新版本」结果强制弹窗（同一版本也可再弹）。 */
    private var forceNextUpdateDialog = false
    private var announcementDialogShowing = false
    private var updateDialogShowing = false

    /** 统一弹窗调度：先公告，公告弹窗关闭后才弹更新 —— 两个弹窗不叠加显示。 */
    private val noticeListener: (com.bilipnp.app.core.update.UpdateCenter.State) -> Unit = { s ->
        if (!isFinishing && !isDestroyed) {
            val item = s.pendingAnnouncement
            if (item != null && shownAnnouncements.add(item.id)) {
                showAnnouncement(item) { maybeShowUpdateDialog() }
            } else if (!announcementDialogShowing) {
                maybeShowUpdateDialog()
            }
        }
    }

    private fun requestManualUpdateCheck() {
        forceNextUpdateDialog = true
        com.bilipnp.app.core.update.UpdateCenter.checkNow(applicationContext)
    }

    /** 更新弹窗（模块风格）：公告弹窗关闭后才弹；按 prompted.update.key 去重，手动检查强制弹。 */
    private fun maybeShowUpdateDialog() {
        if (isFinishing || isDestroyed || announcementDialogShowing || updateDialogShowing) return
        val s = com.bilipnp.app.core.update.UpdateCenter.current(applicationContext)
        val u = s.update ?: return
        if (!s.hasUpdate) return
        val key = "${u.versionCode}|${u.publishedAt}"
        val sp = getSharedPreferences("bilipnp_update", MODE_PRIVATE)
        val prompted = sp.getString("prompted.update.key", "").orEmpty()
        if (!forceNextUpdateDialog && prompted == key) return
        forceNextUpdateDialog = false
        sp.edit().putString("prompted.update.key", key).apply()
        showUpdateDialog(u)
    }

    /** 更新弹窗（模块风格）：不依赖设置页是否打开，冷启动自动检查到新版也弹。 */
    private fun showUpdateDialog(u: com.bilipnp.app.core.update.UpdateFeed.Update) {
        if (isFinishing || isDestroyed || updateDialogShowing) return
        updateDialogShowing = true
        val body = StringBuilder()
        body.append("当前 ${com.bilipnp.app.BuildConfig.VERSION_NAME} (${com.bilipnp.app.BuildConfig.VERSION_CODE})")
        if (u.publishedAt.isNotEmpty()) body.append(" · ").append(u.publishedAt)
        if (u.notes.isNotEmpty()) body.append("\n").append(u.notes)
        u.changes.take(8).forEach { body.append("\n· ").append(it) }
        if (u.changes.size > 8) body.append("\n……")
        val d = com.bilipnp.app.ui.nativeui.NoticeDialog.show(
            this,
            "发现新版本 ${u.versionName}",
            body.toString().trim(),
            "下载并安装",
            onPositive = { com.bilipnp.app.core.update.UpdateInstaller.start(applicationContext) },
            negative = "忽略此版本",
            onNegative = { com.bilipnp.app.core.update.UpdateCenter.ignore(applicationContext) },
        )
        d?.setOnDismissListener { updateDialogShowing = false }
        if (d == null) updateDialogShowing = false
    }
    /** 滑动手势提交后置位：render() 用 Kind.NONE 原位接管预览页，不再重播切换动画。 */
    private var swipeSkipMotion = false
    private var statusInset = 0
    private var updateGeometry: () -> Unit = {}
    /** 独立 App 没有「日志」页，滑动顺序必须跳过 LOG，否则功能页→设置页要滑两次。 */
    private val appTabs=listOf(Tabs.Tab.HOME,Tabs.Tab.FEATURE,Tabs.Tab.SETTING)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState);UiPrefs.init(this)
        // DEBUG 自检：把某个 APK 的桌面图标真的渲染出来（走系统 Resources 管线，等于启动器看到的图）。
        //   adb shell am start -n com.bilipnp.app/.ui.SettingsActivity \
        //       --ez bilipnp.iconrender true --es bilipnp.apk <in.apk> --es bilipnp.out <png>
        if (com.bilipnp.app.BuildConfig.DEBUG && intent?.getBooleanExtra("bilipnp.iconrender", false) == true) {
            val apkPath = intent.getStringExtra("bilipnp.apk")
            val outPath = intent.getStringExtra("bilipnp.out")
            if (!apkPath.isNullOrEmpty() && !outPath.isNullOrEmpty()) {
                Thread {
                    runCatching {
                        val ai = packageManager.getPackageArchiveInfo(apkPath, 0)
                        val iconId = ai?.applicationInfo?.icon ?: 0
                        val am = android.content.res.AssetManager::class.java.getDeclaredConstructor().newInstance()
                        am.javaClass.getMethod("addAssetPath", String::class.java).invoke(am, apkPath)
                        val res = android.content.res.Resources(am, null, null)
                        @Suppress("DEPRECATION")
                        val drawable = res.getDrawable(iconId, null)
                        val size = 192
                        val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                        val canvas = android.graphics.Canvas(bmp)
                        drawable?.setBounds(0, 0, size, size)
                        drawable?.draw(canvas)
                        java.io.File(outPath).outputStream().use {
                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                        android.util.Log.i(
                            "BiliNP-Icon",
                            "render iconId=0x${iconId.toString(16)} cls=${drawable?.javaClass?.name} " +
                                "intrinsic=${drawable?.intrinsicWidth}x${drawable?.intrinsicHeight} -> $outPath",
                        )
                    }.onFailure { android.util.Log.e("BiliNP-Icon", "icon render failed", it) }
                }.also { it.isDaemon = true }.start()
            }
        }
        // DEBUG 自检：完整走一遍打包（含纯净图标），产物写到外部私有目录，不安装、不碰用户数据。
        //   adb shell am start -n com.bilipnp.app/.ui.SettingsActivity \
        //       --ez bilipnp.fullpatch true --es bilipnp.apk <in.apk> --es bilipnp.out <out.apk>
        if (com.bilipnp.app.BuildConfig.DEBUG && intent?.getBooleanExtra("bilipnp.fullpatch", false) == true) {
            val apkPath = intent.getStringExtra("bilipnp.apk")
            val outPath = intent.getStringExtra("bilipnp.out")
            if (!apkPath.isNullOrEmpty() && !outPath.isNullOrEmpty()) {
                Thread {
                    runCatching {
                        val started = System.currentTimeMillis()
                        com.bilipnp.app.patcher.PatchEngine.patch(
                            applicationContext,
                            java.io.File(apkPath),
                            java.io.File(outPath),
                            com.bilipnp.app.patcher.PatchTargets.DEFAULT,
                            null,
                            true,
                        ) { step ->
                            android.util.Log.i("BiliNP-Icon", "step ${step.percent}% ${step.message}")
                        }
                        val ms = System.currentTimeMillis() - started
                        android.util.Log.i(
                            "BiliNP-Icon",
                            "full patch OK -> $outPath ${java.io.File(outPath).length()}B in ${ms}ms",
                        )
                    }.onFailure {
                        android.util.Log.e("BiliNP-Icon", "full patch failed", it)
                    }
                }.also { it.isDaemon = true }.start()
            }
        }
        // DEBUG 自检：纯净图标的资源解析（不改包，只跑解析 + 落盘到 cache，结果进 logcat）。
        //   adb shell am start -n com.bilipnp.app/.ui.SettingsActivity \
        //       --ez bilipnp.iconcheck true --es bilipnp.apk /path/to/base.apk
        if (com.bilipnp.app.BuildConfig.DEBUG && intent?.getBooleanExtra("bilipnp.iconcheck", false) == true) {
            val apkPath = intent.getStringExtra("bilipnp.apk")
            if (!apkPath.isNullOrEmpty()) {
                Thread {
                    runCatching {
                        val entries = com.bilipnp.app.patcher.IconPurifier.prepare(
                            java.io.File(apkPath), java.io.File(cacheDir, "iconcheck"),
                        )
                        android.util.Log.i("BiliNP-Icon", "resolved ${entries.size} icon entries")
                        for ((name, file) in entries) {
                            android.util.Log.i(
                                "BiliNP-Icon",
                                "  $name -> ${file.name} ${file.length()}B magic=${file.readBytes().take(4).joinToString("") { b -> "%02x".format(b) }}",
                            )
                        }
                    }.onFailure {
                        android.util.Log.e("BiliNP-Icon", "icon check failed", it)
                    }
                }.also { it.isDaemon = true }.start()
            }
        }
        // DEBUG 自检：adb … --ez bilipnp.selftest true --el bilipnp.rpid <rpid>
        // 在模块进程内跑一遍游客复查链路（TLS + detail 精确匹配），结果只进 logcat。
        if (com.bilipnp.app.BuildConfig.DEBUG && intent?.getBooleanExtra("bilipnp.selftest", false) == true) {
            val rpid = intent.getLongExtra("bilipnp.rpid", 0L)
            Thread {
                val result = com.bilipnp.app.feature.roam.GuestCommentChecker.check(
                    com.bilipnp.app.feature.roam.GuestCommentChecker.Target(170001, 1, rpid),
                )
                android.util.Log.i("BiliNP-SelfTest", "guest check rpid=$rpid -> $result")
            }.also { it.isDaemon = true }.start()
        }
        // DEBUG 调试桥：向宿主进程的 ConfigReceiver 推一个配置。
        // 布尔：--ez bilipnp.setpref true --es bilipnp.key <key> --ez bilipnp.value true
        // 字符串：--ez bilipnp.setpref true --es bilipnp.key <key> --es bilipnp.valueString <json>
        if (com.bilipnp.app.BuildConfig.DEBUG && intent?.getBooleanExtra("bilipnp.setpref", false) == true) {
            val key = intent.getStringExtra("bilipnp.key")
            val stringValue = intent.getStringExtra("bilipnp.valueString")
                ?: intent.getStringExtra("bilipnp.valueB64")?.let {
                    runCatching {
                        String(android.util.Base64.decode(it, android.util.Base64.NO_WRAP), Charsets.UTF_8)
                    }.getOrNull()
                }
            val value = intent.getBooleanExtra("bilipnp.value", false)
            if (!key.isNullOrEmpty()) {
                val update = android.content.Intent(com.bilipnp.app.core.config.Prefs.ACTION_PREFS_UPDATE)
                    .setPackage(com.bilipnp.app.core.framework.HOST_PACKAGE)
                    .putExtra("key", key)
                if (stringValue != null) {
                    update.putExtra("type", "string").putExtra("value", stringValue)
                } else {
                    update.putExtra("type", "bool").putExtra("value", value)
                }
                // 2026-12-16：原来带 PERM_SYNC 作为 receiverPermission（「接收方必须持有该权限」），
                // 而宿主 B 站进程没有这个模块私有签名权限 ⇒ 广播被系统丢弃，debug 桥从未送达。
                // 接收器注册时已用 broadcastPermission 要求「发送方持有 PREFS_SYNC」，模块 App
                // 自己在 manifest 里声明并 uses-permission 了它，所以这里不带 receiverPermission 即可。
                sendBroadcast(update)
                android.util.Log.i(
                    "BiliNP-SelfTest",
                    "setpref sent $key=" + (stringValue ?: value.toString()),
                )
            }
        }
        root=FrameLayout(this);versionsOverlay=VersionSupportOverlay(this,root){ statusInset };body=SwipePagerFrame(this).apply {
            onSwipe = { direction ->
                val idx = appTabs.indexOf(current)
                val next = appTabs.getOrNull(idx + direction)
                if (next != null && next != current) {
                    // ★ 拖拽已把预览页放到位，render() 直接原位接管，不再重播滑动动画。
                    swipeSkipMotion = true
                    current = next; render()
                }
            }
            // 滑动预览直接构建
            //   真实页面（与 render() 同一构建路径），松手提交后 motion.swap 只是把
            //   preview 构建的页面原位接住（Kind.NONE），不再先看到页名占位。
            pageProvider = { direction ->
                val idx = appTabs.indexOf(current)
                val target = appTabs.getOrNull(idx + direction)
                if (target == null || target == current) null else buildPreviewPage(target)
            }
            // ★ 2026-12-15：左右滑动时投影源切到整个 pager 容器（同时包含当前页 + 预览页）。
            //   只指向预览页时，预览页还在屏幕外，底栏采样区只剩纯背景色 → 折射「消失」。
            onDragState = { dragging ->
                if (dragging) dock.setBackdropSource(body)
                else dock.setBackdropSource(motion.currentView)
            }
        };root.addView(body,FrameLayout.LayoutParams(-1,-1))
        motion=NativePageMotion(body);if(Build.VERSION.SDK_INT>=29)root.isForceDarkAllowed=false
        dock=DockBar(this,appTabs){current=it;render()}
        val bar = dock.build()
        val lp = FrameLayout.LayoutParams(-1, NativeUi.px(this, UiTheme.DOCK_HEIGHT), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        root.addView(bar, lp)
        val loc = IntArray(2)
        val visible = Rect()
        updateGeometry = geometry@{
            if (isDestroyed || root.width <= 0 || root.height <= 0) return@geometry
            statusInset = MenuSystemBars.statusInset(root)
            (motion.currentView as? FadeHeaderScaffold)?.setStatusInset(statusInset)
            root.getLocationOnScreen(loc)
            root.getWindowVisibleDisplayFrame(visible)
            val bottom = (loc[1] + root.height - visible.bottom).coerceIn(0, NativeUi.px(this, 60))
            // The page reaches the top of the window. Only its title reserves room for status icons.
            if (body.paddingBottom != bottom) body.setPadding(0, 0, 0, bottom)
            val mode = StyleOptions.dockMode(this)
            // ★ 2026-12-13：液态玻璃模式壳宽贴内容（tab 少时不再撑满 84%）。
            val w = when (mode) {
                StyleOptions.DOCKED -> root.width
                // Expressive 悬浮胶囊贴内容宽（药丸到容器边只留 4dp）
                StyleOptions.EXPRESSIVE -> FrameLayout.LayoutParams.WRAP_CONTENT
                else -> minOf(dock.contentWidthPx(), (root.width * .84f).toInt().coerceAtMost(NativeUi.px(this, 400)))
            }
            bar.visibility = if (mode == StyleOptions.HIDDEN) View.GONE else View.VISIBLE
            val margin = when (mode) {
                StyleOptions.DOCKED -> bottom
                // 官方 FloatingToolbar 外部间距 Space200 = 16dp
                StyleOptions.EXPRESSIVE -> bottom + NativeUi.px(this, 16)
                else -> bottom + NativeUi.px(this, 12)
            }
            // 胶囊宽度脉冲期间不要重置 LayoutParams，否则动画每帧被打回 wrap_content。
            if (lp.width != w || lp.bottomMargin != margin) {
                lp.width = w; lp.bottomMargin = margin; bar.layoutParams = lp
            }
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateGeometry() }
        root.setOnApplyWindowInsetsListener { v, insets -> v.post { updateGeometry() }; insets }
        bars.apply()
        setContentView(root);active=WeakReference(this);runCatching { bindOnce() };render()
        root.requestApplyInsets()
        // 更新与公告同一轮检查：冷启动后 3s 静默拉取（6h 节流 / 失败 6h 退避）。
        // 只提示新版本与更新内容，不下载、不安装 —— 安装动作交给系统安装器与用户。
        com.bilipnp.app.core.update.UpdateCenter.current(applicationContext)
        com.bilipnp.app.core.update.UpdateCenter.addListener(noticeListener)
        com.bilipnp.app.core.update.UpdateCenter.autoCheck(applicationContext)
    }

    /** 公告弹窗：每条公告只在本次进程弹一次；点「知道了」才记已读；关闭后回调 onClosed。 */
    private fun showAnnouncement(
        item: com.bilipnp.app.core.update.AnnouncementFeed.Item,
        onClosed: (() -> Unit)? = null,
    ) {
        if (isFinishing || isDestroyed || announcementDialogShowing) return
        announcementDialogShowing = true
        val d = com.bilipnp.app.ui.nativeui.NoticeDialog.show(
            this,
            item.title,
            item.content,
            "知道了",
            onPositive = {
                com.bilipnp.app.core.update.UpdateCenter.markAnnouncementRead(applicationContext, item.id)
            },
        )
        d?.setOnDismissListener {
            announcementDialogShowing = false
            onClosed?.invoke()
        }
        if (d == null) announcementDialogShowing = false
    }
    /** 滑动预览页：直接按 [render] 的分支构建真实页面；构建产物存入 [previewPage] 供 render() 接管。 */
    private fun buildPreviewPage(target: Tabs.Tab): View = runCatching {
        when (target) {
            Tabs.Tab.SETTING -> {
                appearance?.close()
                AppearanceScreen(this, ::updateAppearance, statusInset = statusInset, sharedActions = false, onCheckUpdate = ::requestManualUpdateCheck)
                    .also { previewAppearance = it }.build()
            }
            Tabs.Tab.HOME -> {
                val st = homeEnv()
                @Suppress("DEPRECATION")
                val hostVersion = runCatching {
                    val p = packageManager.getPackageInfo(HOST_PACKAGE, 0)
                    "${p.versionName} (${p.versionCode})"
                }.getOrNull() ?: "未安装"
                OverviewScreen.build(
                    this,
                    navigate = { current = it; render() },
                    hostVersion = hostVersion,
                    activeOverride = st.active,
                    frameworkLabel = st.framework,
                    environment = st.environment,
                    statusInset = statusInset,
                    sharedActions = false,
                    onSupportedVersions = { openSupportedVersions() },
                    updateNotice = com.bilipnp.app.core.update.UpdateCenter.noticeLabel(this),
                    announcementNotice = com.bilipnp.app.core.update.UpdateCenter.announcementLabel(this),
                    onAnnouncement = {
                        com.bilipnp.app.core.update.UpdateCenter.pendingAnnouncement(this)?.let { showAnnouncement(it) }
                    },
                )
            }
            Tabs.Tab.FEATURE -> buildFeaturePage()
            Tabs.Tab.LOG -> previewPlaceholder(target)
        }
    }.getOrDefault(previewPlaceholder(target)).also {
    previewPage = target to it
    // ★ 2026-12-15：预览页构建时不再把投影源切到它（它可能还在屏幕外）；
    //   滑动开始后由 onDragState(true) 把源切到整个 body 容器。
}

    /** 占位页没有独立状态面；预览产物若只是占位页（SETTING 时 previewAppearance 为空）则照旧重建。 */
    private fun previewIsPlaceholder(target: Tabs.Tab): Boolean =
        target == Tabs.Tab.SETTING && previewAppearance == null

    private fun previewPlaceholder(target: Tabs.Tab): View = FrameLayout(this).apply {
        setBackgroundColor(UiTheme.sheet(this@SettingsActivity))
        addView(
            NativeUi.text(
                this@SettingsActivity,
                when (target) {
                    Tabs.Tab.HOME -> "首页"
                    Tabs.Tab.FEATURE -> "功能"
                    Tabs.Tab.LOG -> "日志"
                    Tabs.Tab.SETTING -> "设置"
                },
                24f,
                NativeUi.Tone.MUTED,
                true,
            ),
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER),
        )
    }

    private val scrollPositions = mutableMapOf<Tabs.Tab, Int>()

    private fun updateAppearance() {
        bars.apply()
        root.setBackgroundColor(UiTheme.sheet(this))
        dock.refreshAppearance()
        updateGeometry()
    }

    /** 滑动预览的页面被手势取消时（未提交）会从视图树移除；此时要么复用到 render，要么关闭。 */
    private fun onPreviewDiscarded(view: View?) {
        // ★ 2026-12-15：滑动取消 → 折射源回到当前页（buildPreviewPage 已经把源指向预览页）。
        dock.setBackdropSource(motion.currentView)
        val pending = previewAppearance ?: return
        if (view?.parent != null) return // 页面仍挂在树上（提交路径），render() 会接管
        pending.close()
        if (previewAppearance === pending) previewAppearance = null
    }

    /**
     * 模块 App 首页的环境/激活状态。
     * 模块 App 是独立进程：只认 LSPosed 服务（XposedService 作用域包含宿主即已激活，
     * 显示 LSPosed 框架信息）；未激活时框架标签与加载环境都不显示。
     */
    private data class HomeEnv(val active: Boolean, val framework: String?, val environment: String)

    private fun homeEnv(): HomeEnv {
        val svc = service
        val scoped = runCatching { svc?.scope?.contains(HOST_PACKAGE) == true }.getOrDefault(false)
        if (!scoped) return HomeEnv(false, "", "")
        val fw = runCatching { svc?.frameworkName }.getOrNull()
        val env = SysInfoFields.frameworkVersion(fw, runCatching { svc?.frameworkVersion }.getOrNull()) +
            " · API " + SysInfoFields.frameworkApi(runCatching { svc?.apiVersion }.getOrNull())
        return HomeEnv(true, fw, env)
    }

    /** 打开「版本支持」子页：全屏覆盖在 Activity 内容之上，不切底部 tab。 */
    private fun openSupportedVersions() {
        if (isFinishing || isDestroyed || !::versionsOverlay.isInitialized) return
        versionsOverlay.open()
    }

    private fun closeSupportedVersions() {
        if (::versionsOverlay.isInitialized) versionsOverlay.close()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::versionsOverlay.isInitialized && versionsOverlay.close()) return
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val previous = lastTab
        motion.currentView?.let { page ->
            if (page is FadeHeaderScaffold && previous != null) scrollPositions[previous] = page.scrollPosition
        }
        dock.select(current)
        updateAppearance()
        // 滑动提交时 SwipePagerFrame 已把
        //   预览构建的真实页面移出视图树，这里直接把它接回 motion（Kind.NONE 原位），
        //   不再走 when 分支重新构建 —— 避免松手瞬间「闪一下的重build」。
        //   预览是占位页（构建失败回退）时照旧走 when 重建。
        val taken = previewPage?.takeIf { (target, view) ->
            swipeSkipMotion && target == current && view.parent == null && !previewIsPlaceholder(target)
        }
        previewPage = null
        if (taken != null) {
            val view = taken.second
            view.translationX = 0f; view.alpha = 1f
            if (current == Tabs.Tab.SETTING) {
                val pending = previewAppearance
                previewAppearance = null
                if (pending != null) { appearance?.close(); appearance = pending }
            }
            motion.swap(view, NativePageMotion.Kind.NONE, forward = true, enabled = false)
            dock.setBackdropSource(view)
            lastTab = current
            swipeSkipMotion = false
            return
        }
        val page = when (current) {
            Tabs.Tab.SETTING -> {
                // 滑动预览已经构建过设置页就直接复用（同一状态面，不再 close/重建）。
                val reused = previewAppearance
                previewAppearance = null
                if (reused != null) {
                    appearance?.close(); appearance = reused
                    reused.build() // build() 只是 render()+return root，幂等；补一次保证内容就绪
                } else {
                    appearance?.close()
                    AppearanceScreen(this, ::updateAppearance, statusInset = statusInset, sharedActions = false, onCheckUpdate = ::requestManualUpdateCheck)
                        .also { appearance = it }.build()
                }
            }
            Tabs.Tab.HOME -> {
                val st = homeEnv()
                @Suppress("DEPRECATION")
                val hostVersion = runCatching {
                    val p = packageManager.getPackageInfo(HOST_PACKAGE, 0)
                    "${p.versionName} (${p.versionCode})"
                }.getOrNull() ?: "未安装"
                OverviewScreen.build(
                    this,
                    navigate = { current = it; render() },
                    hostVersion = hostVersion,
                    activeOverride = st.active,
                    frameworkLabel = st.framework,
                    environment = st.environment,
                    statusInset = statusInset,
                    sharedActions = false,
                    onSupportedVersions = { openSupportedVersions() },
                    updateNotice = com.bilipnp.app.core.update.UpdateCenter.noticeLabel(this),
                    announcementNotice = com.bilipnp.app.core.update.UpdateCenter.announcementLabel(this),
                    onAnnouncement = {
                        com.bilipnp.app.core.update.UpdateCenter.pendingAnnouncement(this)?.let { showAnnouncement(it) }
                    },
                )
            }
            Tabs.Tab.FEATURE -> buildFeaturePage()
            Tabs.Tab.LOG -> return // This tab belongs to the host menu only.
        }.apply { scrollShortContent = true }
        // ★ 滑动提交后不再重播切换动画：SwipePagerFrame 已把预览页放到位，
        //   但松手时它把预览页移除了，render() 重建的页面用 Kind.NONE 原位淡入接管。
        //   （与宿主 ShellView 的 swipeSkipMotion 同一套机制。）
        val kind = if (swipeSkipMotion) NativePageMotion.Kind.NONE
            else if (previous != null && previous != current) NativePageMotion.Kind.TAB else NativePageMotion.Kind.NONE
        swipeSkipMotion = false
        motion.swap(page, kind, previous == null || current.ordinal > previous.ordinal,
            UiPrefs.motionOn(), StyleOptions.pageMotion(this).uppercase(java.util.Locale.ROOT))
        dock.setBackdropSource(page)
        lastTab = current
        val restoredY = scrollPositions[current] ?: 0
        if (restoredY > 0) page.doOnLayout {
            page.post { if (motion.currentView === page) page.restoreScrollPosition(restoredY) }
        }
    }

    /** 模块 App「功能」页：免 root 打包（第三注入方案）流程。 */
    private var patchScreen: PatchFeatureScreen? = null

    private fun buildFeaturePage(): FadeHeaderScaffold {
        patchScreen?.close()
        return PatchFeatureScreen(this, statusInset).also { patchScreen = it }.build()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == com.bilipnp.app.patcher.PatchController.REQ_PICK_APK) {
            com.bilipnp.app.patcher.PatchController.handlePickResult(this, resultCode, data)
            return
        }
        // 2026-12-25：文件选择器结果兜底转发。
        //   这几个 picker 原来只靠「宿主 Activity 钩子」回收，从本模块自己的
        //   SettingsActivity 打开时没人接 ⇒ 选完文件没反应。这里补一条本地分发。
        if (com.bilipnp.app.feature.picker.ThemeFilePicker.handleResult(this, requestCode, resultCode, data)) return
        if (com.bilipnp.app.feature.picker.SplashImagePicker.handleResult(this, requestCode, resultCode, data)) return
        com.bilipnp.app.ui.nativeui.LocalImagePicker.handleResult(this, requestCode, resultCode, data)
        com.bilipnp.app.ui.nativeui.LocalFontPicker.handleResult(this, requestCode, resultCode, data)
        com.bilipnp.app.ui.nativeui.MenuBackupActions.handleResult(this, requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        com.bilipnp.app.patcher.PatchController.handlePermissionResult(this, requestCode, grantResults)
    }

    override fun onDestroy(){
        if(active?.get()===this)active=null
        com.bilipnp.app.core.update.UpdateCenter.removeListener(noticeListener)
        patchScreen?.close(); patchScreen = null
        if (::versionsOverlay.isInitialized) versionsOverlay.destroy()
        previewAppearance?.close(); previewAppearance=null
        appearance?.close();motion.clear();dock.close();bars.restore();root.removeAllViews();super.onDestroy()
    }
    private companion object {
        private var active:WeakReference<SettingsActivity>?=null
        @Volatile private var service:XposedService?=null
        private var bound=false
        private fun bindOnce(){if(bound)return;XposedServiceHelper.registerListener(object:XposedServiceHelper.OnServiceListener{
            override fun onServiceBind(s:XposedService){service=s;notifyHome()}
            override fun onServiceDied(s:XposedService){service=null;notifyHome()}
        });bound=true}
        private fun notifyHome(){active?.get()?.let{it.runOnUiThread{if(it.current==Tabs.Tab.HOME)it.render()}}}
    }
}
