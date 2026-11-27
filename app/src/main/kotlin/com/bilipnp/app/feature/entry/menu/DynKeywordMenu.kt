package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.DynFilterPolicy
import com.bilipnp.app.feature.roam.TextListAction

/**
 * 「关注页 → 按关键词过滤」子页（第三级）。
 *
 * ★ 2026-10-22 用户定案（两次）：
 * 1. 入口行**不带开关**，点进来；里面 **4 项**（内容 / UP主名 / UID / 话题），
 *    与上游 `FilterDynamicByKeywordFragment` 四组逐条对齐；
 * 2. **这 4 项各自要有开关**（"按关键词过滤里的4项加开关"）。
 *
 * 所以每行 = 开关 + 点行弹输入框（`switchRowAction`），关掉该组 = 保留内容但不参与过滤。
 *
 * 判定口径（上游 `DynListBase.getToRemoveIdxList`）：
 * - 内容：`moduleDesc.text` 或 `extend.origDescList[].origText` 命中（可正则，见 `roam.dyn.regex`）；
 * - UP 主名：`extend.origName`（读不到回落 `moduleAuthor.author.name`）**全等**；
 * - UID：`extend.uid`（读不到回落 `moduleAuthor.mid`）数值命中；
 * - 话题：`moduleTopic.name` **包含**任一关键词。
 */
internal object DynKeywordMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        row(
            screen, ctx, cl,
            switchKey = Prefs.K_ROAM_DYN_KW_CONTENT_ENABLED,
            dataKey = DynFilterPolicy.KEY_CONTENT,
            title = "内容关键词",
            unit = "个关键词",
            hint = "逗号分隔（中英文逗号都行）；命中动态正文或转发说明即移除",
        )
        row(
            screen, ctx, cl,
            switchKey = Prefs.K_ROAM_DYN_KW_UP_ENABLED,
            dataKey = DynFilterPolicy.KEY_UP,
            title = "UP主名关键词",
            unit = "个UP主",
            hint = "逗号分隔；UP 主名全等匹配",
        )
        row(
            screen, ctx, cl,
            switchKey = Prefs.K_ROAM_DYN_KW_UID_ENABLED,
            dataKey = DynFilterPolicy.KEY_UID,
            title = "UID",
            unit = "个UID",
            hint = "逗号分隔；填数字 UID",
        )
        row(
            screen, ctx, cl,
            switchKey = Prefs.K_ROAM_DYN_KW_TOPIC_ENABLED,
            dataKey = DynFilterPolicy.KEY_TOPIC,
            title = "话题",
            unit = "个话题",
            hint = "逗号分隔；话题名包含即移除",
        )
    }

    /** 入口行摘要：配了几组（不显示关键词内容）。 */
    fun summary(): String {
        val groups = DynFilterPolicy.KEYWORD_KEYS.count {
            TextListAction.itemCountCsv(Prefs.string(it)) > 0
        }
        return if (groups == 0) "" else "已配置 $groups 组规则"
    }

    /** 一行 = 开关 + 行内输入框（逗号分隔）。2026-10-28 同首页关键词页改用 [MenuKit.textRow]。 */
    private fun row(
        screen: Any, ctx: Context, cl: ClassLoader,
        switchKey: String, dataKey: String,
        title: String, unit: String, hint: String,
    ) {
        MenuKit.add(
            screen,
            MenuKit.textRow(
                ctx, cl, switchKey, dataKey, title, hint,
                TextListAction.summaryCsv(dataKey, unit),
            ) {
                TextListAction.promptCsv(ctx, dataKey, title, hint) { msg -> MenuKit.toast(ctx, msg) }
            },
        )
    }
}
