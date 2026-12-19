package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.util.dialogThemeOf
import com.bilipnp.app.feature.adblock.JsonHookFeature

/**
 * 「我的页 → 需要隐藏的项目」的动作层（ `CustomizeDrawerFragment` + `CheckBoxGroupPreference`）。
 *
 * ## 实现语义
 *
 * `JSONPatch.customizeMine(AccountMine)` 每解析一次就把可配置项收集进 `drawerItems`：
 * ```
 * drawerItems.add(new BottomItem("【标题项目】", null, title));   // 分区标题
 * drawerItems.add(new BottomItem(itemTitle, uri, id));          // 项目
 * drawerItems.add(new BottomItem("按钮：", uri, buttonText));    // 分区右上角按钮
 * ```
 * `CustomizeDrawerFragment` 把这份列表铺成勾选行（`${name} (${id})`），勾选写入
 * `showing_drawer_items`（StringSet）；`shouldShowing` 命中才保留，否则 `removeIf` 掉。
 *
 * ## 本模块口径
 *
 * 值域统一走**标题**（[Prefs.K_ROAM_MINE_HIDE]，换行分隔）而不是的 id：
 * 7.4.0 的 `MenuGroup$Item.id` 是服务端下发的数字串，跨版本/跨账号会变，标题反而稳定
 * （`applyMineHide` 就是按标题匹配的，见 `JsonHookFeature`）。
 * 候选列表来自 [JsonHookFeature.lastMineEntries] —— 与同一个收集点，只是改成
 * 「打开过「我的」页之后才有候选」。
 */
internal object MineHideAction {

    const val TITLE = "需要隐藏的项目"

    /** 本模块在「我的」页插的入口标题（不是宿主项目，候选里要排除）。 */
    internal const val MINE_ENTRY_TITLE = "哔哩NP"

    /** 音乐播放器入口标题（2026-12-18，同样不是宿主项目）。 */
    internal const val MUSIC_ENTRY_TITLE = "音乐播放器"

    /** 已隐藏、因此已从数据快照里消失的条目 —— 对话框里补回来供取消勾选。 */
    internal const val KIND_HIDDEN = "已隐藏"

    const val MSG_NO_CANDIDATES =
        "还没有候选条目：先打开一次「我的」页面（回到宿主点「我的」），再回来这里勾选"

    const val MSG_SAVE_FAILED = "保存失败：该键未开放或配置过长"

    /** 对话框里最多列多少条（超出的截断并提示；不截断，但我们的键有长度上限）。 */
    const val MAX_ROWS = 64

    /**
     * 候选条目 → 去重后的标题列表（保持宿主顺序）。
     *
     * 把「分区 / 项目 / 按钮」三类混在一个列表里，靠前缀区分（`【标题项目】` / `按钮：`）。
     * 这里保留同样的三类，但**列表只显示标题本身**（-21：「隐藏的项目后面括号和括号里的
 * 项目、分区这些不需要显示」），kind 只用于内部去重与可逆性标记。
     */
    /**
     * 候选条目 = 当前数据快照 ∪ 已隐藏的标题。
     *
     * ★ 2026-10-21 真机反馈（「勾选后重启，需要隐藏的项目里只剩没勾选的，之前勾选的不见了，
     *   想取消勾选还取消不了」）：隐藏是**从数据里把条目删掉**，条目一删就不在快照里，
     *   于是对话框再也列不出来 ⇒ 永远取消不了。所以必须把「已隐藏的标题」并回来
     *   （它们不在快照里时以 kind = [KIND_HIDDEN] 标记），这样勾选态可逆。
     */
    internal fun candidates(): List<JsonHookFeature.MineEntry> =
        mergeCandidates(JsonHookFeature.lastMineEntries(), selected())

