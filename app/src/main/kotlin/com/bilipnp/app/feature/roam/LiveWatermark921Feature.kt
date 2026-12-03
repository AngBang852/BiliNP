package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「移除水印」（直播）—— 9.21 装钩层。
 *
 * 9.21 的直播水印由 `bilibili.live.player.support.playerv1.worker.view.LiveWaterMarkView`
 * 绘制：文字来自 `a(String)`，用户 ID 来自 `setWaterMarkWithUserId(int)`；
 * 外层 `i6a1`（LivePlayerWaterMarkView）用 `S0(int)` 设类型。
 *
 * 开关打开时：`a()` 返回空串、`setWaterMarkWithUserId` / `S0` 不执行 —— 水印文本为空，
 * 视图画不出东西；开关关闭时原样透传。
 */
internal object LiveWatermark921Feature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 210
    private const val SIG = "roam.remove_live_watermark(9.21 LiveWaterMarkView)"
    private const val VIEW = "bilibili.live.player.support.playerv1.worker.view.LiveWaterMarkView"
    private const val OUTER = "i6a1"

    private fun on(): Boolean =
        Prefs.bool(Prefs.K_MASTER) && Prefs.bool(Prefs.K_ROAM_REMOVE_LIVE_WATERMARK, false)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        val viewCls = runCatching { Class.forName(VIEW, false, cl) }.getOrNull()
        if (viewCls != null) {
            val text = runCatching { viewCls.getDeclaredMethod("a", String::class.java) }.getOrNull()
            if (text != null) {
                armed += hook(xp, text, "text") { "" }
            }
            val userId = runCatching {
                viewCls.getDeclaredMethod("setWaterMarkWithUserId", Integer.TYPE)
            }.getOrNull()
            if (userId != null) {
                armed += hook(xp, userId, "userId") { Unit }
            }
        }
        val outerCls = runCatching { Class.forName(OUTER, false, cl) }.getOrNull()
        if (outerCls != null) {
            val type = runCatching { outerCls.getDeclaredMethod("S0", Integer.TYPE) }.getOrNull()
            if (type != null) {
                armed += hook(xp, type, "type") { Unit }
            }
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed > 0,
            reason = if (armed > 0) "live watermark text/type suppressed ($armed); toggle checked at intercept"
            else "LiveWaterMarkView anchors not found",
        )
        Logger.i("roam", "live_watermark921 armed=$armed")
    }

    private fun hook(
        xp: XposedInterface,
        method: java.lang.reflect.Method,
        label: String,
        value: () -> Any?,
    ): Int = if (runCatching {
        xp.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId(HookRegistry.makeId(F, SITE, "$SIG#$label"))
            .intercept { chain -> if (on()) value() else chain.proceed() }
        true
    }.getOrElse {
        Logger.d("roam", "live_watermark921 $label arm failed: ${it.javaClass.simpleName}")
        false
    }) 1 else 0
}
