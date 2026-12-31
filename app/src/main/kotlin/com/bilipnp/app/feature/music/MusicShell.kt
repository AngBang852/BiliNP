package com.bilipnp.app.feature.music

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.bilipnp.app.ui.nativeui.NativeUi

/**
 * 覆盖层的「外壳」两件套（2026-12-31 第二轮重构：MusicOverlay 745 → <600 的第 1 步）。
 *
 * 顶栏（收起键 / 标题 / 右上角「更多」）与底栏五页签（播放 / 队列 / 歌单 / 搜索 / 设置）从 MusicOverlay 搬出；
 * 页签图标与文字的高亮状态也归这里，覆盖层只负责告诉它「当前第几页」。
 *
 * 与宿主只通过 [Host] 通信：
 * - [Host.alive]：覆盖层是否还在；[Host.onBack]：收起键；[Host.onMore]：右上角「更多」菜单（锚点 = 那个按钮）；
 * - [Host.onSelectTab]：点了第几个页签（覆盖层负责页的显隐与切页后的刷新）。
 */
internal class MusicShell(
    private val kit: MusicUiKit,
    private val act: android.app.Activity,
    private val host: Host,
) {
    interface Host {
        fun alive(): Boolean
        fun onBack()
        fun onMore(anchor: View)
        fun onSelectTab(index: Int)
    }

    private val colorText get() = kit.colorText
    private val colorDim get() = kit.colorDim
    private val colorFaint get() = kit.colorFaint
    private val colorAccent get() = kit.colorAccent

    private val tabIcons = arrayOfNulls<MusicIconView>(5)
    private val tabLabels = arrayOfNulls<TextView>(5)

    fun buildTopBar(): LinearLayout {
        val top = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(10), NativeUi.statusBarHeight(act) + kit.dp(4), kit.dp(10), kit.dp(2))
        }
        top.addView(kit.iconButton(MusicIcon.BACK, 24, colorText, 44) { host.onBack() })
        val titleCol = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(kit.dp(6), 0, 0, 0)
        }
        titleCol.addView(kit.tv("音乐播放器", 16f, true, colorText))
        titleCol.addView(kit.tv("收藏夹当歌单 · 搜索 B 站音乐", 10f, false, colorFaint).apply { setPadding(0, kit.dp(2), 0, 0) })
        top.addView(titleCol)
        val moreBtn = kit.iconButton(MusicIcon.MORE, 22, colorDim, 44) { }
        moreBtn.setOnClickListener { if (host.alive()) host.onMore(moreBtn) }
        top.addView(moreBtn)
        return top
    }

    fun buildTabBar(): LinearLayout {
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(kit.dp(10), kit.dp(2), kit.dp(10), kit.dp(12))
        }
        val defs = listOf(
            Triple(MusicIcon.NOTE, "播放", 0),
            Triple(MusicIcon.LIST, "队列", 1),
            Triple(MusicIcon.FOLDER, "歌单", 2),
            Triple(MusicIcon.SEARCH, "搜索", 3),
            Triple(MusicIcon.SLIDERS, "设置", 4),
        )
        for ((icon, label, idx) in defs) {
            val item = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, kit.dp(50), 1f)
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                // 无障碍 + 自动化锚点：页签整行可读（uiautomator 按 desc 精确点到本页签）
                contentDescription = "页签：" + label
                setOnClickListener { if (host.alive()) host.onSelectTab(idx) }
            }
            val iv = MusicIconView(act, icon, 22, colorDim).apply {
                layoutParams = LinearLayout.LayoutParams(kit.dp(22), kit.dp(22))
            }
            item.addView(iv)
            val labelView = kit.tv(label, 10f, false, colorDim).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, kit.dp(4), 0, 0)
            }
            item.addView(labelView)
            tabIcons[idx] = iv
            tabLabels[idx] = labelView
            bar.addView(item)
        }
        return bar
    }

    /** 高亮当前页签（其余变暗）。 */
    fun setActive(index: Int) {
        for (k in tabIcons.indices) {
            val c = if (k == index) colorAccent else colorDim
            tabIcons[k]?.setTint(c)
            tabLabels[k]?.setTextColor(c)
        }
    }
}
