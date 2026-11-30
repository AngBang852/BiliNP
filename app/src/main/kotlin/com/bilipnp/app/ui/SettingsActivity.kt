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
    /** 独立 App 没有「日志」页，滑动顺序必须跳过 LOG，否则功能页→设置页要滑两次。 */
    private val appTabs=listOf(Tabs.Tab.HOME,Tabs.Tab.FEATURE,Tabs.Tab.SETTING)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState);UiPrefs.init(this)
        // DEBUG 自检：adb … --ez bilipnp.selftest true --el bilipnp.rpid <rpid>
        // 在模块进程内跑一遍游客复查链路（TLS + detail 精确匹配），结果只进 logcat。
        if (com.bilipnp.app.BuildConfig.DEBUG && intent?.getBooleanExtra("bilipnp.selftest", false) == true) {
            val rpid = intent.getLongExtra("bilipnp.rpid", 0L)
            Thread {
                val result = com.bilipnp.app.feature.roam.GuestCommentChecker.check(
                    com.bilipnp.app.feature.roam.GuestCommentChecker.Target(170001, 1, rpid),
                )
                android.util.Log.i("BiliNP-SelfTest", "guest check rpid=$rpid -> $result")
            }.also { it.isDaemon = true }.start()
        }
        // DEBUG 调试桥：向宿主进程的 ConfigReceiver 推一个布尔配置。
        // adb shell am start -n com.bilipnp.app/.ui.SettingsActivity \
        //   --ez bilipnp.setpref true --es bilipnp.key <key> --ez bilipnp.value true
        if (com.bilipnp.app.BuildConfig.DEBUG && intent?.getBooleanExtra("bilipnp.setpref", false) == true) {
            val key = intent.getStringExtra("bilipnp.key")
            val value = intent.getBooleanExtra("bilipnp.value", false)
            if (!key.isNullOrEmpty()) {
                val update = android.content.Intent(com.bilipnp.app.core.config.Prefs.ACTION_PREFS_UPDATE)
                    .setPackage(com.bilipnp.app.core.framework.HOST_PACKAGE)
                    .putExtra("key", key)
                    .putExtra("type", "bool")
                    .putExtra("value", value)
                sendBroadcast(update, com.bilipnp.app.core.config.Prefs.PERM_SYNC)
                android.util.Log.i("BiliNP-SelfTest", "setpref sent $key=$value")
            }
        }
        root=FrameLayout(this);body=SwipePagerFrame(this).apply {
            onSwipe = { direction ->
                val idx = appTabs.indexOf(current)
                val next = appTabs.getOrNull(idx + direction)
                if (next != null && next != current) { current = next; render() }
            }
            // 独立 App 没有 ShellView 的 previewPage；给相邻页一个带页名的占位页，
            // 松手后 render() 再构建真实页面。顺序用 appTabs（HOME/FEATURE/SETTING），
            // 不能直接用 Tabs.Tab.entries，否则中间夹着 LOG 会多滑一次。
            pageProvider = { direction ->
                val idx = appTabs.indexOf(current)
                val target = appTabs.getOrNull(idx + direction)
                if (target == null || target == current) null else previewPlaceholder(target)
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
    private fun previewPlaceholder(target: Tabs.Tab): View = FrameLayout(this).apply {
        setBackgroundColor(UiTheme.sheet(this@SettingsActivity))
        addView(
            NativeUi.text(
                this@SettingsActivity,
                when (target) {
                    Tabs.Tab.HOME -> "首页"
                    Tabs.Tab.FEATURE -> "功能"
                    Tabs.Tab.LOG -> "日志"
                    Tabs.Tab.SETTING -> "设置"
                },
                24f,
                NativeUi.Tone.MUTED,
                true,
            ),
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER),
        )
    }

    private fun render() {
        if(isFinishing||isDestroyed)return
        bars.apply();root.setBackgroundColor(UiTheme.sheet(this));dock.select(current);dock.refreshAppearance()
        val v:View=when(current){
            Tabs.Tab.SETTING -> {appearance?.close();AppearanceScreen(this, onVisualChange = {bars.apply();root.setBackgroundColor(UiTheme.sheet(this));dock.refreshAppearance()}).also{appearance=it}.build()}
            Tabs.Tab.HOME -> {
                // 独立 App 的首页与宿主内模块菜单首页复用同一套 OverviewScreen，
                // 字体/卡片/间距完全一致；只把宿主版本、激活状态、框架标签换成
                // 独立进程能拿到的数据。
                val svc=service
                val scoped=runCatching{svc?.scope?.contains(HOST_PACKAGE)==true}.getOrDefault(false)
                val hostVersion=runCatching{
                    @Suppress("DEPRECATION")
                    val p=packageManager.getPackageInfo(HOST_PACKAGE,0)
                    "${p.versionName} (${p.versionCode})"
                }.getOrNull() ?: "未安装"
                val fw=runCatching{svc?.frameworkName}.getOrNull()
                val env=SysInfoFields.frameworkVersion(fw,runCatching{svc?.frameworkVersion}.getOrNull())+
                    " · API "+SysInfoFields.frameworkApi(runCatching{svc?.apiVersion}.getOrNull())
                OverviewScreen.build(
                    this,
                    navigate = { current=it; render() },
                    hostVersion = hostVersion,
                    activeOverride = scoped,
                    frameworkLabel = fw,
                    environment = env,
                )
            }
            else -> {val (page,c)=NativeUi.page(this);c.addView(NativeUi.header(this,"功能",""))
                val card=NativeUi.card(this,"宿主功能");card.addView(NativeUi.text(this,"在哔哩哔哩中打开「设置 → 哔哩NP」管理功能。独立应用不会覆盖宿主配置。",15f));c.addView(card);page}
        }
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
