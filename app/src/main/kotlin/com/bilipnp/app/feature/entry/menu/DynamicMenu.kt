package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

/**
 * 「动态页」菜单（2026-12-03 删掉全部过滤项，只留一项「移除 up主的推荐」）。
 *
 * 历史：这里曾经有「按类型过滤 / 按关键词过滤 / 按时长 / 按播放量 / 按评论数 / 按点赞数」六项，
 * 2026-12-03 整块删除。
 *
 * 现在只有一项：「移除 up主的推荐」—— 启用后同时移除动态列表里的
 * **推荐 up 主卡片**和**推荐商品卡片**按同一逻辑处理。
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
        }
    }
}
