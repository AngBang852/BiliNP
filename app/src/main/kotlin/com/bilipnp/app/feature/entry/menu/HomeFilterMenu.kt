package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.HomeFilterConfig
import com.bilipnp.app.feature.roam.HomeRangeFilter
import com.bilipnp.app.feature.roam.HomeRecommendTypeAction
import com.bilipnp.app.feature.roam.HomeRecommendTypePolicy

/**
 * 「过滤推荐内容」页，**本页直接铺全部控件**。
 *
 * 本页 8 行，一行一个控件，**没有箭头、没有子页**：
 * ```
 * 按类型过滤（16 项多选弹窗）
 * 标题关键词 / UP 主名关键词 / 屏蔽分区 / 屏蔽频道   ← 列表编辑弹窗
 * 按时长过滤     [开关] + 标题下方并排「下限 ～ 上限」
 * 按播放量过滤   [开关] + 同上
 * 按评论数过滤   [开关] + 同上
 * ```
 * 三个区间的输入框由 `RangeRowDecorator` 在该行渲染后就地插入，点一下直接弹输入法，
 * 离开输入框即保存（写法 `1-500` / `10-` / `-500`，留空 = 不设区间 = 不过滤）。
 */
internal object HomeFilterMenu {

    /** 首页那条导航行的摘要：开了几项（只记数量）。 */
    fun summary(): String {
        var on = 0
        if (HomeRecommendTypePolicy.parse(Prefs.string(HomeRecommendTypePolicy.KEY)).isNotEmpty()) on++
        if (Prefs.string(HomeFilterConfig.KEY_TITLE).isNotEmpty()) on++
        if (Prefs.string(HomeFilterConfig.KEY_UP).isNotEmpty()) on++
        if (Prefs.string(HomeFilterConfig.KEY_CATEGORIES).isNotEmpty()) on++
        if (Prefs.string(HomeFilterConfig.KEY_CHANNELS).isNotEmpty()) on++
        if (Prefs.bool(HomeFilterConfig.KEY_DUR_FILTER)) on++
        if (Prefs.bool(HomeFilterConfig.KEY_PLAY_FILTER)) on++
        if (Prefs.bool(HomeFilterConfig.KEY_COMMENT_FILTER)) on++
        return if (on == 0) "" else "已启用 $on 项过滤"
    }

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // ① 按类型过滤：**一行入口，点开才是勾选项**（
        //    「不要开关勾选上就生效」→「点开才是勾选项」）
        MenuKit.add(
            screen,
            MenuKit.checkListRow(
                ctx, cl,
                HomeRecommendTypePolicy.TITLE,
                HomeRecommendTypePolicy.summary(Prefs.string(HomeRecommendTypePolicy.KEY)),
                MenuKit.PAGE_HOME_TYPES,
            ) { HomeRecommendTypeAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
        )

        // ② 按关键词过滤：**保留 > 与子页**（-19 明确要求）
        MenuKit.add(
            screen,
            MenuKit.nav(
                ctx, cl,
                "bilipnp_nav_home_filter_keyword",
                "按关键词过滤",
                HomeFilterKeywordMenu.summary(),
                MenuKit.PAGE_HOME_FILTER_KEYWORD,
            ),
        )

        // ③ 四道区间过滤：开关 + 行内上下限（原生由 RangeRowDecorator 插输入框，
        //    WebUI 由 UiNode.Range 直接渲染输入框 —— 两条路都有框）
        rangeRow(
            screen, ctx, cl,
            HomeFilterConfig.KEY_DUR_FILTER, HomeFilterConfig.KEY_DUR_RANGE,
            "按时长过滤", "时长（秒）", "1-500 表示只保留 1~500 秒；10- 表示 ≥10 秒",
        )
        rangeRow(
            screen, ctx, cl,
            HomeFilterConfig.KEY_PLAY_FILTER, HomeFilterConfig.KEY_PLAY_RANGE,
            "按播放量过滤", "播放量", "1-500 表示只保留 1~500 播放；-1000 表示 ≤1000 播放",
        )
        rangeRow(
            screen, ctx, cl,
            HomeFilterConfig.KEY_COMMENT_FILTER, HomeFilterConfig.KEY_COMMENT_RANGE,
            "按评论数过滤", "评论数", "0-100 表示只保留 0~100 评论；500- 表示 ≥500 评论",
        )
        rangeRow(
            screen, ctx, cl,
            HomeFilterConfig.KEY_LIKE_FILTER, HomeFilterConfig.KEY_LIKE_RANGE,
            "按点赞数过滤", "点赞数", "100- 表示只保留 ≥100 赞；-500 表示 ≤500 赞",
        )
    }

    /**
     * 一行搞定：开关 + 行内上下限。
     *
     * 原生模式：行视图由 [com.bilipnp.app.feature.entry.RangeRowDecorator] 重建，
     * 输入框插在标题下方；WebUI 模式：走 [MenuKit.rangeRow] 产出的 `UiNode.Range`，
     * 输入框由渲染层直接画（旧版这里只产出纯开关节点 ⇒ 页面上没有输入框）。
     */
    private fun rangeRow(
        screen: Any, ctx: Context, cl: ClassLoader,
        switchKey: String, rangeKey: String,
        title: String, unit: String, example: String,
    ) {
        MenuKit.add(
            screen,
            MenuKit.rangeRow(
                ctx, cl, switchKey, rangeKey, title, example, unit,
                com.bilipnp.app.feature.roam.HomeRangeFilter
                    .summary(Prefs.string(rangeKey)),
            ),
        )
    }
}
