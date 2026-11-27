package com.bilipnp.app.feature.roam

import android.net.Uri
import android.view.View
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 禁用打开非官方网页警告（2026-11-07 重做：从「AB 半条」落到**真正的弹窗层**）。
 *
 * ## 现象与根因（为什么此前开关无效）
 *
 * 菜单开关 `roam.disable_webview_alert` 原先只写进 AB 覆盖表
 * （`ff.webview.controller.switch_tips_whitelist = false`，见 [AbConfigPolicy]），
 * 而 7.4.0 的 dex 里这个键**连字面量都不存在**（AbConfigPolicy §「读取点实况」2026-10-16 取证）
 * ⇒ 宿主永远不会来读 ⇒ 覆盖永不生效（"AB 半条"打空）。
 * 上游还有 config 侧半条 `base.h5_alert_whitelist`，本模块此前未做。
 *
 * ## 真正的弹窗（7.4.0 dex 方法体级证据，dataset-1 = _scratch/phone-bili-base-20261026.apk）
 *
 * 「非官方网页」警告是**Snackbar 底部横条**（不是 Dialog），只有两个弹点，
 * 方法体里除了弹横条**什么都没有**（无跳转、无其它副作用）：
 *
 * 1. **Fragment 版** `com.bilibili.lib.biliweb.WebFragment.Hs(View, Uri)`
 *    （dex 42435，file_id=10，protected）：
 *    `c0.u(当前页 Uri)` 与 `c0.u(目标 Uri)` 都不过白名单 →
 *    `Snackbar.make(view, getString(e.y, host), 6000).show()`，action = `e.b`（继续访问）。
 *    白名单判定 `c0.u`：`ConfigManager.config().get("base.h5_alert_whitelist")` 正则 find(host)，
 *    空/异常回落 `c0.t`（`tv.danmaku.app.a.c` 官方域正则）。
 *    **解析 tab 的 web 页就在这一族**（`OGVDetailPageWebFragment` → `InnerWebFragment` →
 *    `WebFragment`），进 tab 触发的正是 `Hs`。
 * 2. **Activity 版** `tv.danmaku.bili.ui.webview.MWebActivity.ma(View, Uri)`
 *    （dex 19786，file_id=1，private）：同一套判定 + Snackbar，内置浏览器独立页走这里。
 *
 * ## 实现（before 跳过 = 横条根本不弹）
 *
 * - 两个方法都按「名字 + 形状 `(View, Uri) -> void`」精确匹配（7.4.0 内各自唯一，
 *   已用 dexsql 验证；混淆名 `Hs`/`ma` 只对 7.4.0 成立，升级后 MISS 会在装钩报告里**如实登记**）；
 * - intercept **before**：开关开 → **不调 `chain.proceed()`**（方法体唯一内容就是弹横条，
 *   跳过 = 横条不出现）；开关关 → `proceed()` 原样（BLOCKER-3：默认关 = 装上即无行为变化）；
 * - 开关每次调用时读（[alertOff]）⇒ 菜单改完**无需重启宿主**即生效；
 * - 「用户主动点链接的跳转」与「继续访问」路径不受影响：跳转发生在 WebViewClient /
 *   别的调用方，`Hs`/`ma` 只负责显示横条；横条没弹时 action 回调本来就不存在。
 *
 * site 号：141（Fragment 版）/ 142（Activity 版），承接 site139/140（MinePurify/MineEntry）之后。
 */
