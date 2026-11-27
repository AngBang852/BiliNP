package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.feature.unlock.UnlockSources
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 「解析播放 → 解析线路」子页（2026-11-06，2026-11-08 加分类）。
 *
 * 页面形态：
 * ```
 * 新增线路
 *   名称      [____________]
 *   接口地址  [____________]
 *   支持分类  [ 全部 ▸ ]            ← 点一下换下一个（全部/番剧/影视/综艺/组合）
 *   [   添加线路   ]
 *
 * 现有线路（32）
 *   名称      [____________]
 *   接口地址  [____________]
 *   支持分类  [ 影视 ▸ ]
 *   [  保存  ] [  删除  ]
 * ```
 *
 * 「影视」按用户口径 = 电影 + 电视剧；空值 = 未标注 = 全部支持。
 */
internal object UnlockLinesMenu {

    private const val KEY_PREFIX = "unlock_lines"

    /** 三个分类（用户口径：影视 = 电影 + 电视剧）。 */
    private val TYPE_OPTIONS = listOf(
        UnlockSources.TYPE_ANIME to "番剧",
        UnlockSources.TYPE_VIDEO to "影视",
        UnlockSources.TYPE_VARIETY to "综艺",
    )

    /** 7 种组合（空串 = 三类全支持）。 */
    private val TYPE_VALUES = listOf(
        "",
        UnlockSources.TYPE_ANIME,
        UnlockSources.TYPE_VIDEO,
        UnlockSources.TYPE_VARIETY,
        UnlockSources.TYPE_ANIME + "," + UnlockSources.TYPE_VIDEO,
        UnlockSources.TYPE_ANIME + "," + UnlockSources.TYPE_VARIETY,
        UnlockSources.TYPE_VIDEO + "," + UnlockSources.TYPE_VARIETY,
    )




    /** 三项勾选态：空 = 全部（三项都勾），否则按存储子集。 */
    private fun typeItems(types: String): List<Pair<String, Boolean>> {
        val set = expandedTypes(types)
        return TYPE_OPTIONS.map { (v, label) -> label to set.contains(v) }
    }

    /** 勾选结果 → CSV；三项全勾存空串（= 全部，保持老数据语义）。 */
    private fun fromChecked(labels: List<String>): String {
        val picked = TYPE_OPTIONS.filter { labels.contains(it.second) }.map { it.first }
        return if (picked.size >= TYPE_OPTIONS.size) "" else picked.joinToString(",")
    }

    /** 当前组合的可读名（空 = 全部，三项都算支持）。 */
    private fun labelOf(types: String): String {
        val set = expandedTypes(types)
        return if (set.size >= TYPE_OPTIONS.size) "全部" else
            TYPE_OPTIONS.filter { set.contains(it.first) }.joinToString("+") { it.second }
    }


    /** 空 = 全支持；否则按存的子集。 */
    private fun expandedTypes(types: String): Set<String> {
        val set = UnlockSources.typesOf(types).split(',').filter { it.isNotBlank() }.toSet()
        return if (set.isEmpty()) TYPE_OPTIONS.map { it.first }.toSet() else set
    }


    /** 父页「解析线路」那一行的小字。 */
    fun summary(): String {
        val n = UnlockSources.lineListTyped().size
        return if (n == 0) "还没有线路" else "共 $n 条线路 · 可改分类"
    }

