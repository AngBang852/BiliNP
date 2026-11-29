package com.bilipnp.app.feature.adblock

import android.view.View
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
    private const val VIEWUNITE_CM = "com.bapis.bilibili.app.viewunite.v1.CM"
    private const val PAUSED_PAGE_SERVICE =
        "com.bilibili.ship.theseus.united.page.pausedpage.PausedPageService"
    private const val UNDER_PLAYER_SERVICE =
        "com.bilibili.ship.theseus2.ugc.ad.AndroidUnderPlayerAdService"
    private const val MENTIONS_REPLY = "com.bapis.bilibili.app.viewunite.v1.KVideoMentionsReply"
    private const val VIDEO_MENTIONS = "com.bapis.bilibili.app.viewunite.common.KVideoMentions"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        installUnderPlayer(xp, cl)
        installPauseAd(xp, cl)
        installMentionAd(xp, cl)
    }

    /** 移除视频提及广告：视频提及接口的 mentions 列表直接返回空。 */
    private fun installMentionAd(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        for (className in listOf(
            MENTIONS_REPLY, VIDEO_MENTIONS,
            // 9.21 实际反序列化/渲染走 Java protobuf 版，K 版只是 kotlinx 包装。
            "com.bapis.bilibili.app.viewunite.v1.VideoMentionsReply",
            "com.bapis.bilibili.app.viewunite.common.VideoMentions",
        )) {
            runCatching {
                val cls = Class.forName(className, false, cl)
                val getter = cls.declaredMethods.firstOrNull {
                    (it.name == "getMentions" || it.name == "getMentionsList") &&
                        it.parameterCount == 0 &&
                        java.util.List::class.java.isAssignableFrom(it.returnType)
                } ?: return@runCatching
                getter.isAccessible = true
                xp.hook(getter)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, 172, "video_mentions#$className"))
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_VIDEO_MENTIONS, false)) {
                            emptyList<Any?>()
                        } else {
                            chain.proceed()
                        }
                    }
                armed++
            }.onFailure { Logger.w("adblock", "video_mentions hook failed($className): ${it.javaClass.simpleName}") }
        }
        HookRegistry.register(
            F, 172, "adblock.block_video_mentions", true, armed > 0,
            reason = if (armed > 0) "video mentions list emptied" else "video mentions class not found",
        )
        if (armed > 0) Logger.i("adblock", "video_mentions hook armed=$armed")
    }

    private fun installUnderPlayer(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        for (className in listOf(
            VIEW_REPLY, "$VIEW_REPLY\$b",
            VIEWUNITE_CM, "$VIEWUNITE_CM\$b",
        )) {
            runCatching {
                val cls = Class.forName(className, false, cl)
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
                        .setId(HookRegistry.makeId(F, SITE_UNDER, "under_player_banner#$className#$name"))
                        .intercept { chain ->
                            if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, false)) {
                                value
                            } else {
                                chain.proceed()
                            }
                        }
                    armed++
                }
            }.onFailure { Logger.w("adblock", "under_player hook failed($className): ${it.javaClass.simpleName}") }
        }
        // 9.21 新版详情页的下方广告容器由 AndroidUnderPlayerAdService 控制；
        // 数据层 cmUnderPlayer 已清空时，这个容器仍可能被 showAdContainer() 显示。
        runCatching {
            val cls = Class.forName(UNDER_PLAYER_SERVICE, false, cl)
            val show = cls.declaredMethods.firstOrNull { it.name == "showAdContainer" && it.parameterCount == 0 }
                ?: return@runCatching
            show.isAccessible = true
            xp.hook(show)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_UNDER, "under_player_banner#showAdContainer"))
                .intercept { chain ->
                    if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, false)) null
                    else chain.proceed()
                }
            armed++
        }.onFailure { Logger.w("adblock", "under_player show hook failed: ${it.javaClass.simpleName}") }
        // 9.21 的广告数据模型：部分渲染路径直接看 AdUnderPlayer.isAd/isAdLoc。
        runCatching {
            val cls = Class.forName("com.bilibili.adcommon.data.model.AdUnderPlayer", false, cl)
            for (name in listOf("isAd", "isAdLoc")) {
                val m = cls.declaredMethods.firstOrNull {
                    it.name == name && it.parameterCount == 0 &&
                        it.returnType == Boolean::class.javaPrimitiveType
                } ?: continue
                m.isAccessible = true
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_UNDER, "under_player_banner#AdUnderPlayer.$name"))
                    .intercept { chain ->
                        if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, false)) false
                        else chain.proceed()
                    }
                armed++
            }
        }.onFailure { Logger.w("adblock", "under_player model hook failed: ${it.javaClass.simpleName}") }
        // 实际渲染容器：com.bilibili.ad.adview.videodetail.upper.AdUpperRootFrameLayout
        // （真机 view hierarchy 的 underplayer_container -> ad_tint_frame）。
        // 数据层/服务层都清掉后它仍可能作为空容器存在，直接对实例置 GONE 最稳。
        runCatching {
            val cls = Class.forName(
                "com.bilibili.ad.adview.videodetail.upper.AdUpperRootFrameLayout", false, cl,
            )
            for (ctor in cls.declaredConstructors) {
                ctor.isAccessible = true
                xp.hook(ctor)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_UNDER, "under_player_banner#viewCtor${ctor.parameterCount}"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, false)) {
                            runCatching { scheduleHideUnderPlayerView(chain.thisObject as? View) }
                        }
                        r
                    }
                armed++
            }
            val attach = cls.declaredMethods.firstOrNull {
                it.name == "onAttachedToWindow" && it.parameterCount == 0
            }
            if (attach != null) {
                attach.isAccessible = true
                xp.hook(attach)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE_UNDER, "under_player_banner#onAttached"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        if (Prefs.bool(Prefs.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, false)) {
                            runCatching { scheduleHideUnderPlayerView(chain.thisObject as? View) }
                        }
                        r
                    }
                armed++
            }
        }.onFailure { Logger.w("adblock", "under_player view hook failed: ${it.javaClass.simpleName}") }
        HookRegistry.register(
            F, SITE_UNDER, "adblock.block_under_player_banner", true, armed > 0,
            reason = if (armed > 0) "ViewReply.cmUnderPlayer hidden" else "ViewReply.cmUnderPlayer not found",
        )
        if (armed > 0) Logger.i("adblock", "under_player banner hook armed=$armed")
    }

    /** 宿主布局会在 attach 后把父容器高度写回来，必须延迟重放几次。 */
    private fun scheduleHideUnderPlayerView(v: View?) {
        if (v == null) return
        hideUnderPlayerView(v)
        v.post { hideUnderPlayerView(v) }
        v.postDelayed({ hideUnderPlayerView(v) }, 350L)
        v.postDelayed({ hideUnderPlayerView(v) }, 1200L)
    }

    /** 隐藏广告 View 本身，并把它的直接包装层（n26）高度压成 0，避免留下 245px 空白。 */
    private fun hideUnderPlayerView(v: View?) {
        if (v == null) return
        v.visibility = View.GONE
        var p = v.parent as? View
        var depth = 0
        while (p != null && depth++ < 6) {
            // n26 是 AdUpperRootFrameLayout 的直接包装；再往上
            // CollapsableChildFrameLayout 是 underplayer_container（固定 245px 的空白来源）。
            p.visibility = View.GONE
            p.layoutParams?.height = 0
            p.requestLayout()
            if (p.javaClass.name.contains("CollapsableChildFrameLayout")) break
            p = p.parent as? View
        }
    }

    private fun installPauseAd(xp: XposedInterface, cl: ClassLoader) {
        var armed = 0
        // 只拦截「开始暂停页流程」h0 和展示判定 e0。
        // 不能拦 requestPausedPage 返回 null：9.21 的 PausedPageService.R 会对结果直接 getData()，
        // 空结果会 NPE 崩溃并留下空白窗口（真机 2026-11-29 已复现）。
        runCatching {
            val cls = Class.forName(PAUSED_PAGE_SERVICE, false, cl)
            for (m in cls.declaredMethods) {
                val skip = when {
                    m.name == "h0" && m.parameterCount == 1 -> true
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
        }.onFailure { Logger.w("adblock", "pause_ad service hook failed: ${it.javaClass.simpleName}") }
        HookRegistry.register(
            F, SITE_PAUSE, "adblock.block_pause_ad", true, armed > 0,
            reason = if (armed > 0) "PausedPageService triggers suppressed" else "PausedPageService anchors missed",
        )
        if (armed > 0) Logger.i("adblock", "pause_ad hook armed=$armed")
    }
}
