package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.DynPromoPolicy

/**
 * 「动态页」菜单（2026-12-03 删掉全部过滤项，只留一项「移除 up主的推荐」）。
 *
 * 历史：这里曾经有「按类型过滤 / 按关键词过滤 / 按时长 / 按播放量 / 按评论数 / 按点赞数」六项，
 * 2026-12-03 整块删除。
 *
 * 2026-12-17 新增「过滤购物推广动态」：过滤带购物链接、外卖券、口令等推广内容的动态
 * （判定见 [DynPromoPolicy]）。
 */
internal object DynamicMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "") {
            it(
                MenuKit.switchRow(
                    ctx, cl,
                    Prefs.K_ROAM_DYN_HIDE_UP_RECOMMEND,
                    "移除 up主的推荐",
                    "",
                ),
            )
            it(
                MenuKit.switchRow(
                    ctx, cl,
                    Prefs.K_ROAM_DYN_HIDE_PROMO,
                    DynPromoPolicy.TITLE,
                    "",
                ),
            )
            it(
                MenuKit.switchRow(
                    ctx, cl,
                    Prefs.K_ROAM_DYN_HIDE_FREQUENT_REDDOT,
                    "去除最常访问红点",
                    "",
                ),
            )
        }
    }
}
