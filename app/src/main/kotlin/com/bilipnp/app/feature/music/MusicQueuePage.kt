package com.bilipnp.app.feature.music

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import com.bilipnp.app.ui.nativeui.UiTheme

/**
 * 「队列」页（2026-12-31 MusicOverlay 状态归属重构：从 2254 行的覆盖层里拆出的第一个页面协作者）。
 *
 * 职责：构建队列页容器、按 [MusicPlayback] 的队列快照重绘行、处理「清空 / 点播 / 删除 / 长按」。
 * 队列状态本身在 [MusicQueue]（`MusicPlayback` 持有），本类**不缓存任何队列数据**，每次 [refresh] 现取。
 *
 * 与宿主的边界只有三处，全部用回调注入，避免反向依赖覆盖层字段：
 * - [alive]：覆盖层是否还在（关掉后不再派发点击）；
 * - [onAfterRefresh]：重绘尾巴（覆盖层用它刷新「下一首」文案）；
 * - [onLongPressItem]：长按某行（覆盖层用它弹「从收藏夹移除」确认框）。
 */
internal class MusicQueuePage(
    private val kit: MusicUiKit,
    private val alive: () -> Boolean = { true },
) {

    /** 重绘完成后的收尾（覆盖层刷新「下一首」行）。 */
    var onAfterRefresh: (() -> Unit)? = null

    /** 长按某行（按下标）。 */
    var onLongPressItem: ((Int) -> Unit)? = null

    private var container: LinearLayout? = null
    private var header: android.widget.TextView? = null

    /** 构建页面（返回可直接塞进页容器的 View）。 */
    fun build(): View {
        val col = LinearLayout(kit.activityRef).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(4), kit.dp(16), kit.dp(6))
        }
        val head = LinearLayout(kit.activityRef).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(4), kit.dp(2), kit.dp(4), kit.dp(6))
        }
        header = kit.tv("播放队列", 15f, true, kit.colorText).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(header)
        head.addView(kit.pill("清空", kit.colorDim, kit.colorCard) { MusicPlayback.clearQueue() })
        col.addView(head)
        val scroll = ScrollView(kit.activityRef).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(kit.activityRef).apply { orientation = LinearLayout.VERTICAL }
        container = list
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(scroll)
        return col
    }

    /** 按当前队列重绘。 */
    fun refresh() {
        val box = container ?: return
        if (!alive()) return
        box.removeAllViews()
        val list = MusicPlayback.queueSnapshot()
        val cur = MusicPlayback.currentIndex()
        header?.text = "播放队列（${list.size}）"
        if (list.isEmpty()) {
            box.addView(kit.hint("队列是空的：去「歌单」选一个收藏夹，或去「搜索」找歌"))
            onAfterRefresh?.invoke()
            return
        }
        for (i in list.indices) {
            val t = list[i]
            val active = i == cur
            val row = LinearLayout(kit.activityRef).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(kit.dp(6), kit.dp(8), kit.dp(6), kit.dp(8))
                if (active) background = kit.rounded(UiTheme.withAlpha(kit.colorAccent, 28), 12)
            }
            row.addView(
                kit.tv(if (active) "▶" else "${i + 1}", 12f, active, if (active) kit.colorAccent else kit.colorFaint)
                    .apply {
                        gravity = Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(kit.dp(26), ViewGroup.LayoutParams.WRAP_CONTENT)
                    },
            )
            val texts = LinearLayout(kit.activityRef).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(kit.dp(6), 0, kit.dp(6), 0)
            }
            texts.addView(
                kit.tv(t.shownTitle, 14f, active, if (active) kit.colorAccent else kit.colorText).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            texts.addView(
                kit.tv(t.shownArtist.ifBlank { "未知UP主" }, 11f, false, kit.colorDim).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, kit.dp(2), 0, 0)
                },
            )
            row.addView(texts)
            row.addView(kit.tv(kit.fmt(t.durationMs), 11f, false, kit.colorDim).apply {
                setPadding(kit.dp(6), 0, kit.dp(6), 0)
            })
            row.addView(kit.iconButton(MusicIcon.CLOSE, 15, kit.colorFaint, 32) { MusicPlayback.removeAt(i) })
            row.setOnClickListener { if (alive()) MusicPlayback.playAt(i) }
            row.setOnLongClickListener {
                if (alive()) onLongPressItem?.invoke(i)
                true
            }
            box.addView(row)
        }
        onAfterRefresh?.invoke()
    }
}
