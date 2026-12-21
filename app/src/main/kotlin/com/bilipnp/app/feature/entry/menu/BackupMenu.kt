package com.bilipnp.app.feature.entry.menu

import android.app.Activity
import android.content.Context
import com.bilipnp.app.core.framework.HOST_PACKAGE
import com.bilipnp.app.core.util.HostActivity
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.ui.nativeui.MenuBackupActions

/** Legacy menu/bookmarks point to the exact same explicit-document operations as the settings tab.
 * There is deliberately no fallback to a previously selected file or legacy asset extraction path. */
internal object BackupMenu {
    fun fill(screen:Any,ctx:Context,cl:ClassLoader) {
        MenuKit.section(screen,ctx,cl,"配置") {
            it(PrefKit.infoRowClickable(ctx,cl,"导出配置","保存一份可迁移的哔哩NP设置") { doExport(ctx) })
            it(PrefKit.infoRowClickable(ctx,cl,"导入配置","选择文件，预览后决定是否应用") { startImportUI(ctx) })
            it(PrefKit.infoRowClickable(ctx,cl,"清空配置","单独确认后恢复可迁移配置的默认值") { startResetUI(ctx) })
        }
    }
    private fun fromHost(ctx:Context, run:(Activity)->Unit):String {
        val a=HostActivity.usable(HostActivity.unwrap(ctx))?.takeIf { it.packageName!=com.bilipnp.app.BuildConfig.APPLICATION_ID }
        if(a==null){MenuKit.toast(ctx,"请从哔哩哔哩设置打开配置菜单。");return "当前没有宿主设置页面"}
        run(a);return "请按系统或菜单提示继续"
    }
    fun doExport(ctx:Context):String=fromHost(ctx,MenuBackupActions::requestExport)
    fun doImport(ctx:Context):String=startImportUI(ctx)
    fun startImportUI(ctx:Context):String=fromHost(ctx){MenuBackupActions.requestImport(it)}
    fun startResetUI(ctx:Context):String=fromHost(ctx){MenuBackupActions.requestClear(it)}
}

