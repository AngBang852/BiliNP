package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 禁用节日主题（2026-11-05，用户：「添加禁用节日主题及开关」）。
 *
 * ## 宿主锚点（7.4.0 dex 实测）
 *
 * `com.bilibili.lib.ui.util.MultipleThemeUtils`（classes11.dex）：
 * ```
 * static isExtraTheme(Context)Z
 *     getCurrentThemeId(ctx) -> v2
 *     const/4 v0, 0x1 ; if-eq v2, v0   // themeId == 1  → 非 extra
 *     const/16 v1, 0x8 ; if-eq v2, v1  // themeId == 8  → 非 extra
 *     const/4 v1, 0x2 ; if-eq v2, v1   // themeId == 2  → 非 extra
 *     → 其余 themeId 一律算 extra
 * ```
 * `themeId` 1/2/8 是宿主内置主题（默认/深色/浅色），**其余都是运营下发的活动/节日主题**
 * （春节、周年、联名等）。所以「禁用节日主题」的正确钩点就是这一条判定：
 * 让 `isExtraTheme()` 恒为 false，宿主就会退回内置主题，节日皮肤不再挂上。
 *
 * 不碰 `getCurrentThemeId()`（改了会连带影响主题商店的选中态），只压这一处判定，
 * 最小改动、可一键关。
 */
internal object FestivalThemeFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    internal const val SITE = 46

    internal const val HOST_CLASS = "com.bilibili.lib.ui.util.MultipleThemeUtils"
    internal const val METHOD = "isExtraTheme"
    internal const val SIG = "roam.disable_festival_theme(MultipleThemeUtils.isExtraTheme)"

    fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_DISABLE_FESTIVAL_THEME)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled() || !enabled()) {
            HookRegistry.register(
                F, SITE, SIG, resolved = true, armed = false,
                reason = "toggle off (roam.disable_festival_theme)",
            )
            return
        }
        val cls = runCatching { cl.loadClass(HOST_CLASS) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(
                F, SITE, SIG, resolved = false, armed = false,
                reason = "$HOST_CLASS not found",
            )
            return
        }
        val m = runCatching {
            cls.getDeclaredMethod(METHOD, android.content.Context::class.java)
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(
                F, SITE, SIG, resolved = false, armed = false,
                reason = "$METHOD(Context) not found",
            )
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { false }
        }.isSuccess
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = ok,
            reason = if (ok) "isExtraTheme -> false (festival skins off)" else "hook() rejected",
        )
        Logger.i("roam", "festival theme disabled: armed=$ok")
    }
}
