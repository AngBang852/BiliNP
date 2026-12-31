package com.bilipnp.app.feature.music

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 「歌单」页的**收藏夹详情半边**（2026-12-31 MusicOverlay 状态归属重构）。
 *
 * 负责：详情页骨架（返回 / 标题 / 「播放全部」）、`openFolder()` 的翻页拉取（最多 20 页）、
 * 逐首列表渲染（封面 / 标题 / UP 主·时长 / 删除按钮）、点行整夹起播、
 * 真删 B 站收藏夹条目（`favDel`）与「删一行不重渲染整页」的局部更新、
 * 以及队列页长按触发的「从收藏夹移除」。
 *
 * 与宿主的边界：`io/ui/toast/loadThumb/rootView`、起播回调 [Host.onPlayList]、列表↔详情切换
 * [Host.onShowDetail] / [Host.onShowList]。
 */
internal class MusicFolderDetailPage(
    private val kit: MusicUiKit,
    private val host: Host,
) {

    interface Host {
        fun alive(): Boolean

        fun io(block: () -> Unit)

        fun ui(block: () -> Unit)

        fun toast(text: String)

        /** 加载封面缩略图（宿主带缓存）。 */
        fun loadThumb(container: FrameLayout, url: String)

        /** 覆盖层根容器（确认对话框挂这里）。 */
        fun rootView(): FrameLayout

        /** 把这批条目设为队列并从 index 起播（宿主负责切到播放页）。 */
        fun onPlayList(list: List<MusicTrack>, index: Int)

        /** 切到详情子页（宿主隐藏收藏夹列表）。 */
        fun onShowDetail()

        /** 切回收藏夹列表。 */
        fun onShowList()
    }

    private val items = ArrayList<MusicTrack>()
    private var page: View? = null
    private var title: TextView? = null
    private var container: LinearLayout? = null
    private var folderId = 0L
    private var folderTitle = ""
    private var loading = false

    /** 构建详情子页（宿主 buildFoldersPage 里塞进 foldersHost）。 */
    fun build(): View {
        val activity = kit.activityRef
        val detailPage = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(4), kit.dp(16), kit.dp(6))
            visibility = View.GONE
        }
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(2), kit.dp(2), kit.dp(2), kit.dp(6))
        }
        head.addView(kit.iconButton(MusicIcon.BACK, 20, kit.colorText, 40) { host.onShowList() })
        title = kit.tv("收藏夹", 15f, true, kit.colorText).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(kit.dp(6), 0, kit.dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(title)
        head.addView(kit.pill("播放全部", kit.colorAccent, kit.colorCard) { if (host.alive()) playFrom(0) })
        detailPage.addView(head)
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        container = list
        scroll.addView(
            list,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        detailPage.addView(scroll)
        page = detailPage
        return detailPage
    }

    /** 打开某个收藏夹（翻页拉取，最多 20 页）。 */
    fun open(f: FavFolder) {
        if (loading) return
        loading = true
        folderId = f.id
        folderTitle = f.title
        page?.visibility = View.VISIBLE
        title?.text = f.title
        host.onShowDetail()
        val box = container ?: return
        box.removeAllViews()
        box.addView(kit.hint("加载中…").apply { setPadding(kit.dp(8), kit.dp(12), 0, 0) })
        host.io {
            val tracks = ArrayList<MusicTrack>()
            var p = 1
            var more = true
            while (more && p <= 20) {
                val (list, hasMore) = BiliMusicApi.favResources(f.id, p)
                tracks.addAll(list)
                more = hasMore && list.isNotEmpty()
                p++
            }
            host.ui {
                loading = false
                if (!host.alive() || folderId != f.id) return@ui
                items.clear()
                items.addAll(tracks)
                render()
            }
        }
    }

    /**
     * 只把「当前收藏夹」标成 f（不拉取、不切页）。
     *
     * 场景：歌单页长按「全部加入播放队列」——旧实现也会顺带把 currentFolderId/Title 指向该夹，
     * 之后队列页长按「从收藏夹移除」才知道删哪个夹。
     */
    fun markCurrent(f: FavFolder) {
        folderId = f.id
        folderTitle = f.title
    }

    /** 收起详情页（宿主切回列表时调用，保持与旧实现一致的可见性状态）。 */
    fun hide() {
        page?.visibility = View.GONE
    }

    /** 收藏夹详情：逐首可播 / 可删，删的是 B 站收藏夹里的这一条。 */
    fun render() {
        val box = container ?: return
        box.removeAllViews()
        title?.text = "${folderTitle.ifBlank { "收藏夹" }}（${items.size}）"
        if (items.isEmpty()) {
            box.addView(kit.hint("收藏夹为空或加载失败"))
            return
        }
        items.forEachIndexed { i, t -> box.addView(itemRow(t, i)) }
    }

    private fun itemRow(t: MusicTrack, i: Int): View {
        val activity = kit.activityRef
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(4), kit.dp(7), kit.dp(4), kit.dp(7))
        }
        val thumb = FrameLayout(activity).apply {
            background = kit.rounded(kit.colorCard, 8)
            layoutParams = LinearLayout.LayoutParams(kit.dp(42), kit.dp(42))
        }
        row.addView(thumb)
        host.loadThumb(thumb, t.cover)
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(kit.dp(10), 0, kit.dp(6), 0)
        }
        texts.addView(kit.tv(t.shownTitle, 14f, false, kit.colorText).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(
            kit.tv(
                "${t.shownArtist.ifBlank { "未知UP主" }} · ${kit.fmt(t.durationMs)}", 11f, false, kit.colorDim,
            ).apply { setPadding(0, kit.dp(3), 0, 0) },
        )
        row.addView(texts)
        row.addView(kit.iconButton(MusicIcon.CLOSE, 15, kit.colorFaint, 34) { removeItem(i) })
        row.setOnClickListener {
            if (host.alive()) host.onPlayList(ArrayList(items), i)
        }
        return row
    }

    private fun playFrom(index: Int) {
        if (items.isEmpty()) {
            host.toast("收藏夹为空")
            return
        }
        host.onPlayList(ArrayList(items), index.coerceIn(0, items.size - 1))
    }

    /** 从当前收藏夹删掉第 i 条（真删 B 站收藏夹内容）。 */
    private fun removeItem(i: Int) {
        val t = items.getOrNull(i) ?: return
        val fid = folderId
        val fname = folderTitle.ifBlank { "收藏夹" }
        if (fid <= 0L) {
            host.toast("当前不在收藏夹里")
            return
        }
        MusicDialog.show(
            host.rootView(),
            kit.activityRef,
            "从收藏夹移除",
            body = { ctx, content ->
                content.addView(
                    com.bilipnp.app.ui.nativeui.NativeUi.text(
                        ctx, "把「${t.shownTitle}」从「$fname」移除？",
                        14f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                    ),
                )
            },
            positive = "移除",
            onPositive = {
                host.toast("正在移除…")
                host.io {
                    // aid 缺失就先查一次 view（收藏夹列表一般已带，兜底防 0）
                    val aid = if (t.aid > 0L) t.aid else (BiliMusicApi.view(t.bvid)?.aid ?: 0L)
                    val (ok, msg) = BiliMusicApi.favDel(fid, listOf(aid))
                    host.ui {
                        if (!host.alive()) return@ui
                        if (ok) {
                            if (folderId == fid) applyRemoval(t.bvid)
                            host.toast("已移除")
                        } else {
                            host.toast("移除失败：$msg")
                        }
                    }
                }
            },
        )
    }

    /** 从当前收藏夹移除某一首（队列页长按触发）。 */
    fun confirmRemoveFromFolder(i: Int) {
        val q = MusicPlayback.queueSnapshot()
        val t = q.getOrNull(i) ?: return
        val fid = folderId
        val fname = folderTitle.ifBlank { "收藏夹" }
        if (fid <= 0L || t.aid <= 0L) {
            host.toast("当前队列不是从收藏夹加载的")
            return
        }
        MusicDialog.show(
            host.rootView(),
            kit.activityRef,
            "从收藏夹移除",
            body = { ctx, content ->
                content.addView(
                    com.bilipnp.app.ui.nativeui.NativeUi.text(
                        ctx,
                        "把「${t.shownTitle}」从「$fname」移除？",
                        14f, com.bilipnp.app.ui.nativeui.NativeUi.Tone.MUTED,
                    ),
                )
            },
            positive = "移除",
            onPositive = {
                host.toast("正在移除…")
                host.io {
                    val aid = if (t.aid > 0L) t.aid else (BiliMusicApi.view(t.bvid)?.aid ?: 0L)
                    val (ok, msg) = BiliMusicApi.favDel(fid, listOf(aid))
                    host.ui {
                        if (!host.alive()) return@ui
                        if (ok) {
                            MusicPlayback.removeByBvid(t.bvid)
                            host.toast("已移除")
                        } else {
                            host.toast("移除失败：$msg")
                        }
                    }
                }
            },
        )
    }

    /** 详情里删掉一行；只动当前文件夹的视图，避免整页重渲染。 */
    private fun applyRemoval(bvid: String) {
        val idx = items.indexOfFirst { it.bvid == bvid }
        if (idx < 0) return
        items.removeAt(idx)
        title?.text = "${folderTitle.ifBlank { "收藏夹" }}（${items.size}）"
        val box = container ?: return
        if (items.isEmpty()) {
            box.removeAllViews()
            box.addView(kit.hint("收藏夹为空或加载失败"))
        } else {
            box.removeViewAt(idx)
        }
    }
}
