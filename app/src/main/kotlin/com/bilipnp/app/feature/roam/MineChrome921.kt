package com.bilipnp.app.feature.roam

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewTreeObserver
import androidx.recyclerview.widget.RecyclerView
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 我的页「设置图标」切换页面时缩放一下的修复（2026-12-02 用户反馈）。
 *
 * 现象：从其它底栏页切到「我的」时，右上角 `mine_day_night_setting`
 * （`MultipleThemeImageView`）会先缩小再弹回 1.0 —— 宿主自己的入场/主题切换缩放动画。
 *
 * 做法：主 Activity 前台时在 decorView 上挂 pre-draw，找到
 * `app:id/mine_day_night_setting`，把它的 `scaleX/scaleY` 压回 1.0 并取消正在跑的
 * ViewPropertyAnimator。只碰这一个图标（及其尺寸相近的直接父容器），不动其它视图。
 *
 * 开关口径与「我的页样式」一致：`K_MASTER + K_FEAT_ROAM`；关闭时完全不遍历。
 */
internal object MineChrome921 {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 205
    private const val SIG = "roam.mine_settings_icon_scale"
    private const val ACTIVITY = "tv.danmaku.bili.MainActivityV2"
    private const val SETTINGS_ACTIVITY = "com.bilibili.app.preferences.BiliPreferencesActivity"
    private const val ICON_ID = "mine_day_night_setting"
    private const val TOP_ID = "mine_top_view"
    private const val HEADER_ID = "main_top_layout"
    private const val PKG = "tv.danmaku.bili"

    private fun on(): Boolean = Prefs.bool(Prefs.K_MASTER)

    internal fun install(xp: XposedInterface, cl: ClassLoader, ctx: Context) {
        hookStart(xp, cl)
        val app = ctx.applicationContext as? Application
        if (app == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "no application context")
            return
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var decor: View? = null
            private var tree: ViewTreeObserver? = null
            private val draw = ViewTreeObserver.OnPreDrawListener { render(); true }

            private fun render() {
                if (!on()) return
                val root = decor ?: return
                for (name in arrayOf(ICON_ID, TOP_ID, HEADER_ID)) {
                    val id = root.resources.getIdentifier(name, "id", PKG)
                    if (id == 0) continue
                    val view = root.findViewById<View>(id) ?: continue
                    reset(view)
                }
                // 我的页列表的 item 动画会在页面切换/重新绑定时缩放「设置」行的图标。
                val rvId = root.resources.getIdentifier("mine_recycle", "id", PKG)
                if (rvId != 0) {
                    val rv = root.findViewById<View>(rvId) as? RecyclerView
                    if (rv != null && rv.itemAnimator != null) {
                        rv.itemAnimator = null
                        Logger.i("roam", "mine recycle itemAnimator disabled")
                    }
                }
            }

            private fun reset(view: View) {
                if (view.scaleX == 1f && view.scaleY == 1f) return
                Logger.d(
                    "roam",
                    "mine chrome reset ${view.javaClass.simpleName} scale=${view.scaleX},${view.scaleY}",
                )
                runCatching { view.animate().cancel() }
                view.scaleX = 1f
                view.scaleY = 1f
            }

            override fun onActivityResumed(activity: Activity) {
                if (activity.javaClass.name != ACTIVITY) return
                clearSharedElement(activity)
                decor = activity.window.decorView
                tree = decor?.viewTreeObserver?.also { it.addOnPreDrawListener(draw) }
                render()
            }

            override fun onActivityPaused(activity: Activity) {
                if (decor !== activity.window.peekDecorView()) return
                tree?.takeIf { it.isAlive }?.removeOnPreDrawListener(draw)
                tree = null
                decor = null
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity.javaClass.name == SETTINGS_ACTIVITY) {
                    clearSharedElement(activity)
                }
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
        HookRegistry.register(F, SITE, SIG, true, true, "force mine settings icon scale=1")
    }

    /**
     * 设置页返回时宿主用共享元素过渡把设置图标从设置页缩回「我的」页。
     * 关掉主 Activity / 设置 Activity 的 shared element 四条过渡，图标就不再被 GhostView 缩放。
     */
    private fun clearSharedElement(activity: Activity) {
        runCatching {
            val window = activity.window
            window.sharedElementEnterTransition = null
            window.sharedElementExitTransition = null
            window.sharedElementReturnTransition = null
            window.sharedElementReenterTransition = null
        }
    }

    /**
     * 真正的入口：启动设置页时**不带 ActivityOptions**，只取消 shared element 过渡，
     * 保留宿主自己的进入/退出页面动画。只对 `BiliPreferencesActivity` 生效。
     */
    private fun hookStart(xp: XposedInterface, cl: ClassLoader) {
        val bundle = Bundle::class.java
        val intent = Intent::class.java
        for ((name, params) in listOf(
            "startActivity" to arrayOf<Class<*>>(intent, bundle),
            "startActivityForResult" to arrayOf<Class<*>>(intent, Integer.TYPE, bundle),
        )) {
            val method = runCatching { Activity::class.java.getMethod(name, *params) }.getOrNull() ?: continue
            runCatching {
                xp.hook(method)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "$SIG#$name"))
                    .intercept { chain ->
                        val target = (chain.getArg(0) as? Intent)?.component?.className
                        if (on() && target == SETTINGS_ACTIVITY) {
                            Logger.i("roam", "mine chrome stripped settings transition options")
                            if (params.size == 2) {
                                chain.proceed(arrayOf(chain.getArg(0), null))
                            } else {
                                chain.proceed(arrayOf(chain.getArg(0), chain.getArg(1), null))
                            }
                        } else {
                            chain.proceed()
                        }
                    }
            }
        }
    }
}