    fun body(ctx: Context): List<UiNode> {
        val lines = UnlockSources.lineListTyped()
        val out = ArrayList<UiNode>(lines.size * 4 + 6)
        // 2026-11-08 诊断：确认这一页到底生成了多少节点、分类节点有没有进列表。
        runCatching {
            com.bilipnp.app.core.util.Logger.i(
                "entry",
                "lines menu: lines=" + lines.size + " firstTypes=" + (lines.firstOrNull()?.third ?: "-"),
            )
        }

        out += UiNode.Section(title = "新增线路")
        out += UiNode.Text(
            title = "名称",
            key = "$KEY_PREFIX:new:name",
            hint = "例如 乐子",
            lines = 1,
            read = { UnlockSources.newDraftName() },
            write = { v -> UnlockSources.saveNewDraftName(v) },
        )
        out += UiNode.Text(
            title = "接口地址",
            key = "$KEY_PREFIX:new:base",
            hint = "https://xxx/api.php/provide/vod/",
            lines = 1,
            read = { UnlockSources.newDraftBase() },
            write = { v -> UnlockSources.saveNewDraftBase(v) },
        )
        out += UiNode.CheckList(
            title = "新增线路的支持分类（可多选）",
            key = "$KEY_PREFIX:new:types",
            summary = "",
            pageId = "$KEY_PREFIX:new:types",
            emptyText = "",
            compact = true,
            read = { typeItems(UnlockSources.newDraftTypes()) },
            write = { picked ->
                UnlockSources.saveNewDraftTypes(fromChecked(picked))
                UnlockLinesRefresh.hook?.invoke()
            },
        )
        out += UiNode.Buttons(
            title = "",
            key = "$KEY_PREFIX:new:add",
            items = listOf(
                UiNode.Buttons.Item(label = "增加线路", run = { addFromDraft(ctx) }),
            ),
        )

        if (lines.isEmpty()) {
            out += UiNode.Note("还没有线路：在上面填好名称与地址，点「增加线路」")
            return out
        }

        out += UiNode.Section(title = "现有线路（${lines.size}）")
        lines.forEachIndexed { i, line ->
            val name = line.first
            val types = line.third
            out += UiNode.Text(
                title = "名称",
                key = "$KEY_PREFIX:$i:name",
                hint = name.ifBlank { "线路 ${i + 1}" },
                lines = 1,
                read = { UnlockSources.lineListTyped().getOrNull(i)?.first.orEmpty() },
                write = { v -> updateLine(ctx, i, name = v) },
            )
            out += UiNode.Text(
                title = "接口地址",
                key = "$KEY_PREFIX:$i:base",
                hint = line.second,
                lines = 1,
                read = { UnlockSources.lineListTyped().getOrNull(i)?.second.orEmpty() },
                write = { v -> updateLine(ctx, i, base = v) },
            )
            out += UiNode.CheckList(
                title = "支持分类（可多选）",
                key = "$KEY_PREFIX:$i:types",
                summary = "",
                pageId = "$KEY_PREFIX:$i:types",
                emptyText = "",
                compact = true,
                read = { typeItems(types) },
                write = { picked -> updateLine(ctx, i, types = fromChecked(picked)) },
            )
            out += UiNode.Buttons(
                title = "",
                key = "$KEY_PREFIX:$i:ops",
                items = listOf(
                    UiNode.Buttons.Item(
                        label = "保存",
                        run = {
                            val list = UnlockSources.lineListTyped()
                            val cur = list.getOrNull(i)
                            if (cur == null) {
                                MenuKit.toast(ctx, "这条线路已不存在")
                            } else {
                                UnlockSources.saveLineListTyped(list)
                                MenuKit.toast(
                                    ctx,
                                    "已保存「" + cur.first + "」（" +
                                        UnlockSources.typesLabel(cur.third) + "）",
                                )
                            }
                        },
                    ),
                    UiNode.Buttons.Item(
                        label = "删除",
                        danger = true,
                        run = { deleteLine(ctx, i, name) },
                    ),
                ),
            )
        }
        return out
    }

    // ---- 动作 ------------------------------------------------------------------

    private fun addFromDraft(ctx: Context) {
        val name = UnlockSources.newDraftName().trim()
        val base = UnlockSources.newDraftBase().trim()
        if (name.isEmpty()) {
            MenuKit.toast(ctx, "线路名称不能为空")
            return
        }
        if (base.isEmpty()) {
            MenuKit.toast(ctx, "接口地址不能为空")
            return
        }
        val list = UnlockSources.lineListTyped().toMutableList()
        list += Triple(name, base, UnlockSources.newDraftTypes())
        UnlockSources.saveLineListTyped(list)
        UnlockSources.clearNewDraft()
        MenuKit.toast(ctx, "已添加「$name」")
        UnlockLinesRefresh.hook?.invoke()
    }

    private fun updateLine(
        ctx: Context,
        index: Int,
        name: String? = null,
        base: String? = null,
        types: String? = null,
    ) {
        val list = UnlockSources.lineListTyped().toMutableList()
        val old = list.getOrNull(index) ?: return
        val nextName = name?.trim()?.ifEmpty { null } ?: old.first
        val nextBase = base?.trim()?.ifEmpty { null } ?: old.second
        val nextTypes = types?.let { UnlockSources.typesOf(it) } ?: old.third
        if (nextName == old.first && nextBase == old.second && nextTypes == old.third) return
        list[index] = Triple(nextName, nextBase, nextTypes)
        UnlockSources.saveLineListTyped(list)
        MenuKit.toast(ctx, "已保存「$nextName」")
        UnlockLinesRefresh.hook?.invoke()
    }

    private fun deleteLine(ctx: Context, index: Int, name: String) {
        val list = UnlockSources.lineListTyped().toMutableList()
        if (index !in list.indices) return
        list.removeAt(index)
        UnlockSources.saveLineListTyped(list)
        MenuKit.toast(ctx, "已删除「$name」")
        UnlockLinesRefresh.hook?.invoke()
    }
}

/**
 * 「解析线路」子页的重绘钩子。
 *
 * 三个界面壳（原生 `NativeMenuView` / `ShellView` / WebUI 的 `MenuBridge`）在打开子页时
 * 把它设成自己的 `render()`；子页内增删改后调用 `hook?.invoke()` 就地刷新，
 * 不必退出再进。
 */
internal object UnlockLinesRefresh {
    @Volatile
    var hook: (() -> Unit)? = null
}
