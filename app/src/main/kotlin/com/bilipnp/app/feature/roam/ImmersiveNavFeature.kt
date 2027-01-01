package com.bilipnp.app.feature.roam

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger

/**
 * 「沉浸小白条」（2027-01-01，美化页开关 [Prefs.K_ROAM_IMMERSIVE_NAV]）：
 * 让宿主**所有页面**的手势导航条区域都沉浸（不只是首页底栏那一块）。
 *
 * 做法（对每个 Activity 的 Window，幂等）：
 *  - 导航条透明 + 关闭系统对比度遮罩（API 29+）；
 *  - `decorView.systemUiVisibility` 加 `LAYOUT_HIDE_NAVIGATION | LAYOUT_STABLE`：
 *    内容布局延伸到导航条后面（状态栏区域不受影响）；
 *  - 把 `android.R.id.content` 的 paddingBottom（AppCompat 按导航条高度设的 84px）收掉，
 *    内容根视图自然铺到屏幕底（UnitedBizDetailsActivity 等页面实测就是这一层挡着）。
 *
 * 覆盖范围：`Activity#onResume` 与 `Activity#onWindowFocusChanged(true)` 对所有宿主 Activity 生效；
 * 首页（MainActivityV2）另有底栏绑定里每帧的 onPreDraw 纠偏，覆盖宿主改回 navigationBarColor 的情况。
 * 关闭开关时按保存的原始值还原（paddingBottom / systemUiVisibility / navigationBarColor）。
 */
internal object ImmersiveNavFeature {
    private const val SITE_RESUME = 261
    private const val SITE_FOCUS = 262
    private const val SITE_COMPOSE = 263
    private const val SIG_RESUME = "roam.immersive_nav(Activity#onResume)"
    private const val SIG_FOCUS = "roam.immersive_nav(Activity#onWindowFocusChanged)"
    private const val SIG_COMPOSE = "roam.immersive_nav(AndroidComposeView#onApplyWindowInsets)"
    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    private class Saved(
        val paddingBottom: Int,
        val flags: Int,
        val navColor: Int,
        val contrast: Boolean,
        val clipToPadding: Boolean,
    )

    private val saved = java.util.WeakHashMap<Activity, Saved>()
    @Volatile
    private var applyLog = 0

    fun enabled(): Boolean = runCatching { Prefs.bool(Prefs.K_ROAM_IMMERSIVE_NAV) }.getOrDefault(false)

    fun install(xp: IHookBridge, cl: ClassLoader) {
        if (!installed.compareAndSet(false, true)) return
        hookResume(xp)
        hookFocus(xp)
        hookComposeInsets(xp, cl)
        Logger.i("roam", "immersive_nav installed (switch=${enabled()})")
    }

