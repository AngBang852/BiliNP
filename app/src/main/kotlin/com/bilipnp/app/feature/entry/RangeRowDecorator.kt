package com.bilipnp.app.feature.entry

import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.roam.HomeFilterConfig
import com.bilipnp.app.feature.roam.HomeRangeFilter
import java.util.WeakHashMap

/**
 * 把「区间过滤开关行」重建成 **一项之内 = 标题 + 开关 + 上下限输入框**。
 *
 * ## 迭代过程（每一版都是真机反馈否掉的，留档避免再走回头路）
 *
 * | 版本 | 做法 | 真机结果 |
 * | --- | --- | --- |
 * | v1 | 整行内容搬进竖容器 + append 输入框 | 输入框挡住标题（行高固定） |
 * | v2 | 只往文字列 append + 行高改 WRAP_CONTENT | 被摘要文字挤成一条缝 |
 * | v3 | 输入行写死宽高（屏宽 60% × 44dp） | 连开关都被挤扁（横向布局分宽度） |
 * | v3b | 输入框单独占一行（空白空白行） | 用户否：**要一项，不要单独一项** |
 *
 * ## v4：自己重建这一行（本文件当前实现）
 *
 * 宿主行布局是「横向：图标 | 文字列 | 控件」，行高固定、子项按权重分宽 ——
 * 往里加东西必然挤压。所以这里**把这一行的子 View 全部摘下**，用我们自己的竖容器重排：
 *
 * ```
 * LinearLayout(竖向)
 * ├─ LinearLayout(横向) : [标题 TextView]  ...  [原 Switch 控件（原对象，监听不动）]
 * └─ LinearLayout(横向) : 下限 [____] ～ 上限 [____]
 * ```
 *
 * 关键点：
 * - 标题与开关**复用宿主原来的 View 对象**（只搬家，不新建）⇒ 开关的点击/状态监听仍然有效；
 * - 行（RecyclerView item）的 `layoutParams.height` 改成 `WRAP_CONTENT`，让这一项自然变高；
 * - 重建只做一次（[decorated] 里记 prefKey）；RecyclerView 把这块视图复用到别的行时先还原不再管；
 * - 摘要文字不显示（它只剩"说明"用途，会把输入框挤掉）。
 */
internal object RangeRowDecorator {


    /** 没有子页、但有 `>` 的行（弹窗类）：统一把箭头藏掉（用户 2026-10-20 要求）。 */
    private val NO_SUBPAGE_KEYS: Set<String> = setOf(
        HomeFilterConfig.KEY_TYPES_ENABLED,
        HomeFilterConfig.KEY_TITLE,
        HomeFilterConfig.KEY_UP,
        HomeFilterConfig.KEY_CATEGORIES,
        HomeFilterConfig.KEY_CHANNELS,
        // 关注页（2026-10-22）：类型/关键词都是弹窗行，同样不要 `>`
        com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_TYPES_ENABLED,
    )
    /** 已处理过 chevron 的行（避免重复打日志刷屏）。 */
    private val chevronLogged: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val decorated = WeakHashMap<View, Pair<String, LinearLayout>>()

    /** 开关键 → 区间键。 */
    private val RANGE_OF: Map<String, String> = mapOf(
        HomeFilterConfig.KEY_DUR_FILTER to HomeFilterConfig.KEY_DUR_RANGE,
        HomeFilterConfig.KEY_PLAY_FILTER to HomeFilterConfig.KEY_PLAY_RANGE,
        HomeFilterConfig.KEY_COMMENT_FILTER to HomeFilterConfig.KEY_COMMENT_RANGE,
        // ★ 2026-10-22 用户：「按点赞数过滤没有输入框么？和按评论数一样啊」——
        //   新加的行必须登记在这里，否则 RangeRowDecorator 不重建该行 ⇒ 没有上限/下限输入框。
        HomeFilterConfig.KEY_LIKE_FILTER to HomeFilterConfig.KEY_LIKE_RANGE,
        // 关注页四道区间（2026-10-22 照首页铺开）
        com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_DUR_FILTER
            to com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_DUR_RANGE,
        com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_PLAY_FILTER
            to com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_PLAY_RANGE,
        com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_COMMENT_FILTER
            to com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_COMMENT_RANGE,
        com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_LIKE_FILTER
            to com.bilipnp.app.feature.roam.DynFilterPolicy.KEY_LIKE_RANGE,
    )



