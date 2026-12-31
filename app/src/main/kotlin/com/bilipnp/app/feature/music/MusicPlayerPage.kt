package com.bilipnp.app.feature.music

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.ui.nativeui.UiTheme

/**
 * 「播放」页（2026-12-31 MusicOverlay 状态归属重构：从 1330 行的覆盖层里拆出的最后一个页面协作者）。
 *
 * 职责：封面 / 歌词两页横向 pager、歌名·歌手·来源、进度条与时间、播放控制键、「下一首」行、
 * 歌词加载与对齐（[LyricRepo] / [LyricDoc]）、歌词预览三行、封面与背景图（[CoverCache]）。
 *
 * 与宿主 [MusicOverlay] 的边界全部用回调注入，不反向读覆盖层字段：
 * - [Host.alive]：覆盖层是否还在（关掉后不再派发 / 回填）；
 * - [Host.io] / [Host.ui]：覆盖层的单线程 worker 与主线程 Handler；
 * - [Host.toast]：提示；[Host.editMeta]：点歌名/歌手/「编辑」→ 曲目编辑弹窗；
 * - [Host.openQueue]：控制行的队列键 → 切队列页。
 */
internal class MusicPlayerPage(
    private val kit: MusicUiKit,
    private val host: Host,
) {
    interface Host {
        fun alive(): Boolean
        fun io(block: () -> Unit)
        fun ui(block: () -> Unit)
        fun toast(text: String)
        fun editMeta()
        fun openQueue()
    }

    private val act get() = kit.activityRef
    private val colorCard get() = kit.colorCard
    private val colorText get() = kit.colorText
    private val colorDim get() = kit.colorDim
    private val colorFaint get() = kit.colorFaint
    private val colorAccent get() = kit.colorAccent
    private val colorOnAccent get() = kit.colorOnAccent

    private fun dp(v: Int): Int = kit.dp(v)

    private fun tv(text: String, size: Float, bold: Boolean = false, color: Int = colorText): TextView =
        kit.tv(text, size, bold, color)

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable = kit.rounded(color, radiusDp)

    private fun pill(text: String, color: Int, bg: Int, onClick: () -> Unit): TextView =
        kit.pill(text, color, bg, onClick)

    private fun iconButton(kind: MusicIcon, sizeDp: Int, tint: Int, touchDp: Int, onClick: () -> Unit): FrameLayout =
        kit.iconButton(kind, sizeDp, tint, touchDp, onClick)

    private fun cell(v: View): FrameLayout = FrameLayout(act).apply {
        layoutParams = LinearLayout.LayoutParams(0, dp(68), 1f)
        // 保留子视图自己的固定尺寸（播放键 62dp），否则 WRAP_CONTENT 会把按钮缩成图标大小
        val lp = v.layoutParams
        val w = if (lp != null && lp.width > 0) lp.width else ViewGroup.LayoutParams.WRAP_CONTENT
        val h = if (lp != null && lp.height > 0) lp.height else ViewGroup.LayoutParams.WRAP_CONTENT
        addView(v, FrameLayout.LayoutParams(w, h, Gravity.CENTER))
    }

    private fun fmt(ms: Long): String = kit.fmt(ms)

    private fun durationOf(): Long =
        MusicPlayback.durationMs().let { if (it > 0L) it else (MusicPlayback.currentTrack()?.durationMs ?: 0L) }

    private fun lyricMode(): LyricMode {
        val i = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_LYRIC_MODE, 0) }.getOrDefault(0)
        return LyricMode.values().getOrElse(i) { LyricMode.ORIGINAL }
    }

    /** 模糊背景图（挂在覆盖层 root 的最底层，由 MusicOverlay.buildUi 添加）。 */
    val bgView: ImageView = ImageView(kit.activityRef).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        alpha = 0.42f
        visibility = View.GONE
    }

    // 播放页视图 / 状态（原 MusicOverlay 字段，整体搬入）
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
    private var lyricDoc: LyricDoc? = null
    private var lyricFor = ""
    private var lyricOffsetMs = 0L
    private var seeking = false
    private var coverTrackBvid = ""

    fun build(): View {
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            // 2026-12-28：顶部留出 dots 的高度（dots 固定覆盖在 pager 顶部）。
            setPadding(dp(22), dp(18), dp(22), dp(2))
        }

        stage = FrameLayout(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // 第一页：正方形封面 + 三行歌词预览（封面占满预览之外的空间，始终是正方形）
        val pageCover = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(2), dp(6), dp(2), dp(2))
        }

        val coverSlot = FrameLayout(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val square = SquareView(act, 1f)
        square.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        )
        coverBox = square
        coverView = ImageView(act).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(colorCard, 18)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, UiTheme.dp(act, 18f))
                }
            }
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        square.addView(coverView)
        coverNote = MusicIconView(act, MusicIcon.NOTE, 72, colorFaint).apply {
            layoutParams = FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER)
        }
        square.addView(coverNote)
        // 2026-12-28：点封面不再跳转歌词页（封面不可点）；封面下面的歌词预览（previewBox）仍点击进歌词页。
        square.isClickable = false
        coverSlot.addView(square)
        pageCover.addView(coverSlot)

        previewBox = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
            isClickable = true
            setOnClickListener { if (host.alive()) showLyrics(true) }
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
        val pageLyrics = FrameLayout(act).apply {
            // 2026-12-28：顶部留出 dots 的高度。
            setPadding(dp(2), dp(18), dp(2), dp(2))
        }
        lyricsView = LyricsView(act).apply {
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
        dots = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        dotViews[0] = View(act)
        dotViews[1] = View(act)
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
            setOnClickListener { if (host.alive()) host.editMeta() }
        }
        col.addView(titleView)
        artistView = tv("从「歌单」选一个收藏夹，或去「搜索」找歌", 12.5f, false, colorDim).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), dp(4), dp(2), 0)
            setOnClickListener { if (host.alive()) host.editMeta() }
        }
        col.addView(artistView)
        sourceView = tv("", 10.5f, false, colorFaint).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sourceRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(3), dp(2), 0)
        }
        sourceRow.addView(sourceView)
        sourceRow.addView(pill("编辑", colorDim, colorCard) { if (host.alive()) host.editMeta() }.apply {
            setPadding(dp(10), dp(4), dp(10), dp(4))
            textSize = 10.5f
        })
        col.addView(sourceRow)

        seekBar = SeekBar(act).apply {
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

        val timeRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        posText = tv("00:00", 11f, false, colorDim)
        durText = tv("00:00", 11f, false, colorDim)
        timeRow.addView(posText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        timeRow.addView(durText)
        col.addView(timeRow)

        val controls = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        }
        val modeBox = iconButton(MusicIcon.REPEAT, 22, colorDim, 44) { MusicPlayback.cycleMode() }
            .apply { contentDescription = "播放模式" }
        modeIcon = modeBox.getChildAt(0) as MusicIconView
        val prevBox = iconButton(MusicIcon.PREV, 28, colorText, 50) { MusicPlayback.prev() }
            .apply { contentDescription = "上一首" }
        val playBtn = FrameLayout(act).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(colorAccent)
            }
            layoutParams = ViewGroup.LayoutParams(dp(62), dp(62))
            isClickable = true
            contentDescription = "播放暂停"
            setOnClickListener { if (host.alive()) MusicPlayback.toggle() }
        }
        playIcon = MusicIconView(act, MusicIcon.PLAY, 26, colorOnAccent).apply {
            layoutParams = FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)
        }
        playBtn.addView(playIcon)
        val nextBox = iconButton(MusicIcon.NEXT, 28, colorText, 50) { MusicPlayback.next() }
            .apply { contentDescription = "下一首" }
        val queueBox = iconButton(MusicIcon.LIST, 22, colorDim, 44) { host.openQueue() }
            .apply { contentDescription = "打开队列" }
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
        pager = MusicPager(act).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setPages(col, pageLyrics)
            onPageChanged = { i -> showingLyrics = i == 1; updateDots() }
        }
        // 2026-12-28：整页 pager + 固定在顶部居中的切换圆点（两页都显示，滑动过半即换高亮）。
        val page = FrameLayout(act)
        page.addView(pager, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        page.addView(dots, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12), Gravity.TOP))
        updateDots() // 打开时先画一次指示点（旧 buildUi 里在 switchPage 之后调的那次）
        return page
    }

    /** 封面 ↔ 歌词（左右滑动；代码里也能直接切）。 */
    fun showLyrics(show: Boolean) {
        if (!host.alive() || !::pager.isInitialized) return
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

    /** 按 B 站字幕自动对齐歌词偏移（字幕时间轴对这条视频天然是准的）。 */
    fun alignLyricBySubtitle() {
        val t = MusicPlayback.currentTrack() ?: return
        val doc = lyricDoc
        if (doc == null || doc.lines.isEmpty()) { host.toast("还没有歌词可对齐"); return }
        host.toast("正在用 B 站字幕对齐…")
        host.io {
            val delta = LyricRepo.alignWithSubtitle(act.applicationContext, t, doc)
            host.ui {
                if (!host.alive()) return@ui
                if (MusicPlayback.currentTrack()?.bvid != t.bvid) return@ui
                if (delta == null) {
                    host.toast("这个视频没有可用字幕，无法自动对齐")
                } else {
                    adjustLyricOffset(delta - lyricOffsetMs)
                    host.toast(String.format(java.util.Locale.US, "已按字幕对齐：%+.1fs", delta / 1000.0))
                }
            }
        }
    }

    // ---------------------------------------------------------------- 歌词

    fun ensureLyric(force: Boolean) {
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
        host.io {
            val doc = LyricRepo.load(act.applicationContext, t, force)
            host.ui {
                if (!host.alive()) return@ui
                val cur = MusicPlayback.currentTrack() ?: return@ui
                if (cur.bvid != t.bvid) return@ui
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
            MusicStore.lyricOffset(act.applicationContext, bvid, doc.key)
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

    fun adjustLyricOffset(delta: Long) {
        val doc = lyricDoc
        lyricOffsetMs = (lyricOffsetMs + delta).coerceIn(-30_000L, 30_000L)
        val bvid = MusicPlayback.currentTrack()?.bvid
        if (doc != null && !bvid.isNullOrBlank()) {
            // 偏移按「视频 + 歌词文件」分别保存
            MusicStore.saveLyricOffset(act.applicationContext, bvid, doc.key, lyricOffsetMs)
            lyricsView.setLyric(doc, lyricOffsetMs)
            updateLyricSourceText()
        }
        updateLyricPreview(MusicPlayback.positionMs())
    }


    /**
     * 歌词偏移二级下拉（2026-12-19 改造）：
     * - 步进式：点一次加/减一次，可连续点（菜单保持打开）；
     * - 「复原」清零；顶部显示当前偏移值；
     * - 「按 B 站字幕自动对齐」只在这里，一级菜单不再重复。
     */

    fun applyChosenLyric(t: MusicTrack, c: LyricCandidate) {
        host.toast("正在加载：${c.source}")
        host.io {
            val doc = LyricRepo.load(act.applicationContext, t, force = true, chosen = c)
            host.ui {
                if (!host.alive()) return@ui
                val cur = MusicPlayback.currentTrack() ?: return@ui
                if (cur.bvid != t.bvid) return@ui
                if (doc == null) { host.toast("这份歌词加载失败"); return@ui }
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

    fun refresh() {
        if (!host.alive() || !::titleView.isInitialized) return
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

    fun updateNextRow() {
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
            val iv = MusicIconView(act, want, 26, colorOnAccent).apply {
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
            val iv = MusicIconView(act, want, 22, colorDim).apply {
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
        host.io {
            val bytes = BiliMusicApi.fetchBytes(t.cover) ?: return@io
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@io
            CoverCache.put(t.cover, bmp)
            val blurred = runCatching {
                val small = Bitmap.createScaledBitmap(bmp, 16, 16, true)
                Bitmap.createScaledBitmap(small, 96, 96, true)
            }.getOrNull()
            blurred?.let { CoverCache.putBlur(t.cover, it) }
            host.ui {
                if (!host.alive() || MusicPlayback.currentTrack()?.bvid != t.bvid) return@ui
                coverView.setImageBitmap(bmp)
                coverNote.visibility = View.GONE
                if (blurred != null) {
                    bgView.setImageBitmap(blurred)
                    bgView.visibility = View.VISIBLE
                }
            }
        }
    }

    // ---------------------------------------------------------------- 覆盖层回调入口

    /** 清掉歌词缓存并重载前的复位（设置页「清空歌词缓存」）。 */
    fun clearLyricCache() {
        lyricFor = ""
        lyricDoc = null
        lyricOffsetMs = 0L
        if (::lyricsView.isInitialized) lyricsView.setLyric(null, 0L)
        updateLyricSourceText()
    }

    /** 强制重载当前曲目的歌词（换源 / 重新匹配 / 手动选源后）。 */
    fun reloadLyric() {
        lyricFor = ""
        ensureLyric(true)
    }

    /** 歌词显示模式（设置页 / 曲目「更多」改完同步到歌词视图）。 */
    fun setLyricMode(mode: LyricMode) {
        if (::lyricsView.isInitialized) lyricsView.setMode(mode)
    }

    /** 播放引擎回调：换曲（重载歌词 + 刷新整页）。 */
    fun onTrackChanged() {
        ensureLyric(false)
        refresh()
    }

    /** 播放引擎回调：进度（拖动中不抢进度条；顺带刷新封面下的三行歌词预览）。 */
    fun onPosition(positionMs: Long) {
        if (!host.alive()) return
        if (!seeking && ::seekBar.isInitialized) {
            val d = durationOf()
            seekBar.progress = if (d > 0L) ((positionMs * 1000L) / d).toInt().coerceIn(0, 1000) else 0
            posText.text = fmt(positionMs)
        }
        updateLyricPreview(positionMs)
    }

    /** 歌词偏移当前值（曲目「更多」→ 歌词偏移二级菜单显示 / 调整用）。 */
    val currentOffsetMs: Long get() = lyricOffsetMs
}
