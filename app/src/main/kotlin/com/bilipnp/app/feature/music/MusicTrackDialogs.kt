package com.bilipnp.app.feature.music

import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.ui.nativeui.NativeUi

/**
 * 播放页用到的两个**曲目级对话框**（2026-12-31 MusicOverlay 状态归属重构）：
 *
 * - 「编辑歌名 / 歌手」：源标题/简介展示、`MetaInfer` 一键推断、保存（`manual=true`）/ 恢复自动；
 *   简介为空时后台补拉并**原地刷新弹窗**（不重建）。
 * - 「歌词来源」：列出 `LyricRepo.candidates` 候选，可切回自动匹配，也可指定某个候选。
 *
 * 与宿主的边界：[Host] 的 `rootView / io / ui / toast / alive` + 三个回调
 * （歌词重建、指定候选、返回上级菜单）。
 */
internal class MusicTrackDialogs(
    private val kit: MusicUiKit,
    private val host: Host,
) {

    interface Host {
        fun alive(): Boolean

        fun io(block: () -> Unit)

        fun ui(block: () -> Unit)

        fun toast(text: String)

        /** 覆盖层根容器（弹窗挂这里）。 */
        fun rootView(): FrameLayout

        /** 清掉当前歌词并强制重新匹配（保存 / 恢复自动 / 切候选后都要）。 */
        fun onLyricReload()

        /** 用指定候选重建歌词。 */
        fun onChosenLyric(track: MusicTrack, candidate: LyricCandidate)

        /** 从「歌词来源」返回时回到「更多」菜单。 */
        fun onBackToMore(anchor: View)

        /** 「刷新当前页」：播放页 + 队列页 +（歌单/设置按当前页）都刷一遍。 */
        fun onRefreshAll()

        /** 清掉选中歌词并强制重新匹配。 */
        fun onReloadLyricMatch()

        /** 当前歌词偏移（毫秒）。 */
        fun lyricOffsetMs(): Long

        /** 调整歌词偏移（毫秒，正=提前）。 */
        fun onAdjustLyricOffset(deltaMs: Long)

        /** 歌词显示模式。 */
        fun lyricMode(): LyricMode

        fun onLyricModeChanged(mode: LyricMode)

        /** 打开「歌词来源」二级菜单。 */
        fun onPickLyricSource(anchor: View)

        /** 按 B 站字幕自动对齐偏移。 */
        fun onAlignBySubtitle()
    }

    /** 编辑歌名 / 歌手。 */
    fun showEditMeta() {
        val activity = kit.activityRef
        val t = MusicPlayback.currentTrack() ?: return
        val srcTitle = t.title.ifBlank { t.displayTitle }
        var srcDesc = t.desc
        val titleEt = MusicDialog.input(activity, "显示的歌名", t.shownTitle)
        val artistEt = MusicDialog.input(activity, "显示的歌手", t.shownArtist)
        var descView: TextView? = null
        var hintView: TextView? = null

        val dialogView = MusicDialog.show(
            host.rootView(),
            activity,
            "编辑歌名 / 歌手",
            body = { ctx, content ->
                // 源信息
                content.addView(
                    NativeUi.text(ctx, "源标题", 11.5f, NativeUi.Tone.MUTED)
                        .apply { setPadding(0, 0, 0, kit.dp(3)) },
                )
                content.addView(
                    NativeUi.text(ctx, srcTitle, 13f, NativeUi.Tone.MAIN)
                        .apply { setPadding(0, 0, 0, kit.dp(8)) },
                )
                content.addView(
                    NativeUi.text(ctx, "简介", 11.5f, NativeUi.Tone.MUTED)
                        .apply { setPadding(0, 0, 0, kit.dp(3)) },
                )
                val desc = NativeUi.text(
                    ctx,
                    srcDesc.ifBlank { "（没有简介）" }.take(300),
                    12.5f, NativeUi.Tone.MUTED,
                ).apply { setPadding(0, 0, 0, kit.dp(10)) }
                descView = desc
                content.addView(desc)
                // 自动识别预览（2026-12-28）：先让用户看到从标题/简介里识别出了什么
                val hint = NativeUi.text(
                    ctx, inferHint(srcTitle, srcDesc, t.artist), 11.5f, NativeUi.Tone.MUTED,
                ).apply { setPadding(0, 0, 0, kit.dp(8)) }
                hintView = hint
                content.addView(hint)
                // 快速推断
                val chips = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 0, 0, kit.dp(12))
                }
                val byTitle = MusicDialog.chip(ctx, "用标题推断") {
                    val r = MetaInfer.infer(srcTitle, "", t.artist)
                    titleEt.setText(r.title)
                    if (r.artist.isNotBlank()) artistEt.setText(r.artist)
                    host.toast("已填入：${r.title}" + if (r.artist.isNotBlank()) " / ${r.artist}" else "")
                }
                val byDesc = MusicDialog.chip(ctx, "用简介推断") {
                    val r = MetaInfer.infer(srcTitle, srcDesc, t.artist)
                    titleEt.setText(r.title)
                    if (r.artist.isNotBlank()) artistEt.setText(r.artist)
                    host.toast("已填入：${r.title}" + if (r.artist.isNotBlank()) " / ${r.artist}" else "")
                }
                chips.addView(byTitle, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = kit.dp(8) })
                chips.addView(byDesc, LinearLayout.LayoutParams(-2, -2))
                content.addView(chips)
                // 输入框（每次弹窗都是新实例，只挂载一次）
                content.addView(titleEt, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = kit.dp(8) })
                content.addView(artistEt, LinearLayout.LayoutParams(-1, -2))
            },
            positive = "保存",
            onPositive = {
                val nt = titleEt.text?.toString()?.trim().orEmpty()
                val na = artistEt.text?.toString()?.trim().orEmpty()
                MusicPlayback.updateTrackMeta(t.bvid, nt, na, manual = true)
                MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                host.onLyricReload()
                host.toast("已保存，正在按新信息匹配歌词…")
            },
            neutral = "恢复自动",
            onNeutral = {
                MusicPlayback.resetTrackMeta(t.bvid)
                MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                host.onLyricReload()
                host.toast("已恢复自动识别")
            },
        )
        // 简介为空时后台补拉：只在同一个弹窗仍显示时原地刷新简介，不重建弹窗
        if (srcDesc.isBlank()) {
            host.io {
                val d = BiliMusicApi.view(t.bvid)?.desc.orEmpty()
                if (d.isNotBlank()) {
                    MusicPlayback.updateTrackDesc(t.bvid, d)
                    host.ui {
                        if (!host.alive()) return@ui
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

    /** 歌词来源候选菜单。 */
    fun showLyricSource(anchor: View) {
        val activity = kit.activityRef
        val t = MusicPlayback.currentTrack()
        if (t == null) {
            host.toast("还没有播放的歌曲")
            return
        }
        host.toast("正在获取歌词候选…")
        host.io {
            val cands = LyricRepo.candidates(activity.applicationContext, t)
            val selectedKey = MusicStore.selectedLyric(activity.applicationContext, t.bvid)
            host.ui {
                if (!host.alive() || MusicPlayback.currentTrack()?.bvid != t.bvid) return@ui
                if (cands.isEmpty()) {
                    host.toast("没有可用的歌词候选")
                    return@ui
                }
                val list = ArrayList<MusicMenu.Entry>()
                list.add(
                    MusicMenu.Entry(
                        "自动匹配",
                        value = "按时长门槛 + 分数选最优，匹配不上用 B 站字幕",
                        checked = selectedKey.isBlank(),
                        onClick = {
                            MusicStore.saveSelectedLyric(activity.applicationContext, t.bvid, "")
                            host.onLyricReload()
                            host.toast("正在重新匹配…")
                        },
                    ),
                )
                for (c in cands) {
                    val dur = kit.fmt(c.durationMs)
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
                            onClick = { host.onChosenLyric(t, c) },
                        ),
                    )
                }
                MusicMenu.showSub(activity, anchor, "歌词来源", list, onBack = { host.onBackToMore(anchor) })
            }
        }
    }

    fun showMoreMenu(anchor: View) {
        val hasTrack = MusicPlayback.currentTrack() != null
        val items = arrayListOf<MusicMenu.Entry>()
        items.add(
            MusicMenu.Entry("刷新当前页") {
                host.onRefreshAll()
                
                
                host.toast("已刷新")
            },
        )
        if (hasTrack) {
            // 恢复下拉菜单形态（2026-12-19）：来源/偏移都进二级下拉，不弹窗
            items.add(MusicMenu.Entry("歌词来源", onClick = { host.onPickLyricSource(anchor) }))
            items.add(
                MusicMenu.Entry("重新匹配歌词") {
                    val t = MusicPlayback.currentTrack()
                    if (t == null) {
                        host.toast("还没有播放的歌曲")
                    } else {
                        host.onReloadLyricMatch()
                        host.toast("正在重新匹配歌词…")
                    }
                },
            )
            items.add(
                MusicMenu.Entry(
                    "歌词偏移",
                    value = if (host.lyricOffsetMs() == 0L) "当前 0.0s" else String.format(java.util.Locale.US, "当前 %+.1fs", host.lyricOffsetMs() / 1000.0),
                    onClick = { showOffsetMenu(anchor) },
                ),
            )

            items.add(
                MusicMenu.Entry("歌词显示：${host.lyricMode().label}") {
                    val next = when (host.lyricMode()) {
                        LyricMode.ORIGINAL -> LyricMode.TRANSLATION
                        LyricMode.TRANSLATION -> LyricMode.BILINGUAL
                        LyricMode.BILINGUAL -> LyricMode.ORIGINAL
                    }
                    Prefs.putLocal(Prefs.K_ROAM_MUSIC_LYRIC_MODE, next.ordinal)
                    host.onLyricModeChanged(next)
                    host.toast("歌词显示：${next.label}")
                },
            )
            items.add(MusicMenu.Entry("编辑歌名 / 歌手") { showEditMeta() })
        }
        items.add(
            MusicMenu.Entry("清空播放队列") {
                MusicPlayback.clearQueue()
                host.toast("队列已清空")
            },
        )
        MusicMenu.show(kit.activityRef, anchor, items)
    }

    fun showOffsetMenu(anchor: View) {
        fun step(delta: Long): () -> Unit = {
            host.onAdjustLyricOffset(delta)
            showOffsetMenu(anchor)   // 重新弹出同层菜单：连续点不打断
        }
        val items = arrayListOf<MusicMenu.Entry>()
        items.add(MusicMenu.Entry("提前 0.5s（+0.5s）", value = "歌词比现在早 0.5 秒", onClick = step(500L)))
        items.add(MusicMenu.Entry("延后 0.5s（−0.5s）", value = "歌词比现在晚 0.5 秒", onClick = step(-500L)))
        items.add(MusicMenu.Entry("提前 0.1s（+0.1s）", value = "微调", onClick = step(100L)))
        items.add(MusicMenu.Entry("延后 0.1s（−0.1s）", value = "微调", onClick = step(-100L)))
        items.add(
            MusicMenu.Entry("复原（0.0s）") {
                host.onAdjustLyricOffset(-host.lyricOffsetMs())
                showOffsetMenu(anchor)
            },
        )
        items.add(
            MusicMenu.Entry("按 B 站字幕自动对齐", value = "以这条视频的字幕时间轴为准") {
                host.onAlignBySubtitle()
            },
        )
        val cur = if (host.lyricOffsetMs() == 0L) "当前 0.0s（未偏移）"
        else String.format(java.util.Locale.US, "当前 %+.1fs（%s）", host.lyricOffsetMs() / 1000.0, if (host.lyricOffsetMs() > 0) "提前" else "延后")
        MusicMenu.showSub(
            kit.activityRef, anchor, "歌词偏移", items,
            onBack = { showMoreMenu(anchor) },
            subtitle = cur,
        )
    }

    /** 编辑弹窗里的「自动识别」预览文字。 */
    fun inferHint(title: String, desc: String, up: String): String {
        val r = MetaInfer.infer(title, desc, up)
        val tail = if (r.artist.isNotBlank()) " / ${r.artist}" else ""
        return (if (r.confident) "自动识别：" else "识别建议：") + r.title + tail
    }
}
