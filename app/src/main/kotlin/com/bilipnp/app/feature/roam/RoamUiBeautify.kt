package com.bilipnp.app.feature.roam

import android.app.Activity
import android.os.Build
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 批次5 · 界面美化（哔哩漫游 D 区首批，2026-10-14）。
 *
 * 锚点经 7.4.0 全 18 dex dump 实测（见阶段记录）：
 * - site16 关闭青少年模式弹窗：`com.bilibili.teenagersmode.ui.TeenagersModeDialogActivity`
 *   （c2 dex const-class 实测）onCreate(Bundle) after → finish()（漫游 Fe(15) 同义）。
 * - site17 全局 Dialog 背景模糊：`android.app.Dialog.onStart`（框架锚，必在位），
 *   Android 12+ 时 blurBehindRadius=50 + setBackgroundBlurRadius(50) + DIM/BLUR flags
 *   + 附着态联动 dim（漫游 C0308o0(6)/Sj 同义）。
 *
 * ★ 2026-12-03 用户定案删除 site18（原生音乐通知样式）与 site19（净化分享链接 /
 *   去你大爷的小程序）：菜单行、配置键、锚点常量与全部纯逻辑一并移除，本文件只剩
 *   青少年弹窗与 Dialog 模糊两项。
 *
 * MISSED（7.4.0 无锚，如实登记）：启动图族（SplashInfo/getMode、brand_splash/
 * splash_container id 全 0 命中）、强制旧版直播间（live_new_room_setting/is_room_feed
 * 串全 0 命中）、显示AV号（上游实现类待定位）。
 *
 * 纪律：所有开关关 = 零动作 proceed；反射失败回退原行为（宁漏勿误杀）；PROTECTIVE。
 */
internal object RoamUiBeautify {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "roam"

    // ---- 锚点常量（7.4.0 实测，测试守护） ------------------------------------
    internal const val TEENAGERS_DIALOG_ACTIVITY =
        "com.bilibili.teenagersmode.ui.TeenagersModeDialogActivity"
    /** ★ 2026-11-22：真正决定弹不弹的门控类（BiliRoamingX TeenagerModePatch 同源）。 */
    /**
     * 弹窗门控类。
     *
     * ★ 9.20.0 适配（dexsql dataset-2 实测）：旧 `com.bilibili.teenagersmode.l`
     * 整类消失；真正读 `restrictedmode.teenagers_alert_api_config` /
     * `teenagers_mode_show_dialog_interval` 的方法迁到
     * `com.bilibili.teenagersmode.c#r(Landroid/content/Context;)Z` ——
     * 入参与返回值和旧版 `l.Z(Context)Z` 完全同形，钩法不变。
     */
    internal const val TEENAGERS_GATE = "com.bilibili.teenagersmode.c"
    internal const val TEENAGERS_GATE_METHOD = "r"

