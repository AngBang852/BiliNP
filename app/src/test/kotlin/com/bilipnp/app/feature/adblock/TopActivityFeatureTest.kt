package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [TopActivityFeature] 的纯逻辑与锚点常量核对（不依赖宿主）。 */
class TopActivityFeatureTest {

    @Test
    fun anchorDescriptorsMatchHostDex() {
        // 三个描述符都是 dxq.py 在宿主 7.4.0 上实测出来的，改动必须同步改这里。
        assertEquals(
            "com.bapis.bilibili.broadcast.message.main.ResourceMoss",
            TopActivityFeature.MOSS_SERVICE,
        )
        assertEquals(
            "com.bilibili.lib.moss.api.MossResponseHandler",
            TopActivityFeature.MOSS_HANDLER,
        )
        assertEquals(
            "com.bapis.bilibili.broadcast.message.main.TopActivityReply",
            TopActivityFeature.TOP_ACTIVITY_REPLY,
        )
    }

    @Test
    fun dropsTopActivityReplyWhenSwitchedOn() {
        assertTrue(TopActivityFeature.shouldDrop(TopActivityFeature.TOP_ACTIVITY_REPLY, true))
    }

    @Test
    fun keepsReplyWhenSwitchedOff() {
        assertFalse(TopActivityFeature.shouldDrop(TopActivityFeature.TOP_ACTIVITY_REPLY, false))
    }

    @Test
    fun keepsUnrelatedPayload() {
        assertFalse(
            TopActivityFeature.shouldDrop(
                "com.bapis.bilibili.broadcast.message.main.RedDot",
                true,
            ),
        )
    }

    @Test
    fun keepsMissingPayload() {
        assertFalse(TopActivityFeature.shouldDrop(null, true))
        assertFalse(TopActivityFeature.shouldDrop(null, false))
    }
}