    /**
     * 动画 / 影视等页是 Compose（`app:id/cvContainer` → AndroidComposeView），底部内边距来自
     * Compose 读到的导航条 insets（实测内容停在 3042 = 屏幕底 − 84 − 42）。
     * Compose 的 insets 由 `AndroidComposeView.getInsetsWatcher()` 返回的 WindowInsetsHolder
     * （`androidx.compose.ui.layout.f0`，实现 OnApplyWindowInsetsListener）持有；
     * 钩它的 `onApplyWindowInsets(View, WindowInsetsCompat)`：开关开着时把导航条 / 系统栏的
     * 底部 inset 清零，Compose 页面就不再把内容顶在小白条上面。
     */
    private fun hookComposeInsets(xp: IHookBridge, cl: ClassLoader) {
        val holderCls = runCatching {
            val cv = Class.forName("androidx.compose.ui.platform.AndroidComposeView", false, cl)
            cv.getDeclaredMethod("getInsetsWatcher").returnType
        }.getOrNull()
        // 不能直接 getDeclaredMethod(..., WindowInsetsCompat::class.java)：模块里的 androidx.core
        // 与宿主的不是同一个 ClassLoader 的类，参数类型对不上 → 按名字 + 参数个数找。
        // 要钩的不止 onApplyWindowInsets：insets 动画（滚动时 app bar 收放 / 系统栏变化）回来走
        // onProgress，另有一个 d(WindowInsetsCompat) 的落库 setter，漏掉任何一个都会把清零结果冲掉
        // （实测：装上后第一次有效，滑一下又回到 3084 截止）。
        val targets = holderCls?.declaredMethods?.filter { m ->
            !java.lang.reflect.Modifier.isStatic(m.modifiers) && (
                (m.name == "onApplyWindowInsets" && m.parameterCount == 2) ||
                    (m.name == "onProgress" && m.parameterCount == 2) ||
                    (m.name == "d" && m.parameterCount == 1 && m.parameterTypes[0].name.contains("WindowInsetsCompat"))
                )
        } ?: emptyList()
        if (targets.isEmpty()) {
            HookRegistry.register(HookRegistry.FEATURE_ROAM, SITE_COMPOSE, SIG_COMPOSE, false, false, "Compose insets holder methods not found")
            return
        }
        for (m in targets) {
            val sig = SIG_COMPOSE + "#" + m.name + "/" + m.parameterCount
            val armed = runCatching {
                xp.hook(m)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE_COMPOSE, sig))
                    .intercept { chain ->
                        if (enabled()) {
                            val args = chain.args
                            for (i in args.indices) {
                                val a = args[i] ?: continue
                                if (a.javaClass.name.contains("WindowInsetsCompat")) {
                                    val mod = zeroNavBottomReflect(a)
                                    if (mod != null) {
                                        val newArgs = args.toTypedArray()
                                        newArgs[i] = mod
                                        return@intercept chain.proceed(newArgs)
                                    }
                                }
                            }
                        }
                        chain.proceed()
                    }
                true
            }.getOrElse { false }
            HookRegistry.register(
                HookRegistry.FEATURE_ROAM, SITE_COMPOSE, sig, true, armed,
                if (armed) "Compose WindowInsetsHolder#${m.name} -> zero nav bottom" else "hook() rejected",
            )
        }
    }

    /** 用宿主 ClassLoader 的 WindowInsetsCompat 反射构造一份「导航条底部为 0」的新 insets。 */
    private fun insetsInt(o: Any, name: String): Int = o.javaClass.getField(name).getInt(o)

    private fun zeroNavBottomReflect(wic: Any): Any? = runCatching {
        val cls = wic.javaClass
        val loader = cls.classLoader
        val typeCls = Class.forName("androidx.core.view.WindowInsetsCompat\$Type", false, loader)
        val navType = typeCls.getMethod("navigationBars").invoke(null) as Int
        val getInsets = cls.getMethod("getInsets", Int::class.javaPrimitiveType)
        val nav = getInsets.invoke(wic, navType) ?: return null
        val insetsCls = nav.javaClass
        if (insetsInt(nav, "bottom") <= 0) return null
        val builderCls = Class.forName("androidx.core.view.WindowInsetsCompat\$Builder", false, loader)
        val builder = builderCls.getConstructor(cls).newInstance(wic)
        val setInsets = builderCls.getMethod("setInsets", Int::class.javaPrimitiveType, insetsCls)
        val of = insetsCls.getMethod(
            "of", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
        )
        setInsets.invoke(builder, navType, of.invoke(null, 0, 0, 0, 0))
        for (name in arrayOf("systemBars", "systemGestures", "mandatorySystemGestures", "tappableElement")) {
            val t = typeCls.getMethod(name).invoke(null) as Int
            val i = getInsets.invoke(wic, t) ?: continue
            if (insetsInt(i, "bottom") > 0) {
                setInsets.invoke(
                    builder, t,
                    of.invoke(null, insetsInt(i, "left"), insetsInt(i, "top"), insetsInt(i, "right"), 0),
                )
            }
        }
        builderCls.getMethod("build").invoke(builder)
    }.getOrNull()

    private fun hookResume(xp: IHookBridge) {
        val m = runCatching { Activity::class.java.getDeclaredMethod("onResume") }.getOrNull()
        if (m == null) {
            HookRegistry.register(HookRegistry.FEATURE_ROAM, SITE_RESUME, SIG_RESUME, false, false, "Activity#onResume not found")
            return
        }
        val armed = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE_RESUME, SIG_RESUME))
                .intercept { chain ->
                    val result = chain.proceed()
                    val act = chain.thisObject as? Activity
                    if (act != null) dispatch(act)
                    result
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            HookRegistry.FEATURE_ROAM, SITE_RESUME, SIG_RESUME, true, armed,
            if (armed) "Activity#onResume -> immersive nav" else "hook() rejected",
        )
    }

    private fun hookFocus(xp: IHookBridge) {
        val m = runCatching {
            Activity::class.java.getDeclaredMethod("onWindowFocusChanged", Boolean::class.javaPrimitiveType)
        }.getOrNull()
        if (m == null) {
            HookRegistry.register(HookRegistry.FEATURE_ROAM, SITE_FOCUS, SIG_FOCUS, false, false, "Activity#onWindowFocusChanged not found")
            return
        }
        val armed = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(HookRegistry.FEATURE_ROAM, SITE_FOCUS, SIG_FOCUS))
                .intercept { chain ->
                    val result = chain.proceed()
                    val hasFocus = chain.getArg(0) as? Boolean ?: false
                    val act = chain.thisObject as? Activity
                    if (hasFocus && act != null) dispatch(act)
                    result
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            HookRegistry.FEATURE_ROAM, SITE_FOCUS, SIG_FOCUS, true, armed,
            if (armed) "Activity#onWindowFocusChanged(true) -> immersive nav" else "hook() rejected",
        )
    }

    private fun dispatch(activity: Activity) {
        runCatching {
            if (enabled()) {
                if (applyLog < 60) {
                    applyLog++
                    Logger.i("roam", "immersive apply #$applyLog " + activity.javaClass.simpleName)
                }
                apply(activity)
            } else restore(activity)
        }
    }

    /** 把当前 Activity 的 Window 设成「小白条沉浸」。可重复调用。 */
    fun apply(activity: Activity) {
        val w = activity.window ?: return
        val decor = w.decorView ?: return
        val content = activity.findViewById<View>(android.R.id.content)
        if (content != null && !saved.containsKey(activity)) {
            saved[activity] = Saved(
                paddingBottom = content.paddingBottom,
                flags = decor.systemUiVisibility,
                navColor = w.navigationBarColor,
                contrast = Build.VERSION.SDK_INT >= 29 && w.isNavigationBarContrastEnforced,
                clipToPadding = content is ViewGroup && content.clipToPadding,
            )
        }
        if (w.navigationBarColor != Color.TRANSPARENT) w.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && w.isNavigationBarContrastEnforced) {
            w.isNavigationBarContrastEnforced = false
        }
        @Suppress("DEPRECATION")
        val flags = decor.systemUiVisibility
        @Suppress("DEPRECATION")
        val want = flags or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        if (want != flags) {
            @Suppress("DEPRECATION")
            decor.systemUiVisibility = want
        }
        if (content == null) return
        if (content.paddingBottom != 0) {
            Logger.i("roam", "immersive_nav clear content paddingBottom=${content.paddingBottom} (${activity.javaClass.simpleName})")
            content.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, 0)
        }
        if (content is ViewGroup && content.clipToPadding) content.clipToPadding = false
    }

    /** 关闭开关时还原 apply() 改过的值。 */
    private fun restore(activity: Activity) {
        val s = saved.remove(activity) ?: return
        val w = activity.window ?: return
        val decor = w.decorView ?: return
        if (w.navigationBarColor != s.navColor) w.navigationBarColor = s.navColor
        if (Build.VERSION.SDK_INT >= 29 && w.isNavigationBarContrastEnforced != s.contrast) {
            w.isNavigationBarContrastEnforced = s.contrast
        }
        @Suppress("DEPRECATION")
        if (decor.systemUiVisibility != s.flags) decor.systemUiVisibility = s.flags
        val content = activity.findViewById<View>(android.R.id.content) ?: return
        if (content.paddingBottom != s.paddingBottom) {
            content.setPadding(content.paddingLeft, content.paddingTop, content.paddingRight, s.paddingBottom)
        }
        if (content is ViewGroup && content.clipToPadding != s.clipToPadding) content.clipToPadding = s.clipToPadding
    }
}
