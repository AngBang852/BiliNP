package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.PlaybackSpeedPolicy

/**
 * 「播放器」页 —— 2026-12-02 第三轮：
 *
 * - 删除「默认清晰度」「禁止直播及视频P2P上传」「解码方式」三项（菜单入口下线，
 *   底层功能保持原样，已有配置仍生效）；
 * - 剩余三项小字全部留空。
 *
 * 2026-12-24：新增「默认倍速」「长按加速倍速」两项圆点单选子页。
 * 2026-12-25：两项并入本页同一张卡（不再单独起「倍速」分区）。
 */
internal object PlayerMenu {
    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HIDE_PLAYER_FOLLOW, "移除关注UP主按钮", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HIDE_PLAYER_RECOMMEND, "移除播放器内视频推荐列表", ""))
            // 2027-01-02：竖屏视频播放器底部「购物 | 视频同款 立即购买」胶囊（StoryDiversionEntryWidget）
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_HIDE_PLAYER_SHOP, "移除视频购物按钮", ""))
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
            // 2026-12-24：「在播放器页增加默认倍速选项」+「新增长按加速倍速项目」。
            //   两项都是圆点单选子页（与清晰度 / 超分目标同一形态），默认「关闭」= 完全不动宿主。
            // 2026-12-25：不再另起「倍速」分区，直接排在本页同一张卡里。
            it(
                MenuKit.radioSubRow(
                    ctx, cl,
                    Prefs.K_ROAM_PLAYER_DEFAULT_SPEED,
                    "默认倍速",
                    PlaybackSpeedPolicy.LABELS,
                    PlaybackSpeedPolicy.VALUES,
                    { Prefs.string(Prefs.K_ROAM_PLAYER_DEFAULT_SPEED, PlaybackSpeedPolicy.OFF) },
                    bodyTitle = "进入播放器后自动套用；「关闭」= 保持宿主原值",
                ) { picked -> Prefs.putLocal(Prefs.K_ROAM_PLAYER_DEFAULT_SPEED, picked) },
            )
            it(
                MenuKit.radioSubRow(
                    ctx, cl,
                    Prefs.K_ROAM_PLAYER_LONG_PRESS_SPEED,
                    "长按加速倍速",
                    PlaybackSpeedPolicy.LABELS,
                    PlaybackSpeedPolicy.VALUES,
                    { Prefs.string(Prefs.K_ROAM_PLAYER_LONG_PRESS_SPEED, PlaybackSpeedPolicy.OFF) },
                    bodyTitle = "长按屏幕加速时的倍率；「关闭」= 跟随宿主（2x / 3x）",
                ) { picked -> Prefs.putLocal(Prefs.K_ROAM_PLAYER_LONG_PRESS_SPEED, picked) },
            )
        }
    }
}
