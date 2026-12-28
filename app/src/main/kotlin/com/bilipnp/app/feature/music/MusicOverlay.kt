package com.bilipnp.app.feature.music

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.ui.nativeui.NativeUi
import com.bilipnp.app.ui.nativeui.UiPrefs
import com.bilipnp.app.ui.nativeui.UiTheme
import java.util.concurrent.Executors
import kotlin.math.min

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
    // 封面/缩略图独立线程池：不占用歌词、搜索、收藏夹写操作的单线程 worker
    private val imageWorker = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "BiliNP-Music-Cover").apply { isDaemon = true }
    }
    private val thumbWaiters = HashMap<String, ArrayList<FrameLayout>>()
    private val root = FrameLayout(activity)

    private val colorBg = UiTheme.sheet(activity)
    private val colorCard = UiTheme.container(activity)
    private val colorText = UiTheme.text(activity)
    private val colorDim = UiTheme.textDim(activity)
    private val colorFaint = UiTheme.textFaint(activity)
    private val colorAccent = UiTheme.primary(activity)
    private val colorOnAccent = UiTheme.onPrimary(activity)

    private var closed = false
    private var openAttempts = 0
    private var page = 0
    private val pages = arrayOfNulls<View>(5)
    private val tabIcons = arrayOfNulls<MusicIconView>(5)
    private val tabLabels = arrayOfNulls<TextView>(5)

    private lateinit var bgView: ImageView

    // 播放页
    private lateinit var stage: FrameLayout
    private lateinit var coverBox: View
    private lateinit var coverView: ImageView
    private lateinit var coverNote: MusicIconView
    private lateinit var lyricsView: LyricsView
    private var lyricStatus = "暂无歌词"
    private lateinit var pager: MusicPager
    private lateinit var dots: LinearLayout
    private val dotViews = arrayOfNulls<View>(2)
    private lateinit var previewBox: LinearLayout
    private lateinit var previewPrev: TextView
    private lateinit var previewCur: TextView
    private lateinit var previewNext: TextView
    private var showingLyrics = false
    private lateinit var titleView: TextView
    private lateinit var artistView: TextView
    private lateinit var sourceView: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var posText: TextView
    private lateinit var durText: TextView
    private lateinit var playIcon: MusicIconView
    private lateinit var modeIcon: MusicIconView
    private lateinit var statusText: TextView
    private lateinit var nextView: TextView

    // 队列页
    private lateinit var queueContainer: LinearLayout
    private lateinit var queueHeader: TextView

    // 歌单页
    private lateinit var foldersContainer: LinearLayout
    private lateinit var foldersHost: FrameLayout
    private lateinit var foldersListPage: View
    private lateinit var folderDetailPage: View
    private lateinit var folderDetailTitle: TextView
    private lateinit var folderDetailContainer: LinearLayout
    private val folderItems = ArrayList<MusicTrack>()
    private var allFolders: List<FavFolder> = emptyList()
    private var pendingVisibilityDialog = false
    private var foldersLoading = false
    private var folderLoading = false
    private var currentFolderId = 0L
    private var currentFolderTitle = ""

    // 搜索页
    private lateinit var searchInput: EditText
    private lateinit var searchStatus: TextView
    private lateinit var searchResults: LinearLayout
    private lateinit var musicOnlyBox: CheckBox
    private var searching = false
    private var lastSearch: List<MusicTrack> = emptyList()
    private val addedBvids = HashSet<String>()

    // 设置页
    private lateinit var settingsContainer: LinearLayout

    private var lyricDoc: LyricDoc? = null
    private var lyricFor = ""
    private var lyricOffsetMs = 0L

    private var seeking = false
    private var coverTrackBvid = ""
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
        refreshPlayer()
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
            thumbWaiters.clear()
            runCatching { worker.shutdownNow() }
            runCatching { imageWorker.shutdownNow() }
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

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun tv(text: String, size: Float, bold: Boolean = false, color: Int = colorText): TextView =
        TextView(activity).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
        }

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = UiTheme.dp(activity, radiusDp.toFloat())
        }

    private fun pill(text: String, color: Int, bg: Int, onClick: () -> Unit): TextView =
        tv(text, 12f, false, color).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(bg, 16)
            isClickable = true
            setOnClickListener { if (!closed) onClick() }
        }

    private fun iconButton(kind: MusicIcon, sizeDp: Int, tint: Int, touchDp: Int, onClick: () -> Unit): FrameLayout {
        val box = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(dp(touchDp), dp(touchDp))
            isClickable = true
            setOnClickListener { if (!closed) onClick() }
        }
        box.addView(
            MusicIconView(activity, kind, sizeDp, tint).apply {
                layoutParams = FrameLayout.LayoutParams(dp(sizeDp), dp(sizeDp), Gravity.CENTER)
            },
        )
        return box
    }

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
        bgView = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = 0.42f
            visibility = View.GONE
        }
        root.addView(bgView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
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
        column.addView(buildTopBar())

        val content = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        pages[0] = buildPlayerPage()
        pages[1] = buildQueuePage()
        pages[2] = buildFoldersPage()
        pages[3] = buildSearchPage()
        pages[4] = buildSettingsPage()
        for (p in pages) {
            content.addView(p, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        column.addView(content)
        column.addView(buildTabBar())
        root.addView(column)
        switchPage(runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_DEFAULT_PAGE, 0) }.getOrDefault(0).coerceIn(0, 3))
        updateDots()
        if (runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_START_LYRICS, false) }.getOrDefault(false)) {
            ui.postDelayed({ if (!closed) showLyrics(true) }, 60L)
        }
    }

    private fun buildTopBar(): LinearLayout {
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), NativeUi.statusBarHeight(activity) + dp(4), dp(10), dp(2))
        }
        top.addView(iconButton(MusicIcon.BACK, 24, colorText, 44) { dismiss() })
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(6), 0, 0, 0)
        }
        titleCol.addView(tv("音乐播放器", 16f, true, colorText))
        titleCol.addView(tv("收藏夹当歌单 · 搜索 B 站音乐", 10f, false, colorFaint).apply { setPadding(0, dp(2), 0, 0) })
        top.addView(titleCol)
        val moreBtn = iconButton(MusicIcon.MORE, 22, colorDim, 44) { }
        moreBtn.setOnClickListener { if (!closed) showMoreMenu(moreBtn) }
        top.addView(moreBtn)
        return top
    }

    /** 右上角「更多」菜单：刷新 / 歌词换源、偏移、显示模式 / 编辑歌名歌手 / 清空队列。 */
    private fun showMoreMenu(anchor: View) {
        val hasTrack = MusicPlayback.currentTrack() != null
        val items = arrayListOf<MusicMenu.Entry>()
        items.add(
            MusicMenu.Entry("刷新当前页") {
                refreshPlayer(); refreshQueue()
                if (page == 2) loadFolders()
                if (page == 4) rebuildSettings()
                toast("已刷新")
            },
        )
        if (hasTrack) {
            // 恢复下拉菜单形态（2026-12-19）：来源/偏移都进二级下拉，不弹窗
            items.add(MusicMenu.Entry("歌词来源", onClick = { showLyricSourceMenu(anchor) }))
            items.add(
                MusicMenu.Entry("重新匹配歌词") {
                    val t = MusicPlayback.currentTrack()
                    if (t == null) {
                        toast("还没有播放的歌曲")
                    } else {
                        MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                        ensureLyric(true)
                        toast("正在重新匹配歌词…")
                    }
                },
            )
            items.add(
                MusicMenu.Entry(
                    "歌词偏移",
                    value = if (lyricOffsetMs == 0L) "当前 0.0s" else String.format(java.util.Locale.US, "当前 %+.1fs", lyricOffsetMs / 1000.0),
                    onClick = { showOffsetMenu(anchor) },
                ),
            )

            items.add(
                MusicMenu.Entry("歌词显示：${lyricMode().label}") {
                    val next = when (lyricMode()) {
                        LyricMode.ORIGINAL -> LyricMode.TRANSLATION
                        LyricMode.TRANSLATION -> LyricMode.BILINGUAL
                        LyricMode.BILINGUAL -> LyricMode.ORIGINAL
                    }
                    Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_MODE, next.ordinal)
                    lyricsView.setMode(next)
                    toast("歌词显示：${next.label}")
                },
            )
            items.add(MusicMenu.Entry("编辑歌名 / 歌手") { showEditMetaDialog() })
        }
        items.add(
            MusicMenu.Entry("清空播放队列") {
                MusicPlayback.clearQueue()
                toast("队列已清空")
            },
        )
        MusicMenu.show(activity, anchor, items)
    }

    /** 按 B 站字幕自动对齐歌词偏移（字幕时间轴对这条视频天然是准的）。 */
    private fun alignLyricBySubtitle() {
        val t = MusicPlayback.currentTrack() ?: return
        val doc = lyricDoc
        if (doc == null || doc.lines.isEmpty()) { toast("还没有歌词可对齐"); return }
        toast("正在用 B 站字幕对齐…")
        worker.execute {
            val delta = LyricRepo.alignWithSubtitle(activity.applicationContext, t, doc)
            ui.post {
                if (closed) return@post
                if (MusicPlayback.currentTrack()?.bvid != t.bvid) return@post
                if (delta == null) {
                    toast("这个视频没有可用字幕，无法自动对齐")
                } else {
                    adjustLyricOffset(delta - lyricOffsetMs)
                    toast(String.format(java.util.Locale.US, "已按字幕对齐：%+.1fs", delta / 1000.0))
                }
            }
        }
    }

    private fun buildTabBar(): LinearLayout {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(2), dp(10), dp(12))
        }
        val defs = listOf(
            Triple(MusicIcon.NOTE, "播放", 0),
            Triple(MusicIcon.LIST, "队列", 1),
            Triple(MusicIcon.FOLDER, "歌单", 2),
            Triple(MusicIcon.SEARCH, "搜索", 3),
            Triple(MusicIcon.SLIDERS, "设置", 4),
        )
        for ((icon, label, idx) in defs) {
            val item = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f)
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                setOnClickListener { if (!closed) switchPage(idx) }
            }
            val iv = MusicIconView(activity, icon, 22, colorDim).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
            }
            item.addView(iv)
            val labelView = tv(label, 10f, false, colorDim).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, dp(4), 0, 0)
            }
            item.addView(labelView)
            tabIcons[idx] = iv
            tabLabels[idx] = labelView
            bar.addView(item)
        }
        return bar
    }

    private fun switchPage(i: Int) {
        if (page == 3 && i != 3) hideIme()
        page = i
        for (k in pages.indices) pages[k]?.visibility = if (k == i) View.VISIBLE else View.GONE
        for (k in tabIcons.indices) {
            val c = if (k == i) colorAccent else colorDim
            tabIcons[k]?.setTint(c)
            tabLabels[k]?.setTextColor(c)
        }
        when (i) {
            0 -> { refreshPlayer(); refreshQueue() }
            1 -> refreshQueue()
            2 -> if (foldersContainer.childCount == 0) loadFolders()
            4 -> rebuildSettings()
        }
    }

    // ---------------------------------------------------------------- 播放页

    private fun buildPlayerPage(): View {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            // 2026-12-28：顶部留出 dots 的高度（dots 固定覆盖在 pager 顶部）。
            setPadding(dp(22), dp(18), dp(22), dp(2))
        }

        stage = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // 第一页：正方形封面 + 三行歌词预览（封面占满预览之外的空间，始终是正方形）
        val pageCover = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }

        val coverSlot = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val square = SquareView(activity, 1f)
        square.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        )
        coverBox = square
        coverView = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(colorCard, 18)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, UiTheme.dp(activity, 18f))
                }
            }
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        square.addView(coverView)
        coverNote = MusicIconView(activity, MusicIcon.NOTE, 72, colorFaint).apply {
            layoutParams = FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER)
        }
        square.addView(coverNote)
        // 2026-12-28：点封面不再跳转歌词页（封面不可点）；封面下面的歌词预览（previewBox）仍点击进歌词页。
        square.isClickable = false
        coverSlot.addView(square)
        pageCover.addView(coverSlot)

        previewBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
            isClickable = true
            setOnClickListener { if (!closed) showLyrics(true) }
        }
        previewPrev = tv("", 12f, false, colorFaint).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        previewCur = tv("", 15f, true, colorAccent).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, dp(5))
        }
        previewNext = tv("", 12f, false, colorFaint).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        previewBox.addView(previewPrev)
        previewBox.addView(previewCur)
        previewBox.addView(previewNext)
        pageCover.addView(previewBox)

        // 第二页：歌词（换源/偏移/编辑都收进右上角「更多」，见 showMoreMenu）
        val pageLyrics = FrameLayout(activity).apply {
            // 2026-12-28：顶部留出 dots 的高度。
            setPadding(dp(2), dp(18), dp(2), dp(2))
        }
        lyricsView = LyricsView(activity).apply {
            positionProvider = { MusicPlayback.positionMs() }
            onSeek = { ms -> MusicPlayback.seekTo(ms) }
            setMode(lyricMode())
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        pageLyrics.addView(lyricsView)

        // 2026-12-28：pager 移到整页级别（封面页 = col 整列，歌词页 = 整页 LyricsView），
        // 滑动时封面与下方控件一体平移；歌词页占满整页。这里 stage 只放封面内容。
        stage.addView(pageCover, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 页指示点（封面 / 歌词）——2026-12-28：从 col 里挪出来，固定在 pager 之上（两页都可见、切换时高亮变化）。
        dots = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        dotViews[0] = View(activity)
        dotViews[1] = View(activity)
        for (v in dotViews) {
            dots.addView(v, LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            })
        }
        col.addView(stage)

        titleView = tv("还没有播放的歌曲", 19f, true, colorText).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(10), dp(2), 0)
            setOnClickListener { if (!closed) showEditMetaDialog() }
        }
        col.addView(titleView)
        artistView = tv("从「歌单」选一个收藏夹，或去「搜索」找歌", 12.5f, false, colorDim).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(4), dp(2), 0)
            setOnClickListener { if (!closed) showEditMetaDialog() }
        }
        col.addView(artistView)
        sourceView = tv("", 10.5f, false, colorFaint).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sourceRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(3), dp(2), 0)
        }
        sourceRow.addView(sourceView)
        sourceRow.addView(pill("编辑", colorDim, colorCard) { if (!closed) showEditMetaDialog() }.apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            textSize = 10.5f
        })
        col.addView(sourceRow)

        seekBar = SeekBar(activity).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(colorAccent)
            thumbTintList = ColorStateList.valueOf(colorAccent)
            progressBackgroundTintList = ColorStateList.valueOf(UiTheme.withAlpha(colorDim, 70))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                posText.text = fmt(durationOf() * progress / 1000L)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) { seeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                seeking = false
                MusicPlayback.seekTo(durationOf() * (sb?.progress ?: 0) / 1000L)
            }
        })
        col.addView(seekBar)

        val timeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        posText = tv("00:00", 11f, false, colorDim)
        durText = tv("00:00", 11f, false, colorDim)
        timeRow.addView(posText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(durText)
        col.addView(timeRow)

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        }
        val modeBox = iconButton(MusicIcon.REPEAT, 22, colorDim, 44) { MusicPlayback.cycleMode() }
        modeIcon = modeBox.getChildAt(0) as MusicIconView
        val prevBox = iconButton(MusicIcon.PREV, 28, colorText, 50) { MusicPlayback.prev() }
        val playBtn = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorAccent)
            }
            layoutParams = ViewGroup.LayoutParams(dp(62), dp(62))
            isClickable = true
            setOnClickListener { if (!closed) MusicPlayback.toggle() }
        }
        playIcon = MusicIconView(activity, MusicIcon.PLAY, 26, colorOnAccent).apply {
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        playBtn.addView(playIcon)
        val nextBox = iconButton(MusicIcon.NEXT, 28, colorText, 50) { MusicPlayback.next() }
        val queueBox = iconButton(MusicIcon.LIST, 22, colorDim, 44) { switchPage(1) }
        controls.addView(cell(modeBox))
        controls.addView(cell(prevBox))
        controls.addView(cell(playBtn))
        controls.addView(cell(nextBox))
        controls.addView(cell(queueBox))
        col.addView(controls)

        statusText = tv("", 11.5f, false, colorDim).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, 0)
        }
        col.addView(statusText)
        nextView = tv("", 10.5f, false, colorFaint).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, dp(6))
        }
        col.addView(nextView)
        // 2026-12-28：整页级 pager —— pageA = col（封面 + 下方全部控件，一体滑动），pageB = pageLyrics（整页歌词）。
        pager = MusicPager(activity).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setPages(col, pageLyrics)
            onPageChanged = { i -> showingLyrics = i == 1; updateDots() }
        }
        // 2026-12-28：整页 pager + 固定在顶部居中的切换圆点（两页都显示，滑动过半即换高亮）。
        val page = FrameLayout(activity)
        page.addView(pager, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        page.addView(dots, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12), Gravity.TOP))
        return page
    }

    /** 封面 ↔ 歌词（左右滑动；代码里也能直接切）。 */
    private fun showLyrics(show: Boolean) {
        if (closed || !::pager.isInitialized) return
        pager.show(if (show) 1 else 0, true)
        showingLyrics = show
        updateDots()
        if (show) ensureLyric(false)
    }

    private fun updateDots() {
        if (!::dots.isInitialized) return
        for (i in dotViews.indices) {
            val v = dotViews[i] ?: continue
            val active = (i == 1) == showingLyrics
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (active) colorAccent else UiTheme.withAlpha(colorDim, 0x66))
            }
            v.alpha = if (active) 1f else 0.7f
        }
    }

    // ---------------------------------------------------------------- 队列页

    private fun buildQueuePage(): View {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
        }
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        queueHeader = tv("播放队列", 15f, true, colorText).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(queueHeader)
        head.addView(pill("清空", colorDim, colorCard) { MusicPlayback.clearQueue() })
        col.addView(head)
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        queueContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(queueContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(scroll)
        return col
    }

    // ---------------------------------------------------------------- 歌单页

    private fun buildFoldersPage(): View {
        foldersHost = FrameLayout(activity)

        // ① 收藏夹列表
        val listPage = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
        }
        val listHead = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), 0, dp(6))
        }
        listHead.addView(tv("我的收藏夹", 15f, true, colorText), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        listHead.addView(pill("显示管理", colorAccent, colorCard) { showFolderVisibilityDialog() })
        listPage.addView(listHead)
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        foldersContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(foldersContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        listPage.addView(scroll)
        foldersListPage = listPage
        foldersHost.addView(listPage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ② 收藏夹详情（可逐首删减）
        val detailPage = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
            visibility = View.GONE
        }
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(6))
        }
        head.addView(iconButton(MusicIcon.BACK, 20, colorText, 40) { showFolderList() })
        folderDetailTitle = tv("收藏夹", 15f, true, colorText).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(folderDetailTitle)
        head.addView(pill("播放全部", colorAccent, colorCard) { if (!closed) playFolderFrom(0) })
        detailPage.addView(head)
        val detailScroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        folderDetailContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        detailScroll.addView(folderDetailContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        detailPage.addView(detailScroll)
        folderDetailPage = detailPage
        foldersHost.addView(detailPage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        return foldersHost
    }

    // ---------------------------------------------------------------- 搜索页

    private fun buildSearchPage(): View {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(colorCard, 24)
            setPadding(dp(14), dp(2), dp(6), dp(2))
        }
        box.addView(MusicIconView(activity, MusicIcon.SEARCH, 18, colorDim))
        searchInput = EditText(activity).apply {
            hint = "搜索 B 站音乐"
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            textSize = 14f
            setTextColor(colorText)
            setHintTextColor(colorDim)
            background = null
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEARCH || enter) {
                    hideIme(); doSearch(); true
                } else false
            }
        }
        box.addView(searchInput)
        box.addView(tv("搜索", 13f, true, colorAccent).apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener { hideIme(); doSearch() }
        })
        col.addView(box)
        musicOnlyBox = CheckBox(activity).apply {
            text = "仅音乐区"
            textSize = 12f
            setTextColor(colorDim)
            buttonTintList = ColorStateList.valueOf(colorAccent)
        }
        col.addView(musicOnlyBox)
        searchStatus = tv("输入关键词搜索 B 站视频，点标题播放，点＋加入队列", 12f, false, colorDim).apply {
            setPadding(dp(4), 0, 0, dp(4))
        }
        col.addView(searchStatus)
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        searchResults = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(searchResults, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(scroll)
        return col
    }

    // ---------------------------------------------------------------- 设置页

    private fun buildSettingsPage(): View {
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        settingsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(12))
        }
        scroll.addView(settingsContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        rebuildSettings()
        return scroll
    }

    private fun rebuildSettings() {
        if (!::settingsContainer.isInitialized) return
        settingsContainer.removeAllViews()

        settingsContainer.addView(sectionTitle("歌词与显示"))
        val source = runCatching { Prefs.string(Prefs.K_ROAM_MUSIC_LYRIC_SOURCE, "auto") }.getOrDefault("auto")

        val sourceValues = listOf("auto", "netease", "qq", "subtitle")
        settingsContainer.addView(
            optionRow(
                "歌词来源",
                listOf("自动", "仅网易云", "仅 QQ 音乐", "仅 B 站字幕"),
                sourceValues.indexOf(source).coerceAtLeast(0),
            ) { i ->
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_SOURCE, sourceValues[i])
                lyricFor = ""
                ensureLyric(true)
            },
        )

        val quality = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_QUALITY, 0) }.getOrDefault(0)

        val qualityValues = listOf(0, 192, 132, 64)
        settingsContainer.addView(
            optionRow(
                "音质",
                listOf("自动", "192K", "132K", "64K"),
                qualityValues.indexOf(quality).coerceAtLeast(0),
            ) { i -> Prefs.putLocal(Prefs.K_ROAM_MUSIC_QUALITY, qualityValues[i]) },
        )

        settingsContainer.addView(
            switchRow("显示视频原标题", runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_SHOW_TITLE, true) }.getOrDefault(true)) { on ->
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_SHOW_TITLE, on)
                refreshPlayer()
            },
        )
        settingsContainer.addView(
            switchRow("打开时显示歌词", runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_START_LYRICS, false) }.getOrDefault(false)) { on ->
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_START_LYRICS, on)
            },
        )

        val defPage = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_DEFAULT_PAGE, 0) }.getOrDefault(0)

        settingsContainer.addView(
            optionRow(
                "默认页",
                listOf("播放", "队列", "歌单", "搜索"),
                defPage.coerceIn(0, 3),
            ) { i -> Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_PAGE, i) },
        )

        // 歌词显示模式（原文 / 译文 / 双语）
        settingsContainer.addView(
            optionRow(
                "歌词显示",
                LyricMode.values().map { it.label },
                lyricMode().ordinal,
            ) { i ->
                val m = LyricMode.values()[i]
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_MODE, m.ordinal)
                if (::lyricsView.isInitialized) lyricsView.setMode(m)
            },
        )

        // 默认收藏夹
        val defFavName = runCatching { Prefs.string(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, "") }.getOrDefault("")
        val defFavId = runCatching { Prefs.long(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, 0L) }.getOrDefault(0L)
        settingsContainer.addView(
            settingRow("默认收藏夹", defFavName.ifBlank { "未设置" }) { anchor ->
                pickDefaultFolder(defFavId, anchor)
            },
        )

        settingsContainer.addView(sectionTitle("缓存与数据"))
        settingsContainer.addView(
            actionRow("清空歌词缓存") {
                worker.execute { LyricRepo.clearCache(activity.applicationContext) }
                lyricFor = ""
                lyricDoc = null
                lyricOffsetMs = 0L
                lyricsView.setLyric(null, 0L)
                updateLyricSourceText()
                toast("歌词缓存已清空")
            },
        )
        settingsContainer.addView(
            actionRow("清空播放队列") {
                MusicPlayback.clearQueue()
                toast("队列已清空")
            },
        )
    }

    private fun sectionTitle(text: String): TextView =
        tv(text, 11f, true, colorFaint).apply { setPadding(dp(4), dp(14), 0, dp(4)) }

    private fun settingRow(title: String, value: String, onPick: (View) -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(13), dp(4), dp(13))
            isClickable = true
        }
        row.addView(tv(title, 14f, false, colorText), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(tv(value, 12.5f, false, colorDim))
        row.addView(MusicIconView(activity, MusicIcon.CHEVRON_RIGHT, 16, colorFaint).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { leftMargin = dp(6) }
        })
        row.setOnClickListener { if (!closed) onPick(row) }
        return row
    }

    /**
     * 选项行（2026-12-19）：点开是**下拉菜单**选一项，不再「点一下循环切一个」。
     * @param labels 显示文案；@param current 当前项下标；@param onSelected 回调下标
     */
    private fun optionRow(
        title: String,
        labels: List<String>,
        current: Int,
        onSelected: (Int) -> Unit,
    ): View {
        val row = settingRow(title, labels.getOrElse(current) { labels.firstOrNull().orEmpty() }) { anchor ->
            val items = labels.mapIndexed { i, label ->
                MusicMenu.Entry(label, checked = i == current, onClick = {
                    onSelected(i)
                    // 选中后立即重建这一页，右侧文案跟着变
                    rebuildSettings()
                })
            }
            MusicMenu.show(activity, anchor, items, title)
        }
        return row
    }

    private fun switchRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(11), dp(4), dp(11))
        }
        row.addView(tv(title, 14f, false, colorText), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = android.widget.Switch(activity).apply {
            isChecked = checked
            trackTintList = ColorStateList.valueOf(
                if (checked) UiTheme.withAlpha(colorAccent, 0x88) else UiTheme.withAlpha(colorDim, 0x44),
            )
            thumbTintList = ColorStateList.valueOf(if (checked) colorAccent else colorDim)
            setOnCheckedChangeListener { _, v ->
                if (!closed) {
                    thumbTintList = ColorStateList.valueOf(if (v) colorAccent else colorDim)
                    trackTintList = ColorStateList.valueOf(
                        if (v) UiTheme.withAlpha(colorAccent, 0x88) else UiTheme.withAlpha(colorDim, 0x44),
                    )
                    onChange(v)
                }
            }
        }
        row.addView(sw)
        row.isClickable = true
        row.setOnClickListener { if (!closed) sw.isChecked = !sw.isChecked }
        return row
    }

    private fun actionRow(title: String, onClick: () -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(13), dp(4), dp(13))
            isClickable = true
            setOnClickListener { if (!closed) onClick() }
        }
        row.addView(tv(title, 14f, false, colorText), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(MusicIconView(activity, MusicIcon.CHEVRON_RIGHT, 16, colorFaint).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
        })
        return row
    }

    private fun toast(text: String) {
        runCatching { android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun lyricMode(): LyricMode {
        val i = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_LYRIC_MODE, 0) }.getOrDefault(0)
        return LyricMode.values().getOrElse(i) { LyricMode.ORIGINAL }
    }

    /** 设置页：选默认收藏夹（下拉菜单，2026-12-19）。 */
    private fun pickDefaultFolder(currentId: Long, anchor: View) {
        toast("正在获取收藏夹…")
        worker.execute {
            val nav = BiliMusicApi.nav()
            val folders = if (nav != null && nav.isLogin && nav.mid > 0) BiliMusicApi.favFolders(nav.mid) else emptyList()
            ui.post {
                if (closed) return@post
                if (folders.isEmpty()) { toast("没有可用收藏夹（或未登录）"); return@post }
                val items = folders.map { f ->
                    MusicMenu.Entry(
                        f.title.ifBlank { "未命名收藏夹" },
                        value = "${f.count} 首" + if (f.id == currentId) " · 当前默认" else "",
                        checked = f.id == currentId,
                        onClick = {
                            Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, f.id)
                            Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, f.title)
                            loadFolders()
                            rebuildSettings()
                            toast("默认收藏夹：${f.title}")
                        },
                    )
                }
                MusicMenu.show(activity, anchor, items, "默认收藏夹")
            }
        }
    }

    // ---------------------------------------------------------------- 数据加载

    private fun loadFolders() {
        if (foldersLoading) return
        foldersLoading = true
        foldersContainer.removeAllViews()
        foldersContainer.addView(tv("加载中…", 13f, false, colorDim).apply { setPadding(dp(8), dp(12), 0, 0) })
        worker.execute {
            val nav = BiliMusicApi.nav()
            val folders = if (nav != null && nav.isLogin && nav.mid > 0L) BiliMusicApi.favFolders(nav.mid) else emptyList()
            ui.post {
                foldersLoading = false
                if (closed) return@post
                allFolders = folders
                foldersContainer.removeAllViews()
                when {
                    nav == null -> {
                        pendingVisibilityDialog = false
                        foldersContainer.addView(hint("网络请求失败，点右上角刷新重试"))
                    }
                    !nav.isLogin -> {
                        pendingVisibilityDialog = false
                        foldersContainer.addView(hint("未登录 B 站，请先在宿主登录"))
                    }
                    folders.isEmpty() -> {
                        pendingVisibilityDialog = false
                        foldersContainer.addView(hint("没有可用的收藏夹"))
                    }
                    else -> {
                        renderVisibleFolders()
                        if (pendingVisibilityDialog) {
                            pendingVisibilityDialog = false
                            showFolderVisibilityDialog()
                        }
                    }
                }
            }
        }
    }

    private fun hiddenFavIds(): Set<String> =
        runCatching { Prefs.tokenSet(Prefs.K_ROAM_MUSIC_HIDDEN_FAV_IDS) }.getOrDefault(emptySet())

    private fun saveHiddenFavIds(ids: Set<String>) {
        runCatching { Prefs.putTokenSet(Prefs.K_ROAM_MUSIC_HIDDEN_FAV_IDS, ids) }
    }

    /** 只重绘歌单页的收藏夹列表：隐藏项不显示，默认收藏夹置顶。 */
    private fun renderVisibleFolders() {
        foldersContainer.removeAllViews()
        val hidden = hiddenFavIds()
        val defId = runCatching { Prefs.long(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, 0L) }.getOrDefault(0L)
        val visible = visibleFolders(allFolders, hidden, defId)
        if (visible.isEmpty()) {
            foldersContainer.addView(hint("收藏夹已全部隐藏，点右上角「显示管理」恢复"))
            return
        }
        visible.forEach { f ->
            foldersContainer.addView(folderRow(f, def = f.id == defId))
        }
    }

    /** 收藏夹显示管理：勾选=显示，取消勾选=隐藏；改动即时落盘并刷新列表。 */
    private fun showFolderVisibilityDialog() {
        if (allFolders.isEmpty()) {
            pendingVisibilityDialog = true
            if (!foldersLoading) {
                toast("正在获取收藏夹…")
                loadFolders()
            }
            return
        }
        val hidden = hiddenFavIds().toMutableSet()
        MusicDialog.show(
            root,
            activity,
            "收藏夹显示管理",
            body = { ctx, content ->
                content.addView(
                    NativeUi.text(ctx, "勾选要在歌单页显示的收藏夹，取消勾选即隐藏", 12f, NativeUi.Tone.MUTED)
                        .apply { setPadding(0, 0, 0, dp(8)) },
                )
                for (f in allFolders) {
                    val cb = CheckBox(ctx).apply {
                        text = "${f.title.ifBlank { "未命名收藏夹" }}（${f.count} 首）"
                        textSize = 13.5f
                        setTextColor(colorText)
                        buttonTintList = ColorStateList.valueOf(colorAccent)
                        isChecked = f.id.toString() !in hidden
                        setPadding(0, dp(4), 0, dp(4))
                        setOnCheckedChangeListener { _, checked ->
                            val id = f.id.toString()
                            if (checked) hidden.remove(id) else hidden.add(id)
                            saveHiddenFavIds(hidden)
                            renderVisibleFolders()
                        }
                    }
                    content.addView(cb, LinearLayout.LayoutParams(-1, -2))
                }
            },
            positive = "全部显示",
            onPositive = {
                saveHiddenFavIds(emptySet())
                renderVisibleFolders()
                toast("已显示全部收藏夹")
            },
            negative = "完成",
        )
    }

    private fun hint(text: String): TextView =
        tv(text, 13f, false, colorDim).apply { setPadding(dp(8), dp(12), 0, 0) }

    private fun folderRow(f: FavFolder, def: Boolean = false): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (def) rounded(UiTheme.withAlpha(colorAccent, 30), 14) else rounded(colorCard, 14)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(7)
            }
        }
        val iconBg = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(UiTheme.withAlpha(colorAccent, 36))
            }
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
        }
        iconBg.addView(
            MusicIconView(activity, MusicIcon.FOLDER, 19, colorAccent).apply {
                layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
            },
        )
        row.addView(iconBg)
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(12), 0, dp(8), 0)
        }
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(tv(f.title.ifBlank { "未命名收藏夹" }, 14.5f, false, colorText).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (def) {
            titleRow.addView(tv("默认", 10f, true, colorAccent).apply {
                setPadding(dp(6), dp(1), dp(6), dp(1))
                background = rounded(UiTheme.withAlpha(colorAccent, 40), 8)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(8)
                }
            })
        }
        texts.addView(titleRow)
        texts.addView(tv("${f.count} 首 · 长按设为默认", 11f, false, colorDim).apply { setPadding(0, dp(3), 0, 0) })
        row.addView(texts)
        row.addView(MusicIconView(activity, MusicIcon.CHEVRON_RIGHT, 17, colorFaint))
        row.setOnClickListener { if (!closed) openFolder(f) }
        // 长按：设为默认收藏夹 / 加入队列（走 overlay 内的 MusicMenu，避开系统 Dialog 的触摸问题）
        row.setOnLongClickListener {
            if (closed) return@setOnLongClickListener true
            MusicMenu.show(
                activity,
                row,
                listOf(
                    MusicMenu.Entry("设为默认收藏夹") {
                        Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, f.id)
                        Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, f.title)
                        toast("默认收藏夹：${f.title}")
                        loadFolders()
                        if (page == 4) rebuildSettings()
                    },
                    MusicMenu.Entry("全部加入播放队列") { enqueueFolder(f) },
                    MusicMenu.Entry("隐藏此收藏夹") {
                        val hidden = hiddenFavIds().toMutableSet()
                        hidden.add(f.id.toString())
                        saveHiddenFavIds(hidden)
                        renderVisibleFolders()
                        toast("已隐藏「${f.title.ifBlank { "收藏夹" }}」")
                    },
                ),
                f.title.ifBlank { "收藏夹" },
            )
            true
        }
        return row
    }

    /** 只把整夹加入队列（不打断当前播放）。 */
    private fun enqueueFolder(f: FavFolder) {
        if (folderLoading) return
        folderLoading = true
        toast("正在加载「${f.title}」…")
        worker.execute {
            val tracks = ArrayList<MusicTrack>()
            var p = 1
            var more = true
            while (more && p <= 20) {
                val (list, hasMore) = BiliMusicApi.favResources(f.id, p)
                tracks.addAll(list)
                more = hasMore && list.isNotEmpty()
                p++
            }
            ui.post {
                folderLoading = false
                if (closed) return@post
                if (tracks.isEmpty()) { toast("收藏夹为空或加载失败"); return@post }
                MusicPlayback.addMany(tracks)
                currentFolderId = f.id
                currentFolderTitle = f.title
                toast("已加入队列 ${tracks.size} 首")
            }
        }
    }

    private fun openFolder(f: FavFolder) {
        if (folderLoading) return
        folderLoading = true
        currentFolderId = f.id
        currentFolderTitle = f.title
        showFolderDetail(f.title)
        folderDetailContainer.removeAllViews()
        folderDetailContainer.addView(hint("加载中…").apply { setPadding(dp(8), dp(12), 0, 0) })
        worker.execute {
            val tracks = ArrayList<MusicTrack>()
            var p = 1
            var more = true
            while (more && p <= 20) {
                val (list, hasMore) = BiliMusicApi.favResources(f.id, p)
                tracks.addAll(list)
                more = hasMore && list.isNotEmpty()
                p++
            }
            ui.post {
                folderLoading = false
                if (closed || currentFolderId != f.id) return@post
                folderItems.clear()
                folderItems.addAll(tracks)
                renderFolderDetail()
            }
        }
    }

    private fun showFolderDetail(title: String) {
        foldersListPage.visibility = View.GONE
        folderDetailPage.visibility = View.VISIBLE
        folderDetailTitle.text = title
    }

    private fun showFolderList() {
        folderDetailPage.visibility = View.GONE
        foldersListPage.visibility = View.VISIBLE
    }

    /** 收藏夹详情：逐首可播 / 可删，删的是 B 站收藏夹里的这一条。 */
    private fun renderFolderDetail() {
        folderDetailContainer.removeAllViews()
        folderDetailTitle.text = "${currentFolderTitle.ifBlank { "收藏夹" }}（${folderItems.size}）"
        if (folderItems.isEmpty()) {
            folderDetailContainer.addView(hint("收藏夹为空或加载失败"))
            return
        }
        folderItems.forEachIndexed { i, t -> folderDetailContainer.addView(folderItemRow(t, i)) }
    }

    private fun folderItemRow(t: MusicTrack, i: Int): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(7), dp(4), dp(7))
        }
        val thumb = FrameLayout(activity).apply {
            background = rounded(colorCard, 8)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }
        row.addView(thumb)
        loadThumb(thumb, t.cover)
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, dp(6), 0)
        }
        texts.addView(tv(t.shownTitle, 14f, false, colorText).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(tv("${t.shownArtist.ifBlank { "未知UP主" }} · ${fmt(t.durationMs)}", 11f, false, colorDim).apply {
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(texts)
        row.addView(
            iconButton(MusicIcon.CLOSE, 15, colorFaint, 34) { removeFolderItem(i) },
        )
        row.setOnClickListener {
            if (!closed) MusicPlayback.setQueue(ArrayList(folderItems), i, true).also { switchPage(0) }
        }
        return row
    }

    private fun playFolderFrom(index: Int) {
        if (folderItems.isEmpty()) { toast("收藏夹为空"); return }
        MusicPlayback.setQueue(ArrayList(folderItems), index.coerceIn(0, folderItems.size - 1), true)
        switchPage(0)
    }

    /** 从当前收藏夹删掉第 i 条（真删 B 站收藏夹内容）。 */
    private fun removeFolderItem(i: Int) {
        val t = folderItems.getOrNull(i) ?: return
        val folderId = currentFolderId
        val folderTitle = currentFolderTitle.ifBlank { "收藏夹" }
        if (folderId <= 0L) { toast("当前不在收藏夹里"); return }
        MusicDialog.show(
            root,
            activity,
            "从收藏夹移除",
            body = { ctx, content ->
                content.addView(com.bilipnp.app.ui.nativeui.NativeUi.text(
                    ctx, "把「${t.shownTitle}」从「$folderTitle」移除？",
                    14f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                ))
            },
            positive = "移除",
            onPositive = {
                toast("正在移除…")
                worker.execute {
                    // aid 缺失就先查一次 view（收藏夹列表一般已带，兜底防 0）
                    val aid = if (t.aid > 0L) t.aid else (BiliMusicApi.view(t.bvid)?.aid ?: 0L)
                    val (ok, msg) = BiliMusicApi.favDel(folderId, listOf(aid))
                    ui.post {
                        if (closed) return@post
                        if (ok) {
                            if (currentFolderId == folderId) applyFolderRemoval(t.bvid)
                            toast("已移除")
                        } else {
                            toast("移除失败：$msg")
                        }
                    }
                }
            },
        )
    }

    /** 从当前收藏夹移除某一首（队列页长按触发）。 */
    private fun confirmRemoveFromFolder(i: Int) {
        val q = MusicPlayback.queueSnapshot()
        val t = q.getOrNull(i) ?: return
        val folderId = currentFolderId
        val folderTitle = currentFolderTitle.ifBlank { "收藏夹" }
        if (folderId <= 0L || t.aid <= 0L) {
            toast("当前队列不是从收藏夹加载的")
            return
        }
        MusicDialog.show(
            root,
            activity,
            "从收藏夹移除",
            body = { ctx, content ->
                content.addView(com.bilipnp.app.ui.nativeui.NativeUi.text(
                    ctx,
                    "把「${t.shownTitle}」从「$folderTitle」移除？",
                    14f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                ))
            },
            positive = "移除",
            onPositive = {
                toast("正在移除…")
                worker.execute {
                    // aid 缺失就先查一次 view（收藏夹列表一般已带，兜底防 0）
                    val aid = if (t.aid > 0L) t.aid else (BiliMusicApi.view(t.bvid)?.aid ?: 0L)
                    val (ok, msg) = BiliMusicApi.favDel(folderId, listOf(aid))
                    ui.post {
                        if (closed) return@post
                        if (ok) {
                            MusicPlayback.removeByBvid(t.bvid)
                            toast("已移除")
                        } else {
                            toast("移除失败：$msg")
                        }
                    }
                }
            },
        )
    }

    /** 收藏夹详情里删掉一行；只动当前文件夹的视图，避免整页重渲染。 */
    private fun applyFolderRemoval(bvid: String) {
        val idx = folderItems.indexOfFirst { it.bvid == bvid }
        if (idx < 0) return
        folderItems.removeAt(idx)
        folderDetailTitle.text = "${currentFolderTitle.ifBlank { "收藏夹" }}（${folderItems.size}）"
        if (folderItems.isEmpty()) {
            folderDetailContainer.removeAllViews()
            folderDetailContainer.addView(hint("收藏夹为空或加载失败"))
        } else {
            folderDetailContainer.removeViewAt(idx)
        }
    }

    private fun doSearch() {
        val kw = searchInput.text?.toString()?.trim().orEmpty()
        if (kw.isEmpty() || searching) return
        searching = true
        searchStatus.text = "搜索中…"
        searchResults.removeAllViews()
        val musicOnly = musicOnlyBox.isChecked
        worker.execute {
            val list = BiliMusicApi.search(kw, 1, musicOnly)
            ui.post {
                searching = false
                if (closed) return@post
                lastSearch = list
                searchResults.removeAllViews()
                if (list.isEmpty()) {
                    searchStatus.text = "没有结果（或网络失败）"
                    return@post
                }
                searchStatus.text = "共 ${list.size} 条（点标题播放，点＋加入队列）"
                list.forEachIndexed { i, t -> searchResults.addView(searchRow(t, i)) }
                hideIme()
            }
        }
    }

    private fun searchRow(t: MusicTrack, i: Int): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(7), dp(4), dp(7))
        }
        val thumb = FrameLayout(activity).apply {
            background = rounded(colorCard, 10)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        row.addView(thumb)
        loadThumb(thumb, t.cover)
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, dp(6), 0)
        }
        texts.addView(tv(t.shownTitle, 14f, false, colorText).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(tv((t.artist.ifBlank { "未知UP主" }) + " · " + fmt(t.durationMs), 11f, false, colorDim).apply {
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(texts)
        // 「＋」有明确反馈：加入后变成 ✓（并禁用重复添加）；长按整行可加入收藏夹
        val addBox = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            isClickable = true
        }
        renderAddState(addBox, t)
        addBox.setOnClickListener {
            if (addedBvids.contains(t.bvid) || MusicPlayback.queueSnapshot().any { it.bvid == t.bvid }) {
                toast("已在播放队列里")
            } else {
                MusicPlayback.addToQueue(t)
                addedBvids.add(t.bvid)
                renderAddState(addBox, t)
                toast("已加入队列")
            }
        }
        row.addView(addBox)
        row.setOnClickListener {
            if (lastSearch.isEmpty()) return@setOnClickListener
            hideIme()
            MusicPlayback.setQueue(lastSearch, i, true)
            switchPage(0)
        }
        row.setOnLongClickListener {
            if (!closed) showAddToFavDialog(t)
            true
        }
        return row
    }

    /** ＋ / ✓ 两种状态（已加入队列=✓）。 */
    private fun renderAddState(box: FrameLayout, t: MusicTrack) {
        box.removeAllViews()
        val added = addedBvids.contains(t.bvid) || MusicPlayback.queueSnapshot().any { it.bvid == t.bvid }
        if (added) {
            box.addView(
                tv("✓", 15f, true, colorAccent).apply {
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(dp(40), dp(40))
                },
            )
        } else {
            box.addView(
                MusicIconView(activity, MusicIcon.PLUS, 20, colorDim).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                },
            )
        }
    }

    /** 把某个视频加入收藏夹（长按搜索结果触发）。 */
    private fun showAddToFavDialog(t: MusicTrack) {
        toast("正在获取收藏夹…")
        worker.execute {
            val nav = BiliMusicApi.nav()
            val folders = if (nav != null && nav.isLogin && nav.mid > 0) BiliMusicApi.favFolders(nav.mid) else emptyList()
            ui.post {
                if (closed) return@post
                if (folders.isEmpty()) { toast("没有可用收藏夹（或未登录）"); return@post }
                val items = folders.map { f ->
                    MusicDialog.Item(
                        label = f.title.ifBlank { "未命名收藏夹" },
                        sub = "${f.count} 首",
                        onClick = {
                            toast("正在加入「${f.title}」…")
                            worker.execute {
                                val aid = if (t.aid > 0L) t.aid else (BiliMusicApi.view(t.bvid)?.aid ?: 0L)
                                val (ok, msg) = BiliMusicApi.favAdd(f.id, listOf(aid))
                                ui.post {
                                    if (closed) return@post
                                    toast(if (ok) "已加入「${f.title}」" else "加入失败：$msg")
                                }
                            }
                        },
                    )
                }
                MusicDialog.list(root, activity, "加入收藏夹", items)
            }
        }
    }

    private fun loadThumb(container: FrameLayout, url: String) {
        if (url.isBlank()) return
        CoverCache.get(url)?.let {
            setThumb(container, it)
            return
        }
        val waiters = thumbWaiters[url]
        if (waiters != null) {
            waiters.add(container)
            return
        }
        thumbWaiters[url] = arrayListOf(container)
        val task = Runnable {
            val bmp = runCatching {
                val bytes = BiliMusicApi.fetchBytes(url) ?: return@runCatching null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) CoverCache.put(url, bmp)
            ui.post {
                val targets = thumbWaiters.remove(url).orEmpty()
                if (closed || bmp == null) return@post
                for (target in targets) setThumb(target, bmp)
            }
        }
        runCatching { imageWorker.execute(task) }.onFailure { thumbWaiters.remove(url) }
    }

    private fun setThumb(container: FrameLayout, bmp: Bitmap) {
        val iv = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, UiTheme.dp(activity, 10f))
                }
            }
            setImageBitmap(bmp)
        }
        container.removeAllViews()
        container.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ---------------------------------------------------------------- 歌词

    private fun ensureLyric(force: Boolean) {
        val t = MusicPlayback.currentTrack()
        if (t == null) {
            lyricFor = ""
            lyricDoc = null
            lyricOffsetMs = 0L
            if (::lyricsView.isInitialized) lyricsView.setLyric(null, 0L)
            updateLyricSourceText()
            clearPreview()
            return
        }
        if (!force && lyricFor == t.bvid && lyricDoc != null) return
        lyricFor = t.bvid
        lyricDoc = null
        lyricOffsetMs = 0L
        if (::lyricsView.isInitialized) lyricsView.setLyric(null, 0L)
        updateLyricSourceText()
        worker.execute {
            val doc = LyricRepo.load(activity.applicationContext, t, force)
            ui.post {
                if (closed) return@post
                val cur = MusicPlayback.currentTrack() ?: return@post
                if (cur.bvid != t.bvid) return@post
                applyLoadedLyric(doc)
                // 歌词源给出曲名/歌手时回填队列（手动改过的、标题推断有明确结论的不会被覆盖——
                // 2026-12-28：歌词源匹配到别的歌时不能把页面上的歌名/歌手带偏）
                if (doc != null && docMetaApplies(cur, doc)) {
                    MusicPlayback.updateTrackMeta(cur.bvid, doc.songTitle, doc.songArtist)
                }
            }
        }
    }

    /** 套用一份歌词：按「视频 + 歌词文件」取出各自的偏移。 */
    private fun applyLoadedLyric(doc: LyricDoc?) {
        lyricDoc = doc
        val bvid = MusicPlayback.currentTrack()?.bvid.orEmpty()
        lyricOffsetMs = if (doc != null && bvid.isNotBlank()) {
            MusicStore.lyricOffset(activity.applicationContext, bvid, doc.key)
        } else 0L
        if (::lyricsView.isInitialized) lyricsView.setLyric(doc, lyricOffsetMs)
        updateLyricSourceText()
        updateLyricPreview(MusicPlayback.positionMs())
    }

    private fun updateLyricSourceText() {
        val doc = lyricDoc
        if (doc == null || doc.lines.isEmpty()) {
            lyricStatus = "暂无歌词"
            return
        }
        val words = doc.lines.count { it.words.isNotEmpty() }
        val kind = if (words > 0) "逐字" else "整句"
        val bi = if (doc.translations.isNotEmpty()) " · 有译文" else ""
        val off = if (lyricOffsetMs != 0L) {
            String.format(java.util.Locale.US, " · %+.1fs", lyricOffsetMs / 1000.0)
        } else ""
        lyricStatus = "${doc.source} · $kind · ${doc.lines.size} 行$bi$off"
    }

    private fun adjustLyricOffset(delta: Long) {
        val doc = lyricDoc
        lyricOffsetMs = (lyricOffsetMs + delta).coerceIn(-30_000L, 30_000L)
        val bvid = MusicPlayback.currentTrack()?.bvid
        if (doc != null && !bvid.isNullOrBlank()) {
            // 偏移按「视频 + 歌词文件」分别保存
            MusicStore.saveLyricOffset(activity.applicationContext, bvid, doc.key, lyricOffsetMs)
            lyricsView.setLyric(doc, lyricOffsetMs)
            updateLyricSourceText()
        }
        updateLyricPreview(MusicPlayback.positionMs())
    }

    /** 歌词来源二级下拉：只列候选 + 当前项勾选（2026-12-19）。 */
    private fun showLyricSourceMenu(anchor: View) {
        val t = MusicPlayback.currentTrack()
        if (t == null) { toast("还没有播放的歌曲"); return }
        toast("正在获取歌词候选…")
        worker.execute {
            val cands = LyricRepo.candidates(activity.applicationContext, t)
            val selectedKey = MusicStore.selectedLyric(activity.applicationContext, t.bvid)
            ui.post {
                if (closed || MusicPlayback.currentTrack()?.bvid != t.bvid) return@post
                if (cands.isEmpty()) { toast("没有可用的歌词候选"); return@post }
                val list = ArrayList<MusicMenu.Entry>()
                list.add(
                    MusicMenu.Entry(
                        "自动匹配",
                        value = "按时长门槛 + 分数选最优，匹配不上用 B 站字幕",
                        checked = selectedKey.isBlank(),
                        onClick = {
                            MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                            ensureLyric(true)
                            toast("正在重新匹配…")
                        },
                    ),
                )
                for (c in cands) {
                    val dur = fmt(c.durationMs)
                    val tag = if (c.isSubtitle) "字幕" else "匹配分 ${c.score}"
                    list.add(
                        MusicMenu.Entry(
                            "${c.source} · ${c.title}",
                            value = buildString {
                                append(c.artist.ifBlank { "未知" })
                                append(" · ").append(dur).append(" · ").append(tag)
                                if (c.note.isNotBlank()) append(" · ").append(c.note)
                            },
                            checked = c.key == selectedKey,
                            onClick = { applyChosenLyric(t, c) },
                        ),
                    )
                }
                MusicMenu.showSub(activity, anchor, "歌词来源", list, onBack = { showMoreMenu(anchor) })
            }
        }
    }

    /**
     * 歌词偏移二级下拉（2026-12-19 改造）：
     * - 步进式：点一次加/减一次，可连续点（菜单保持打开）；
     * - 「复原」清零；顶部显示当前偏移值；
     * - 「按 B 站字幕自动对齐」只在这里，一级菜单不再重复。
     */
    private fun showOffsetMenu(anchor: View) {
        fun step(delta: Long): () -> Unit = {
            adjustLyricOffset(delta)
            showOffsetMenu(anchor)   // 重新弹出同层菜单：连续点不打断
        }
        val items = arrayListOf<MusicMenu.Entry>()
        items.add(MusicMenu.Entry("提前 0.5s（+0.5s）", value = "歌词比现在早 0.5 秒", onClick = step(500L)))
        items.add(MusicMenu.Entry("延后 0.5s（−0.5s）", value = "歌词比现在晚 0.5 秒", onClick = step(-500L)))
        items.add(MusicMenu.Entry("提前 0.1s（+0.1s）", value = "微调", onClick = step(100L)))
        items.add(MusicMenu.Entry("延后 0.1s（−0.1s）", value = "微调", onClick = step(-100L)))
        items.add(
            MusicMenu.Entry("复原（0.0s）") {
                adjustLyricOffset(-lyricOffsetMs)
                showOffsetMenu(anchor)
            },
        )
        items.add(
            MusicMenu.Entry("按 B 站字幕自动对齐", value = "以这条视频的字幕时间轴为准") {
                alignLyricBySubtitle()
            },
        )
        val cur = if (lyricOffsetMs == 0L) "当前 0.0s（未偏移）"
        else String.format(java.util.Locale.US, "当前 %+.1fs（%s）", lyricOffsetMs / 1000.0, if (lyricOffsetMs > 0) "提前" else "延后")
        MusicMenu.showSub(
            activity, anchor, "歌词偏移", items,
            onBack = { showMoreMenu(anchor) },
            subtitle = cur,
        )
    }

    private fun applyChosenLyric(t: MusicTrack, c: LyricCandidate) {
        toast("正在加载：${c.source}")
        worker.execute {
            val doc = LyricRepo.load(activity.applicationContext, t, force = true, chosen = c)
            ui.post {
                if (closed) return@post
                val cur = MusicPlayback.currentTrack() ?: return@post
                if (cur.bvid != t.bvid) return@post
                if (doc == null) { toast("这份歌词加载失败"); return@post }
                applyLoadedLyric(doc)
                if (docMetaApplies(cur, doc)) {
                    MusicPlayback.updateTrackMeta(cur.bvid, doc.songTitle, doc.songArtist)
                }
            }
        }
    }

    /**
     * 歌词源带的曲名/歌手要不要回填到队列（2026-12-28）：
     * 只有曲名非空、用户没手动改过、且标题/简介推断没有明确结论时才回填。
     * 反例：标题「【4K修复】陶喆《susan说》…」被歌词源匹配成《飞机场的10:30》，回填后页面就一直显示错歌名。
     */
    private fun docMetaApplies(t: MusicTrack, doc: LyricDoc): Boolean =
        doc.songTitle.isNotBlank() && !t.metaManual && !t.inferred.confident

    /** 编辑弹窗里的「自动识别」预览文字。 */
    private fun inferHint(title: String, desc: String, up: String): String {
        val r = MetaInfer.infer(title, desc, up)
        val tail = if (r.artist.isNotBlank()) " / ${r.artist}" else ""
        return (if (r.confident) "自动识别：" else "识别建议：") + r.title + tail
    }

    /**
     * 编辑歌名/歌手（2026-12-19 改版）：
     * - 模块风格弹窗（`MusicDialog`，跟随主题/风格/字体大小）；
     * - 上方展示**源标题**与**简介**，并给「用标题推断 / 用简介推断」快速按钮；
     * - 下面两个输入框直接改显示用的歌名/歌手，保存后 `metaManual=true` 不再被自动匹配覆盖。
     */
    private fun showEditMetaDialog() {
        val t = MusicPlayback.currentTrack() ?: return
        val srcTitle = t.title.ifBlank { t.displayTitle }
        var srcDesc = t.desc
        val titleEt = MusicDialog.input(activity, "显示的歌名", t.shownTitle)
        val artistEt = MusicDialog.input(activity, "显示的歌手", t.shownArtist)
        var descView: TextView? = null
        var hintView: TextView? = null

        val dialogView = MusicDialog.show(
            root,
            activity,
            "编辑歌名 / 歌手",
            body = { ctx, content ->
                // 源信息
                content.addView(
                    com.bilipnp.app.ui.nativeui.NativeUi.text(ctx, "源标题", 11.5f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED)
                        .apply { setPadding(0, 0, 0, dp(3)) },
                )
                content.addView(
                    com.bilipnp.app.ui.nativeui.NativeUi.text(ctx, srcTitle, 13f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MAIN)
                        .apply { setPadding(0, 0, 0, dp(8)) },
                )
                content.addView(
                    com.bilipnp.app.ui.nativeui.NativeUi.text(ctx, "简介", 11.5f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED)
                        .apply { setPadding(0, 0, 0, dp(3)) },
                )
                val desc = com.bilipnp.app.ui.nativeui.NativeUi.text(
                    ctx,
                    srcDesc.ifBlank { "（没有简介）" }.take(300),
                    12.5f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                ).apply { setPadding(0, 0, 0, dp(10)) }
                descView = desc
                content.addView(desc)
                // 自动识别预览（2026-12-28）：先让用户看到从标题/简介里识别出了什么
                val hint = com.bilipnp.app.ui.nativeui.NativeUi.text(
                    ctx, inferHint(srcTitle, srcDesc, t.artist), 11.5f,
                    com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                ).apply { setPadding(0, 0, 0, dp(8)) }
                hintView = hint
                content.addView(hint)
                // 快速推断
                val chips = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, dp(12))
                }
                val byTitle = MusicDialog.chip(ctx, "用标题推断") {
                    val r = MetaInfer.infer(srcTitle, "", t.artist)
                    titleEt.setText(r.title)
                    if (r.artist.isNotBlank()) artistEt.setText(r.artist)
                    toast("已填入：${r.title}" + if (r.artist.isNotBlank()) " / ${r.artist}" else "")
                }
                val byDesc = MusicDialog.chip(ctx, "用简介推断") {
                    val r = MetaInfer.infer(srcTitle, srcDesc, t.artist)
                    titleEt.setText(r.title)
                    if (r.artist.isNotBlank()) artistEt.setText(r.artist)
                    toast("已填入：${r.title}" + if (r.artist.isNotBlank()) " / ${r.artist}" else "")
                }
                chips.addView(byTitle, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
                chips.addView(byDesc, LinearLayout.LayoutParams(-2, -2))
                content.addView(chips)
                // 输入框（每次弹窗都是新实例，只挂载一次）
                content.addView(titleEt, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                content.addView(artistEt, LinearLayout.LayoutParams(-1, -2))
            },
            positive = "保存",
            onPositive = {
                val nt = titleEt.text?.toString()?.trim().orEmpty()
                val na = artistEt.text?.toString()?.trim().orEmpty()
                MusicPlayback.updateTrackMeta(t.bvid, nt, na, manual = true)
                MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                lyricFor = ""
                ensureLyric(true)
                toast("已保存，正在按新信息匹配歌词…")
            },
            neutral = "恢复自动",
            onNeutral = {
                MusicPlayback.resetTrackMeta(t.bvid)
                MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                lyricFor = ""
                ensureLyric(true)
                toast("已恢复自动识别")
            },
        )
        // 简介为空时后台补拉：只在同一个弹窗仍显示时原地刷新简介，不重建弹窗
        if (srcDesc.isBlank()) {
            worker.execute {
                val d = BiliMusicApi.view(t.bvid)?.desc.orEmpty()
                if (d.isNotBlank()) {
                    MusicPlayback.updateTrackDesc(t.bvid, d)
                    ui.post {
                        if (closed) return@post
                        srcDesc = d
                        if (MusicDialog.isCurrent(dialogView)) {
                            descView?.text = d.take(300)
                            hintView?.text = inferHint(srcTitle, d, t.artist)
                        }
                    }
                }
            }
        }
    }

    private fun updateLyricPreview(positionMs: Long) {
        if (!::previewBox.isInitialized) return
        val lines = lyricDoc?.lines.orEmpty()
        if (lines.isEmpty()) { clearPreview(); return }
        val pos = positionMs + lyricOffsetMs
        var idx = -1
        for (i in lines.indices) if (lines[i].startMs <= pos) idx = i else break
        previewPrev.text = if (idx - 1 in lines.indices) lines[idx - 1].text else ""
        previewCur.text = if (idx in lines.indices) lines[idx].text else ""
        previewNext.text = if (idx + 1 in lines.indices) lines[idx + 1].text else ""
    }

    private fun clearPreview() {
        if (!::previewBox.isInitialized) return
        previewPrev.text = ""
        previewCur.text = ""
        previewNext.text = ""
    }

    // ---------------------------------------------------------------- 刷新界面

    private fun durationOf(): Long =
        MusicPlayback.durationMs().let { if (it > 0L) it else (MusicPlayback.currentTrack()?.durationMs ?: 0L) }

    private fun refreshPlayer() {
        if (closed || !::titleView.isInitialized) return
        val t = MusicPlayback.currentTrack()
        titleView.text = t?.shownTitle ?: "还没有播放的歌曲"
        artistView.text = t?.shownArtist?.takeIf { it.isNotBlank() }
            ?: "从「歌单」选一个收藏夹，或去「搜索」找歌"
        val showSource = runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_SHOW_TITLE, true) }.getOrDefault(true)
        val source = t?.displayTitle.orEmpty()
        sourceView.text = if (showSource && source.isNotBlank() && source != t?.shownTitle) "视频：$source" else ""
        sourceView.visibility = if (sourceView.text.isBlank()) View.GONE else View.VISIBLE

        val st = MusicPlayback.state()
        setPlayIcon(st == MusicPlayback.State.PLAYING)
        setModeIcon(MusicPlayback.mode())
        val d = durationOf()
        durText.text = fmt(d)
        if (!seeking) {
            seekBar.progress = if (d > 0L) ((MusicPlayback.positionMs() * 1000L) / d).toInt().coerceIn(0, 1000) else 0
            posText.text = fmt(MusicPlayback.positionMs())
        }
        statusText.text = when (st) {
            MusicPlayback.State.LOADING -> "加载中…"
            MusicPlayback.State.ERROR -> MusicPlayback.currentError()
            else -> if (t == null) "打开歌单或搜索来添加歌曲" else ""
        }
        if (t != null && t.bvid != coverTrackBvid) {
            coverTrackBvid = t.bvid
            coverView.setImageDrawable(null)
            coverNote.visibility = View.VISIBLE
            bgView.setImageDrawable(null)
            bgView.visibility = View.GONE
            loadCoverIntoView(t)
        }
        updateNextRow()
    }

    private fun updateNextRow() {
        if (!::nextView.isInitialized) return
        val q = MusicPlayback.queueSnapshot()
        val i = MusicPlayback.currentIndex()
        if (q.isEmpty() || i < 0) { nextView.text = ""; return }
        val next = q.getOrNull(i + 1)
        nextView.text = if (next == null) {
            if (MusicPlayback.mode() == PlayMode.LIST_LOOP && q.size > 1) "下一首 · ${q[0].shownTitle}" else ""
        } else {
            "下一首 · ${next.shownTitle}${if (next.shownArtist.isNotBlank()) " — ${next.shownArtist}" else ""}"
        }
    }

    private fun setPlayIcon(playing: Boolean) {
        val want = if (playing) MusicIcon.PAUSE else MusicIcon.PLAY
        if (playIcon.kind != want) {
            val parent = playIcon.parent as? FrameLayout ?: return
            parent.removeAllViews()
            val iv = MusicIconView(activity, want, 26, colorOnAccent).apply {
                layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
            }
            parent.addView(iv)
            playIcon = iv
        }
    }

    private fun setModeIcon(mode: PlayMode) {
        val want = when (mode) {
            PlayMode.LIST_LOOP -> MusicIcon.REPEAT
            PlayMode.SINGLE_LOOP -> MusicIcon.REPEAT_ONE
            PlayMode.SHUFFLE -> MusicIcon.SHUFFLE
            PlayMode.SEQUENCE -> MusicIcon.CHEVRON_RIGHT
        }
        if (modeIcon.kind != want) {
            val parent = modeIcon.parent as? FrameLayout ?: return
            parent.removeAllViews()
            val iv = MusicIconView(activity, want, 22, colorDim).apply {
                layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            }
            parent.addView(iv)
            modeIcon = iv
        }
    }

    private fun loadCoverIntoView(t: MusicTrack) {
        if (t.cover.isBlank()) return
        // 命中内存缓存：进播放器/切歌不再重新下载（2026-12-19）
        CoverCache.get(t.cover)?.let { bmp ->
            coverView.setImageBitmap(bmp)
            coverNote.visibility = View.GONE
            CoverCache.getBlur(t.cover)?.let {
                bgView.setImageBitmap(it)
                bgView.visibility = View.VISIBLE
            }
            return
        }
        worker.execute {
            val bytes = BiliMusicApi.fetchBytes(t.cover) ?: return@execute
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@execute
            CoverCache.put(t.cover, bmp)
            val blurred = runCatching {
                val small = Bitmap.createScaledBitmap(bmp, 16, 16, true)
                Bitmap.createScaledBitmap(small, 96, 96, true)
            }.getOrNull()
            blurred?.let { CoverCache.putBlur(t.cover, it) }
            ui.post {
                if (closed || MusicPlayback.currentTrack()?.bvid != t.bvid) return@post
                coverView.setImageBitmap(bmp)
                coverNote.visibility = View.GONE
                if (blurred != null) {
                    bgView.setImageBitmap(blurred)
                    bgView.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun refreshQueue() {
        if (closed || !::queueContainer.isInitialized) return
        queueContainer.removeAllViews()
        val list = MusicPlayback.queueSnapshot()
        val cur = MusicPlayback.currentIndex()
        queueHeader.text = "播放队列（${list.size}）"
        if (list.isEmpty()) {
            queueContainer.addView(hint("队列是空的：去「歌单」选一个收藏夹，或去「搜索」找歌"))
            updateNextRow()
            return
        }
        for (i in list.indices) {
            val t = list[i]
            val active = i == cur
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(8), dp(6), dp(8))
                if (active) background = rounded(UiTheme.withAlpha(colorAccent, 28), 12)
            }
            row.addView(tv(if (active) "▶" else "${i + 1}", 12f, active, if (active) colorAccent else colorFaint).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(26), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            val texts = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(dp(6), 0, dp(6), 0)
            }
            texts.addView(tv(t.shownTitle, 14f, active, if (active) colorAccent else colorText).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            texts.addView(tv(t.shownArtist.ifBlank { "未知UP主" }, 11f, false, colorDim).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(texts)
            row.addView(tv(fmt(t.durationMs), 11f, false, colorDim).apply { setPadding(dp(6), 0, dp(6), 0) })
            row.addView(iconButton(MusicIcon.CLOSE, 15, colorFaint, 32) { MusicPlayback.removeAt(i) })
            row.setOnClickListener { if (!closed) MusicPlayback.playAt(i) }
            // 长按：从收藏夹移除（队列来自收藏夹时）
            row.setOnLongClickListener {
                if (!closed) confirmRemoveFromFolder(i)
                true
            }
            queueContainer.addView(row)
        }
        updateNextRow()
    }

    private fun fmt(ms: Long): String {
        if (ms <= 0L) return "00:00"
        val s = ms / 1000L
        return String.format(java.util.Locale.US, "%02d:%02d", s / 60L, s % 60L)
    }

    private fun hideIme() {
        runCatching {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager ?: return
            imm.hideSoftInputFromWindow(root.windowToken, 0)
        }
        runCatching { if (::searchInput.isInitialized) searchInput.clearFocus() }
    }

    // ---------------------------------------------------------------- 播放引擎回调

    override fun onStateChanged() {
        ui.post { if (!closed) refreshPlayer() }
    }

    override fun onTrackChanged() {
        ui.post {
            if (closed) return@post
            ensureLyric(false)
            refreshPlayer()
            refreshQueue()
        }
    }

    override fun onPositionChanged(positionMs: Long) {
        if (closed) return
        if (!seeking && ::seekBar.isInitialized) {
            val d = durationOf()
            seekBar.progress = if (d > 0L) ((positionMs * 1000L) / d).toInt().coerceIn(0, 1000) else 0
            posText.text = fmt(positionMs)
        }
        updateLyricPreview(positionMs)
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

/**
 * 正方形子视图：宽取父容器宽度，高按 [fraction] 上限收缩，保证封面永远是正方形（不裁成竖长条）。
 */
internal class SquareView(ctx: Context, private val fraction: Float) : android.widget.FrameLayout(ctx) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val mode = MeasureSpec.getMode(heightMeasureSpec)
        val availH = if (mode == MeasureSpec.UNSPECIFIED) w else MeasureSpec.getSize(heightMeasureSpec)
        val side = kotlin.math.min(w, (availH * fraction).toInt().coerceAtLeast(1))
        val spec = MeasureSpec.makeMeasureSpec(side, MeasureSpec.EXACTLY)
        super.onMeasure(spec, spec)
    }
}
