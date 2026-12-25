package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.bilipnp.app.core.framework.FrameworkInfo
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.framework.ModuleInfo
import com.bilipnp.app.core.framework.SysInfoFields

/** Material-style module status banner followed by labelled information groups. All data belongs to BiliNP. */
internal object OverviewScreen {
    /** 模块自身包名：独立 App 进程里 ctx.packageName 就是它。 */
    private const val MODULE_PACKAGE = "com.bilipnp.app"
    /**
     * @param hostVersion 独立 App 里 `ctx.packageName` 是模块自己，必须显式传入 B站版本；
     *                    宿主内菜单传 null 时沿用原来的 `ctx.packageName` 读取。
     * @param activeOverride 独立 App 用 XposedService 的 scope 判定是否激活，宿主内用 HookRegistry。
     * @param frameworkLabel 独立 App 里 FrameworkInfo 未必有宿主内的绑定状态，允许显式覆盖。
     * @param updateNotice 非空 = 顶部显示一条「发现新版本」提示（由 `UpdateCenter` 的缓存结论拼好传入）。
     *                     宿主内菜单不传 —— 更新检查只在模块 App 进程里做。
     */
    fun build(
        ctx: Context,
        navigate: (Tabs.Tab)->Unit,
        hostVersion: String? = null,
        activeOverride: Boolean? = null,
        frameworkLabel: String? = null,
        environment: String? = null,
        statusInset: Int = 0,
        sharedActions: Boolean = true,
        onSupportedVersions: (() -> Unit)? = null,
        updateNotice: String? = null,
        announcementNotice: String? = null,
        onAnnouncement: (() -> Unit)? = null,
    ): FadeHeaderScaffold {
        val mi=UiTheme.isMiuix(ctx)
        val (scroll,column)=NativeUi.page(ctx)
        val root = FadeHeaderScaffold(ctx, scroll, scroll,
            FeatureOverview.header(ctx, "哔哩NP", "让每一次打开，都更合心意", null, sharedActions), statusInset)
        fun dp(v:Int)=NativeUi.px(ctx,v)
        fun gap(v:Int)=column.addView(View(ctx),LinearLayout.LayoutParams(1,dp(v)))
        fun group(label:String){ gap(16);column.addView(NativeUi.text(ctx,label,13f,if(mi) NativeUi.Tone.MUTED else NativeUi.Tone.ACCENT,true).apply { setPadding(dp(4),0,0,dp(7)) }) }
        gap(10)
        val active=activeOverride ?: (HookRegistry.stats().first>0 || FrameworkInfo.bound)
        val palette=ActivationPalette.forState(active,UiTheme.isDark(ctx))
        val banner=NativeUi.row(ctx).apply { minimumHeight=dp(if(mi) 92 else 82);setPadding(dp(18),dp(10),dp(16),dp(10));background=GradientDrawable().apply{cornerRadius=dp(if(mi) 24 else 22).toFloat();setColor(palette.surface)} }
        banner.addView(object: View(ctx){val pen=Paint(Paint.ANTI_ALIAS_FLAG).apply{style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND;strokeJoin=Paint.Join.ROUND};val check=Path()
            override fun onDraw(c:Canvas){val r=minOf(width,height)/2f;pen.color=palette.text;pen.strokeWidth=r*.14f;c.drawCircle(r,r,r*.88f,pen)
                if(active){check.reset();check.moveTo(r*.55f,r);check.lineTo(r*.88f,r*1.30f);check.lineTo(r*1.49f,r*.68f);c.drawPath(check,pen)}else {c.drawLine(r*.66f,r*.66f,r*1.34f,r*1.34f,pen);c.drawLine(r*1.34f,r*.66f,r*.66f,r*1.34f,pen)}}
        },LinearLayout.LayoutParams(dp(30),dp(30)))
        banner.addView(LinearLayout(ctx).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(15),0,dp(8),0)
            addView(NativeUi.text(ctx,if(active) "已激活" else "未激活",18f,bold=true).apply {setTextColor(palette.text)}); addView(NativeUi.text(ctx,"模块版本 ${ModuleInfo.VERSION}",13f,NativeUi.Tone.MUTED).apply {setTextColor(palette.text)})
        },LinearLayout.LayoutParams(0,-2,1f))
        val chipText=frameworkLabel ?: if(FrameworkInfo.bound) FrameworkInfo.injectionName else "未连接"
        if(chipText.isNotBlank()) banner.addView(NativeUi.text(ctx,chipText,11f,bold=true).apply{
            background=GradientDrawable().apply{cornerRadius=dp(6).toFloat();setColor(palette.chip)};setTextColor(palette.onChip);setPadding(dp(8),dp(4),dp(8),dp(4))})
        column.addView(banner,LinearLayout.LayoutParams(-1,-2));
        // 未读公告提示条：点击弹公告全文（没有回调时退回设置页）。
        if (!announcementNotice.isNullOrBlank()) {
            val notice = NativeUi.card(ctx).apply {
                minimumHeight = dp(54); gravity = Gravity.CENTER_VERTICAL
                foreground = UiTheme.rowRipple(ctx)
                setOnClickListener { onAnnouncement?.invoke() ?: navigate(Tabs.Tab.SETTING) }
                addView(NativeUi.text(ctx, announcementNotice, 14f, NativeUi.Tone.ACCENT, true))
            }
            column.addView(notice, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(8) })
        }
        // 「发现新版本」提示条：只在有缓存结论时出现，点击进设置页看更新内容与下载入口。
        //   刻意不做成弹窗 —— 提示不该打断用户打开 App 的目的。
        if (!updateNotice.isNullOrBlank()) {
            val notice = NativeUi.card(ctx).apply {
                minimumHeight = dp(54); gravity = Gravity.CENTER_VERTICAL
                foreground = UiTheme.rowRipple(ctx)
                setOnClickListener { navigate(Tabs.Tab.SETTING) }
                addView(NativeUi.text(ctx, updateNotice, 14f, NativeUi.Tone.ACCENT, true))
            }
            column.addView(notice, LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(8) })
        }
        group("设备信息")
        @Suppress("DEPRECATION") val host=hostVersion ?: runCatching {val p=ctx.packageManager.getPackageInfo(ctx.packageName,0);"${p.versionName} (${p.versionCode})"}.getOrDefault("未读取")
        val env = environment ?: "${SysInfoFields.frameworkVersion(FrameworkInfo.injectionName,FrameworkInfo.injectionVersion)} · API ${SysInfoFields.frameworkApi(FrameworkInfo.injectionApi)}"
        val fields=listOf("宿主版本" to host,"模块版本" to ModuleInfo.VERSION,"构建时间" to SysInfoFields.buildTime(ctx),"设备型号" to SysInfoFields.deviceModel(),
            "安卓版本" to SysInfoFields.deviceAndroid(),"加载环境" to env,"系统架构" to SysInfoFields.deviceAbi())
        fields.forEachIndexed { i,(title,value)-> val row=LinearLayout(ctx).apply{
            orientation=if(mi) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL
            minimumHeight=dp(if(mi) 58 else 63);setPadding(dp(18),dp(8),dp(16),dp(8))
            val a=dp(if(i==0) (if(mi) 22 else 18) else if(mi) 0 else 5).toFloat();val b=dp(if(i==fields.lastIndex) (if(mi) 22 else 18) else if(mi) 0 else 5).toFloat()
            background=GradientDrawable().apply{cornerRadii=floatArrayOf(a,a,a,a,b,b,b,b);setColor(UiTheme.container(ctx))}
            if(mi){addView(NativeUi.text(ctx,title,15f),LinearLayout.LayoutParams(0,-2,1f));addView(NativeUi.text(ctx,value,13f,NativeUi.Tone.MUTED).apply {gravity=Gravity.END},LinearLayout.LayoutParams(0,-2,1.45f))}
            else {addView(NativeUi.text(ctx,title,16f));addView(NativeUi.text(ctx,value,13f,NativeUi.Tone.MUTED))}
        };if(mi && i>0){column.addView(View(ctx).apply{setBackgroundColor(UiTheme.sectionDivider(ctx))},LinearLayout.LayoutParams(-1,1).apply {marginStart=dp(18);marginEnd=dp(16)})}
          column.addView(row,LinearLayout.LayoutParams(-1,-2).apply{if(i>0 && !mi) topMargin=dp(2)}) }
        group("版本支持");val settings=NativeUi.card(ctx).apply{minimumHeight=dp(54);gravity=Gravity.CENTER_VERTICAL;setOnClickListener{ if (onSupportedVersions != null) onSupportedVersions() else navigate(Tabs.Tab.SETTING) };foreground=UiTheme.rowRipple(ctx)
            addView(NativeUi.text(ctx,"查看支持的版本",16f))}
        column.addView(settings,LinearLayout.LayoutParams(-1,-2))
        // 2026-12-25：补丁版可以「去掉桌面图标」（manifest 摘掉 LAUNCHER category），
        //   桌面点不到，只能从模块 App 进。这里给一条固定入口，模块自身进程才显示
        //   （宿主内菜单里 ctx 是宿主，点了也没有意义）。
        if (ctx.packageName == MODULE_PACKAGE) {
            val target = com.bilipnp.app.patcher.PatchController.lastPatchedPackage(ctx)
                .ifBlank { com.bilipnp.app.core.framework.HOST_PACKAGE }
            val launchIntent = runCatching {
                com.bilipnp.app.core.util.HostLaunch.intent(
                    ctx, target, android.content.Intent.FLAG_ACTIVITY_NEW_TASK, bestEffort = true,
                )
            }.getOrNull()
            if (launchIntent != null) {
                gap(16)
                column.addView(NativeUi.text(ctx, "快捷入口", 13f,
                    if (mi) NativeUi.Tone.MUTED else NativeUi.Tone.ACCENT, true).apply { setPadding(dp(4),0,0,dp(7)) })
                val entry = NativeUi.card(ctx).apply {
                    minimumHeight = dp(54); gravity = Gravity.CENTER_VERTICAL
                    foreground = UiTheme.rowRipple(ctx)
                    setOnClickListener {
                        runCatching { ctx.startActivity(launchIntent) }.onFailure {
                            android.widget.Toast.makeText(ctx, "打不开 $target，可能没安装", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                    addView(NativeUi.text(ctx, "打开哔哩哔哩", 16f))
                }
                column.addView(entry, LinearLayout.LayoutParams(-1, -2))
                column.addView(
                    NativeUi.note(ctx, "补丁版去掉桌面图标后，从这里进入（当前目标：$target）"),
                    LinearLayout.LayoutParams(-1, -2),
                )
            }
        }
        return root
    }
}