    /**
     * 候选合并（纯逻辑，单测守护）：快照 ∪ 已隐藏标题。
     *
     * 规则：
     * 1. 快照里排掉占位文案（`(无标题项目)` 这类）与本模块自己的入口「哔哩NP」；
     * 2. 已隐藏但已从数据里删掉的标题**补回来**（kind = [KIND_HIDDEN]），否则用户取消不了；
     * 3. 按出现顺序去重，最多 [MAX_ROWS] 条。
     */
    internal fun mergeCandidates(
        entries: List<JsonHookFeature.MineEntry>,
        hidden: Set<String>,
    ): List<JsonHookFeature.MineEntry> {
        val seen = LinkedHashMap<String, JsonHookFeature.MineEntry>()
        for (e in entries) {
            // 无标题分区/按钮是宿主数据的占位文案，勾了也匹配不到，直接不列。
            if (e.label.startsWith("(")) continue
            // 本模块自己的「我的」页入口不是宿主的项目，不该出现在可隐藏清单里。
            if (e.label == MINE_ENTRY_TITLE || e.label == MUSIC_ENTRY_TITLE) continue
            seen.putIfAbsent(e.label, e)
        }
        for (title in hidden) {
            if (title.isBlank() || title == MINE_ENTRY_TITLE || title == MUSIC_ENTRY_TITLE) continue
            seen.putIfAbsent(title, JsonHookFeature.MineEntry(KIND_HIDDEN, title))
        }
        return seen.values.toList().take(MAX_ROWS)
    }

    /** 当前已隐藏的标题集（读 `roam.mine.hide`）。 */
    internal fun selected(): Set<String> =
        JsonHookFeature.parseHiddenTitles(Prefs.string(Prefs.K_ROAM_MINE_HIDE))

    /** 勾选结果 → 落库文本（保持用户原顺序不重要，这里按候选顺序写，稳定可 diff）。 */
    internal fun serialize(picked: Set<String>): String =
        picked.filter { it.isNotBlank() }.take(MAX_ROWS).joinToString("\n")

    /**
     * 弹多选对话框。
     *
     * 没有候选（用户还没打开过「我的」页）时只 toast 一句，不弹空框 —— 空框会让用户
     * 以为功能坏了（在这种情况弹的是「从我的页面进入」提示）。
     */
    fun prompt(ctx: Context, onResult: (String) -> Unit) {
        Handler(Looper.getMainLooper()).post {
            val list = candidates()
            if (list.isEmpty()) {
                onResult(MSG_NO_CANDIDATES)
                return@post
            }
            val host = resolveActivity(ctx)
            if (host == null) {
                Logger.w("roam", "mine_hide: no activity in context chain")
                onResult("打开配置框失败：当前界面不可用")
                return@post
            }
            val selected = selected()
            val checked = BooleanArray(list.size) { list[it].label in selected }
            val labels = list.map { it.label }.toTypedArray()
            runCatching {
                AlertDialog.Builder(host, dialogThemeOf(host))
                    .setTitle(TITLE)
                    .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                        if (which in checked.indices) checked[which] = isChecked
                    }
                    .setPositiveButton("保存") { _, _ ->
                        val picked = list.filterIndexed { i, _ -> checked.getOrElse(i) { false } }
                            .map { it.label }.toSet()
                        onResult(save(picked))
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }.onFailure {
                Logger.w("roam", "mine_hide dialog failed: ${it.javaClass.simpleName}")
                onResult("打开配置框失败：" + it.javaClass.simpleName)
            }
        }
    }

    /** 落库：勾中的标题原样写入（空 = 清空 = 全部显示）。 */
    fun save(picked: Set<String>): String {
        val raw = serialize(picked)
        if (!Prefs.putLocal(Prefs.K_ROAM_MINE_HIDE, raw)) {
            Logger.w("roam", "mine_hide: Prefs.putLocal rejected")
            return MSG_SAVE_FAILED
        }
        Logger.i("roam", "mine_hide saved=${picked.size} titles: " + picked.joinToString(",").take(300))
        return if (picked.isEmpty()) "已清空，全部项目重新显示" else "已保存，隐藏 ${picked.size} 条"
    }

    /** 从 Context 链里找 Activity（同 [HomeRecommendTypeAction] 的写法，对话框必须有宿主）。 */
    private fun resolveActivity(ctx: Context): Activity? {
        var c: Context? = ctx
        while (c is ContextWrapper) {
            if (c is Activity) return c
            c = c.baseContext
        }
        return c as? Activity
    }
}
