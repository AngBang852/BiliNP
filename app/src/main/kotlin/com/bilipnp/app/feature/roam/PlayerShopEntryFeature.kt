package com.bilipnp.app.feature.roam

import android.view.View
import android.view.ViewTreeObserver
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger

/**
 * 「移除视频购物按钮」（2027-01-02，播放器页新开关 `roam.hide_player_shop`）。
 *
 * 现象：竖屏视频播放器（StoryVideoActivity / StoryTransparentActivity）左下角有一枚
 * 「购物 | 视频同款 立即购买」胶囊（例如 影视飓风 的竖屏动态视频）。真机 uiautomator 实证：
 * ```
 * story_ctrl_layer_videoInfo (LinearLayout)
 *   story_video_top_info (LinearLayout)
 *     story_diversion_entry (ViewGroup)            ← com.bilibili.video.story.action.widget.StoryDiversionEntryWidget
 *       entry_root (ConstraintLayout, clickable)
 *         entry_icon / entry_fold_root / entry_type(购物) / entry_divider / entry_title(视频同款 立即购买)
 * ```
 * 宿主布局 `res/IC3.xml`（9.26）里该节点的类就是
 * `com.bilibili.video.story.action.widget.StoryDiversionEntryWidget`（id 0x7f094034 = story_diversion_entry），
 * 由 `StoryInfoModule` 与 `StoryShopCartWidget`（广告购物车）、`StoryLiveReservationWidget` 等同一列 action widget 组成。
 *
 * 做法：开着时
 * 1) 构造完（`<init>(Context)` / `<init>(Context, AttributeSet)`）立即置 GONE；
 * 2) 钩 `setVisibility(int)`：宿主每次 bind/动画结束时把它改回 VISIBLE(0) 时，把入参改成 GONE(8) 再放行
 *    （它的 override 会同步把 StateFlow<Boolean> 置 false，动画分支不会再把视图撑开）；
 * 3) 再挂 pre-draw 监听持续压住（和 PlayerChrome921 的 hideForever 同一套兜底）。
 * 关着时一律 `chain.proceed()`，零行为变化。锚点缺失只记 MISSED。
 */
internal object PlayerShopEntryFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 265
    private const val TAG = "player_shop"
    private const val CLS = "com.bilibili.video.story.action.widget.StoryDiversionEntryWidget"

    private fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ROAM) && Prefs.bool(Prefs.K_ROAM_HIDE_PLAYER_SHOP)

    fun install(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(CLS, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, "player_shop#StoryDiversionEntryWidget", resolved = false, armed = false,
                reason = "$CLS not found")
            return
        }
        var armed = 0
        // 1) 构造函数：建完就 GONE + pre-draw 兜底
        for (ctor in cls.declaredConstructors) {
            val ok = runCatching {
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "player_shop#ctor${ctor.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        val v = chain.thisObject as? View
                        if (v != null && enabled()) {
                            hideForever(v)
                            Logger.d(TAG, "shop entry hidden")
                        }
                        r
                    }
                true
            }.getOrDefault(false)
            if (ok) armed++
        }
        // 2) setVisibility(int)：开着时把 VISIBLE(0) 改成 GONE(8) 再走原方法
        val visOk = runCatching {
            val m = cls.getDeclaredMethod("setVisibility", Int::class.javaPrimitiveType)
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "player_shop#setVisibility"))
                .intercept { chain ->
                    if (enabled()) chain.proceed(arrayOf<Any?>(View.GONE)) else chain.proceed()
                }
            true
        }.getOrDefault(false)
        if (visOk) armed++
        HookRegistry.register(F, SITE, "player_shop#StoryDiversionEntryWidget", resolved = true, armed = armed > 0,
            reason = if (armed > 0) "armed on $CLS ctor+setVisibility -> hide video shop entry"
            else "hook() failed")
        Logger.i("roam", "player shop entry armed=$armed (ctor+setVisibility)")
    }

    /** 宿主每次 bind/动画结束都会把 visibility 改回 VISIBLE；pre-draw 持续压住（开关关掉自动放行）。 */
    private fun hideForever(view: View) {
        view.visibility = View.GONE
        view.post { if (enabled()) view.visibility = View.GONE }
        val observer = view.viewTreeObserver
        if (!observer.isAlive) return
        observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (enabled() && view.visibility != View.GONE) view.visibility = View.GONE
                return true
            }
        })
    }
}
