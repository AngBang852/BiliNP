package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

/**
 * 「播放器」页 —— 2026-12-02 第三轮：
 *
 * - 删除「默认清晰度」「禁止直播及视频P2P上传」「解码方式」三项（菜单入口下线，
 *   底层功能保持原样，已有配置仍生效）；
 * - 剩余三项小字全部留空。
 */
internal object PlayerMenu {
    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "播放器") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HIDE_PLAYER_FOLLOW, "移除关注UP主按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HIDE_PLAYER_RECOMMEND, "移除播放器内视频推荐列表", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DM_NO_AUTO_NEXT, "小窗播放时禁止自动连播相关视频", ""))
        }
    }
}
