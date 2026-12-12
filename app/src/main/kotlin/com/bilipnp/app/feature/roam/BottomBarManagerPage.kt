package com.bilipnp.app.feature.roam

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs

/**
 * 底栏项目管理（2026-12-12 用户定稿形态，**整页**）。
 *
 * ```
 * ⠿ 首页            [替换] [删除]
 * ⠿ 关注            [替换] [删除]
 * ...
 *        ＋ 添加项目
 *         恢复默认底栏
 * ── 已隐藏（宿主原有项才列）──
 *   发布            [恢复]
 * ```
 *
 * 交互细节（2026-12-12 第二轮按用户反馈改）：
 * - **拖动**：长按 ⠿ 250ms 抬起（阴影 + 放大），行**跟手平移**，相邻行实时让位；
 *   松手按落点写回顺序。原来只在跨过半个行高时硬换位、且不跟手，观感是「跳」。
 * - **删除**：宿主原有项 → 进隐藏列表（可在底部恢复）；
 *   用户新加的项 → 直接从「添加」列表移除（不留恢复项，因为原本就没有）。
 * - **替换**：「我的」等受保护项禁用；替换只改 name/uri，图标保留原槽位。
 */
internal object BottomBarManagerPage {

    fun build(ctx: Context): View {
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val hidden = BottomBarPolicy.parseHidden(BottomBarFeature.hiddenRaw()).toMutableSet()
        val order = BottomBarPolicy.parseOrder(Prefs.string(Prefs.K_ROAM_BOTTOM_ORDER))
        // 列表 = 宿主原有底栏项（9.21 只支持这几项，见 docs/2026-12-12_底栏项目管理.md）。
        val rows = BottomBarFeature.candidates(ctx)
            .distinctBy { it.id }
            .filterNot { BottomBarPolicy.isHidden(it, hidden) }
            .sortedBy { order.indexOf(it.id).let { i -> if (i >= 0) i else Int.MAX_VALUE } }
            .toMutableList()

        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val page = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }
        page.addView(column, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        fun persist() {
            Prefs.putLocal(
                Prefs.K_ROAM_BOTTOM_ORDER,
                BottomBarPolicy.encodeOrder(rows.map { it.id }),
            )
        }

        lateinit var rebuild: () -> Unit

        fun moveAndPersist(from: Int, to: Int) {
            if (from == to || from !in rows.indices || to !in rows.indices) return
            val item = rows.removeAt(from)
            rows.add(to, item)
            persist()
            rebuild()
            Toast.makeText(ctx, "顺序已保存（重启 B 站生效）", Toast.LENGTH_SHORT).show()
        }

        rebuild = {
            column.removeAllViews()
            if (rows.isEmpty()) {
                column.addView(
                    TextView(ctx).apply {
                        text = BottomBarPolicy.MSG_NO_CAPTURE
                        textSize = 14f
                        setTextColor(0xFF9A9AA0.toInt())
                        setPadding(dp(8), dp(16), dp(8), dp(16))
                    },
                    LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }
            val gap = dp(8)
            rows.toList().forEach { entry ->
                column.addView(
                    rowView(ctx, ::dp, entry, rows, ::persist, rebuild, hidden, ::moveAndPersist),
                    LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = gap
                    },
                )
            }
            // 已隐藏：只列**宿主原有**的项；用户新加的项删除即消失，不需要恢复项。
            val hiddenEntries = BottomBarFeature.candidates(ctx)
                .filter { BottomBarPolicy.isHidden(it, hidden) }
            if (hiddenEntries.isNotEmpty()) {
                column.addView(
                    TextView(ctx).apply {
                        text = "已隐藏（点「恢复」放回底栏）"
                        textSize = 13f
                        setTextColor(0xFF9A9AA0.toInt())
                        setPadding(dp(10), dp(12), dp(10), dp(6))
                    },
                    LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
                hiddenEntries.forEach { entry ->
                    column.addView(
                        hiddenRow(ctx, ::dp, entry) {
                            hidden.remove(entry.id)
                            hidden.remove(entry.name)
                            Prefs.putLocal(
                                Prefs.K_ROAM_HIDE_BOTTOM_ITEMS,
                                hidden.joinToString("\n"),
                            )
                            rows.add(entry)
                            persist()
                            rebuild()
                            Toast.makeText(ctx, "已恢复：${entry.name}（重启 B 站生效）", Toast.LENGTH_SHORT).show()
                        },
                        LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = gap
                        },
                    )
                }
            }
        }

        // 2026-12-12 定案：宿主不支持「换页面/加新项」，所以这里只保留
        // 排序（拖动）、删除（进隐藏区可恢复）、恢复默认底栏。
        val restore = button(ctx, ::dp, "恢复默认底栏", 0xFFB9C7FF.toInt(), 0xFF242628.toInt()) {
            Prefs.putLocal(Prefs.K_ROAM_HIDE_BOTTOM_ITEMS, "")
            Prefs.putLocal(Prefs.K_ROAM_BOTTOM_ORDER, "")
            Prefs.putLocal(Prefs.K_ROAM_BOTTOM_REPLACE, "")
            Prefs.putLocal(Prefs.K_ROAM_BOTTOM_ADDED, "")
            hidden.clear()
            rows.clear()
            rows.addAll(BottomBarFeature.candidates(ctx))
            rebuild()
            Toast.makeText(ctx, "已恢复默认底栏（重启 B 站生效）", Toast.LENGTH_SHORT).show()
        }
        page.addView(restore, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        rebuild()
        return page
    }

    /** 一行：⠿ 名称 [替换] [删除]；⠿ 上长按可拖动。 */
    private fun rowView(
        ctx: Context,
        dp: (Int) -> Int,
        entry: BottomBarPolicy.BottomEntry,
        rows: MutableList<BottomBarPolicy.BottomEntry>,
        persist: () -> Unit,
        rebuild: () -> Unit,
        hidden: MutableSet<String>,
        onMove: (Int, Int) -> Unit,
    ): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(8), 0, dp(4), 0)
            tag = entry.id
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xFF242628.toInt())
            }
        }
        val handle = TextView(ctx).apply {
            text = "⠿"
            textSize = 18f
            setTextColor(0xFF8A8A90.toInt())
            gravity = Gravity.CENTER
        }
        row.addView(handle, LinearLayout.LayoutParams(dp(32), dp(56)))
        val title = TextView(ctx).apply {
            text = if (entry.name.isNotEmpty()) entry.name else entry.id
            textSize = 15f
            setTextColor(0xFFF2F2F5.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // ★ 「我的」是模块菜单的唯一入口，删掉就再也进不来 —— 禁删除。
        val locked = BottomBarPolicy.isProtected(entry)
        val delete = action(ctx, dp, "删除", enabled = !locked) {
            // 删除 = 写进隐藏列表（底部「已隐藏」区可恢复）。
            hidden.add(entry.id)
            hidden.add(entry.name)
            Prefs.putLocal(Prefs.K_ROAM_HIDE_BOTTOM_ITEMS, hidden.joinToString("\n"))
            Toast.makeText(ctx, "已删除：${entry.name}（重启 B 站生效）", Toast.LENGTH_SHORT).show()
            rows.remove(entry)
            persist()
            rebuild()
        }
        row.addView(delete, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        attachDrag(row, handle, dp, rows, rows.indexOf(entry), onMove)
        return row
    }

    /**
     * 拖动：长按 ⠿ 250ms 抬起（阴影 + 放大），行跟手平移，相邻行实时让位（空出落点）。
     * 松手把数据按落点重排并写盘。
     */
    private fun attachDrag(
        row: View,
        handle: View,
        dp: (Int) -> Int,
        rows: MutableList<BottomBarPolicy.BottomEntry>,
        fromIndex: Int,
        onMove: (Int, Int) -> Unit,
    ) {
        var dragging = false
        var startRawY = 0f
        var target = fromIndex
        val start = Runnable {
            dragging = true
            row.elevation = dp(8).toFloat()
            row.scaleX = 1.02f
            row.scaleY = 1.02f
            row.alpha = .96f
        }
        handle.setOnTouchListener { _, event ->
            val parent = row.parent as? ViewGroup
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = event.rawY
                    dragging = false
                    target = fromIndex
                    handle.postDelayed(start, 250L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging || parent == null) return@setOnTouchListener true
                    val offset = event.rawY - startRawY
                    row.translationY = offset
                    val step = (row.height + dp(8)).coerceAtLeast(1)
                    val idx = (fromIndex + Math.round(offset / step)).coerceIn(0, rows.size - 1)
                    if (idx != target) {
                        target = idx
                        // 让位：夹在被拖行原位置与目标位置之间的行，反向平移一格。
                        for (i in 0 until parent.childCount) {
                            val child = parent.getChildAt(i)
                            if (child === row) continue
                            child.translationY = when {
                                fromIndex < idx && i in (fromIndex + 1)..idx -> -step.toFloat()
                                fromIndex > idx && i in idx until fromIndex -> step.toFloat()
                                else -> 0f
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handle.removeCallbacks(start)
                    if (dragging) {
                        dragging = false
                        row.elevation = 0f
                        row.scaleX = 1f
                        row.scaleY = 1f
                        row.alpha = 1f
                        row.translationY = 0f
                        if (parent != null) {
                            for (i in 0 until parent.childCount) parent.getChildAt(i).translationY = 0f
                        }
                        onMove(fromIndex, target)
                    }
                    true
                }
                else -> false
            }
        }
    }

    /** 已隐藏的一行：名称 + 「恢复」。 */
    private fun hiddenRow(
        ctx: Context,
        dp: (Int) -> Int,
        entry: BottomBarPolicy.BottomEntry,
        onRestore: () -> Unit,
    ): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(16), 0, dp(4), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0xFF1E2022.toInt())
            }
        }
        val title = TextView(ctx).apply {
            text = if (entry.name.isNotEmpty()) entry.name else entry.id
            textSize = 14f
            setTextColor(0xFF9A9AA0.toInt())
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val restore = action(ctx, dp, "恢复") { onRestore() }
        row.addView(restore, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        return row
    }

    private fun button(
        ctx: Context,
        dp: (Int) -> Int,
        text: String,
        textColor: Int,
        fill: Int,
        enabled: Boolean = true,
        run: () -> Unit,
    ): TextView = TextView(ctx).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 15f
        setTextColor(textColor)
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(fill)
        }
        setPadding(0, dp(14), 0, dp(14))
        isClickable = enabled
        if (enabled) setOnClickListener { run() }
    }

    private fun action(
        ctx: Context,
        dp: (Int) -> Int,
        text: String,
        enabled: Boolean = true,
        run: () -> Unit,
    ): TextView = TextView(ctx).apply {
        this.text = text
        textSize = 13f
        setTextColor(if (enabled) 0xFFB9C7FF.toInt() else 0xFF5A5A60.toInt())
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(if (enabled) 0xFF2E3033.toInt() else 0xFF232526.toInt())
        }
        isClickable = enabled
        isEnabled = enabled
        if (enabled) setOnClickListener { run() }
    }

    private fun dialogTheme(ctx: Context): Int = runCatching {
        val dark = com.bilipnp.app.ui.nativeui.UiTheme.isDark(ctx)
        if (dark) android.R.style.Theme_Material_Dialog_Alert
        else android.R.style.Theme_Material_Light_Dialog_Alert
    }.getOrDefault(0)
}
