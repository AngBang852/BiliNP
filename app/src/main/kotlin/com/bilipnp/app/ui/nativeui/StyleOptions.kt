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
    // Kept only to migrate/read values written by earlier builds.
    private const val LEGACY_BLUR = "blur"
    private const val LEGACY_PLAIN = "plain"

    private const val FILE = "bilipnp_native_ui_style"
    private const val UI_STYLE = "ui_style"
    private const val PAGE_MOTION = "page_motion"
    private const val DOCK_MODE = "dock_mode"
    private const val PREDICTIVE_BACK = "predictive_back"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun read(ctx: Context, key: String): String? = try {
        prefs(ctx).getString(key, null)
    } catch (_: ClassCastException) {
        null // A stale value of the wrong type is ignored, not deleted or rewritten on read.
    }

    fun uiStyle(ctx: Context): String = when (read(ctx, UI_STYLE)) {
        MIUIX -> MIUIX
        else -> MATERIAL
    }

    fun setUiStyle(ctx: Context, value: String) {
        require(value == MATERIAL || value == MIUIX)
        prefs(ctx).edit().putString(UI_STYLE, value).apply()
    }

    fun pageMotion(ctx: Context): String = when (read(ctx, PAGE_MOTION)) {
        MIUIX -> MIUIX
        else -> AOSP
    }

    fun dockMode(ctx: Context): String = when (read(ctx, DOCK_MODE)) {
        DOCKED, LEGACY_BLUR -> DOCKED // blur was the previous floating, non-refractive mode
        HIDDEN, LEGACY_PLAIN -> HIDDEN // plain was effectively the old "no effect" mode
        else -> GLASS
    }

    fun setPageMotion(ctx: Context, value: String) {
        require(value == AOSP || value == MIUIX)
        prefs(ctx).edit().putString(PAGE_MOTION, value).apply()
    }

    fun setDockMode(ctx: Context, value: String) {
        require(value == GLASS || value == DOCKED || value == HIDDEN)
        prefs(ctx).edit().putString(DOCK_MODE, value).apply()
    }

    fun predictiveBack(ctx: Context): Boolean = try {
        prefs(ctx).getBoolean(PREDICTIVE_BACK, true)
    } catch (_: ClassCastException) { true }

    fun setPredictiveBack(ctx: Context, value: Boolean) {
        prefs(ctx).edit().putBoolean(PREDICTIVE_BACK, value).apply()
    }
}
