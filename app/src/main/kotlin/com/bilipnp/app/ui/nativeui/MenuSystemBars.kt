package com.bilipnp.app.ui.nativeui

import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowInsetsController

/** Scope system-bar appearance to the time a native menu owns this foreground window. */
@Suppress("DEPRECATION")
internal class MenuSystemBars(private val window: Window) {
    private val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    private val beforeFlags = window.decorView.systemUiVisibility and mask
    private val beforeStatus = window.statusBarColor
    private val beforeNav = window.navigationBarColor
    private val beforeLight = if (Build.VERSION.SDK_INT>=30) window.insetsController?.systemBarsAppearance?.and(modernMask()) else null
    private var light: Boolean? = null
    private var color: Int? = null
    fun apply() {
        val ctx=window.context;val newLight=UiTheme.isLight(ctx);val c=UiTheme.sheet(ctx)
        if (light==newLight && color==c) return
        light=newLight;color=c
        window.statusBarColor=c; window.navigationBarColor=c
        if (Build.VERSION.SDK_INT>=30) window.insetsController?.setSystemBarsAppearance(if(newLight) modernMask() else 0, modernMask())
        else window.decorView.systemUiVisibility=(window.decorView.systemUiVisibility and mask.inv()) or (if(newLight)mask else 0)
    }
    fun restore() {
        if(light==null)return
        window.statusBarColor=beforeStatus;window.navigationBarColor=beforeNav
        if(Build.VERSION.SDK_INT>=30 && beforeLight!=null)window.insetsController?.setSystemBarsAppearance(beforeLight,modernMask())
        else window.decorView.systemUiVisibility=(window.decorView.systemUiVisibility and mask.inv()) or beforeFlags
        light=null;color=null
    }
    @androidx.annotation.RequiresApi(30) private fun modernMask()=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
}