internal object WebviewAlertFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    internal const val SITE_FRAGMENT = 141
    internal const val SITE_ACTIVITY = 142

    internal const val SIG_FRAGMENT = "roam.webview_alert(WebFragment#Hs skip)"
    internal const val SIG_ACTIVITY = "roam.webview_alert(MWebActivity#ma skip)"

    /** Fragment 版内置浏览器基类（`InnerWebFragment` 等的父类，方法声明在这层）。 */
    private const val CLS_WEB_FRAGMENT = "com.bilibili.lib.biliweb.WebFragment"

    /** Activity 版内置浏览器。 */
    private const val CLS_M_WEB_ACTIVITY = "tv.danmaku.bili.ui.webview.MWebActivity"

    /** 7.4.0 混淆方法名（dex 42435 / 19786；升级版本会变，MISS 时如实登记）。 */
    private const val M_FRAGMENT = "Hs"
    private const val M_ACTIVITY = "ma"

    /** 开关语义：true = 禁用警告（弹点被跳过）。每次读 SP，改完即生效。 */
    internal fun alertOff(): Boolean = Prefs.bool(Prefs.K_ROAM_DISABLE_WEBVIEW_ALERT)

    fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!RoamFeature.enabled()) {
            register(SITE_FRAGMENT, SIG_FRAGMENT, resolved = true, armed = false, reason = "roam master/feature off (gate)")
            register(SITE_ACTIVITY, SIG_ACTIVITY, resolved = true, armed = false, reason = "roam master/feature off (gate)")
            return
        }
        val fragOk = arm(
            xp = xp,
            cl = cl,
            className = CLS_WEB_FRAGMENT,
            methodName = M_FRAGMENT,
            site = SITE_FRAGMENT,
            sig = SIG_FRAGMENT,
            label = "fragment",
        )
        val actOk = arm(
            xp = xp,
            cl = cl,
            className = CLS_M_WEB_ACTIVITY,
            methodName = M_ACTIVITY,
            site = SITE_ACTIVITY,
            sig = SIG_ACTIVITY,
            label = "activity",
        )
        Logger.i("roam", "webview_alert install fragment=$fragOk activity=$actOk")
    }

    /**
     * 解析并挂一个弹点。方法体只弹横条 ⇒ before 直接跳过 proceed 即可根除。
     *
     * @return 是否至少挂上一个方法（登记无论成败都写一行，MISS 可见）。
     */
    private fun arm(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        methodName: String,
        site: Int,
        sig: String,
        label: String,
    ): Boolean {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull()
        if (cls == null) {
            register(site, sig, false, false, "$className not found on host（宿主改版？）")
            return false
        }
        val target = cls.declaredMethods.firstOrNull { m ->
            m.name == methodName &&
                m.parameterCount == 2 &&
                m.parameterTypes[0] == View::class.java &&
                m.parameterTypes[1] == Uri::class.java &&
                m.returnType == Void.TYPE
        }
        if (target == null) {
            register(
                site, sig, false, false,
                "$className#$methodName(View,Uri)V 形状取不到（7.4.0 混淆名，升级后如实 MISS）",
            )
            return false
        }
        val armed = runCatching {
            xp.hook(target)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, site, sig))
                .intercept { chain ->
                    // before：开关开 = 整个方法体（只弹 Snackbar 横条）跳过；
                    // 开关关 = 原样放行（默认状态，行为与未装钩一致）。
                    if (alertOff()) {
                        if (logOncePerSite(site, label)) {
                            Logger.i("roam", "webview_alert: skipped unofficial-web snackbar ($label)")
                        }
                        null
                    } else {
                        chain.proceed()
                    }
                }
            true
        }.getOrElse {
            Logger.w("roam", "webview_alert hook($label) failed: ${it.javaClass.simpleName}")
            false
        }
        register(
            site, sig, true, armed,
            if (armed) {
                "armed on ${cls.simpleName}#$methodName(View,Uri) before-skip " +
                    "(method body = unofficial-web Snackbar only; toggle read per call)"
            } else {
                "hook() rejected by framework"
            },
        )
        return armed
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, site, sig, resolved, armed, reason)
    }

    /** 每个弹点只打一次命中日志（横条在滚动加载时可能反复触发，不刷屏）。 */
    private val loggedSites = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    private fun logOncePerSite(site: Int, label: String): Boolean = loggedSites.add(site) && label.isNotEmpty()
}