    /** 行视图渲染完成后调用。 */
    fun attach(ctx: Context, row: View, prefKey: String) {
        // 没有子页的行一律不要 `>`：按类型过滤 + 四个关键词/分区/频道行（都是弹窗行）。
        if (prefKey in NO_SUBPAGE_KEYS) {
            hideChevron(row)
            return
        }
        val rangeKey = RANGE_OF[prefKey] ?: return
        val prev = decorated[row]
        if (prev != null && prev.first == prefKey) {
            refresh(prev.second, rangeKey)
            return
        }
        if (prev != null) {
            decorated.remove(row)
            // 复用给别的行时不再拆（宿主会重新 bind 覆盖内容），只是不再维护。
        }
        runCatching { rebuild(ctx, row, prefKey, rangeKey) }
            .onFailure { Logger.w("entry", "range row rebuild failed: ${it.javaClass.simpleName}: ${it.message}") }
    }

    private fun rebuild(ctx: Context, row: View, prefKey: String, rangeKey: String) {
        val root = row as? ViewGroup ?: return
        if (root.childCount == 0) return

        // 1) 找一个标题 TextView 与一个开关控件（复用原对象，监听不动）
        val titleView = findFirst(root) { it is TextView && it.id == android.R.id.title } as? TextView
            ?: findFirst(root) { it is TextView } as? TextView
        val switchView = findFirst(root) { it is CompoundButton } as? CompoundButton

        // 2) 把我们自己上一轮加的东西先摘掉（防重复）
        (decorated[row]?.second?.parent as? ViewGroup)?.removeView(decorated[row]?.second)

        // 3) 摘下原行全部子 View（它们被复用进新容器）
        val children = ArrayList<View>(root.childCount)
        for (i in 0 until root.childCount) root.getChildAt(i)?.let { children.add(it) }
        root.removeAllViews()

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        // 标题回到最左；开关靠右
        if (titleView != null) {
            (titleView.parent as? ViewGroup)?.removeView(titleView)
            titleView.visibility = View.VISIBLE
            header.addView(
                titleView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        } else {
            // 找不到标题就做一个（保守兜底）
            header.addView(
                TextView(ctx).apply {
                    text = prefKey
                    textSize = 16f
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
        }
        if (switchView != null) {
            (switchView.parent as? ViewGroup)?.removeView(switchView)
            header.addView(switchView, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
        }

        val range = HomeRangeFilter.parse(Prefs.string(rangeKey))
        val inputRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setPadding(0, dp(ctx, 2), 0, dp(ctx, 6))
        }
        val minEdit = makeEdit(ctx, "下限", range?.min?.toString().orEmpty())
        val sep = TextView(ctx).apply {
            text = " ～ "
            textSize = 15f
        }
        val maxEdit = makeEdit(ctx, "上限", range?.max?.toString().orEmpty())
        inputRow.addView(minEdit)
        inputRow.addView(sep)
        inputRow.addView(maxEdit)

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setPadding(dp(ctx, 16), dp(ctx, 6), dp(ctx, 16), dp(ctx, 6))
        }
        box.addView(header)
        box.addView(inputRow)
        root.addView(box)

        // 行高自适应：宿主写死高度会把这一项裁掉/压扁。
        (row.layoutParams as? ViewGroup.LayoutParams)?.let {
            it.height = ViewGroup.LayoutParams.WRAP_CONTENT
            row.layoutParams = it
        }
        row.requestLayout()

        val persist = {
            val text = specOf(minEdit.text?.toString(), maxEdit.text?.toString())
            Prefs.putLocal(rangeKey, text)
            Logger.i("entry", "range saved ${HomeRangeFilter.describe(text)}")
        }
        minEdit.setOnFocusChangeListener { _, has -> if (!has) persist() }
        maxEdit.setOnFocusChangeListener { _, has -> if (!has) persist() }
        val onDone = { _: TextView, action: Int, _: android.view.KeyEvent? ->
            if (action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_ACTION_NEXT) persist()
            false
        }
        minEdit.setOnEditorActionListener(onDone)
        maxEdit.setOnEditorActionListener(onDone)

        decorated[row] = prefKey to box
        row.post {
            Logger.i(
                "entry",
                "range row size: row=${row.width}x${row.height} box=${box.width}x${box.height} " +
                    "input=${inputRow.width}x${inputRow.height} min=${minEdit.width}x${minEdit.height}",
            )
        }
    }

    private fun refresh(box: LinearLayout, rangeKey: String) {
        val inputRow = box.getChildAt(1) as? ViewGroup ?: return
        val minEdit = inputRow.getChildAt(0) as? EditText ?: return
        val maxEdit = inputRow.getChildAt(2) as? EditText ?: return
        if (minEdit.hasFocus() || maxEdit.hasFocus()) return
        val range = HomeRangeFilter.parse(Prefs.string(rangeKey))
        minEdit.setText(range?.min?.toString().orEmpty())
        maxEdit.setText(range?.max?.toString().orEmpty())
    }

    private fun findFirst(v: View, predicate: (View) -> Boolean): View? {
        if (predicate(v)) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                findFirst(v.getChildAt(i), predicate)?.let { return it }
            }
        }
        return null
    }

