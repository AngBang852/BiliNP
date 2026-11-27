package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue

/**
 * 全应用的设计 token 访问层。
 *
 * **视觉规范全部来自 [ThemeTokens]**（逐值照搬 设计参考 的 `:root`）：改用 设计参考 的 iOS 系统色、
 * 字号阶梯、圆角和弹簧。这里只做三件事：
 *
 * 1. 保留 [UiPrefs] 的用户可调项（强调色、字号倍率、圆角、间距），把默认值指向 设计参考 的值；
 * 2. 提供 `dp/sp/withAlpha/blend` 这类工具；
 * 3. 让 24 处旧调用点无需改动就拿到新皮肤。
 *
 * 尺寸对齐：设计参考 `.container` 左右 16、卡片内距 16、卡片间距 16、圆角 16、底栏高 64。
 */
internal object UiTheme {
    const val RADIUS_PILL = ThemeTokens.R_PILL
    const val PAD_PAGE = ThemeTokens.PAD_PAGE
    const val PAD_CARD = ThemeTokens.PAD_CARD
    const val GAP_CARD = ThemeTokens.GAP_CARD
    const val DOCK_HEIGHT = ThemeTokens.DOCK_HEIGHT

    const val FS_SM_BASE = ThemeTokens.FS_SM
    fun fsSm() = FS_SM_BASE * fontScale()

    // ---- 语义色（iOS 系统色） ----
    val OK: Int get() = ThemeTokens.OK

    /** Global menu optical size; Android system font and the saved user scale still apply. */
    fun fontScale() = .92f * UiPrefs.fontScale()
    fun spacing() = UiPrefs.values.density / 100f
    fun accent() = UiPrefs.accentColor()
    fun accentText(ctx: Context): Int =
        if (isDark(ctx)) blend(accent(), Color.WHITE, 0.30f) else accent()

    fun isDark(ctx: Context): Boolean = ThemeTokens.dark(ctx)
    fun isLight(ctx: Context) = !isDark(ctx)

    fun text(ctx: Context) = ThemeTokens.text(ctx)
    fun textDim(ctx: Context) = ThemeTokens.textDim(ctx)
    fun textFaint(ctx: Context) = ThemeTokens.textFaint(ctx)

    /** Appearance family is orthogonal to the theme mode, page transition and lens quality. */
    fun isMiuix(ctx: Context) = StyleOptions.uiStyle(ctx) == StyleOptions.MIUIX
    fun sheet(ctx: Context): Int = if (isMiuix(ctx)) {
        if (isDark(ctx)) 0xFF101012.toInt() else 0xFFF5F5F7.toInt()
    } else if (isDark(ctx)) blend(0xFF121318.toInt(),accent(),.025f) else blend(0xFFF9F9FC.toInt(),accent(),.018f)
    fun container(ctx: Context): Int = if (isMiuix(ctx)) {
        if (isDark(ctx)) 0xFF212124.toInt() else Color.WHITE
    } else if (isDark(ctx)) blend(0xFF22242B.toInt(),accent(),.035f) else blend(0xFFEFF0F5.toInt(),accent(),.022f)
    fun groupRadius(ctx: Context) = if (isMiuix(ctx)) (radiusCardDp()+6f).coerceIn(16f,32f) else radiusCardDp()
    fun sectionDivider(ctx: Context) = blend(container(ctx),text(ctx),if (isDark(ctx)) .12f else .10f)
    /** Widgets may otherwise inherit Bilibili's opposite night mode, tint lists and text appearances.
     * Scope the override to an individual View or dialog; never change the host theme or system settings. */
    fun controlContext(ctx: Context): Context {
        val dark=isDark(ctx)
        val theme=if(dark) android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar
        return android.view.ContextThemeWrapper(ctx,theme).apply {
            val override=Configuration();override.uiMode=if(dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            applyOverrideConfiguration(override)
        }
    }
    fun primary(ctx: Context): Int = if(isDark(ctx)) blend(accent(),Color.WHITE,.58f) else blend(accent(),Color.BLACK,.29f)
    fun secondaryContainer(ctx: Context): Int = blend(container(ctx),primary(ctx),if(isDark(ctx)) .20f else .16f)
    fun onPrimary(ctx: Context): Int = if(isDark(ctx)) 0xFF172232.toInt() else Color.WHITE
    fun base(ctx: Context) = sheet(ctx)

    fun radiusCardDp() = UiPrefs.radiusDp().toFloat()

    fun pageBackground(ctx: Context) = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        if (isDark(ctx)) intArrayOf(0xFF000000.toInt(), 0xFF1C1C1E.toInt())
        else intArrayOf(0xFFF2F2F7.toInt(), 0xFFFFFFFF.toInt()),
    )

    fun rowRipple(ctx: Context): android.graphics.drawable.Drawable {
        val mask = GradientDrawable().apply { cornerRadius = dp(ctx, ThemeTokens.R_MD); setColor(Color.WHITE) }
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(withAlpha(accent(), 36)), null, mask)
    }

    fun pill(ctx: Context, fill: Int, stroke: Int) = GradientDrawable().apply {
        cornerRadius = dp(ctx, RADIUS_PILL); setColor(fill)
        if (stroke != 0) setStroke(dp(ctx, 0.75f).toInt().coerceAtLeast(1), stroke)
    }

    fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)

    fun blend(from: Int, to: Int, f: Float): Int {
        val t = f.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(from) * (1f - t) + Color.red(to) * t).toInt(),
            (Color.green(from) * (1f - t) + Color.green(to) * t).toInt(),
            (Color.blue(from) * (1f - t) + Color.blue(to) * t).toInt(),
        )
    }

    fun dp(ctx: Context, v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)
    fun sp(ctx: Context, v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, ctx.resources.displayMetrics)

    // ---- 字体（设计参考 的五级降级链） ----
    fun titleTypeface(): Typeface = ThemeTokens.titleTypeface()
    fun bodyTypeface(): Typeface = ThemeTokens.bodyTypeface()
    fun monoTypeface(): Typeface = ThemeTokens.monoTypeface()
}
