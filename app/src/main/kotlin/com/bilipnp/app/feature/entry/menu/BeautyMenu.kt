package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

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
 * 还把「启用自制主题」当成颜色开关 —— 全部与上游不符，已按上游语义改正。
 *
 * ★ 2026-12-04 用户：「自定义主题色这个功能也删除吧，不要了」⇒ 该菜单行已移除
 * （底层 `ThemeColorFeature` 仍服务于「我的主题 → 自定义颜色」，见 `fill()` 的注释）。
 * 「启发自制主题」= `skin` 开关，管的是**皮肤 JSON**（`skin_json`）；
 * 「导入自制主题配置」= 粘贴整份皮肤 JSON（与 `skin` 联动，未启用时提示先开）。
 *
 * 「禁用节日主题」是本模块新增（上游没有），放在主题组末尾。
 */
internal object BeautyMenu {


    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "美化") {
            // 2026-11-10 用户：改成「按项目分页、每项一个总开关」的结构
            //
            // ★★ 2026-12-04 用户：「自定义主题色这个功能也删除吧，不要了」——
            //   **菜单行已删除**。
            //
            //   底层没有跟着删，因为它们还有别的用户：
            //   - `ThemeColorFeature`（site44，钩宿主 `ui.theme.a` 的 d/e/f/g 取色器）——
            //     `ThemeStoreCustomColor`（我的主题 → 自定义颜色）与 `GarbColorOverride`
            //     都依赖它，`K_ROAM_CUSTOM_THEME_ENABLED` 由主题库自己写；
            //   - `ThemeColorPolicy` —— 纯逻辑（颜色解析 + 派生），被上面两者共用。
            //   只删了 `ThemeColorAction`（唯一入口就是这个菜单行，现已无人调用）。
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
            // 2026-12-04 用户：「历史主题仓库这个项目就不要了，删掉吧」。
            // 入口、页面（BeautySubMenus.themeRepo）、路由分派与 PAGE_THEME_REPO 一并移除。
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
