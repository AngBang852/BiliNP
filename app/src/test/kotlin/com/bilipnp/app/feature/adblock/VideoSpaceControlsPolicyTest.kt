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

    @Test fun newSwitchesAreOptIn() {
        for (key in listOf(Prefs.K_ROAM_SPACE_HIDE_RESERVATION, Prefs.K_ADBLOCK_VIDEO_RELATE_CLEAN, Prefs.K_ADBLOCK_VIDEO_RESERVATION)) {
            assertTrue(Prefs.isAllowedKey(key))
            assertFalse(Prefs.bool(key))
        }
    }
}
