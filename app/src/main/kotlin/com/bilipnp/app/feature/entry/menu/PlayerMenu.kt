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
        MenuKit.section(screen, ctx, cl, "") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HIDE_PLAYER_FOLLOW, "移除关注UP主按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HIDE_PLAYER_RECOMMEND, "移除播放器内视频推荐列表", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DM_NO_AUTO_NEXT, "小窗播放时禁止自动连播相关视频", ""))
            // 2026-12-18：音乐播放器（启用后在「我的」页注入入口，点开是全屏播放器界面）
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_ROAM_MUSIC_ON,
                    "音乐播放器", "启用后在「我的」页显示入口",
                ),
            )
            //   ⇒ 播放器页只放一行入口，开关与档位都在子页里（与「清晰度 / 倍速」同一个形态）。
            it(
                MenuKit.nav(
                    ctx, cl,
                    "bilipnp_nav_fx_memc",
                    "视频补帧",
                    "",
                    MenuKit.PAGE_FX_MEMC,
                ),
            )
            // 2026-12-09 「还是在播放器里增加视频超分项目，里面加开关，
            //   加下拉菜单可以选择超分到什么分辨率，默认手机实际分辨率，还有几个默认档 1080/2K/4K」
            it(
                MenuKit.nav(
                    ctx, cl,
                    "bilipnp_nav_fx_sr",
                    "视频超分",
                    "",
                    MenuKit.PAGE_FX_SR,
                ),
            )
        }
    }
}
