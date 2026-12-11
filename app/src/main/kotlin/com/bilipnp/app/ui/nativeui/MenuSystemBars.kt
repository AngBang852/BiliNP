package com.bilipnp.app.ui.nativeui

import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/** Scope system-bar appearance to the time a native menu owns this foreground window. */
@Suppress("DEPRECATION")
internal class MenuSystemBars(private val window: Window) {
    private val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
    private val beforeFlags = window.decorView.systemUiVisibility and mask
    private val beforeStatus = window.statusBarColor
    private val beforeNav = window.navigationBarColor
    private val beforeStatusContrast = if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else false
    private val beforeLight = if (Build.VERSION.SDK_INT>=30) window.insetsController?.systemBarsAppearance?.and(modernMask()) else null
    private var beforeFits = true
    private var edgeApplied = false
    private var light: Boolean? = null
    private var color: Int? = null
    fun apply() {
        val ctx=window.context;val newLight=UiTheme.isLight(ctx);val c=UiTheme.sheet(ctx)
        if (!edgeApplied) {
            beforeFits = window.decorView.fitsSystemWindows
            edgeApplied = true
        }
        // Let the scrolled page draw through the transparent status bar. System icons stay above it.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
        if (light==newLight && color==c) {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = c
            return
        }
        light=newLight;color=c
        window.statusBarColor=Color.TRANSPARENT; window.navigationBarColor=c
        if (Build.VERSION.SDK_INT>=30) window.insetsController?.setSystemBarsAppearance(if(newLight) modernMask() else 0, modernMask())
        else window.decorView.systemUiVisibility=(window.decorView.systemUiVisibility and mask.inv()) or (if(newLight)mask else 0)
    }
    fun restore() {
        if(light==null)return
        WindowCompat.setDecorFitsSystemWindows(window, beforeFits)
        window.statusBarColor=beforeStatus;window.navigationBarColor=beforeNav
        if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = beforeStatusContrast
        if(Build.VERSION.SDK_INT>=30 && beforeLight!=null)window.insetsController?.setSystemBarsAppearance(beforeLight,modernMask())
        else window.decorView.systemUiVisibility=(window.decorView.systemUiVisibility and mask.inv()) or beforeFlags
        light=null;color=null;edgeApplied=false
    }
    @androidx.annotation.RequiresApi(30) private fun modernMask()=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS

    companion object {
        /** The part of the status bar/cutout that still overlaps this page, after any host offset. */
        fun statusInset(root: View): Int {
            val location = IntArray(2)
            val bars = ViewCompat.getRootWindowInsets(root)
                ?.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout())
            val top = if (bars != null) {
                root.getLocationInWindow(location)
                bars.top - location[1]
            } else {
                val visible = Rect()
                root.getWindowVisibleDisplayFrame(visible)
                root.getLocationOnScreen(location)
                visible.top - location[1]
            }
            return top.coerceIn(0, root.height)
        }
    }
}
