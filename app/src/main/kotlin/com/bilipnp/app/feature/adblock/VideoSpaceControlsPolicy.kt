package com.bilipnp.app.feature.adblock

import java.net.URI
import java.util.Locale

internal object VideoSpaceControlsPolicy {
    private val blockedTypes = setOf("cm", "ad", "ads", "ad_av", "game", "mall", "promotion", "promo", "creative_promotion")
    private val blockedBadges = setOf("广告", "推广", "创作推广", "游戏", "会员购")

    fun dropRecommendation(type: String?, uri: String?, badge: String?): Boolean {
        if (type?.lowercase(Locale.ROOT) in blockedTypes || badge?.trim() in blockedBadges) return true
        val url = runCatching { URI(uri.orEmpty()) }.getOrNull() ?: return false
        val host = url.host?.lowercase(Locale.ROOT) ?: return false
        val path = url.path.orEmpty()
        return when (url.scheme?.lowercase(Locale.ROOT)) {
            "bilibili" -> host in setOf("mall", "game", "game_center", "ad", "commercial")
            "http", "https" -> host == "mall.bilibili.com" || host == "game.bilibili.com" ||
                host == "gamecenter.bilibili.com" || host == "biligame.com" || host.endsWith(".biligame.com") ||
                (host == "www.bilibili.com" && (path == "/mall" || path.startsWith("/mall/")))
            else -> false
        }
    }

    /** Keep explicitly live reservations under the existing, separate live switch. */
    fun isVideoReservation(business: String?, text: String?): Boolean {
        val kind = business.orEmpty().trim().lowercase(Locale.ROOT)
        val title = text.orEmpty().trim()
        if (kind in setOf("live", "live_order", "live_reserve") || title.contains("直播")) return false
        return kind in setOf("video", "archive", "ugc", "video_order", "video_reserve") ||
            title.contains("视频预约") || title.contains("预约视频") || title.contains("预约投稿") ||
            title.startsWith("预约")
    }
}
