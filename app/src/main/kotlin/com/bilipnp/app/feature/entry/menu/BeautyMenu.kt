package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

/**
 * 「美化」页（主题 + 启动图）。
 *
 * 条目分组与命名（2026-11-05 重做）：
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
 * 「自定义主题色」菜单行已移除；底层 `ThemeColorFeature` 仍服务于「我的主题 → 自定义颜色」。
 * 「启用自制主题」= `skin` 开关，管的是**皮肤 JSON**（`skin_json`）；
 * 「导入自制主题配置」= 粘贴整份皮肤 JSON（与 `skin` 联动，未启用时提示先开）。
 * 「禁用节日主题」放在主题组末尾。
 */
internal object BeautyMenu {


    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "") {
            // 2026-11-10 改成「按项目分页、每项一个总开关」的结构
            //
            //   **菜单行已删除**。
            //
            // 底层没有跟着删，因为它们还有别的
            //   - `ThemeColorFeature`（site44，钩宿主 `ui.theme.a` 的 d/e/f/g 取色器）——
            //     `ThemeStoreCustomColor`（我的主题 → 自定义颜色）与 `GarbColorOverride`
            //     都依赖它，`K_ROAM_CUSTOM_THEME_ENABLED` 由主题库自己写；
            //   - `ThemeColorPolicy` —— 纯逻辑（颜色解析 + 派生），被上面两者共用。
            //   只删了 `ThemeColorAction`（唯一入口就是这个菜单行，现已无人调用）。
            // 2026-11-10：美化页只留「我的主题」一个入口，按项目分的东西都在里面
            //   原来摘要位放的是当前主题名（`皮肤 xxx` / `收藏集 xxx`），删掉，只留标题。
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:my_theme", "本地装扮",
                    "",
                    MenuKit.PAGE_MY_THEME,
                ),
            )
            //   ⇒ 美化页顶层不再放「导入主题」，入口移到 `BeautySubMenus.skinHome`（皮肤页）。
            // 入口、页面（BeautySubMenus.themeRepo）、路由分派与 PAGE_THEME_REPO 一并移除。
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:skinlib", "装扮索引", "", MenuKit.PAGE_SKIN_LIB,
                ),
            )
            //   ⇒ 入口删掉，只剩「长按输入框表情按钮」这一条路（EmotePanelHook）。
            // 2026-11-11：收藏集卡面（dlc_act 的典藏卡，只保存）
            it(
                MenuKit.nav(
                    ctx, cl, "beauty:dcards", "收藏集索引", "", MenuKit.PAGE_DCARD_HOME,
                ),
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DISABLE_FESTIVAL_THEME, "禁用节日主题"))
            // 2027-01-01：沉浸小白条——开启后所有页面（含没有底栏的页面）的手势导航条区域都沉浸
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_ROAM_IMMERSIVE_NAV, "沉浸小白条",
                    "开启后所有页面内容延伸到手势导航条后面",
                ),
            )
        }
    }
}
