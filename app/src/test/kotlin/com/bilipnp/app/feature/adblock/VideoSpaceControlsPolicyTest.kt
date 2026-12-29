package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.*
import org.junit.Test

class VideoSpaceControlsPolicyTest {
    @Test fun filtersTypedAndExplicitlyLabeledPromotionsOnly() {
        for (type in listOf("CM", "AD", "GAME", "MALL", "PROMOTION", "CREATIVE_PROMOTION")) {
            assertTrue(type, VideoSpaceControlsPolicy.dropRecommendation(type, null, null))
        }
        assertTrue(VideoSpaceControlsPolicy.dropRecommendation("AV", "bilibili://video/1", "创作推广"))
        assertTrue(VideoSpaceControlsPolicy.dropRecommendation("RESOURCE", "bilibili://mall/detail", null))
        assertFalse(VideoSpaceControlsPolicy.dropRecommendation("AV", "bilibili://video/1", "游戏攻略"))
        assertFalse(VideoSpaceControlsPolicy.dropRecommendation("AV", "https://www.bilibili.com/video/BV1?ref=mall", null))
        assertFalse(VideoSpaceControlsPolicy.dropRecommendation(null, "https://biligame.com.invalid/a", null))
    }

    @Test fun videoAndLiveReservationsAreSeparate() {
        assertTrue(VideoSpaceControlsPolicy.isVideoReservation("ugc", "新作预告"))
        assertTrue(VideoSpaceControlsPolicy.isVideoReservation(null, "视频预约"))
        assertFalse(VideoSpaceControlsPolicy.isVideoReservation("live", "预约"))
        assertFalse(VideoSpaceControlsPolicy.isVideoReservation(null, "直播预约"))
        assertFalse(VideoSpaceControlsPolicy.isVideoReservation(null, "订阅合集"))
    }

    @Test fun videoReserveFromTheseusDetailIsRecognized() {
        // 2026-12-29 真机 9.25 详情页实测：theseus.DetailReserveService#c(t590)
        // t590.b = title「视频预约：2027年1月11日 11:00 …」、t590.c = business「video_reserve」
        assertTrue(VideoSpaceControlsPolicy.isVideoReservation("video_reserve", "视频预约：2027年1月11日 11:00 更新巴拿…"))
        // 直播预约仍归「屏蔽直播预约横幅」开关管
        assertFalse(VideoSpaceControlsPolicy.isVideoReservation("live_reserve", "直播预约：今晚八点"))
        // 旧代码把 b/c 读反后传进来的是 (title, business)：这个组合不应命中（防止再次读反字段）
        assertFalse(VideoSpaceControlsPolicy.isVideoReservation("视频预约：2027年1月11日 11:00 更新巴拿…", "video_reserve"))
    }

    @Test fun newSwitchesAreOptIn() {
        for (key in listOf(Prefs.K_ROAM_SPACE_HIDE_RESERVATION, Prefs.K_ADBLOCK_VIDEO_RELATE_CLEAN, Prefs.K_ADBLOCK_VIDEO_RESERVATION)) {
            assertTrue(Prefs.isAllowedKey(key))
            assertFalse(Prefs.bool(key))
        }
    }
}
