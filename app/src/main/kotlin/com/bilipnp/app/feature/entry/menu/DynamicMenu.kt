package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.DynFilterPolicy
import com.bilipnp.app.feature.roam.DynKeywordAction
import com.bilipnp.app.feature.roam.DynTypeAction
import com.bilipnp.app.feature.roam.TextListAction

/**
 * 「关注页」页（上游 XML 文件仍叫 `biliroaming_setting_customize_dynamic.xml`，标题「动态页」）。
 *
 * ★ 2026-10-22 用户两次定案：
 * 1. **改名「关注页」，只留两项**（按类型 / 按关键词），其余动态开关整块下线；
 * 2. 之后又要求**照「首页 → 过滤推荐内容」那一页的样子铺开**：
 *    - 按类型过滤 = **开关 + 点行弹多选**（同首页 `switchRowAction`）；
 *    - 按关键词过滤 = **点行进子页**（无开关；子页 4 组：内容 / UP主名 / UID / 话题）；
 *    - 按时长 / 按播放量 / 按评论数 = **开关 + 行内上下限输入框**
 *      （由 [com.bilipnp.app.feature.entry.RangeRowDecorator] 把这一行重建成
 *      标题 + 开关 + 「下限 ～ 上限」，与首页那三行同一套实现）。
 *
 * 判定口径见 [DynFilterPolicy]（类型 = `cardTypeValue`；关键词 = 正文/转发说明；
 * 区间 = [com.bilipnp.app.feature.roam.HomeRangeFilter]）。
 */
internal object DynamicMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★ 2026-10-28 用户：「动态页的里面的标题关注页改成动态页」
        MenuKit.section(screen, ctx, cl, "动态页") {
            // ① 按类型过滤：**一行入口，点开才是勾选项**（2026-10-28 用户两轮：
            //    「不要开关勾选上就生效」→「动态页的按类型过滤也是点开才是勾选项」）
            MenuKit.add(
                screen,
                MenuKit.checkListRow(
                    ctx, cl,
                    DynFilterPolicy.TYPE_TITLE,
                    DynTypeAction.summary(),
                    MenuKit.PAGE_DYN_TYPES,
                ) { DynTypeAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )

            // ② 按关键词过滤：**不带开关**，点行进子页（里面 4 组：内容 / UP主名 / UID / 话题）
            it(
                MenuKit.nav(
                    ctx, cl, "bilipnp_nav_dyn_keyword", DynFilterPolicy.KEYWORD_TITLE,
                    DynKeywordMenu.summary(), MenuKit.PAGE_DYN_KEYWORD,
                ),
            )

            // ③④⑤⑥ 四道区间：开关 + 行内上下限输入框
            //    （2026-10-28 用户：「动态页的按时长过滤…一样没有输入框」）
            for ((switchKey, rangeKey, unit) in DynFilterPolicy.RANGE_KEYS) {
                it(
                    MenuKit.rangeRow(
                        ctx, cl, switchKey, rangeKey, titleOf(switchKey),
                        rangeHint(unit), unit,
                        com.bilipnp.app.feature.roam.HomeRangeFilter
                            .summary(Prefs.string(rangeKey)),
                    ),
                )
            }
        }
    }

    /** 开关键 → 菜单标题（与首页那三行同名）。 */
    private fun titleOf(switchKey: String): String = when (switchKey) {
        DynFilterPolicy.KEY_DUR_FILTER -> "按时长过滤"
        DynFilterPolicy.KEY_PLAY_FILTER -> "按播放量过滤"
        DynFilterPolicy.KEY_COMMENT_FILTER -> "按评论数过滤"
        DynFilterPolicy.KEY_LIKE_FILTER -> "按点赞数过滤"
        else -> switchKey
    }

    /** 区间行的提示语（与首页同一套写法）。 */
    private fun rangeHint(unit: String): String = when (unit) {
        "时长（秒）" -> "1-500 表示只保留 1~500 秒；10- 表示 ≥10 秒"
        "播放量" -> "1-500 表示只保留 1~500 播放；-1000 表示 ≤1000 播放"
        "评论数" -> "0-100 表示只保留 0~100 评论；500- 表示 ≥500 评论"
        "点赞数" -> "100- 表示只保留 ≥100 赞；-500 表示 ≤500 赞"
        else -> "上限和下限，例 1-500；留空 = 不设区间"
    }
}
