package com.bilipnp.app.ui.nativeui

import android.content.Context

/** UI-local settings. The visual style, route animation and dock material are independent choices. */
internal object StyleOptions {
    const val MATERIAL = "material"
    const val AOSP = "aosp"
    const val MIUIX = "miuix"
    const val GLASS = "glass"
    const val DOCKED = "docked"
    const val HIDDEN = "hidden"
    /** 2026-12-23：Material 3 Expressive 悬浮工具栏式底栏（胶囊容器 + 弹性药丸指示器）。 */
    const val EXPRESSIVE = "expressive"
    // Kept only to migrate/read values written by earlier builds.
    private const val LEGACY_BLUR = "blur"
    private const val LEGACY_PLAIN = "plain"

    private const val FILE = "bilipnp_native_ui_style"
    private const val UI_STYLE = "ui_style"
    private const val PAGE_MOTION = "page_motion"
    private const val DOCK_MODE = "dock_mode"
    private const val PREDICTIVE_BACK = "predictive_back"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /**
     * ★ 2026-12-16 性能第四轮：进程内缓存。
     *
     * `uiStyle()` 经 `UiTheme.isMiuix()` 被 `container/sheet/groupRadius/sectionDivider`
     * 反复问到 —— 构建一页设置几百行就是几百次 `getSharedPreferences + getString`。
     * 这几项只在用户自己改样式时变，写入点就在本类，改完顺手更新缓存即可。
     */
    @Volatile private var cacheStyle: String? = null
    @Volatile private var cacheMotion: String? = null
    @Volatile private var cacheDock: String? = null
    @Volatile private var cacheBack: Boolean? = null

    private fun read(ctx: Context, key: String): String? = try {
        prefs(ctx).getString(key, null)
    } catch (_: ClassCastException) {
        null // A stale value of the wrong type is ignored, not deleted or rewritten on read.
    }

    fun uiStyle(ctx: Context): String = cacheStyle ?: when (read(ctx, UI_STYLE)) {
        MIUIX -> MIUIX
        else -> MATERIAL
    }.also { cacheStyle = it }

    fun setUiStyle(ctx: Context, value: String) {
        require(value == MATERIAL || value == MIUIX)
        prefs(ctx).edit().putString(UI_STYLE, value).apply()
        cacheStyle = value
    }

    fun pageMotion(ctx: Context): String = cacheMotion ?: when (read(ctx, PAGE_MOTION)) {
        MIUIX -> MIUIX
        else -> AOSP
    }.also { cacheMotion = it }

    fun dockMode(ctx: Context): String = cacheDock ?: when (read(ctx, DOCK_MODE)) {
        DOCKED, LEGACY_BLUR -> DOCKED // blur was the previous floating, non-refractive mode
        HIDDEN, LEGACY_PLAIN -> HIDDEN // plain was effectively the old "no effect" mode
        EXPRESSIVE -> EXPRESSIVE
        else -> GLASS
    }.also { cacheDock = it }

    fun setPageMotion(ctx: Context, value: String) {
        require(value == AOSP || value == MIUIX)
        prefs(ctx).edit().putString(PAGE_MOTION, value).apply()
        cacheMotion = value
    }

    fun setDockMode(ctx: Context, value: String) {
        require(value == GLASS || value == DOCKED || value == HIDDEN || value == EXPRESSIVE)
        prefs(ctx).edit().putString(DOCK_MODE, value).apply()
        cacheDock = value
    }

    fun predictiveBack(ctx: Context): Boolean {
        cacheBack?.let { return it }
        val value = try {
            prefs(ctx).getBoolean(PREDICTIVE_BACK, true)
        } catch (_: ClassCastException) { true }
        cacheBack = value
        return value
    }

    fun setPredictiveBack(ctx: Context, value: Boolean) {
        prefs(ctx).edit().putBoolean(PREDICTIVE_BACK, value).apply()
        cacheBack = value
    }
}
