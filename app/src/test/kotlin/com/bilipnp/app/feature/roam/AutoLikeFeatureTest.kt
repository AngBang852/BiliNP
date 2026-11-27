package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** AutoLikeFeature（批次5 site22 自动点赞）纯逻辑与锚点契约。 */
class AutoLikeFeatureTest {

    // ---- shouldAutoLike：漫游语义（liked==0 + aid>0 + 每视频一次） ----

    @Test
    fun likesOnlyUnlikedVideos() {
        val seen = HashSet<Long>()
        assertTrue(AutoLikeFeature.shouldAutoLike(0, 170001L, seen))
    }

    @Test
    fun skipsAlreadyLikedOrDisliked() {
        val seen = HashSet<Long>()
        assertFalse(AutoLikeFeature.shouldAutoLike(1, 170001L, seen))
        assertFalse(AutoLikeFeature.shouldAutoLike(2, 170001L, seen))
        // like 提取失败回退 -1（ReqUser 缺失等），宁漏勿误杀。
        assertFalse(AutoLikeFeature.shouldAutoLike(-1, 170001L, seen))
    }

    @Test
    fun skipsInvalidAid() {
        val seen = HashSet<Long>()
        assertFalse(AutoLikeFeature.shouldAutoLike(0, 0L, seen))
        assertFalse(AutoLikeFeature.shouldAutoLike(0, -5L, seen))
    }

    @Test
    fun firesOncePerAid() {
        val seen = HashSet<Long>()
        assertTrue(AutoLikeFeature.shouldAutoLike(0, 170001L, seen))
        seen.add(170001L)
        assertFalse(AutoLikeFeature.shouldAutoLike(0, 170001L, seen))
    }

    // ---- 锚点契约（7.4.0 dump 实测值） ----

    @Test
    fun anchorConstants() {
        assertEquals(22, AutoLikeFeature.SITE)
        assertEquals("com.bapis.bilibili.app.view.v1.ViewMoss", AutoLikeFeature.VIEW_MOSS)
        assertEquals("view", AutoLikeFeature.VIEW_METHOD)
        assertEquals("frame_like", AutoLikeFeature.LIKE_ID_MAIN)
        assertEquals("like_layout", AutoLikeFeature.LIKE_ID_ALT)
        assertEquals("tv.danmaku.bili", AutoLikeFeature.HOST_PACKAGE)
    }

    @Test
    fun retryDelaysMatchUpstream() {
        // 漫游 RunnableC0242l0 case0 无重试链；此处取 DynamicCommentFix 同款三档节奏。
        assertTrue(AutoLikeFeature.RETRY_DELAYS_MS.contentEquals(longArrayOf(300L, 900L, 2200L)))
    }
}
