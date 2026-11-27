package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.adblock.SearchPurifyPage
import com.bilipnp.app.feature.adblock.SearchTypeFilter
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.SearchPurifyAction
import com.bilipnp.app.feature.roam.SearchTypeAction
import com.bilipnp.app.feature.roam.TextListAction

/**
 * 「搜索页」页 —— 对应 BiliRoamingX `biliroaming_setting_customize_search.xml`。
 *
 * 上游条目名与顺序照抄：
 * ```
 * 开启其它地区番剧搜索 / 开启其它地区影剧搜索 / 净化搜索页面 /
 * 按类型净化搜索结果 / 按关键词净化搜索结果
 * ```
 * 后三条上游都是子页（`PurifySearchTypesFragment` / `FilterSearchTypeFragment` /
 * `FilterSearchKeywordsFragment`）；本模块只有「按关键词」这一条对接了实现，另两条占位。
 *
 * 本模块「屏蔽评论关键词搜索」（`adblock.word_search`）归在本页 —— 它拦的是搜索页的
 * 关键词联想入口。
 */
internal object SearchMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "搜索页") {
            // ★ 2026-10-31 用户（三条）：
            //   ①「搜索页的选项小字去掉」⇒ 摘要全部空串；
            //   ②「其他地区搜索状态去掉」⇒ 删 `SearchAreaFeature.TITLE_FOR_MENU` 那条只读信息行；
            //   ③「净化搜索页面、按类型净化搜索结果应为勾选不为开关」
            //     ⇒ 两个子页从 N 个开关改成一行入口 + 勾选子页；
            //   ④「按关键词净化搜索结果和首页的按关键词过滤一样」⇒ 改成 `MenuKit.textRow`
            //     （开关 + 逗号分隔输入框），与 `HomeFilterKeywordMenu` 同一套；
            //   ⑤「搜索关键词按正则解释删掉」⇒ 删 `K_ADBLOCK_SEARCH_REGEX` 那行（键保留）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SEARCH_AREA_BANGUMI, "开启其它地区番剧搜索", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SEARCH_AREA_MOVIE, "开启其它地区影剧搜索", ""))
            it(
                MenuKit.checkListRow(
                    ctx, cl, "净化搜索页面",
                    SearchPurifyPage.summary(Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES)),
                    MenuKit.PAGE_SEARCH_PURIFY_MULTI,
                ) { SearchPurifyAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )
            it(
                MenuKit.checkListRow(
                    ctx, cl, "按类型净化搜索结果",
                    SearchTypeFilter.summary(Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_TYPES)),
                    MenuKit.PAGE_SEARCH_TYPES,
                ) { SearchTypeAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )
            // 按关键词净化搜索结果：与首页「按关键词过滤」同一形态（开关 + 输入框）
            it(
                MenuKit.textRow(
                    ctx, cl,
                    Prefs.K_ADBLOCK_SEARCH_KEYWORDS_ON, Prefs.K_ADBLOCK_SEARCH_KEYWORDS,
                    "按关键词净化搜索结果", "逗号分隔（中英文逗号都行）",
                    TextListAction.summaryCsv(Prefs.K_ADBLOCK_SEARCH_KEYWORDS, "个关键词"),
                ) {
                    TextListAction.promptCsv(
                        ctx, Prefs.K_ADBLOCK_SEARCH_KEYWORDS, "按关键词净化搜索结果",
                        "逗号分隔（中英文逗号都行）",
                    ) { msg -> MenuKit.toast(ctx, msg) }
                },
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_WORD_SEARCH, "屏蔽评论关键词搜索", ""))
        }
    }
}