    /**
     * 把行尾那个 `>` 藏掉。
     *
     * 宿主实现有三种可能，这里一次性全干掉（2026-10-20 用户连报两次「还没删」）：
     * 1. 独立 ImageView / ImageButton（含类名带 arrow/chevron/indicator 的自绘控件）；
     * 2. TextView 上的 **compound drawable**（右箭头画在标题/摘要控件自己身上）；
     * 3. 文本就是 `>` / `›` 的 TextView。
     * 首次处理某一行时把视图树打一行日志，便于下次直接看出箭头到底是什么。
     */
    private fun hideChevron(row: View) {
        runCatching {
            val dump = StringBuilder()
            hideInTree(row, dump)
            if (!chevronLogged.add(row.hashCode().toString()) || chevronLogged.size <= 2) {
                Logger.i("entry", "chevron tree: $dump")
            }
        }
    }

    private fun hideInTree(v: View, dump: StringBuilder) {
        if (dump.length < 600) dump.append(v.javaClass.simpleName).append('/').append(v.id).append(' ')
        val name = v.javaClass.simpleName.lowercase()
        val looksArrow = name.contains("arrow") || name.contains("chevron") ||
            name.contains("indicator") || name.contains("extend")
        if (v is android.widget.ImageView || looksArrow) {
            v.visibility = View.GONE
        }
        if (v is TextView) {
            v.setCompoundDrawablesRelative(null, null, null, null)
            v.setCompoundDrawables(null, null, null, null)
            val t = v.text?.toString()?.trim()
            if (t == ">" || t == "›" || t == "〉" || t == "❯") v.visibility = View.GONE
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) v.getChildAt(i)?.let { hideInTree(it, dump) }
    }

    private fun walkImages(v: View, action: (android.widget.ImageView) -> Unit) {
        if (v is android.widget.ImageView) {
            action(v)
            return
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) v.getChildAt(i)?.let { walkImages(it, action) }
    }

    /** 两个输入框的文本拼成区间写法；两端都空 = 空串（不设区间）。 */
    internal fun specOf(min: String?, max: String?): String {
        val a = min?.trim().orEmpty()
        val b = max?.trim().orEmpty()
        return when {
            a.isEmpty() && b.isEmpty() -> ""
            a.isEmpty() -> "-$b"
            b.isEmpty() -> "$a-"
            else -> "$a-$b"
        }
    }

    private fun makeEdit(ctx: Context, hint: String, value: String): EditText =
        EditText(ctx).apply {
            this.hint = hint
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            textSize = 15f
            setSingleLine(true)
            setText(value)
            layoutParams = LinearLayout.LayoutParams(0, dp(ctx, 42), 1f)
            minWidth = dp(ctx, 72)
            isFocusableInTouchMode = true
        }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()
}
