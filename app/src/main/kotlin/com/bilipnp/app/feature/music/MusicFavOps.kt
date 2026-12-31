package com.bilipnp.app.feature.music

import android.view.View
import android.widget.FrameLayout
import com.bilipnp.app.core.config.Prefs

/**
 * 收藏夹杂活（2026-12-31 第二轮重构：从 MusicOverlay 搬出的三件收藏夹相关操作）。
 *
 * - [pickDefaultFolder]：设置页「默认收藏夹」下拉（拉收藏夹列表 → MusicMenu）；
 * - [enqueueFolder]：歌单页「整夹加入队列」（不打断当前播放，防连点）；
 * - [addToFav]：搜索结果长按 →「加入收藏夹」（MusicDialog 列表 → favAdd）。
 *
 * 全部走宿主回调（[Host]）：不反向读覆盖层字段；`io`/`ui` 仍是覆盖层那套单线程 worker + 主线程 Handler。
 */
internal class MusicFavOps(
    private val kit: MusicUiKit,
    private val host: Host,
) {
    interface Host {
        fun alive(): Boolean
        fun io(block: () -> Unit)
        fun ui(block: () -> Unit)
        fun toast(text: String)
        fun rootView(): FrameLayout

        /** 默认收藏夹变了 → 歌单页重新拉列表。 */
        fun onFoldersReload()

        /** 默认收藏夹变了 → 设置页重建（把当前默认那行刷新）。 */
        fun onSettingsReload()

        /** 整夹入队成功 → 收藏夹详情页把「当前收藏夹」标记上。 */
        fun onFolderMarked(f: FavFolder)
    }

    /** 「整夹加入队列」进行中（避免连点重复拉取）。 */
    private var enqueueing = false

    /** 设置页：选默认收藏夹（下拉菜单，2026-12-19）。 */
    fun pickDefaultFolder(currentId: Long, anchor: View) {
        host.toast("正在获取收藏夹…")
        host.io {
            val nav = BiliMusicApi.nav()
            val folders = if (nav != null && nav.isLogin && nav.mid > 0) BiliMusicApi.favFolders(nav.mid) else emptyList()
            host.ui {
                if (!host.alive()) return@ui
                if (folders.isEmpty()) { host.toast("没有可用收藏夹（或未登录）"); return@ui }
                val items = folders.map { f ->
                    MusicMenu.Entry(
                        f.title.ifBlank { "未命名收藏夹" },
                        value = "${f.count} 首" + if (f.id == currentId) " · 当前默认" else "",
                        checked = f.id == currentId,
                        onClick = {
                            Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, f.id)
                            Prefs.putLocal(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_NAME, f.title)
                            host.onFoldersReload()
                            host.onSettingsReload()
                            host.toast("默认收藏夹：${f.title}")
                        },
                    )
                }
                MusicMenu.show(kit.activityRef, anchor, items, "默认收藏夹")
            }
        }
    }

    /** 只把整夹加入队列（不打断当前播放）。 */
    fun enqueueFolder(f: FavFolder) {
        if (enqueueing) return
        enqueueing = true
        host.toast("正在加载「${f.title}」…")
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
                enqueueing = false
                if (!host.alive()) return@ui
                if (tracks.isEmpty()) { host.toast("收藏夹为空或加载失败"); return@ui }
                MusicPlayback.addMany(tracks)
                host.onFolderMarked(f)
                host.toast("已加入队列 ${tracks.size} 首")
            }
        }
    }

    /** 把某个视频加入收藏夹（长按搜索结果触发）。 */
    fun addToFav(t: MusicTrack) {
        host.toast("正在获取收藏夹…")
        host.io {
            val nav = BiliMusicApi.nav()
            val folders = if (nav != null && nav.isLogin && nav.mid > 0) BiliMusicApi.favFolders(nav.mid) else emptyList()
            host.ui {
                if (!host.alive()) return@ui
                if (folders.isEmpty()) { host.toast("没有可用收藏夹（或未登录）"); return@ui }
                val items = folders.map { f ->
                    MusicDialog.Item(
                        label = f.title.ifBlank { "未命名收藏夹" },
                        sub = "${f.count} 首",
                        onClick = {
                            host.toast("正在加入「${f.title}」…")
                            host.io {
                                val aid = if (t.aid > 0L) t.aid else (BiliMusicApi.view(t.bvid)?.aid ?: 0L)
                                val (ok, msg) = BiliMusicApi.favAdd(f.id, listOf(aid))
                                host.ui {
                                    if (!host.alive()) return@ui
                                    host.toast(if (ok) "已加入「${f.title}」" else "加入失败：$msg")
                                }
                            }
                        },
                    )
                }
                MusicDialog.list(host.rootView(), kit.activityRef, "加入收藏夹", items)
            }
        }
    }
}
