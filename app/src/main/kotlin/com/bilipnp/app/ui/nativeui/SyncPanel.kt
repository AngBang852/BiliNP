package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.feature.entry.menu.MenuKit
import com.bilipnp.app.feature.roam.DCardLibraryStore
import com.bilipnp.app.feature.roam.SkinLibraryStore
import com.bilipnp.app.feature.roam.sync.SyncBudget
import com.bilipnp.app.feature.roam.sync.SyncEngine
import com.bilipnp.app.feature.roam.sync.SyncMode
import com.bilipnp.app.feature.roam.sync.kindLabel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「拉取数据」的**确认/恢复弹窗**（2026-12-05）。
 *
 * 进度详细面板已经改成 [SyncStatusBar] 的展开态（点击状态条或任务开始自动展开），
 * 这里只保留：
 * 1. [confirmAndStart]：二次确认 + 模式选择 + 预算；
 * 2. [maybePromptRestore]：断点恢复。
 */
internal object SyncPanel {

    private val restorePrompted = java.util.Collections.synchronizedSet(HashSet<String>())

    // ---- 二次确认 -----------------------------------------------------------

    fun confirmAndStart(ctx: Context, kind: String) {
        if (SyncEngine.hasTask()) {
            SyncStatusBar.expandAttached()
            return
        }
        val act = HostActivity.resolve(ctx)
        if (act == null) {
            MenuKit.toast(ctx, "当前界面不可用，重进设置页再试")
            return
        }
        val skin = kind == "skin"
        val titleText = if (skin) "拉取装扮索引数据" else "拉取收藏集索引数据"
        val intro = if (skin) {
            "将联网扫描官方目录，并逐条核验详情（去空壳）。\n当前本地 " +
                SkinLibraryStore.count(act) + " 套。"
        } else {
            "将联网扫描收藏集目录，并逐个核验卡面（去空壳）。\n当前目录 " +
                DCardLibraryStore.count(act) + " 个。"
        }

        val dlg = SyncDialog(act)
        val col = dlg.content
        col.addView(text(act, titleText, 17f, bold = true))
        col.addView(text(act, intro).apply { setPadding(0, dp(act, 8), 0, 0) })

        val group = RadioGroup(act).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(act, 8), 0, 0)
        }
        val rbIncremental = RadioButton(act).apply {
            id = View.generateViewId()
            text = "仅增量（推荐）"
            isChecked = true
            setTextColor(UiTheme.text(act))
            buttonTintList = ColorStateList.valueOf(UiTheme.primary(act))
        }
        val rbFull = RadioButton(act).apply {
            id = View.generateViewId()
            text = "全量核验"
            setTextColor(UiTheme.text(act))
            buttonTintList = ColorStateList.valueOf(UiTheme.primary(act))
        }
        group.addView(rbIncremental)
        group.addView(rbFull)
        col.addView(group)

        val budgetView = text(act, "").apply { setPadding(0, dp(act, 6), 0, 0) }
        col.addView(budgetView)
        col.addView(
            text(
                act,
                "请求过快会触发官方限速（412）：任务会自动降速，连续触发会暂停 90 秒后自动继续。\n可随时暂停、停止或收起面板，进度会保存。",
            ).apply {
                setTextColor(UiTheme.textDim(act))
                setPadding(0, dp(act, 8), 0, 0)
            },
        )

        fun mode(): SyncMode = if (rbFull.isChecked) SyncMode.FULL else SyncMode.INCREMENTAL
        fun renderBudget() {
            val b = budgetOf(kind, mode())
            budgetView.text = "预计 " + b.requests + " 次请求 · 约 " + b.minutes + " 分钟 · 约 " + b.mb + "MB" +
                (if (b.note.isBlank()) "" else "\n" + b.note)
            budgetView.setTextColor(UiTheme.textDim(act))
        }
        group.setOnCheckedChangeListener { _, _ -> renderBudget() }
        renderBudget()

        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(act, 14), 0, 0)
        }
        row.addView(
            pill(act, "取消", primary = false) { dlg.dismiss() },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(act, 8) },
        )
        row.addView(
            pill(act, "开始拉取", primary = true) {
                val m = mode()
                dlg.dismiss()
                if (!SyncEngine.start(act, kind, m)) {
                    MenuKit.toast(ctx, "已有任务在跑，先看进度")
                }
                // 状态条自动展开成详细面板
                SyncStatusBar.expandAttached()
            },
        )
        col.addView(row)
        dlg.show()
    }

    private fun budgetOf(kind: String, mode: SyncMode): SyncBudget {
        val full = mode == SyncMode.FULL
        return if (kind == "skin") {
            if (full) SyncBudget(4300, 28, 150, "全量会逐条打详情；可后台运行")
            else SyncBudget(700, 8, 30, "只核验新增 / 过期 / 上次失败")
        } else {
            if (full) SyncBudget(3000, 25, 40, "全部重新核验卡面；首次全量会逐个拉，之后 24h 内跳过")
            else SyncBudget(200, 4, 8, "只核验新增 / 24 小时内未核验的收藏集；要全部重拉请选全量")
        }
    }

    // ---- 进度入口 -----------------------------------------------------------

    /** 有状态条就展开；没有（理论上不会）给提示。 */
    fun showPanel(ctx: Context) {
        if (SyncStatusBar.expandAttached()) return
        MenuKit.toast(ctx, "请从菜单底部的进度条查看")
    }

    // ---- 断点恢复提示 -------------------------------------------------------

    fun maybePromptRestore(ctx: Context, kind: String) {
        if (!restorePrompted.add(kind)) return
        val info = SyncEngine.restore(ctx, kind) ?: return
        val act = HostActivity.resolve(ctx) ?: return
        val at = if (info.updatedAt > 0) {
            SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(info.updatedAt))
        } else {
            "上次"
        }
        val dlg = SyncDialog(act)
        val col = dlg.content
        col.addView(text(act, "上次拉取没完成", 17f, bold = true))
        col.addView(
            text(
                act,
                "「" + kindLabel(kind) + "」中断在 " + info.phase.label + "，已完成 " + info.done + "/" + info.total +
                    "（" + at + "）。\n继续会从断点接着跑，不会重复请求已完成的条目。",
            ).apply { setPadding(0, dp(act, 8), 0, 0) },
        )
        val row = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(act, 14), 0, 0)
        }
        row.addView(
            pill(act, "放弃", primary = false) {
                dlg.dismiss()
                SyncEngine.discardRestore(ctx, kind)
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(act, 8) },
        )
        row.addView(
            pill(act, "继续", primary = true) {
                dlg.dismiss()
                SyncEngine.start(ctx, kind, info.mode)
                SyncStatusBar.expandAttached()
            },
        )
        col.addView(row)
        dlg.show()
    }

    // ---- 小工具 -------------------------------------------------------------

    private fun text(ctx: Context, label: String, size: Float = 13f, bold: Boolean = false): TextView =
        NativeUi.text(ctx, label, size, NativeUi.Tone.MAIN, bold)

    private fun pill(ctx: Context, label: String, primary: Boolean, run: () -> Unit): TextView {
        val bg = if (primary) {
            UiTheme.pill(ctx, UiTheme.primary(ctx), 0)
        } else {
            UiTheme.pill(ctx, UiTheme.container(ctx), 0)
        }
        val fg = if (primary) {
            if (UiTheme.isDark(ctx)) Color.BLACK else Color.WHITE
        } else {
            UiTheme.text(ctx)
        }
        return NativeUi.text(ctx, label, 13f, NativeUi.Tone.MAIN, bold = primary).apply {
            setPadding(dp(ctx, 14), dp(ctx, 9), dp(ctx, 14), dp(ctx, 9))
            background = bg
            setTextColor(fg)
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { run() }
        }
    }

    private fun dp(ctx: Context, v: Int): Int = NativeUi.px(ctx, v)
}
