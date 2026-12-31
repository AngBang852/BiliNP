package com.bilipnp.app.feature.music

import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 「搜索」页（2026-12-31 MusicOverlay 状态归属重构：第二个页面协作者）。
 *
 * 职责：搜索框 + 「仅音乐区」+ 状态行 + 结果列表、搜索请求的调度、结果行的「＋/✓」状态、
 * 点行播放整列结果。**队列与搜索结果都不缓存**（结果列表 [last] 只在页内用于「点标题后整列播放」）。
 *
 * 与宿主的边界全部走 [Host]（9 个方法）：IO/UI 调度、toast、收键盘、封面加载、加入收藏夹、切页。
 */
internal class MusicSearchPage(
    private val kit: MusicUiKit,
    private val host: Host,
) {

    interface Host {
        /** 覆盖层是否还活着。 */
        fun alive(): Boolean

        /** 后台线程（宿主只有一个串行 worker）。 */
        fun io(block: () -> Unit)

        /** 主线程。 */
        fun ui(block: () -> Unit)

        fun toast(text: String)

        fun hideIme()

        /** 加载封面缩略图（宿主带缓存与等待队列）。 */
        fun loadThumb(container: FrameLayout, url: String)

        /** 长按结果行：加入收藏夹（宿主弹对话框）。 */
        fun onAddToFav(track: MusicTrack)

        /** 点标题：把整列结果设为队列并从第 i 首起播（宿主负责切到播放页）。 */
        fun onPlayResults(list: List<MusicTrack>, index: Int)

        /** 已加入队列的 bvid 集合（宿主持有，跨页共享）。 */
        fun addedBvids(): MutableSet<String>
    }

    private var input: EditText? = null
    private var musicOnly: CheckBox? = null
    private var status: TextView? = null
    private var results: LinearLayout? = null
    private var searching = false
    private var last: List<MusicTrack> = emptyList()

    /** 失焦收键盘用（宿主 hideIme 调）。 */
    fun clearFocus() {
        runCatching { input?.clearFocus() }
    }

    fun build(): View {
        val activity = kit.activityRef
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(4), kit.dp(16), kit.dp(6))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = kit.rounded(kit.colorCard, 24)
            setPadding(kit.dp(14), kit.dp(2), kit.dp(6), kit.dp(2))
        }
        box.addView(MusicIconView(activity, MusicIcon.SEARCH, 18, kit.colorDim))
        val edit = EditText(activity).apply {
            hint = "搜索 B 站音乐"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            textSize = 14f
            setTextColor(kit.colorText)
            setHintTextColor(kit.colorDim)
            background = null
            setPadding(kit.dp(8), kit.dp(8), kit.dp(8), kit.dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, event ->
                val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_SEARCH || enter) {
                    host.hideIme(); doSearch(); true
                } else {
                    false
                }
            }
        }
        input = edit
        box.addView(edit)
        box.addView(kit.tv("搜索", 13f, true, kit.colorAccent).apply {
            setPadding(kit.dp(10), kit.dp(8), kit.dp(10), kit.dp(8))
            setOnClickListener { host.hideIme(); doSearch() }
        })
        col.addView(box)
        val cb = CheckBox(activity).apply {
            text = "仅音乐区"
            textSize = 12f
            setTextColor(kit.colorDim)
            buttonTintList = android.content.res.ColorStateList.valueOf(kit.colorAccent)
        }
        musicOnly = cb
        col.addView(cb)
        val st = kit.tv("输入关键词搜索 B 站视频，点标题播放，点＋加入队列", 12f, false, kit.colorDim).apply {
            setPadding(kit.dp(4), 0, 0, kit.dp(4))
        }
        status = st
        col.addView(st)
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        results = list
        scroll.addView(
            list,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        col.addView(scroll)
        return col
    }

    /** 执行一次搜索（关键词取自输入框）。 */
    fun doSearch() {
        val kw = input?.text?.toString()?.trim().orEmpty()
        if (kw.isEmpty() || searching) return
        searching = true
        status?.text = "搜索中…"
        results?.removeAllViews()
        val onlyMusic = musicOnly?.isChecked ?: false
        host.io {
            val list = BiliMusicApi.search(kw, 1, onlyMusic)
            host.ui {
                searching = false
                if (!host.alive()) return@ui
                last = list
                results?.removeAllViews()
                if (list.isEmpty()) {
                    status?.text = "没有结果（或网络失败）"
                    return@ui
                }
                status?.text = "共 ${list.size} 条（点标题播放，点＋加入队列）"
                list.forEachIndexed { i, t -> results?.addView(searchRow(t, i)) }
                host.hideIme()
            }
        }
    }

    private fun searchRow(t: MusicTrack, i: Int): View {
        val activity = kit.activityRef
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(4), kit.dp(7), kit.dp(4), kit.dp(7))
            // 无障碍 + 自动化：整行给一个可读描述（uiautomator 靠 content-desc 精确点到这一行）
            contentDescription = "搜索结果行：" + t.shownTitle
        }
        val thumb = FrameLayout(activity).apply {
            background = kit.rounded(kit.colorCard, 10)
            layoutParams = LinearLayout.LayoutParams(kit.dp(44), kit.dp(44))
        }
        row.addView(thumb)
        host.loadThumb(thumb, t.cover)
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(kit.dp(10), 0, kit.dp(6), 0)
        }
        texts.addView(kit.tv(t.shownTitle, 14f, false, kit.colorText).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(
            kit.tv((t.artist.ifBlank { "未知UP主" }) + " · " + kit.fmt(t.durationMs), 11f, false, kit.colorDim).apply {
                setPadding(0, kit.dp(3), 0, 0)
            },
        )
        row.addView(texts)
        // 「＋」有明确反馈：加入后变成 ✓（并禁用重复添加）；长按整行可加入收藏夹
        val addBox = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(kit.dp(40), kit.dp(40))
            isClickable = true
        }
        renderAddState(addBox, t)
        addBox.setOnClickListener {
            if (host.addedBvids().contains(t.bvid) || MusicPlayback.queueSnapshot().any { it.bvid == t.bvid }) {
                host.toast("已在播放队列里")
            } else {
                MusicPlayback.addToQueue(t)
                host.addedBvids().add(t.bvid)
                renderAddState(addBox, t)
                host.toast("已加入队列")
            }
        }
        row.addView(addBox)
        row.setOnClickListener {
            if (last.isEmpty()) return@setOnClickListener
            host.hideIme()
            host.onPlayResults(last, i)
        }
        row.setOnLongClickListener {
            if (host.alive()) host.onAddToFav(t)
            true
        }
        return row
    }

    /** ＋ / ✓ 两种状态（已加入队列=✓）。 */
    private fun renderAddState(box: FrameLayout, t: MusicTrack) {
        box.removeAllViews()
        val added = host.addedBvids().contains(t.bvid) || MusicPlayback.queueSnapshot().any { it.bvid == t.bvid }
        if (added) {
            box.addView(
                kit.tv("✓", 15f, true, kit.colorAccent).apply {
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(kit.dp(40), kit.dp(40))
                },
            )
        } else {
            box.addView(
                MusicIconView(kit.activityRef, MusicIcon.PLUS, 20, kit.colorDim).apply {
                    layoutParams = FrameLayout.LayoutParams(kit.dp(20), kit.dp(20), Gravity.CENTER)
                },
            )
        }
    }
}
