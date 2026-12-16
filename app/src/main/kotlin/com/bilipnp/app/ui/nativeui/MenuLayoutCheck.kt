package com.bilipnp.app.ui.nativeui

import android.graphics.Rect
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView

/** Debug APK acceptance: only geometry of known, public menu controls. No text input, setting values or user content. */
internal class MenuLayoutCheck(private val surface: ViewGroup) : ViewTreeObserver.OnGlobalLayoutListener {
    private var prev=""
    private val rect=Rect()
    private val tick=Runnable { inspect() }
    fun attach() { if (com.bilipnp.app.core.util.DebugMode.on) { surface.viewTreeObserver.addOnGlobalLayoutListener(this); onGlobalLayout() } }
    fun close() { surface.removeCallbacks(tick); if(surface.viewTreeObserver.isAlive) surface.viewTreeObserver.removeOnGlobalLayoutListener(this) }
    override fun onGlobalLayout() { surface.removeCallbacks(tick); surface.postDelayed(tick,100L) }
    private fun inspect() {
        if(!surface.isShown || surface.height==0)return
        val out=linkedMapOf<String,String>(); val bounds=Rect();surface.getGlobalVisibleRect(bounds)
        fun walk(v: View) {
            if(v.visibility!=View.VISIBLE)return
            val label=(v as? TextView)?.text?.takeIf { it.length<14 }?.toString().orEmpty()
            val alt=v.contentDescription?.takeIf { it.length<18 }?.toString().orEmpty()
            val code=when {
                alt.contains("关闭菜单") || alt=="关闭" -> "x"
                label=="已激活" || label=="未激活" -> "active"
                label=="模块版本" -> "vModule"
                label=="宿主版本" -> "vHost"
                label=="播放器" || label=="页面净化" && v.isClickable -> if(label=="播放器") "player" else "category"
                alt=="搜索设置项" || alt=="搜索功能" -> "search"
                label=="运行日志" || alt=="运行日志" -> "runTab"
                label=="崩溃日志" || alt=="崩溃日志" -> "crashTab"
                alt=="筛选" -> "filters"
                alt=="搜索标签或日志正文" -> "logSearch"
                label=="全部等级" || label=="全部级别" -> "levels"
                label=="主题与配色" || alt.startsWith("主题与配色，") || label=="主题模式" || alt.startsWith("主题模式") -> "themeSection"
                alt.startsWith("日志操作") || label=="更多" -> "more"
                label=="浅色" -> "light"
                label=="深色" -> "dark"
                label=="随系统" || label=="跟随系统" -> "system"
                label=="界面风格" || v.tag=="settings:ui-style" -> "uiStyle"
                label=="导出配置" || label=="导出设置" -> "exportConfig"
                label=="导入配置" || label=="导入设置" -> "importConfig"
                label=="清空配置" || label=="清除配置" -> "clearConfig"
                alt.startsWith("跳到当前结果顶部") || alt=="回到顶部" -> "jumpTop"
                alt.startsWith("跳到当前结果底部") || alt=="回到底部" -> "jumpBottom"
                label.contains("页面过渡") || label.contains("页面切换") -> "motionStyle"
                label.contains("底栏样式") || label.contains("底栏模式") || label.contains("导航栏模式") || label.contains("导航栏样式") -> "dockStyle"
                label=="备份与恢复" || label=="备份与还原" || label=="配置备份与恢复" -> "backup"
                label=="字幕样式" -> "subtitle"
                label.startsWith("返回上") || label.contains("返回上一") -> "up"
                label=="首页" || label=="主页" || alt=="首页" -> "home"
                label=="功能" || alt=="功能" -> "feature"
                label=="日志" || alt=="日志" -> "log"
                label=="设置" || alt=="设置" -> "settings"
                else -> null
            }
            if(code!=null && v.getGlobalVisibleRect(rect) && rect.width()>0 && rect.height()>0) {
                val key=if(rect.centerY()>bounds.top+bounds.height()*.82f && code in setOf("home","feature","log","settings")) "dock.$code" else code
                val point=IntArray(2);v.getLocationOnScreen(point)
                out[key]="${point[0]+v.width/2},${point[1]+v.height/2}"
            }
            if(v is ViewGroup) for(i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(surface);val msg=out.entries.joinToString(" "){"${it.key}=${it.value}"}
        if(msg.isNotBlank() && msg!=prev){prev=msg;Log.i("BiliNP-MenuTest","layout $msg")}
    }
}
