package com.bilipnp.app.feature.roam

import android.view.View
import android.view.ViewTreeObserver
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * 9.21 全屏播放器两块「多余 UI」的移除（2026-12-02 用户新增）：
 *
 * 1. `移除关注UP主按钮`：左上角的关注按钮 + 头像；
 * 2. `移除播放器内视频推荐列表`：右下角可滑出的推荐视频列表。
 *
 * ## 锚点（host921 DEX 实证）
 *
 * | 类 | 作用 |
 * | --- | --- |
 * | `com.bilibili.app.gemini.player.widget.follow.GeminiPlayerFollowWithFaceWidget` | 带脸（头像）的关注按钮，FrameLayout |
 * | `com.bilibili.app.gemini.player.widget.follow.GeminiPlayerFollowCapsuleWidget` | 胶囊关注按钮，FrameLayout |
 * | `com.bilibili.ship.theseus.ugc.recommend.a` | 底部推荐卡片列表（AbsFunctionWidget + RecyclerView） |
 * | `com.bilibili.ship.theseus.ugc.recommend.f` | 相关推荐面板（AbsFunctionWidget + ComposeView） |
 * | `com.bilibili.ship.theseus.ugc.recommend.h` | 右下角可滑出的侧边条（LinearLayout） |
 *
 * ## 做法
 *
 * 只隐藏视图，不改播放数据、不改推荐接口、不拦点击：
 * - 关注按钮在构造时置 GONE，并挂 `OnPreDrawListener` 持续压住（宿主会在 bind 时改回 VISIBLE）；
 * - 推荐卡片/面板在 `createContentView()` 返回后置 GONE；侧边条在构造时置 GONE。
 *
 * 开关关闭时不做任何事（`on()` 现查 Prefs），视图由宿主下次 bind 自行恢复。
 */
internal object PlayerChrome921 {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 202

    private const val FOLLOW_FACE =
        "com.bilibili.app.gemini.player.widget.follow.GeminiPlayerFollowWithFaceWidget"
    private const val FOLLOW_CAPSULE =
        "com.bilibili.app.gemini.player.widget.follow.GeminiPlayerFollowCapsuleWidget"
    private const val RECOMMEND_CARD = "com.bilibili.ship.theseus.ugc.recommend.a"
    private const val RECOMMEND_PANEL = "com.bilibili.ship.theseus.ugc.recommend.f"
    private const val RECOMMEND_SIDEBAR = "com.bilibili.ship.theseus.ugc.recommend.h"

    private const val SIG_FOLLOW = "player_chrome#follow"
    private const val SIG_RECOMMEND = "player_chrome#recommend"

    private fun on(key: String) =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_FEAT_ROAM) && Prefs.bool(key)

    private fun followOn() = on(Prefs.K_ROAM_HIDE_PLAYER_FOLLOW)
    private fun recommendOn() = on(Prefs.K_ROAM_HIDE_PLAYER_RECOMMEND)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        var followArmed = 0
        followArmed += hideView(xp, cl, FOLLOW_FACE, "follow_face", ::followOn)
        followArmed += hideView(xp, cl, FOLLOW_CAPSULE, "follow_capsule", ::followOn)
        HookRegistry.register(
            F, SITE, SIG_FOLLOW, resolved = true, armed = followArmed > 0,
            reason = if (followArmed > 0) "follow widget hidden in player"
            else "follow widget classes not found",
        )

        var recommendArmed = 0
        recommendArmed += hideContent(xp, cl, RECOMMEND_CARD, "recommend_card")
        recommendArmed += hideContent(xp, cl, RECOMMEND_PANEL, "recommend_panel")
        recommendArmed += hideView(xp, cl, RECOMMEND_SIDEBAR, "recommend_sidebar", ::recommendOn)
        HookRegistry.register(
            F, SITE, SIG_RECOMMEND, resolved = true, armed = recommendArmed > 0,
            reason = if (recommendArmed > 0) "player recommend views hidden"
            else "player recommend classes not found",
        )
        Logger.i("roam", "player chrome follow=$followArmed recommend=$recommendArmed")
    }

    /** 直接是 View 的 widget：构造完就置 GONE，并持续压住。 */
    private fun hideView(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        label: String,
        enabled: () -> Boolean,
    ): Int {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return 0
        var armed = 0
        for (ctor in cls.declaredConstructors) {
            if (hookConstructor(xp, ctor, label, enabled)) armed++
        }
        return armed
    }

    private fun hookConstructor(
        xp: XposedInterface,
        ctor: Constructor<*>,
        label: String,
        enabled: () -> Boolean,
    ): Boolean = runCatching {
        ctor.isAccessible = true
        xp.hook(ctor)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, "$label#ctor${ctor.parameterCount}"))
            .intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? View
                if (view != null && enabled()) {
                    hideForever(view, enabled)
                    Logger.d("roam", "player chrome $label hidden")
                }
                result
            }
        true
    }.getOrElse {
        Logger.d("roam", "player chrome $label arm failed: ${it.javaClass.simpleName}")
        false
    }

    /** AbsFunctionWidget 子类：拦 `createContentView(Context)` 的返回值。 */
    private fun hideContent(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        label: String,
    ): Int {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return 0
        val method: Method = cls.declaredMethods.firstOrNull {
            it.name == "createContentView" && it.parameterCount == 1 &&
                View::class.java.isAssignableFrom(it.returnType)
        } ?: return 0
        return if (runCatching {
            method.isAccessible = true
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$label#createContentView"))
                .intercept { chain ->
                    val view = chain.proceed() as? View
                    if (view != null && recommendOn()) {
                        hideForever(view, ::recommendOn)
                        Logger.d("roam", "player chrome $label hidden")
                    }
                    view
                }
            true
        }.getOrElse {
            Logger.d("roam", "player chrome $label arm failed: ${it.javaClass.simpleName}")
            false
        }) 1 else 0
    }

    /**
     * 宿主会在每次 bind/动画结束时把 visibility 改回 VISIBLE，所以单次 GONE 不够；
     * 这里挂 pre-draw 监听持续压住，开关关掉时监听自动放行。
     */
    private fun hideForever(view: View, enabled: () -> Boolean) {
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
