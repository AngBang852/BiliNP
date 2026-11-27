package com.bilipnp.app.ui

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.framework.ModuleInfo
import com.bilipnp.app.core.framework.SysInfoFields
import com.bilipnp.app.ui.nativeui.*
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.lang.ref.WeakReference

/** Standalone status App uses the same no-image native theme. Never reads or replaces the host's preferences. */
class SettingsActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var body: SwipePagerFrame
    private lateinit var dock: DockBar
    private var appearance: AppearanceScreen?=null
    private val bars by lazy { MenuSystemBars(window) }
    private lateinit var motion:NativePageMotion
    private var lastTab:Tabs.Tab?=null
    private var current=Tabs.Tab.HOME
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState);UiPrefs.init(this)
        root=FrameLayout(this);body=SwipePagerFrame(this).apply {
            onSwipe = { direction ->
                val next = Tabs.Tab.entries.getOrNull(current.ordinal + direction)
                if (next != null && next != current) { current = next; render() }
            }
        };root.addView(body,FrameLayout.LayoutParams(-1,-1))
        motion=NativePageMotion(body);if(Build.VERSION.SDK_INT>=29)root.isForceDarkAllowed=false
        dock=DockBar(this,listOf(Tabs.Tab.HOME,Tabs.Tab.FEATURE,Tabs.Tab.SETTING)){current=it;render()}
        val bar=dock.build();val lp=FrameLayout.LayoutParams(-1,NativeUi.px(this,64),Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        root.addView(bar,lp);val loc=IntArray(2)
        fun geometry() {
            if(root.width==0)return
            root.getLocationOnScreen(loc)
            val bars=if(Build.VERSION.SDK_INT>=30)windowManager.currentWindowMetrics.windowInsets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout()) else null
            val top=((bars?.top ?: 0)-loc[1]).coerceIn(0,NativeUi.px(this,72));val nav=(bars?.bottom?:0)
            val total=if(Build.VERSION.SDK_INT>=30)windowManager.currentWindowMetrics.bounds.height() else loc[1]+root.height
            val bottom=(loc[1]+root.height-(total-nav)).coerceIn(0,NativeUi.px(this,60))
            if(body.paddingTop!=top||body.paddingBottom!=bottom)body.setPadding(0,top,0,bottom)
            val mode=StyleOptions.dockMode(this)
            val w=if(mode==StyleOptions.DOCKED) root.width else (root.width*.84f).toInt().coerceAtMost(NativeUi.px(this,400))
            bar.visibility=if(mode==StyleOptions.HIDDEN)View.GONE else View.VISIBLE
            val margin=if(mode==StyleOptions.DOCKED) bottom else bottom+NativeUi.px(this,12)
            if(lp.width!=w||lp.bottomMargin!=margin){lp.width=w;lp.bottomMargin=margin;bar.layoutParams=lp}
        }
        root.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> geometry() };root.setOnApplyWindowInsetsListener{v,i->v.post{geometry()};i}
        setContentView(root);active=WeakReference(this);runCatching { bindOnce() };render()
    }
    private fun render() {
        if(isFinishing||isDestroyed)return
        bars.apply();root.setBackgroundColor(UiTheme.sheet(this));dock.select(current);dock.refreshAppearance()
        val v:View=if(current==Tabs.Tab.SETTING){appearance?.close();AppearanceScreen(this, onVisualChange = {bars.apply();root.setBackgroundColor(UiTheme.sheet(this));dock.refreshAppearance()}).also{appearance=it}.build()}
        else {val (page,c)=NativeUi.page(this);c.addView(NativeUi.header(this,if(current==Tabs.Tab.HOME)"哔哩NP" else "功能",""))
            if(current==Tabs.Tab.HOME){val svc=service;val scoped=runCatching{svc?.scope?.contains(HOST_PACKAGE)==true}.getOrDefault(false)
                val palette=ActivationPalette.forState(scoped,UiTheme.isDark(this));val status=NativeUi.card(this)
                status.background=android.graphics.drawable.GradientDrawable().apply{cornerRadius=NativeUi.px(this@SettingsActivity,22).toFloat();setColor(palette.surface)}
                status.addView(NativeUi.text(this,if(scoped)"已激活" else "未激活",19f,bold=true).apply{setTextColor(palette.text)});status.addView(NativeUi.note(this,"模块版本 ${ModuleInfo.VERSION}").apply{setTextColor(palette.text)});c.addView(status)
                val info=NativeUi.card(this,"设备信息");val host=runCatching{packageManager.getPackageInfo(HOST_PACKAGE,0).versionName}.getOrNull()?:"未安装"
                val rows=listOf("宿主版本" to host,"加载环境" to SysInfoFields.frameworkVersion(runCatching{svc?.frameworkName}.getOrNull(),runCatching{svc?.frameworkVersion}.getOrNull()),"框架 API" to SysInfoFields.frameworkApi(runCatching{svc?.apiVersion}.getOrNull()),"构建时间" to SysInfoFields.buildTime(this),"设备型号" to SysInfoFields.deviceModel(),"安卓版本" to SysInfoFields.deviceAndroid())
                rows.forEachIndexed { i,(label,value)->if(i>0)info.addView(NativeUi.divider(this));info.addView(NativeUi.text(this,label,15f));info.addView(NativeUi.note(this,value)) }; c.addView(info)
            }else{val card=NativeUi.card(this,"宿主功能");card.addView(NativeUi.text(this,"在哔哩哔哩中打开「设置 → 哔哩NP」管理功能。独立应用不会覆盖宿主配置。",15f));c.addView(card)};page}
        val previous=lastTab;val kind=if(previous!=null && previous!=current)NativePageMotion.Kind.TAB else NativePageMotion.Kind.NONE
        motion.swap(v,kind,previous==null || current.ordinal>previous.ordinal,UiPrefs.motionOn(),StyleOptions.pageMotion(this).uppercase(java.util.Locale.ROOT));dock.setBackdropSource(v);lastTab=current
    }
    override fun onDestroy(){if(active?.get()===this)active=null;appearance?.close();motion.clear();dock.close();bars.restore();root.removeAllViews();super.onDestroy()}
    private companion object {
        private var active:WeakReference<SettingsActivity>?=null
        @Volatile private var service:XposedService?=null
        private var bound=false
        private fun bindOnce(){if(bound)return;XposedServiceHelper.registerListener(object:XposedServiceHelper.OnServiceListener{
            override fun onServiceBind(s:XposedService){service=s;notifyHome()}
            override fun onServiceDied(s:XposedService){service=null;notifyHome()}
        });bound=true}
        private fun notifyHome(){active?.get()?.let{it.runOnUiThread{if(it.current==Tabs.Tab.HOME)it.render()}}}
    }
}