    /** 9.21 的「真正加弹窗」方法：`c#t(Context, boolean)`，方法体里 `MainDialogManager.addDialog`。 */
    internal const val TEENAGERS_DIALOG_METHOD = "t"
    internal const val ON_CREATE = "onCreate"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        installTeenagersDialog(xp, cl)  // site16
        installDialogBlur(xp)           // site17
        registerSplashMissed()          // 启动图族 MISSED 登记
        registerLiveFeedMissed()        // 强制旧版直播间 MISSED 登记
    }

    // ---------------------------------------------------------------- site16

    private fun installTeenagersDialog(xp: XposedInterface, cl: ClassLoader) {
        val sig = "roam.teenagers_dialog(teenagersmode.l.Z)"
        var armed = 0
        // ★ 2026-11-22 用户：「杂项里的禁止青少年弹窗未生效」。
        //   真正决定弹不弹的是 `com.bilibili.teenagersmode.l.Z(Context):Boolean`
        //   （BiliRoamingX `TeenagerModePatch` 同源锚点，它靠
        //   `restrictedmode.teenagers_alert_api_config` + `teenagers_mode_show_dialog_interval`
        //   两个字符串定位，7.4.0 实测就是 `l.Z`）。
        //   原实现 hook 的是 Dialog Activity 的 onCreate 再 finish() —— 弹窗已经创建、甚至已可见，
        //   抢不过宿主自己的启动流程。这里直接让门控方法返回 false，弹窗根本不会创建；
        //   9.21 再加一道 `c#t(Context, boolean)`（方法体里 addDialog）before-skip，
        //   即使门控因版本差异放行，弹窗也不会被加进 DialogManager。Activity finish 仅作兜底。
        //   三者都**在调用时检查开关**，所以设置里现开也生效。
        val gateOk = runCatching {
            val c = Class.forName(TEENAGERS_GATE, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == TEENAGERS_GATE_METHOD && it.parameterCount == 1 &&
                    android.content.Context::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    it.returnType == Boolean::class.javaPrimitiveType
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 16, sig))
                .intercept { chain ->
                    if (RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_TEENAGERS_DIALOG, false)) {
                        false
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse { false }
        if (gateOk) armed++
        val activityOk = runCatching {
            val c = Class.forName(TEENAGERS_DIALOG_ACTIVITY, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == ON_CREATE && it.parameterTypes.size == 1 &&
                    android.os.Bundle::class.java.isAssignableFrom(it.parameterTypes[0])
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 16, sig + "#activity"))
                .intercept { chain ->
                    val r = chain.proceed()
                    if (RoamFeature.enabled() &&
                        Prefs.bool(Prefs.K_ROAM_TEENAGERS_DIALOG, false)
                    ) {
                        runCatching { (chain.thisObject as? Activity)?.finish() }
                    }
                    r
                }
            true
        }.getOrElse { false }
        if (activityOk) armed++
        // 9.21：`c#t(Context, boolean)` 是真正把弹窗加进 MainDialogManager 的方法。
        // 9.20/7.4.0 没有同形方法时如实记 MISS，不影响前两道。
        val dialogOk = runCatching {
            val c = Class.forName(TEENAGERS_GATE, false, cl)
            val m = c.declaredMethods.firstOrNull {
                it.name == TEENAGERS_DIALOG_METHOD && it.parameterCount == 2 &&
                    android.content.Context::class.java.isAssignableFrom(it.parameterTypes[0]) &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                    it.returnType == Void.TYPE
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 16, sig + "#dialog"))
                .intercept { chain ->
                    if (RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_TEENAGERS_DIALOG, false)) {
                        null // before：跳过 addDialog
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse { false }
        if (dialogOk) armed++
        Logger.i(
            TAG,
            "roam_ui: teenagers gate=" + gateOk + " activity=" + activityOk +
                " dialog=" + dialogOk + " armed=" + armed,
        )
        HookRegistry.register(
            F, 16, sig, true, armed > 0,
            reason = if (armed > 0) {
                "gate=$gateOk activityFinish=$activityOk dialogSkip=$dialogOk"
            } else {
                "teenagers anchors reflection/hook failed"
            },
        )
    }

    // ---------------------------------------------------------------- site17

    /** dim 联动：视图附着时 0.1，分离恢复 0.6（漫游 Sj 同义）。 */
    internal fun dimAmountFor(attached: Boolean): Float = if (attached) 0.1f else 0.6f

    private fun installDialogBlur(xp: XposedInterface) {
        val sig = "roam.dialog_blur(Dialog.onStart)"
        val ok = runCatching {
            if (!Prefs.bool(Prefs.K_ROAM_DIALOG_BLUR, false)) return@runCatching false
            val m = android.app.Dialog::class.java.getDeclaredMethod("onStart")
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 17, sig))
                .intercept { chain ->
                    val r = chain.proceed()
                    if (RoamFeature.enabled() &&
                        Prefs.bool(Prefs.K_ROAM_DIALOG_BLUR, false) &&
                        Build.VERSION.SDK_INT >= 31
                    ) {
                        runCatching {
                            val dialog = chain.thisObject as? android.app.Dialog
                            val window = dialog?.window
                            if (window != null) {
                                window.addFlags(4) // FLAG_BLUR_BEHIND
                                val attrs = window.attributes
                                attrs.blurBehindRadius = 50
                                window.attributes = attrs
                                window.setBackgroundBlurRadius(50)
                                window.addFlags(2) // FLAG_DIM_BEHIND
                            }
                        }
                    }
                    r
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, 17, sig, true, ok,
            reason = if (ok) "blur radius 50 applied on start (API>=31)"
            else "toggle off at install time / Dialog reflection failed",
        )
    }

    // ---------------------------------------------------------------- MISSED

    private fun registerSplashMissed() {
        HookRegistry.register(
            F, 20, "roam.splash.custom(full/auto_dark/logo)", false, false,
            reason = "7.4.0 anchors absent: SplashInfo/getMode class, brand_splash/" +
                "splash_container/brand_logo ids all 0-hit across 18 dex dumps; " +
                "upstream custom_splash faces need 7.4.x-specific splash structure",
        )
    }

    private fun registerLiveFeedMissed() {
        HookRegistry.register(
            F, 21, "roam.live.revert_feed", false, false,
            reason = "7.4.0 anchors absent: 'live_new_room_setting'/'is_room_feed' " +
                "strings 0-hit across all dumps; upstream getLocalValue face has no target",
        )
    }
}
