package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「禁止自动开启小窗播放」（直播，`roam.live_float`）—— 9.21 装钩层。
 *
 * 9.21 实证（dexsql）：
 * - `com.bilibili.bililive.blps.core.business.share.LivePlayerShareBundleManager`
 *   有 `setForbiddenShowFloatWindow(boolean)`：宿主在准备显示直播小窗前会读这个标志；
 * - `com.bilibili.bililive.blps.playerwrapper.context.PlayerMediaBusinessInfo`
 *   有 `setFloatWindowByHome(boolean)`：首页侧触发的小窗标记。
 *
 * 开关打开时把两者分别钉成 `true` / `false`；开关关闭时原样透传。
 * 常装钩、拦截器里现查 Prefs，改菜单免重启。
 */
internal object LiveFloatFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 206
    private const val SIG = "roam.live_float(forbid auto float window)"
    private const val SHARE_MANAGER =
        "com.bilibili.bililive.blps.core.business.share.LivePlayerShareBundleManager"
    private const val MEDIA_INFO =
        "com.bilibili.bililive.blps.playerwrapper.context.PlayerMediaBusinessInfo"

    private fun on(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_ROAM_LIVE_FLOAT, false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        armed += hookBoolean(
            xp, cl, SHARE_MANAGER, "setForbiddenShowFloatWindow", true,
            "forbiddenShowFloatWindow=true",
        )
        armed += hookBoolean(
            xp, cl, MEDIA_INFO, "setFloatWindowByHome", false,
            "floatWindowByHome=false",
        )
        HookRegistry.register(
            F, SITE, SIG, resolved = armed > 0, armed = armed > 0,
            reason = if (armed > 0) "live auto float window suppressed ($armed hook(s)); toggle checked at intercept"
            else "LivePlayerShareBundleManager/PlayerMediaBusinessInfo not found",
        )
        Logger.i("roam", "live_float armed=$armed")
    }

    private fun hookBoolean(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        methodName: String,
        value: Boolean,
        label: String,
    ): Int {
        val cls = runCatching { Class.forName(className, false, cl) }.getOrNull() ?: return 0
        val method = cls.declaredMethods.firstOrNull {
            it.name == methodName && it.parameterCount == 1 &&
                it.parameterTypes[0] == java.lang.Boolean.TYPE
        } ?: return 0
        return if (runCatching {
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "$SIG#$methodName"))
                .intercept { chain ->
                    if (on()) chain.proceed(arrayOf(value)) else chain.proceed()
                }
            true
        }.getOrElse {
            Logger.d("roam", "live_float $label arm failed: ${it.javaClass.simpleName}")
            false
        }) 1 else 0
    }
}
