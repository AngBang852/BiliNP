package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.SplashAction
import com.bilipnp.app.feature.roam.SplashPolicy
import com.bilipnp.app.feature.roam.ThemeColorAction
import com.bilipnp.app.feature.roam.ThemeColorFeature
import com.bilipnp.app.feature.roam.ThemeImportAction
import com.bilipnp.app.feature.roam.ThemeImportPolicy

/**
 * 「美化」页（主题 + 启动图）。
 *
 * ## 行序与命名按上游 `biliroaming_setting_misc.xml` 的两组原样搬（2026-11-05 重做）
 *
 * ```xml
 * <category_theme>                      <!-- 主题 -->
 *   custom_theme      自定义主题色      SwitchPreferenceCompat
 *   skin              启用自制主题      SwitchPreferenceCompat
 *   skin_json_pref    导入自制主题配置  Preference，android:dependency="skin"
 * </category_theme>
 * <category_splash>                     <!-- 启动图 -->
 *   custom_splash       替换启动图      Switch（开关打开时弹选图）
 *   custom_splash_logo  替换启动 Logo   Switch（同上）
 *   full_splash         强制满屏启动图  Switch
 *   splash_follow_dark  开屏页背景色跟随深色模式 Switch
 * </category_splash>
 * ```
 *
 * 上一版我把「自定义主题色」拆成两个开关、把「导入主题」自造成 `{accent,primary}` 格式、
 * 还把「启用自制主题」当成颜色开关 —— 全部与上游不符，已按上游语义改正：
 * - 自定义主题色 = **一个**开关（`custom_theme`），颜色由本模块的色盘写入；
 * - 启用自制主题 = `skin` 开关，管的是**皮肤 JSON**（`skin_json`）；
 * - 导入自制主题配置 = 粘贴整份皮肤 JSON（与 `skin` 联动，未启用时提示先开）。
 *
 * 「禁用节日主题」是本模块新增（上游没有），放在主题组末尾。
 */
internal object BeautyMenu {

    /** 「自定义主题色」色盘（#AARRGGBB，与 UiNode.Color 同格式）。 */
    private val THEME_PALETTE = listOf(
        "#FFFB7299", // 哔哩粉（默认主色）
        "#FF00AEEC", // 哔哩蓝
        "#FFFF6699",
        "#FFFFA500",
        "#FFFFD700",
        "#FF7BC96F",
        "#FF00C8C8",
        "#FF9B59B6",
        "#FFE74C3C",
        "#FF34495E",
        "#FF1E1E1E",
        "#FFFFFFFF",
    )

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "美化") {
            // 2026-11-10 用户：改成「按项目分页、每项一个总开关」的结构
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_CUSTOM_THEME_ENABLED, "自定义主题色"))
            // 2026-11-10：美化页只留「我的主题」一个入口，按项目分的东西都在里面
            // ★ 2026-11-10 用户：「美化页里我的主题下面不需要显示什么皮肤」——
            //   原来摘要位放的是当前主题名（`皮肤 xxx` / `收藏集 xxx`），删掉，只留标题。
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:my_theme", "我的主题",
                    "",
                    MenuKit.PAGE_MY_THEME,
                ),
            )
            // 2026-11-10 用户：「两个仓库呢？」——放回美化页顶层，一眼能看到
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:import", "导入主题", "", MenuKit.PAGE_THEME_IMPORT,
                ),
            )
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:repo", "历史主题仓库", "", MenuKit.PAGE_THEME_REPO,
                ),
            )
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:skinlib", "本地装扮库", "", MenuKit.PAGE_SKIN_LIB,
                ),
            )
            // 2026-11-11 用户：「美化里的本地表情项目就去掉」
            //   ⇒ 入口删掉，只剩「长按输入框表情按钮」这一条路（EmotePanelHook）。
            // 2026-11-11：收藏集卡面（dlc_act 的典藏卡，只保存）
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:dcards", "收藏集卡面", "", MenuKit.PAGE_DCARD_HOME,
                ),
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DISABLE_FESTIVAL_THEME, "禁用节日主题"))
        }
    }
}
