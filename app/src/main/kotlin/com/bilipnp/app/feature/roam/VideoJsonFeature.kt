package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「屏蔽关注UP主引导」（site 100）与「隐藏活动标签」（site 101）的装钩层。
 *
 * 两项都落在本模块既有的 okhttp 汇聚点 [OkHttpJsonRewrite] 所钩的
 * `com.bilibili.lib.moss.util.a#intercept`，与
 * [com.bilipnp.app.feature.adblock.BangumiAdsFeature]（site 46）、
 * [com.bilipnp.app.feature.adblock.DmFeedbackFeature]、[SpaceJsonFeature]（site 105）
 * 同一宿主方法、**不同 id**（`makeId` 含 site 与 sig；libxposed 允许同一方法多条 hook）。
 *
 * 顺序纪律与风险控制见 [OkHttpJsonRewrite] 的 KDoc。
 */
internal object VideoJsonFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val SITE_FAN_GUIDE = 100
    private const val SITE_ACTIVITY_TAB = 101

    private const val SIG_FAN_GUIDE =
        "roam.video_block_fan_guide(moss okhttp intercept json rewrite)"
    private const val SIG_ACTIVITY_TAB =
        "roam.video_hide_activity_tab(moss okhttp intercept json rewrite)"

    /** 短状态行（`HookRegistry.report()` 超 8192 字符会被 Logger 脱敏，见批次13 教训）。 */
    private val statuses = linkedMapOf<Int, String>()

    internal fun fanGuideOn(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_VIDEO_BLOCK_FAN_GUIDE)

    internal fun activityTabOn(): Boolean =
        RoamFeature.enabled() && Prefs.bool(Prefs.K_VIDEO_HIDE_ACTIVITY_TAB)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        arm(
            xp, cl, SITE_FAN_GUIDE, SIG_FAN_GUIDE, fanGuideOn(),
            path = VideoJsonPolicy.PATH_LIKE_TRIPLE,
            isTarget = VideoJsonPolicy::isLikeTriple,
            rewrite = VideoJsonPolicy::rewriteLikeTriple,
        )
        arm(
            xp, cl, SITE_ACTIVITY_TAB, SIG_ACTIVITY_TAB, activityTabOn(),
            path = "${VideoJsonPolicy.PATH_SEASON} | ${VideoJsonPolicy.PATH_SEASON_FAV}",
            isTarget = VideoJsonPolicy::isSeason,
            rewrite = VideoJsonPolicy::rewriteSeason,
        )
        Logger.i(
            "roam",
            "video_json batch16: " +
                statuses.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                "  [site100 like/triple, 101 season activity_tab]",
        )
        Logger.i("roam", HookRegistry.report())
    }

    private fun arm(
        xp: XposedInterface,
        cl: ClassLoader,
        site: Int,
        sig: String,
        on: Boolean,
        path: String,
        isTarget: (String?) -> Boolean,
        rewrite: (String?) -> String?,
    ) {
        val outcome = OkHttpJsonRewrite.arm(
            xp = xp,
            cl = cl,
            feature = F,
            site = site,
            sig = sig,
            on = on,
            path = path,
            tag = "video json",
            isTarget = isTarget,
            rewrite = rewrite,
        )
        register(site, sig, outcome.resolved, outcome.armed, outcome.reason)
    }

    private fun register(site: Int, sig: String, resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(F, site, sig, resolved, armed, reason)
        statuses[site] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
    }
}
