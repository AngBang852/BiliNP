package com.bilipnp.app.feature.music

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.bilipnp.app.core.config.Prefs

/**
 * 「设置」页（2026-12-31 MusicOverlay 状态归属重构：第三个页面协作者）。
 *
 * 职责：歌词来源 / 音质 / 原标题 / 开屏歌词 / 默认页 / 歌词显示模式 / 默认收藏夹 / 清歌词缓存 / 清队列。
 * 选项全部落 [Prefs]，与播放器/歌词的联动通过 [Host] 回调交给宿主（本页不持有播放状态）。
 */
internal class MusicSettingsPage(
    private val kit: MusicUiKit,
    private val host: Host,
) {

    interface Host {
        fun alive(): Boolean

        /** 后台线程（清歌词缓存用）。 */
        fun io(block: () -> Unit)

        fun toast(text: String)

        /** 「显示视频原标题」开关变化 → 宿主刷新播放页文案。 */
        fun onShowTitleChanged()

        /** 当前歌词显示模式。 */
        fun lyricMode(): LyricMode

        /** 歌词显示模式切换（宿主同步给歌词视图）。 */
        fun onLyricModeChanged(mode: LyricMode)

        /** 歌词来源切换（宿主清掉 lyricFor 并重取）。 */
        fun onLyricSourceChanged()

        /** 清空歌词缓存（宿主清内存态并刷新来源文案）。 */
        fun onClearLyricCache()

        /** 选默认收藏夹（宿主弹下拉）。 */
        fun onPickDefaultFolder(currentId: Long, anchor: View)
    }

    private var container: LinearLayout? = null

    fun build(): View {
        val scroll = ScrollView(kit.activityRef).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val col = LinearLayout(kit.activityRef).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(4), kit.dp(16), kit.dp(12))
        }
        container = col
        scroll.addView(
            col,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        rebuild()
        return scroll
    }

    /** 重建整页（选项右侧文案要跟着变，所以选中后整页重绘）。 */
    fun rebuild() {
        val box = container ?: return
        if (!host.alive()) return
        box.removeAllViews()

        box.addView(kit.sectionTitle("歌词与显示"))
        val source = runCatching { Prefs.string(Prefs.K_ROAM_MUSIC_LYRIC_SOURCE, "auto") }.getOrDefault("auto")
        val sourceValues = listOf("auto", "netease", "qq", "subtitle")
        box.addView(
            kit.optionRow(
                "歌词来源",
                listOf("自动", "仅网易云", "仅 QQ 音乐", "仅 B 站字幕"),
                sourceValues.indexOf(source).coerceAtLeast(0),
                onAfterSelect = { rebuild() },
            ) { i ->
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_SOURCE, sourceValues[i])
                host.onLyricSourceChanged()
            },
        )

        val quality = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_QUALITY, 0) }.getOrDefault(0)
        val qualityValues = listOf(0, 192, 132, 64)
        box.addView(
            kit.optionRow(
                "音质",
                listOf("自动", "192K", "132K", "64K"),
                qualityValues.indexOf(quality).coerceAtLeast(0),
                onAfterSelect = { rebuild() },
            ) { i -> Prefs.putLocal(Prefs.K_ROAM_MUSIC_QUALITY, qualityValues[i]) },
        )

        box.addView(
            kit.switchRow(
                "显示视频原标题",
                runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_SHOW_TITLE, true) }.getOrDefault(true),
            ) { on ->
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_SHOW_TITLE, on)
                host.onShowTitleChanged()
            },
        )
        box.addView(
            kit.switchRow(
                "打开时显示歌词",
                runCatching { Prefs.bool(Prefs.K_ROAM_MUSIC_START_LYRICS, false) }.getOrDefault(false),
            ) { on ->
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_START_LYRICS, on)
            },
        )

        val defPage = runCatching { Prefs.int(Prefs.K_ROAM_MUSIC_DEFAULT_PAGE, 0) }.getOrDefault(0)
        box.addView(
            kit.optionRow(
                "默认页",
                listOf("播放", "队列", "歌单", "搜索"),
                defPage.coerceIn(0, 3),
                onAfterSelect = { rebuild() },
            ) { i -> Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_PAGE, i) },
        )

        // 歌词显示模式（原文 / 译文 / 双语）
        box.addView(
            kit.optionRow(
                "歌词显示",
                LyricMode.values().map { it.label },
                host.lyricMode().ordinal,
                onAfterSelect = { rebuild() },
            ) { i ->
                val m = LyricMode.values()[i]
                Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_MODE, m.ordinal)
                host.onLyricModeChanged(m)
            },
        )

        // 默认收藏夹
        val defFavName = runCatching { Prefs.string(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, "") }.getOrDefault("")
        val defFavId = runCatching { Prefs.long(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, 0L) }.getOrDefault(0L)
        box.addView(
            kit.settingRow("默认收藏夹", defFavName.ifBlank { "未设置" }) { anchor ->
                host.onPickDefaultFolder(defFavId, anchor)
            },
        )

        box.addView(kit.sectionTitle("缓存与数据"))
        box.addView(
            kit.actionRow("清空歌词缓存") {
                host.io { LyricRepo.clearCache(kit.activityRef.applicationContext) }
                host.onClearLyricCache()
                host.toast("歌词缓存已清空")
            },
        )
        box.addView(
            kit.actionRow("清空播放队列") {
                MusicPlayback.clearQueue()
                host.toast("队列已清空")
            },
        )
    }
}
