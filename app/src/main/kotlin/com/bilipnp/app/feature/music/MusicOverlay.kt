package com.bilipnp.app.feature.music

import android.app.Activity
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.UiPrefs
import com.bilipnp.app.ui.nativeui.UiTheme
import java.util.concurrent.Executors

/**
 * 音乐播放器全屏界面（2026-12-18 第三版，按反馈重排）。
 *
 * 结构：顶栏 → 内容区（播放 / 队列 / 歌单 / 搜索 / 设置）→ 底部页签。
 * 播放页：封面与歌词**同区切换**（点封面看歌词，点歌词回封面），剩余高度全部给封面/歌词，
 * 下面依次是歌名、歌手、视频来源、进度、控制键、下一首。
 */
internal class MusicOverlay private constructor(
    private val activity: Activity,
    private val cl: ClassLoader,
) : MusicPlayback.Listener {

    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BiliNP-Music-UI").apply { isDaemon = true }
    }
    private val root = FrameLayout(activity)

    /** 共享 UI 工具箱（2026-12-31 重构：主题色与 dp/tv/pill/… 都从这里取，页面拆分时直接复用）。 */
    private val kit = MusicUiKit(activity) { closed }

    /** 播放页（2026-12-31 重构：pager / 封面 / 歌词 / 进度 / 控制键 /「下一首」行都搬进 [MusicPlayerPage]）。 */
    private val playerPage by lazy {
        MusicPlayerPage(kit, object : MusicPlayerPage.Host {
            override fun alive() = !closed
            override fun io(block: () -> Unit) { worker.execute(block) }
            override fun ui(block: () -> Unit) { ui.post(block) }
            override fun toast(text: String) = this@MusicOverlay.toast(text)
            override fun editMeta() = showEditMetaDialog()
            override fun openQueue() = switchPage(1)
        })
    }

    /** 覆盖层外壳：顶栏 + 五页签底栏（2026-12-31 第二轮重构搬出）。 */
    private val shell by lazy {
        MusicShell(kit, activity, object : MusicShell.Host {
            override fun alive() = !closed
            override fun onBack() = dismiss()
            override fun onMore(anchor: View) = showMoreMenu(anchor)
            override fun onSelectTab(index: Int) = switchPage(index)
        })
    }

    /** 列表行缩略图池（3 线程，覆盖层 dismiss 时 shutdown）。 */
    private val thumbs = MusicThumbs(kit, ui) { closed }

    /** 收藏夹杂活：默认收藏夹 / 整夹入队 / 搜索结果加入收藏夹（2026-12-31 第二轮重构搬出）。 */
    private val favOps by lazy {
        MusicFavOps(kit, object : MusicFavOps.Host {
            override fun alive() = !closed
            override fun io(block: () -> Unit) { worker.execute(block) }
            override fun ui(block: () -> Unit) { ui.post(block) }
            override fun toast(text: String) = this@MusicOverlay.toast(text)
            override fun rootView(): FrameLayout = root
            override fun onFoldersReload() = loadFolders()
            override fun onSettingsReload() = rebuildSettings()
            override fun onFolderMarked(f: FavFolder) = folderDetailPage.markCurrent(f)
        })
    }

    /** 歌单页的收藏夹列表半边（2026-12-31：容器/加载态/隐藏过滤/行渲染都搬进 [MusicFoldersPage]）。 */
    /** 自引用（Host.onSetDefault 要触发本页重新加载，而那时 lazy 已完成初始化）。 */
    private lateinit var foldersPageRef: MusicFoldersPage
    private val foldersPage: MusicFoldersPage by lazy {
        MusicFoldersPage(kit, object : MusicFoldersPage.Host {
            override fun alive() = !closed
            override fun io(block: () -> Unit) { worker.execute(block) }
            override fun ui(block: () -> Unit) { ui.post(block) }
            override fun toast(text: String) = this@MusicOverlay.toast(text)
            override fun folders(): List<FavFolder> = allFolders
            override fun setFolders(list: List<FavFolder>) { allFolders = list }
            override fun onPickFolder(f: FavFolder) = folderDetailPage.open(f)
            override fun onEnqueueFolder(f: FavFolder) = favOps.enqueueFolder(f)
            override fun rootView(): FrameLayout = root
            override fun onSetDefault(f: FavFolder) {
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, f.id)
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, f.title)
                toast("默认收藏夹：${f.title}")
                foldersPageRef.loadFolders()
                if (page == 4) rebuildSettings()
            }
        }).also { foldersPageRef = it }
    }

    /** 曲目级对话框（编辑歌名/歌手、歌词来源）—— 实现在 [MusicTrackDialogs]。 */
    private val trackDialogs: MusicTrackDialogs by lazy {
        MusicTrackDialogs(kit, object : MusicTrackDialogs.Host {
            override fun alive() = !closed
            override fun io(block: () -> Unit) { worker.execute(block) }
            override fun ui(block: () -> Unit) { ui.post(block) }
            override fun toast(text: String) = this@MusicOverlay.toast(text)
            override fun rootView(): FrameLayout = root
            override fun onLyricReload() = playerPage.reloadLyric()
            override fun onChosenLyric(track: MusicTrack, candidate: LyricCandidate) =
                playerPage.applyChosenLyric(track, candidate)
            override fun onBackToMore(anchor: View) = showMoreMenu(anchor)
            override fun onRefreshAll() {
                playerPage.refresh(); refreshQueue()
                if (page == 2) loadFolders()
                if (page == 4) rebuildSettings()
            }
            override fun onReloadLyricMatch() {
                val t = MusicPlayback.currentTrack()
                if (t == null) {
                    toast("还没有播放的歌曲")
                } else {
                    MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                    playerPage.reloadLyric()
                }
            }
            override fun lyricOffsetMs(): Long = playerPage.currentOffsetMs
            override fun onAdjustLyricOffset(deltaMs: Long) = playerPage.adjustLyricOffset(deltaMs)
            override fun lyricMode(): LyricMode = this@MusicOverlay.lyricMode()
            override fun onLyricModeChanged(mode: LyricMode) = playerPage.setLyricMode(mode)
            override fun onPickLyricSource(anchor: View) = showLyricSourceMenu(anchor)
            override fun onAlignBySubtitle() = playerPage.alignLyricBySubtitle()
        })
    }

    /** 收藏夹详情页（2026-12-31：骨架/翻页拉取/逐首渲染/真删都搬进 [MusicFolderDetailPage]）。 */
    private val folderDetailPage by lazy {
        MusicFolderDetailPage(kit, object : MusicFolderDetailPage.Host {
            override fun alive() = !closed
            override fun io(block: () -> Unit) { worker.execute(block) }
            override fun ui(block: () -> Unit) { ui.post(block) }
            override fun toast(text: String) = this@MusicOverlay.toast(text)
            override fun loadThumb(container: FrameLayout, url: String) = thumbs.load(container, url)
            override fun rootView(): FrameLayout = root
            override fun onPlayList(list: List<MusicTrack>, index: Int) {
                MusicPlayback.setQueue(list, index, true)
                switchPage(0)
            }
            override fun onShowDetail() { foldersPage.showList(false) }
            override fun onShowList() { foldersPage.showList(true) }
        })
    }

    private val colorBg get() = kit.colorBg
    private val colorCard get() = kit.colorCard
    private val colorText get() = kit.colorText
    private val colorDim get() = kit.colorDim
    private val colorFaint get() = kit.colorFaint
    private val colorAccent get() = kit.colorAccent
    private val colorOnAccent get() = kit.colorOnAccent

    private var closed = false
    private var openAttempts = 0
    private var page = 0
    private val pages = arrayOfNulls<View>(5)

    // 队列页
    /** 队列页（2026-12-31：页面状态与重绘搬进 [MusicQueuePage]，这里不再持有列表控件）。 */
    private val queuePage by lazy {
        MusicQueuePage(kit) { closed }.apply {
            onAfterRefresh = { playerPage.updateNextRow() }
            onLongPressItem = { i -> confirmRemoveFromFolder(i) }
        }
    }

    // 歌单页
    private lateinit var foldersHost: FrameLayout
    private var allFolders: List<FavFolder> = emptyList()

    // 搜索页
    /** 队列页长按「从收藏夹移除」→ 详情页处理（当前收藏夹状态也在那边）。 */
    private fun confirmRemoveFromFolder(i: Int) = folderDetailPage.confirmRemoveFromFolder(i)

    /** 歌单页加载（列表容器由 [MusicFoldersPage] 持有）。 */
    private fun loadFolders() = foldersPage.loadFolders()

    /** 搜索页（2026-12-31：搜索框/结果列表/请求调度都搬进 [MusicSearchPage]）。 */
    private val searchPage by lazy {
        MusicSearchPage(kit, object : MusicSearchPage.Host {
            override fun alive() = !closed
            override fun io(block: () -> Unit) { worker.execute(block) }
            override fun ui(block: () -> Unit) { ui.post(block) }
            override fun toast(text: String) = this@MusicOverlay.toast(text)
            override fun hideIme() = this@MusicOverlay.hideIme()
            override fun loadThumb(container: FrameLayout, url: String) = thumbs.load(container, url)
            override fun onAddToFav(track: MusicTrack) = favOps.addToFav(track)
            override fun onPlayResults(list: List<MusicTrack>, index: Int) {
                MusicPlayback.setQueue(list, index, true)
                switchPage(0)
            }
            override fun addedBvids(): MutableSet<String> = addedBvids
        })
    }
    private val addedBvids = HashSet<String>()

    // 设置页
    /** 设置页（2026-12-31：选项行与联动都搬进 [MusicSettingsPage]）。 */
    private val settingsPage by lazy {
        MusicSettingsPage(kit, object : MusicSettingsPage.Host {
            override fun alive() = !closed
            override fun io(block: () -> Unit) { worker.execute(block) }
            override fun toast(text: String) = this@MusicOverlay.toast(text)
            override fun onShowTitleChanged() { playerPage.refresh() }
            override fun lyricMode(): LyricMode = this@MusicOverlay.lyricMode()
            override fun onLyricModeChanged(mode: LyricMode) = playerPage.setLyricMode(mode)
            override fun onLyricSourceChanged() = playerPage.reloadLyric()
            override fun onClearLyricCache() = playerPage.clearLyricCache()
            override fun onPickDefaultFolder(currentId: Long, anchor: View) =
                favOps.pickDefaultFolder(currentId, anchor)
        })
    }

    private var previousCallback: Window.Callback? = null
    private var ourCallback: Window.Callback? = null
    private var backRegistration: AutoCloseable? = null

    // ---------------------------------------------------------------- 打开 / 关闭

    private fun open() {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        if (content == null || !content.isAttachedToWindow || !content.isHardwareAccelerated) {
            if (openAttempts++ < 60) {
                ui.postDelayed({ if (!closed) open() }, 60L)
                return
            }
            Logger.w("music", "overlay open failed: window not attached")
            return
        }
        runCatching { UiPrefs.init(activity) }
        BiliMusicApi.init(activity)
        root.setBackgroundColor(colorBg)
        root.isClickable = true
        root.isFocusableInTouchMode = true
        // 兜底拦截：任何没被子 View 消费的触摸都在这里吃掉，绝不落到宿主页面（2026-12-19）
        root.setOnTouchListener { _, _ -> true }
        content.addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        // 入场动画：淡入 + 轻微上滑（2026-12-19）
        root.alpha = 0f
        root.translationY = dp(26).toFloat()
        root.animate().alpha(1f).translationY(0f).setDuration(220L).start()
        buildUi()
        MusicPlayback.init(activity)
        MusicPlayback.addListener(this)
        interceptBack()
        playerPage.refresh()
        refreshQueue()
    }

    private fun dismiss() {
        if (closed) return
        closed = true
        MusicPlayback.removeListener(this)
        if (ourCallback != null && activity.window.callback === ourCallback) {
            activity.window.callback = previousCallback
        }
        runCatching { backRegistration?.close() }
        backRegistration = null
        // 退出动画期间也要吞掉触摸：否则淡出的 180ms 里点到的是「看得见的播放器」，
        // 事件却已经落到下面的宿主页面（2026-12-19 反馈「偶尔穿透」）
        runCatching {
            root.setOnTouchListener { _, _ -> true }
            MusicDialog.dismissCurrent()
            MusicMenu.dismiss()
        }
        // 退场动画：淡出 + 轻微下滑后再摘除（2026-12-19）
        val finish = Runnable {
            (root.parent as? ViewGroup)?.removeView(root)
            thumbs.shutdown()
            runCatching { worker.shutdownNow() }
        }
        if (!root.isAttachedToWindow) {
            finish.run()
            return
        }
        root.animate().cancel()
        root.animate().alpha(0f).translationY(dp(26).toFloat()).setDuration(180L)
            .withEndAction { runCatching { finish.run() } }
            .start()
    }

    private fun interceptBack() {
        if (Build.VERSION.SDK_INT >= 33) {
            backRegistration = runCatching {
                val dispatcher = activity.onBackInvokedDispatcher
                val cb = android.window.OnBackInvokedCallback { dismiss() }
                dispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY, cb,
                )
                AutoCloseable { dispatcher.unregisterOnBackInvokedCallback(cb) }
            }.getOrNull()
        }
        val window = activity.window ?: return
        window.callback?.let { original ->
            val callback = object : Window.Callback by original {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (!closed && event.keyCode == KeyEvent.KEYCODE_BACK) {
                        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) dismiss()
                        return true
                    }
                    return original.dispatchKeyEvent(event)
                }
            }
            previousCallback = original
            ourCallback = callback
            window.callback = callback
        }
    }

    // ---------------------------------------------------------------- 基础工具

    private fun dp(v: Int): Int = kit.dp(v)

    private fun tv(text: String, size: Float, bold: Boolean = false, color: Int = colorText): TextView =
        kit.tv(text, size, bold, color)

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable = kit.rounded(color, radiusDp)

    private fun pill(text: String, color: Int, bg: Int, onClick: () -> Unit): TextView =
        kit.pill(text, color, bg, onClick)

    private fun iconButton(kind: MusicIcon, sizeDp: Int, tint: Int, touchDp: Int, onClick: () -> Unit): FrameLayout =
        kit.iconButton(kind, sizeDp, tint, touchDp, onClick)

    private fun cell(v: View): FrameLayout = FrameLayout(activity).apply {
        layoutParams = LinearLayout.LayoutParams(0, dp(68), 1f)
        // 保留子视图自己的固定尺寸（播放键 64dp），否则 WRAP_CONTENT 会把按钮缩成图标大小
        val lp = v.layoutParams
        val w = if (lp != null && lp.width > 0) lp.width else ViewGroup.LayoutParams.WRAP_CONTENT
        val h = if (lp != null && lp.height > 0) lp.height else ViewGroup.LayoutParams.WRAP_CONTENT
        addView(v, FrameLayout.LayoutParams(w, h, Gravity.CENTER))
    }


    // ---------------------------------------------------------------- 界面搭建

    private fun buildUi() {
        root.addView(playerPage.bgView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val scrim = View(activity).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(UiTheme.withAlpha(colorBg, 0x55), colorBg, colorBg),
            )
        }
        root.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        column.addView(shell.buildTopBar())

        val content = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        pages[0] = playerPage.build()
        pages[1] = buildQueuePage()
        pages[2] = buildFoldersPage()
        pages[3] = buildSearchPage()
        pages[4] = buildSettingsPage()
        for (p in pages) {
            content.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        column.addView(content)
        column.addView(shell.buildTabBar())
        root.addView(column)
        switchPage(runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_DEFAULT_PAGE, 0) }.getOrDefault(0).coerceIn(0, 3))
        if (runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_START_LYRICS, false) }.getOrDefault(false)) {
            ui.postDelayed({ if (!closed) playerPage.showLyrics(true) }, 60L)
        }
    }


    private fun switchPage(i: Int) {
        if (page == 3 && i != 3) hideIme()
        page = i
        for (k in pages.indices) pages[k]?.visibility = if (k == i) View.VISIBLE else View.GONE
        shell.setActive(i)
        when (i) {
            0 -> { playerPage.refresh(); refreshQueue() }
            1 -> refreshQueue()
            2 -> if (foldersPage.isEmpty()) loadFolders()
            4 -> rebuildSettings()
        }
    }

    // ---------------------------------------------------------------- 播放页


    // ---------------------------------------------------------------- 队列页

    private fun buildQueuePage(): View = queuePage.build()

    // ---------------------------------------------------------------- 歌单页

    private fun buildFoldersPage(): View {
        foldersHost = FrameLayout(activity)

        // ① 收藏夹列表（容器/加载态/隐藏过滤/行渲染都在 MusicFoldersPage）
        foldersHost.addView(
            foldersPage.buildList(),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )

        // ② 收藏夹详情（骨架/渲染都在 MusicFolderDetailPage）
        foldersHost.addView(
            folderDetailPage.build(),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        return foldersHost
    }

    // ---------------------------------------------------------------- 搜索页

    private fun buildSearchPage(): View = searchPage.build()

    // ---------------------------------------------------------------- 设置页

    private fun buildSettingsPage(): View = settingsPage.build()

    private fun rebuildSettings() {
        if (closed) return
        settingsPage.rebuild()
    }

    private fun toast(text: String) {
        runCatching { android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun lyricMode(): LyricMode {
        val i = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_LYRIC_MODE, 0) }.getOrDefault(0)
        return LyricMode.values().getOrElse(i) { LyricMode.ORIGINAL }
    }


    // ---------------------------------------------------------------- 数据加载






    private fun showEditMetaDialog() = trackDialogs.showEditMeta()

    private fun showMoreMenu(anchor: View) = trackDialogs.showMoreMenu(anchor)

    private fun showOffsetMenu(anchor: View) = trackDialogs.showOffsetMenu(anchor)

    private fun showLyricSourceMenu(anchor: View) = trackDialogs.showLyricSource(anchor)















    private fun refreshQueue() {
        if (closed) return
        queuePage.refresh()
    }


    private fun hideIme() {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager ?: return
            imm.hideSoftInputFromWindow(root.windowToken, 0)
        }
        searchPage.clearFocus()
    }

    // ---------------------------------------------------------------- 播放引擎回调

    override fun onStateChanged() {
        ui.post { if (!closed) playerPage.refresh() }
    }

    override fun onTrackChanged() {
        ui.post {
            if (closed) return@post
            playerPage.onTrackChanged()
            refreshQueue()
        }
    }

    override fun onPositionChanged(positionMs: Long) {
        if (closed) return
        playerPage.onPosition(positionMs)
    }

    override fun onQueueChanged() {
        ui.post { if (!closed) refreshQueue() }
    }

    companion object {
        private var active: MusicOverlay? = null

        fun show(ctx: Context?, cl: ClassLoader): Boolean {
            val act = HostActivity.usable(HostActivity.unwrap(ctx)) ?: return false
            if (Looper.myLooper() != Looper.getMainLooper()) {
                act.runOnUiThread { show(act, cl) }
                return true
            }
            if (active?.closed == false) return true
            return runCatching {
                val o = MusicOverlay(act, cl)
                active = o
                o.open()
                true
            }.getOrElse {
                active?.dismiss()
                active = null
                Logger.w("music", "overlay show failed: ${it.javaClass.simpleName}")
                false
            }
        }
    }
}

