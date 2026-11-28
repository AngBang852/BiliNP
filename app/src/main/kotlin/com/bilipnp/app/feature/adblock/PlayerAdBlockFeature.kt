package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 视频详情页两个播放器广告开关（2026-11-29 用户新增）：
 * - 屏蔽播放器下方广告横幅：`ViewReply.cmUnderPlayer`（`getCmUnderPlayer/hasCmUnderPlayer`）
 * - 屏蔽暂停弹出广告：`PausedPageService` 的暂停页触发入口
 *
 * 两条都按 Prefs 开关在拦截器里现查，关闭时直接放行；反射失败只记日志，不影响播放。
 */
internal object PlayerAdBlockFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK
    private const val SITE_UNDER = 170
    private const val SITE_PAUSE = 171

    private const val VIEW_REPLY = "com.bapis.bilibili.app.view.v1.ViewReply"
    private const val PAUSED_PAGE_SERVICE =
        "com.bilibili.ship.theseus.united.page.pausedpage.PausedPageService"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        installUnderPlayer(xp, cl)
        installPauseAd(xp, cl)
    }

    private fun installUnderPlayer(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        runCatching {
            val cls = Class.forName(VIEW_REPLY, false, cl)
            for ((name, value) in listOf<Pair<String, Any?>>(
                "getCmUnderPlayer" to null,
                "hasCmUnderPlayer" to false,
            )) {
                val m = cls.declaredMethods.firstOrNull {
                    it.name == name && it.parameterCount == 0
                } ?: continue
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_UNDER, "under_player_banner#$name"))
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, false)) {
                            value
                        } else {
                            chain.proceed()
                        }
                    }
                armed++
            }
        }.onFailure { Logger.w("adblock", "under_player hook failed: ${it.javaClass.simpleName}") }
        HookRegistry.register(
            F, SITE_UNDER, "adblock.block_under_player_banner", true, armed > 0,
            reason = if (armed > 0) "ViewReply.cmUnderPlayer hidden" else "ViewReply.cmUnderPlayer not found",
        )
        if (armed > 0) Logger.i("adblock", "under_player banner hook armed=$armed")
    }

    private fun installPauseAd(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        runCatching {
            val cls = Class.forName(PAUSED_PAGE_SERVICE, false, cl)
            // C/D/E/G/H 是暂停页的多个触发入口（不同来源：播放暂停、手势、返回等）；
            // e0 是“当前是否允许展示暂停页”的判定。全部返回空/ false 即不展示。
            for (m in cls.declaredMethods) {
                val skip = when {
                    m.name in setOf("C", "D", "E", "G", "H") && m.parameterCount == 1 -> true
                    m.name == "e0" && m.parameterCount == 1 && m.returnType == Boolean::class.javaPrimitiveType -> true
                    else -> false
                }
                if (!skip) continue
                m.isAccessible = true
                val id = HookRegistry.makeId(F, SITE_PAUSE, "pause_ad#${m.name}")
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(id)
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_PAUSE_AD, false)) {
                            if (m.returnType == Boolean::class.javaPrimitiveType) false else null
                        } else {
                            chain.proceed()
                        }
                    }
                armed++
            }
        }.onFailure { Logger.w("adblock", "pause_ad hook failed: ${it.javaClass.simpleName}") }
        HookRegistry.register(
            F, SITE_PAUSE, "adblock.block_pause_ad", true, armed > 0,
            reason = if (armed > 0) "PausedPageService triggers suppressed" else "PausedPageService anchors missed",
        )
        if (armed > 0) Logger.i("adblock", "pause_ad hook armed=$armed")
    }
}
