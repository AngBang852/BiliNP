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
        // 退场动画：淡出 + 轻微下滑后再摘除（2026-12-19）
        val finish = Runnable {
            (root.parent as? ViewGroup)?.removeView(root)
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
        val items = arrayListOf<Pair<String, () -> Unit>>()
        items.add("刷新当前页" to {
            refreshPlayer(); refreshQueue()
            if (page == 2) loadFolders()
            if (page == 4) rebuildSettings()
            toast("已刷新")
        })
        if (hasTrack) {
            items.add("歌词来源：$lyricStatus" to { if (!closed) showLyricPicker() })
            items.add("重新匹配歌词" to {
                val t = MusicPlayback.currentTrack()
                if (t == null) {
                    toast("还没有播放的歌曲")
                } else {
                    MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                    ensureLyric(true)
                    toast("正在重新匹配歌词…")
                }
            })
            items.add("歌词提前 0.5s" to { adjustLyricOffset(-500L) })
            items.add("歌词延后 0.5s" to { adjustLyricOffset(500L) })
            items.add("歌词偏移归零" to { adjustLyricOffset(-lyricOffsetMs) })
            items.add("歌词显示：${lyricMode().label}" to {
                val next = when (lyricMode()) {
                    LyricMode.ORIGINAL -> LyricMode.TRANSLATION
                    LyricMode.TRANSLATION -> LyricMode.BILINGUAL
                    LyricMode.BILINGUAL -> LyricMode.ORIGINAL
                }
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_MODE, next.ordinal)
                lyricsView.setMode(next)
                toast("歌词显示：${next.label}")
            })
            items.add("编辑歌名 / 歌手" to { showEditMetaDialog() })
        }
        items.add("清空播放队列" to {
            MusicPlayback.clearQueue()
            toast("队列已清空")
        })
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(colorCard, 14)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val popup = android.widget.PopupWindow(list, dp(250), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            elevation = dp(8).toFloat()
        }
        for ((text, action) in items) {
            val row = tv(text, 13.5f, false, colorText).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isClickable = true
                setOnClickListener {
                    popup.dismiss()
                    if (!closed) action()
                }
            }
            list.addView(row)
        }
        runCatching { popup.showAsDropDown(anchor, -dp(200), dp(4)) }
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
            setPadding(dp(22), dp(2), dp(22), dp(2))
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
        square.isClickable = true
        square.setOnClickListener { if (!closed) showLyrics(true) }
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
            setPadding(dp(2), dp(4), dp(2), dp(2))
        }
        lyricsView = LyricsView(activity).apply {
            positionProvider = { MusicPlayback.positionMs() }
            onSeek = { ms -> MusicPlayback.seekTo(ms) }
            setMode(lyricMode())
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        pageLyrics.addView(lyricsView)

        pager = MusicPager(activity).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setPages(pageCover, pageLyrics)
            onPageChanged = { i -> showingLyrics = i == 1; updateDots() }
        }
        stage.addView(pager)

        // 页指示点（封面 / 歌词）
        dots = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12))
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
        col.addView(dots)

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
        return col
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
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(6))
        }
        col.addView(tv("我的收藏夹", 15f, true, colorText).apply { setPadding(dp(4), dp(2), 0, dp(6)) })
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        foldersContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(foldersContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(scroll)
        return col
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
        val sourceLabel = when (source) {
            "subtitle" -> "仅 B 站字幕"
            "netease" -> "仅网易云"
            "qq" -> "仅 QQ 音乐"
            else -> "自动（网易云 → QQ → B 站字幕）"
        }
        settingsContainer.addView(
            settingRow("歌词来源", sourceLabel) {
                val next = when (source) {
                    "auto" -> "netease"
                    "netease" -> "qq"
                    "qq" -> "subtitle"
                    else -> "auto"
                }
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_SOURCE, next)
                lyricFor = ""
                ensureLyric(true)
                rebuildSettings()
            },
        )

        val quality = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_QUALITY, 0) }.getOrDefault(0)
        val qLabel = when (quality) {
            192 -> "192K"
            132 -> "132K"
            64 -> "64K"
            else -> "自动（最高可用）"
        }
        settingsContainer.addView(
            settingRow("音质", qLabel) {
                val next = when (quality) {
                    0 -> 192
                    192 -> 132
                    132 -> 64
                    else -> 0
                }
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_QUALITY, next)
                rebuildSettings()
            },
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
        val defLabel = arrayOf("播放", "队列", "歌单", "搜索").getOrElse(defPage) { "播放" }
        settingsContainer.addView(
            settingRow("默认页", defLabel) {
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_PAGE, (defPage + 1) % 4)
                rebuildSettings()
            },
        )

        // 歌词显示模式（原文 / 译文 / 双语）
        settingsContainer.addView(
            settingRow("歌词显示", lyricMode().label) {
                val next = when (lyricMode()) {
                    LyricMode.ORIGINAL -> LyricMode.TRANSLATION
                    LyricMode.TRANSLATION -> LyricMode.BILINGUAL
                    LyricMode.BILINGUAL -> LyricMode.ORIGINAL
                }
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_MODE, next.ordinal)
                if (::lyricsView.isInitialized) lyricsView.setMode(next)
                rebuildSettings()
            },
        )

        // 默认收藏夹
        val defFavName = runCatching { Prefs.string(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, "") }.getOrDefault("")
        val defFavId = runCatching { Prefs.long(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, 0L) }.getOrDefault(0L)
        settingsContainer.addView(
            settingRow("默认收藏夹", defFavName.ifBlank { "未设置" }) {
                pickDefaultFolder(defFavId)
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
        settingsContainer.addView(
            tv(
                "逐字歌词支持：网易云 YRC、QQ QRC、酷狗 KRC、增强 LRC（A2）、TTML。B 站字幕只有整句时间轴。\n" +
                    "歌词换源 / 偏移 / 显示模式 / 编辑歌名歌手 都在右上角「更多」里；偏移按「视频 + 歌词文件」分别保存。",
                11f, false, colorFaint,
            ).apply { setPadding(dp(4), dp(10), dp(4), 0) },
        )
    }

    private fun sectionTitle(text: String): TextView =
        tv(text, 11f, true, colorFaint).apply { setPadding(dp(4), dp(14), 0, dp(4)) }

    private fun settingRow(title: String, value: String, onClick: () -> Unit): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(13), dp(4), dp(13))
            isClickable = true
            setOnClickListener { if (!closed) onClick() }
        }
        row.addView(tv(title, 14f, false, colorText), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(tv(value, 12.5f, false, colorDim))
        row.addView(MusicIconView(activity, MusicIcon.CHEVRON_RIGHT, 16, colorFaint).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply { leftMargin = dp(6) }
        })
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

    /** 设置页：选默认收藏夹。 */
    private fun pickDefaultFolder(currentId: Long) {
        toast("正在获取收藏夹…")
        worker.execute {
            val nav = BiliMusicApi.nav()
            val folders = if (nav != null && nav.isLogin && nav.mid > 0) BiliMusicApi.favFolders(nav.mid) else emptyList()
            ui.post {
                if (closed) return@post
                if (folders.isEmpty()) { toast("没有可用收藏夹（或未登录）"); return@post }
                val names = folders.map {
                    (if (it.id == currentId) "✓ " else "") + "${it.title}（${it.count}）"
                }.toTypedArray()
                android.app.AlertDialog.Builder(activity)
                    .setTitle("默认收藏夹")
                    .setItems(names) { _, which ->
                        val f = folders.getOrNull(which) ?: return@setItems
                        Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, f.id)
                        Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, f.title)
                        loadFolders()
                        rebuildSettings()
                        toast("默认收藏夹：${f.title}")
                    }
                    .setNegativeButton("取消", null)
                    .show()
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
                foldersContainer.removeAllViews()
                when {
                    nav == null -> foldersContainer.addView(hint("网络请求失败，点右上角刷新重试"))
                    !nav.isLogin -> foldersContainer.addView(hint("未登录 B 站，请先在宿主登录"))
                    folders.isEmpty() -> foldersContainer.addView(hint("没有可用的收藏夹"))
                    else -> {
                        // 默认收藏夹置顶并打星标（设置里可改）
                        val defId = runCatching { Prefs.long(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, 0L) }.getOrDefault(0L)
                        val sorted = folders.sortedByDescending { it.id == defId }
                        sorted.forEach { f ->
                            foldersContainer.addView(folderRow(f, def = f.id == defId))
                        }
                    }
                }
            }
        }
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
        // 长按：设为默认收藏夹 / 加入队列
        row.setOnLongClickListener {
            if (closed) return@setOnLongClickListener true
            android.app.AlertDialog.Builder(activity)
                .setTitle(f.title.ifBlank { "收藏夹" })
                .setItems(arrayOf("设为默认收藏夹", "全部加入播放队列")) { _, which ->
                    when (which) {
                        0 -> {
                            Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, f.id)
                            Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, f.title)
                            toast("默认收藏夹：${f.title}")
                            loadFolders()
                            if (page == 4) rebuildSettings()
                        }
                        1 -> enqueueFolder(f)
                    }
                }
                .setNegativeButton("取消", null)
                .show()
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
        statusText.text = "正在加载收藏夹：${f.title}…"
        switchPage(0)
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
                if (tracks.isEmpty()) {
                    statusText.text = "收藏夹为空或加载失败"
                    return@post
                }
                statusText.text = ""
                MusicPlayback.setQueue(tracks, 0, true)
            }
        }
    }

    /** 从当前收藏夹移除某一首（队列页长按触发）。 */
    private fun confirmRemoveFromFolder(i: Int) {
        val q = MusicPlayback.queueSnapshot()
        val t = q.getOrNull(i) ?: return
        if (currentFolderId <= 0L || t.aid <= 0L) {
            toast("当前队列不是从收藏夹加载的")
            return
        }
        android.app.AlertDialog.Builder(activity)
            .setTitle("从收藏夹移除")
            .setMessage("把「${t.shownTitle}」从「${currentFolderTitle.ifBlank { "收藏夹" }}」移除？")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除") { _, _ ->
                toast("正在移除…")
                worker.execute {
                    val ok = BiliMusicApi.favDel(currentFolderId, listOf(t.aid))
                    ui.post {
                        if (closed) return@post
                        if (ok) {
                            MusicPlayback.removeAt(i)
                            toast("已移除")
                        } else {
                            toast("移除失败（可能未登录或无权限）")
                        }
                    }
                }
            }
            .show()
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
                val names = folders.map { "${it.title}（${it.count}）" }.toTypedArray()
                android.app.AlertDialog.Builder(activity)
                    .setTitle("加入收藏夹")
                    .setItems(names) { _, which ->
                        val f = folders.getOrNull(which) ?: return@setItems
                        toast("正在加入「${f.title}」…")
                        worker.execute {
                            val ok = BiliMusicApi.favAdd(f.id, listOf(t.aid).filter { it > 0L })
                            ui.post {
                                if (closed) return@post
                                toast(if (ok) "已加入「${f.title}」" else "加入失败（可能未登录或该视频不允许收藏）")
                            }
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun loadThumb(container: FrameLayout, url: String) {
        if (url.isBlank()) return
        worker.execute {
            val bytes = BiliMusicApi.fetchBytes(url) ?: return@execute
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@execute
            ui.post {
                if (closed) return@post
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
        }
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
                // 歌词源给出曲名/歌手时回填队列（手动改过的不会被覆盖）
                if (doc != null && doc.songTitle.isNotBlank() && !cur.metaManual) {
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

    /** 歌词来源选择器：列出当前视频的所有候选歌词文件（含 B 站字幕）。 */
    private fun showLyricPicker() {
        val t = MusicPlayback.currentTrack()
        if (t == null) { toast("还没有播放的歌曲"); return }
        toast("正在获取歌词候选…")
        worker.execute {
            val cands = LyricRepo.candidates(activity.applicationContext, t)
            ui.post {
                if (closed || MusicPlayback.currentTrack()?.bvid != t.bvid) return@post
                if (cands.isEmpty()) { toast("没有可用的歌词候选"); return@post }
                val items = ArrayList<String>()
                items.add("自动匹配（按时长门槛 + 分数）")
                for (c in cands) {
                    val dur = fmt(c.durationMs)
                    val tag = if (c.isSubtitle) "字幕" else "分 ${c.score}"
                    items.add("${c.source} · ${c.title} — ${c.artist} · $dur · $tag${if (c.note.isNotBlank()) " · ${c.note}" else ""}")
                }
                android.app.AlertDialog.Builder(activity)
                    .setTitle("选择歌词文件")
                    .setItems(items.toTypedArray()) { _, which ->
                        if (which == 0) {
                            MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                            ensureLyric(true)
                            toast("正在重新匹配…")
                        } else {
                            val c = cands.getOrNull(which - 1) ?: return@setItems
                            applyChosenLyric(t, c)
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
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
                if (doc.songTitle.isNotBlank() && !cur.metaManual) {
                    MusicPlayback.updateTrackMeta(cur.bvid, doc.songTitle, doc.songArtist)
                }
            }
        }
    }

    /** 手动编辑当前视频显示的歌名/歌手（按视频保存；自动匹配不再覆盖）。 */
    private fun showEditMetaDialog() {
        val t = MusicPlayback.currentTrack() ?: return
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val titleEt = EditText(activity).apply {
            hint = "歌名"
            setText(t.shownTitle)
            setSingleLine()
            textSize = 14f
            setTextColor(colorText)
            setHintTextColor(colorDim)
        }
        val artistEt = EditText(activity).apply {
            hint = "歌手"
            setText(t.shownArtist)
            setSingleLine()
            textSize = 14f
            setTextColor(colorText)
            setHintTextColor(colorDim)
        }
        box.addView(titleEt)
        box.addView(artistEt)
        android.app.AlertDialog.Builder(activity)
            .setTitle("编辑歌名 / 歌手")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val nt = titleEt.text?.toString()?.trim().orEmpty()
                val na = artistEt.text?.toString()?.trim().orEmpty()
                MusicPlayback.updateTrackMeta(t.bvid, nt, na, manual = true)
                MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                ensureLyric(true)
                toast("已保存，正在按新信息匹配歌词…")
            }
            .setNeutralButton("恢复自动") { _, _ ->
                MusicPlayback.resetTrackMeta(t.bvid)
                MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                ensureLyric(true)
            }
            .setNegativeButton("取消", null)
            .show()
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
