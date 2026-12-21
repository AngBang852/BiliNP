package com.bilipnp.app.feature.roam

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「底栏 → 隐藏关注直播头像」纯逻辑测试。 */
class BottomTabLiveAvatarTest {

    @Test
    fun `only strips a non-null cover when enabled`() {
        assertTrue(BottomTabLiveAvatarFeature.shouldStrip(enabled = true, cover = Any()))
        assertFalse(BottomTabLiveAvatarFeature.shouldStrip(enabled = false, cover = Any()))
        assertFalse(BottomTabLiveAvatarFeature.shouldStrip(enabled = true, cover = null))
    }

    @Test
    fun `anchor names are the 9_24 dex verified ones`() {
        // 2026-12-21：9.24 的 R8 重排把底栏类改成 r6z2 / blq0（9.21 是 q8w2 / tlp0）。
        assertTrue(BottomTabLiveAvatarFeature.ACTION_CLASS.endsWith("r6z2"))
        assertTrue(BottomTabLiveAvatarFeature.COVER_CLASS.endsWith("blq0"))
        assertTrue(BottomTabLiveAvatarFeature.VIEW_MODEL_CLASS.endsWith("HomeFrameViewModel"))
    }
}
