package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.HomeFilterConfig
import com.bilipnp.app.feature.roam.HomeTaxonomy
import com.bilipnp.app.feature.roam.HomeTaxonomyAction
import com.bilipnp.app.feature.roam.HomeRangeFilter
import com.bilipnp.app.feature.roam.TextListAction

/**
 * 「按关键词过滤」页（第三级）。
 *
 * ★ 2026-10-19 用户定案（**不照搬上游**）：
 *
 * > 按关键词过滤里面只需要有标题、UP主、分区、频道。再加按时长过滤、按播放量过滤、按评论数过滤，
 * > 都加开关，文字下面就是输入框上限和下限，比如 1-500，其他的选项就不需要了。
 *
 * 因此本页只有 7 组（顺序即用户列的顺序）：
 * ```
 * 标题关键词 / UP 主名 / 屏蔽分区 / 屏蔽频道
 * 按时长过滤   [开关] + 上限下限
 * 按播放量过滤 [开关] + 上限下限
 * 按评论数过滤 [开关] + 上限下限
 * ```
 * 上游那几项（同时应用于热门/竖屏、推荐理由、UP 主 UID、竖屏时长、三个正则开关）**一律不出现** ——
 * 没有入口的开关就是僵尸开关，不做。
 *
 * 区间写法见 [HomeRangeFilter]：`1-500` / `10-` / `-500` / `500`（单值=下限）。
 */
internal object HomeFilterKeywordMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // —— 关键词四组：**每行都带开关**（2026-10-22 用户：与关注页一致） ——
        text(
            screen, ctx, cl, HomeFilterConfig.KEY_KW_TITLE_ENABLED, HomeFilterConfig.KEY_TITLE,
            "标题关键词", "逗号分隔（中英文逗号都行）", "个关键词",
        )
        text(
            screen, ctx, cl, HomeFilterConfig.KEY_KW_UP_ENABLED, HomeFilterConfig.KEY_UP,
            "UP 主名关键词", "逗号分隔（中英文逗号都行）", "个关键词",
        )
        // 分区：**一行入口，点开才是固定条目勾选**（2026-10-28 用户两轮：
        //   「屏蔽分区不是输入框，应该是固定条目勾选」→「屏蔽分区也是点开才是勾选项」）
        MenuKit.add(
            screen,
            MenuKit.checkListRow(
                ctx, cl,
                "屏蔽分区（rname）",
                HomeTaxonomy.summary(),
                MenuKit.PAGE_HOME_CATEGORIES,
            ) { HomeTaxonomyAction.promptCategories(ctx) { msg -> MenuKit.toast(ctx, msg) } },
        )
        // 频道：候选太多，保留**逗号分隔输入框**，行内带开关
        text(
            screen, ctx, cl, HomeFilterConfig.KEY_KW_CHANNELS_ENABLED, HomeFilterConfig.KEY_CHANNELS,
            "屏蔽频道（tname）", "逗号分隔（中英文逗号都行）", "个频道",
        )
    }

    /** 该页摘要：配了几组规则（只记数量，不记关键词内容）。 */
    fun summary(): String {
        var groups = 0
        if (Prefs.bool(HomeFilterConfig.KEY_KW_TITLE_ENABLED, true) &&
            Prefs.string(HomeFilterConfig.KEY_TITLE).isNotEmpty()
        ) groups++
        if (Prefs.bool(HomeFilterConfig.KEY_KW_UP_ENABLED, true) &&
            Prefs.string(HomeFilterConfig.KEY_UP).isNotEmpty()
        ) groups++
        if (Prefs.bool(HomeFilterConfig.KEY_KW_CATEGORIES_ENABLED, true) &&
            Prefs.string(HomeFilterConfig.KEY_CATEGORIES).isNotEmpty()
        ) groups++
        if (Prefs.bool(HomeFilterConfig.KEY_KW_CHANNELS_ENABLED, true) &&
            Prefs.string(HomeFilterConfig.KEY_CHANNELS).isNotEmpty()
        ) groups++

        return if (groups == 0) "" else "已配置 $groups 组规则"
    }

    /**
     * 关键词行：**开关 + 单行输入框（逗号分隔）**。
     *
     * 2026-10-22 用户要求四行都带开关：开关管「这组是否参与过滤」，点行仍然弹输入框编辑。
     *
     * ★ 2026-10-28 用户反馈「按关键词过滤里项目只有开关没有输入框」：旧写法 `switchRowAction`
     *   在 WebUI 的节点模型里只能产出纯开关节点，输入入口整块丢失。现在改走
     *   [MenuKit.textRow]（产出 `UiNode.Text`）：WebUI 与原生界面都直接给输入框。
     */
    private fun text(
        screen: Any, ctx: Context, cl: ClassLoader,
        switchKey: String, dataKey: String,
        title: String, hint: String, unit: String,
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

    /**
     * 「开关 + 上限下限」一组：开关行在上，输入行紧跟其下（用户原话「文字下面就是输入框上限和下限」）。
     *
     * 输入行摘要实时显示当前区间（`HomeRangeFilter.summary`），没填就提示点这里填。
     */
    private fun range(
        screen: Any, ctx: Context, cl: ClassLoader,
        switchKey: String, rangeKey: String,
        title: String, unit: String, hint: String,
    ) {
        MenuKit.add(
            screen,
            MenuKit.switchRow(ctx, cl, switchKey, title, "开着才按下面的区间过滤；关闭 = 不按${unit}过滤"),
        )
        val cur = Prefs.string(rangeKey).trim()
        val summary = HomeRangeFilter.summary(cur).ifEmpty { "未设置：点这里填上限和下限（例 1-500）" }
        MenuKit.add(
            screen,
            PrefKit.infoRowClickable(ctx, cl, "${title} · 上限下限", summary) {
                TextListAction.prompt(ctx, rangeKey, "${title} · 上限下限", "$hint；留空 = 不设区间") { msg ->
                    MenuKit.toast(ctx, msg)
                }
            },
        )
    }
}
