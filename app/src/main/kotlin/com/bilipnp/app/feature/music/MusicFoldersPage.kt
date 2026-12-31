package com.bilipnp.app.feature.music

import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.ui.nativeui.NativeUi
import com.bilipnp.app.ui.nativeui.UiTheme

/**
 * 「歌单」页的**收藏夹列表半边**（2026-12-31 MusicOverlay 状态归属重构）。
 *
 * 负责：列表容器与「我的收藏夹 / 显示管理」头、`loadFolders()` 的三种空态（网络失败 / 未登录 / 无收藏夹）、
 * 隐藏项过滤与默认收藏夹置顶渲染、`folderRow` 行（点进详情、长按「设为默认 / 全部入队 / 隐藏」）、
 * 显示管理对话框、列表/详情两个子页的可见性切换。
 *
 * 未搬的部分（留在宿主）：收藏夹**详情页**（逐首播放/删减）、`pickDefaultFolder`（设置页用）。
 * 宿主只需提供 [Host] 里那组回调，不再把 `foldersContainer / foldersListPage / allFolders` 私有字段借给页面。
 */
internal class MusicFoldersPage(
    private val kit: MusicUiKit,
    private val host: Host,
) {

    interface Host {
        fun alive(): Boolean

        /** 后台线程。 */
        fun io(block: () -> Unit)

        /** 主线程。 */
        fun ui(block: () -> Unit)

        fun toast(text: String)

        /** 当前收藏夹快照（宿主与设置页共享）。 */
        fun folders(): List<FavFolder>

        /** 拉取结果写回宿主。 */
        fun setFolders(list: List<FavFolder>)

        /** 点进某个收藏夹（宿主切到详情页并加载条目）。 */
        fun onPickFolder(f: FavFolder)

        /** 整夹加入播放队列。 */
        fun onEnqueueFolder(f: FavFolder)

        /** 设为默认收藏夹（宿主写 Prefs、刷新列表、必要时重建设置页）。 */
        fun onSetDefault(f: FavFolder)

        /** 覆盖层根容器（显示管理对话框要挂在这里）。 */
        fun rootView(): FrameLayout
    }

    private var container: LinearLayout? = null
    private var listPage: View? = null
    private var loading = false
    private var pendingVisibilityDialog = false

    /** 列表子页（宿主 buildFoldersPage 里塞进 foldersHost）。 */
    fun buildList(): View {
        val activity = kit.activityRef
        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(16), kit.dp(4), kit.dp(16), kit.dp(6))
        }
        val head = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(4), kit.dp(2), 0, kit.dp(6))
        }
        head.addView(
            kit.tv("我的收藏夹", 15f, true, kit.colorText),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        head.addView(kit.pill("显示管理", kit.colorAccent, kit.colorCard) { showVisibilityDialog() })
        page.addView(head)
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        container = list
        scroll.addView(
            list,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        page.addView(scroll)
        listPage = page
        return page
    }

    /** 列表当前是否有内容（宿主用它判断「切到歌单页要不要触发加载」）。 */
    fun isEmpty(): Boolean = (container?.childCount ?: 0) == 0

    /** 列表与详情两个子页的可见性。 */
    fun showList(visible: Boolean) {
        listPage?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** 重新拉收藏夹（点了「刷新」或切到本页时）。 */
    fun loadFolders() {
        val box = container ?: return
        if (loading) return
        loading = true
        box.removeAllViews()
        box.addView(kit.tv("加载中…", 13f, false, kit.colorDim).apply { setPadding(kit.dp(8), kit.dp(12), 0, 0) })
        host.io {
            val nav = BiliMusicApi.nav()
            val folders = if (nav != null && nav.isLogin && nav.mid > 0L) BiliMusicApi.favFolders(nav.mid) else emptyList()
            host.ui {
                loading = false
                if (!host.alive()) return@ui
                host.setFolders(folders)
                box.removeAllViews()
                when {
                    nav == null -> {
                        pendingVisibilityDialog = false
                        box.addView(kit.hint("网络请求失败，点右上角刷新重试"))
                    }
                    !nav.isLogin -> {
                        pendingVisibilityDialog = false
                        box.addView(kit.hint("未登录 B 站，请先在宿主登录"))
                    }
                    folders.isEmpty() -> {
                        pendingVisibilityDialog = false
                        box.addView(kit.hint("没有可用的收藏夹"))
                    }
                    else -> {
                        render()
                        if (pendingVisibilityDialog) {
                            pendingVisibilityDialog = false
                            showVisibilityDialog()
                        }
                    }
                }
            }
        }
    }

    /** 只重绘列表：隐藏项不显示，默认收藏夹置顶。 */
    fun render() {
        val box = container ?: return
        if (!host.alive()) return
        box.removeAllViews()
        val hidden = hiddenFavIds()
        val defId = runCatching { Prefs.long(Prefs.K_ROAM_MUSIC_DEFAULT_FAV_ID, 0L) }.getOrDefault(0L)
        val visible = visibleFolders(host.folders(), hidden, defId)
        if (visible.isEmpty()) {
            box.addView(kit.hint("收藏夹已全部隐藏，点右上角「显示管理」恢复"))
            return
        }
        visible.forEach { f -> box.addView(folderRow(f, def = f.id == defId)) }
    }

    private fun hiddenFavIds(): Set<String> =
        runCatching { Prefs.tokenSet(Prefs.K_ROAM_MUSIC_HIDDEN_FAV_IDS) }.getOrDefault(emptySet())

    private fun saveHiddenFavIds(ids: Set<String>) {
        runCatching { Prefs.putTokenSet(Prefs.K_ROAM_MUSIC_HIDDEN_FAV_IDS, ids) }
    }

    /** 收藏夹显示管理：勾选=显示，取消勾选=隐藏；改动即时落盘并刷新列表。 */
    private fun showVisibilityDialog() {
        if (host.folders().isEmpty()) {
            pendingVisibilityDialog = true
            loadFolders()
            return
        }
        if (listPage == null) return
        val activity = kit.activityRef
        val hidden = hiddenFavIds().toMutableSet()
        MusicDialog.show(
            host.rootView(),
            activity,
            "收藏夹显示管理",
            body = { ctx, content ->
                content.addView(
                    NativeUi.text(ctx, "勾选要在歌单页显示的收藏夹，取消勾选即隐藏", 12f, NativeUi.Tone.MUTED)
                        .apply { setPadding(0, 0, 0, kit.dp(8)) },
                )
                for (f in host.folders()) {
                    val cb = CheckBox(ctx).apply {
                        text = "${f.title.ifBlank { "未命名收藏夹" }}（${f.count} 首）"
                        textSize = 13.5f
                        setTextColor(kit.colorText)
                        buttonTintList = android.content.res.ColorStateList.valueOf(kit.colorAccent)
                        isChecked = f.id.toString() !in hidden
                        setPadding(0, kit.dp(4), 0, kit.dp(4))
                        setOnCheckedChangeListener { _, checked ->
                            val id = f.id.toString()
                            if (checked) hidden.remove(id) else hidden.add(id)
                            saveHiddenFavIds(hidden)
                            render()
                        }
                    }
                    content.addView(cb, LinearLayout.LayoutParams(-1, -2))
                }
            },
            positive = "全部显示",
            onPositive = {
                saveHiddenFavIds(emptySet())
                render()
                host.toast("已显示全部收藏夹")
            },
            negative = "完成",
        )
    }

    private fun folderRow(f: FavFolder, def: Boolean = false): View {
        val activity = kit.activityRef
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = if (def) kit.rounded(UiTheme.withAlpha(kit.colorAccent, 30), 14) else kit.rounded(kit.colorCard, 14)
            setPadding(kit.dp(12), kit.dp(11), kit.dp(12), kit.dp(11))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = kit.dp(7)
            }
        }
        val iconBg = FrameLayout(activity).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(UiTheme.withAlpha(kit.colorAccent, 36))
            }
            layoutParams = LinearLayout.LayoutParams(kit.dp(36), kit.dp(36))
        }
        iconBg.addView(
            MusicIconView(activity, MusicIcon.FOLDER, 19, kit.colorAccent).apply {
                layoutParams = FrameLayout.LayoutParams(kit.dp(19), kit.dp(19), Gravity.CENTER)
            },
        )
        row.addView(iconBg)
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(kit.dp(12), 0, kit.dp(8), 0)
        }
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(kit.tv(f.title.ifBlank { "未命名收藏夹" }, 14.5f, false, kit.colorText).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (def) {
            titleRow.addView(kit.tv("默认", 10f, true, kit.colorAccent).apply {
                setPadding(kit.dp(6), kit.dp(1), kit.dp(6), kit.dp(1))
                background = kit.rounded(UiTheme.withAlpha(kit.colorAccent, 40), 8)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = kit.dp(8) }
            })
        }
        texts.addView(titleRow)
        texts.addView(kit.tv("${f.count} 首 · 长按设为默认", 11f, false, kit.colorDim).apply {
            setPadding(0, kit.dp(3), 0, 0)
        })
        row.addView(texts)
        row.addView(MusicIconView(activity, MusicIcon.CHEVRON_RIGHT, 17, kit.colorFaint))
        row.setOnClickListener { if (host.alive()) host.onPickFolder(f) }
        // 长按：设为默认收藏夹 / 加入队列（走 overlay 内的 MusicMenu，避开系统 Dialog 的触摸问题）
        row.setOnLongClickListener {
            if (!host.alive()) return@setOnLongClickListener true
            MusicMenu.show(
                activity,
                row,
                listOf(
                    MusicMenu.Entry("设为默认收藏夹") { host.onSetDefault(f) },
                    MusicMenu.Entry("全部加入播放队列") { host.onEnqueueFolder(f) },
                    MusicMenu.Entry("隐藏此收藏夹") {
                        val hidden = hiddenFavIds().toMutableSet()
                        hidden.add(f.id.toString())
                        saveHiddenFavIds(hidden)
                        render()
                        host.toast("已隐藏「${f.title.ifBlank { "收藏夹" }}」")
                    },
                ),
                f.title.ifBlank { "收藏夹" },
            )
            true
        }
        return row
    }
}
