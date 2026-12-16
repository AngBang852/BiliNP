package com.bilipnp.app.feature.adblock

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
/**
 * 搜索页「移除反馈按钮」。
 *
 * 搜索页底部有一个「反馈」胶囊按钮（图标 + 文字），不是固定 id 的原生控件，
 * 因此按**文本 + 父容器**隐藏：pre-draw 时遍历 decorView，找到 `text == "反馈"`
 * TextView，连同它的直接父容器（图标 + 文字的小胶囊）一起 GONE。
 *
 * 只在 `BiliMainSearchActivity` 前台时挂监听；开关关闭时不遍历、不改任何视图。
 */
internal object SearchChrome921 {

    private const val F = HookRegistry.FEATURE_ADBLOCK
    private const val SITE = 69
    private const val SIG = "adblock.search.hide_feedback"
    private const val SEARCH_ACTIVITY = "com.bilibili.search2.main.BiliMainSearchActivity"

    private fun on(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_FEEDBACK)

    internal fun install(xp: IHookBridge, cl: ClassLoader, ctx: Context) {
        val app = ctx.applicationContext as? Application
        if (app == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "no application context")
            return
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var decor: View? = null
            private var tree: ViewTreeObserver? = null
            private var hidden = 0
            private val draw = ViewTreeObserver.OnPreDrawListener { render(); true }

            // ★ 2026-12-16 性能第五轮：pre-draw 每帧都会跑，walk 全树 60 次/秒纯属白烧。
            //   隐藏是「持续压住」，300ms 兜底一次足够（宿主重建后最多 300ms 补上）。
            private var lastRenderAt = 0L

            private fun render() {
                if (!on()) return
                val root = decor ?: return
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastRenderAt < 300L) return
                lastRenderAt = now
                hidden = walk(root)
            }

            override fun onActivityResumed(activity: Activity) {
                if (activity.javaClass.name != SEARCH_ACTIVITY) return
                decor = activity.window.decorView
                lastRenderAt = 0L
                tree = decor?.viewTreeObserver?.also { it.addOnPreDrawListener(draw) }
                render()
                if (hidden > 0) Logger.i("adblock", "search chrome: feedback hidden=$hidden")
            }

            override fun onActivityPaused(activity: Activity) {
                if (decor !== activity.window.peekDecorView()) return
                tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(draw)
                tree = null
                decor = null
                hidden = 0
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
        HookRegistry.register(F, SITE, SIG, true, true, "hide feedback pill by text")
    }

    /** 返回本次隐藏的反馈按钮数量；遍历很浅，搜索页控件树只有几十个节点。 */
    private fun walk(view: View?): Int {
        if (view == null || view.visibility == View.GONE) return 0
        var count = 0
        if (view is TextView && view.text?.toString() == "反馈") {
            val parent = view.parent as? ViewGroup
            val target: View = if (parent != null && parent.childCount <= 4) parent else view
            if (target.visibility != View.GONE) {
                target.visibility = View.GONE
                count++
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) count += walk(view.getChildAt(i))
        }
        return count
    }
}
