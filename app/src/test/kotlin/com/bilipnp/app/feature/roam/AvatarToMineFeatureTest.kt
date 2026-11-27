package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AvatarToMineFeature（批次5 site25，上游 `disable_main_page_story`）的 JVM 单测。
 *
 * 三类断言：
 * 1. 纯逻辑 [AvatarToMineFeature.shouldPatch] 的组合表；
 * 2. 锚点契约常量/方法表（防止上游语义在重构中漂移）；
 * 3. **真反射路径**：用同形夹具 [FakeTopLeft] 调 [AvatarToMineFeature.applyToTopLeft]，
 *    断言 5 个 clear* 被调用、`getUrl/getUrlV2` 的 StringValue 与 `getGotoV2` 的
 *    Int64Value 被写成了「我的」页地址与 1。
 */
class AvatarToMineFeatureTest {

    // ---- 1. 门控组合 ----------------------------------------------------------

    @Test
    fun patchesOnlyWhenBothMasterAndOptionOn() {
        assertTrue(AvatarToMineFeature.shouldPatch(masterOn = true, optionOn = true))
    }

    @Test
    fun doesNotPatchWhenMasterOff() {
        assertFalse(AvatarToMineFeature.shouldPatch(masterOn = false, optionOn = true))
    }

    @Test
    fun doesNotPatchWhenOptionOff() {
        assertFalse(AvatarToMineFeature.shouldPatch(masterOn = true, optionOn = false))
    }

    @Test
    fun doesNotPatchWhenBothOff() {
        assertFalse(AvatarToMineFeature.shouldPatch(masterOn = false, optionOn = false))
    }

    // ---- 2. 锚点契约 ----------------------------------------------------------

    @Test
    fun anchorConstantsMatchUpstream() {
        assertEquals(25, AvatarToMineFeature.SITE)
        assertEquals(
            "com.bapis.bilibili.app.distribution.setting.experimental.MultipleTusConfig",
            AvatarToMineFeature.HOST_CONFIG,
        )
        assertEquals("getTopLeft", AvatarToMineFeature.HOST_GETTER)
        // 2026-10-20 真机改判：上游的 `bilibili://root?tab_name=我的` 在本版本点了没反应，
        // 改用 7.4.0 字符串表里存在的 `bilibili://user_center/mine`；上游值保留为对照常量。
        assertEquals("bilibili://user_center/mine", AvatarToMineFeature.MINE_URL)
        assertEquals("bilibili://root?tab_name=我的", AvatarToMineFeature.MINE_URL_UPSTREAM)
        assertEquals("1", AvatarToMineFeature.GOTO_STRING)
        assertEquals(1L, AvatarToMineFeature.GOTO_V2_LONG)
    }

    @Test
    fun clearMethodTableMatchesUpstreamFe2() {
        assertEquals(
            listOf(
                "clearBadge",
                "clearListenBackgroundImage",
                "clearListenForegroundImage",
                "clearStoryBackgroundImage",
                "clearStoryForegroundImage",
            ),
            AvatarToMineFeature.CLEAR_METHODS,
        )
    }

    @Test
    fun urlAndGotoGetterTablesMatchUpstreamFe2() {
        assertEquals(listOf("getUrl", "getUrlV2"), AvatarToMineFeature.URL_GETTERS)
        assertEquals(listOf("getGoto", "getGotoV2"), AvatarToMineFeature.GOTO_GETTERS)
    }

    // ---- 3. 真反射路径 --------------------------------------------------------

    @Test
    fun applyToTopLeftClearsAllFiveFields() {
        val topLeft = FakeTopLeft()
        AvatarToMineFeature.applyToTopLeft(topLeft)
        assertTrue(topLeft.badgeCleared)
        assertTrue(topLeft.listenBackgroundCleared)
        assertTrue(topLeft.listenForegroundCleared)
        assertTrue(topLeft.storyBackgroundCleared)
        assertTrue(topLeft.storyForegroundCleared)
    }

    @Test
    fun applyToTopLeftRetargetsBothUrlsToMine() {
        val topLeft = FakeTopLeft()
        val patched = AvatarToMineFeature.applyToTopLeft(topLeft)
        assertEquals(2, patched)
        assertEquals(AvatarToMineFeature.MINE_URL, topLeft.getUrl().stored)
        assertEquals(AvatarToMineFeature.MINE_URL, topLeft.getUrlV2().stored)
    }

    @Test
    fun applyToTopLeftWritesGotoValues() {
        val topLeft = FakeTopLeft()
        AvatarToMineFeature.applyToTopLeft(topLeft)
        assertEquals(AvatarToMineFeature.GOTO_STRING, topLeft.getGoto().stored)
        // Int64Value.setValue(long)：实现先试 Long 再兜底 Int，夹具只认 Long
        assertEquals(AvatarToMineFeature.GOTO_V2_LONG, topLeft.getGotoV2().stored)
    }

    @Test
    fun applyToTopLeftToleratesNull() {
        assertEquals(0, AvatarToMineFeature.applyToTopLeft(null))
    }

    @Test
    fun applyToTopLeftToleratesObjectWithoutAnyTargetMethod() {
        // 宿主类被混淆/裁剪时不得抛：整块应静默返回 0
        assertEquals(0, AvatarToMineFeature.applyToTopLeft(Any()))
    }

    // ---- 夹具：与 7.4.0 TopLeft/StringValue/Int64Value 同形 --------------------

    class FakeStringValue {
        var stored: String? = null
        fun setValue(v: String) { stored = v }
        fun getValue(): String? = stored
    }

    class FakeInt64Value {
        var stored: Long = 0L
        fun setValue(v: Long) { stored = v }
        fun getValue(): Long = stored
    }

    class FakeTopLeft {
        var badgeCleared = false
        var listenBackgroundCleared = false
        var listenForegroundCleared = false
        var storyBackgroundCleared = false
        var storyForegroundCleared = false

        // 字段名避开 getUrl/getGoto（否则 Kotlin 属性生成的 getUrl() 与夹具方法 JVM 签名冲突）
        private val urlSlot = FakeStringValue()
        private val urlV2Slot = FakeStringValue()
        private val gotoSlot = FakeStringValue()
        private val gotoV2Slot = FakeInt64Value()

        fun clearBadge() { badgeCleared = true }
        fun clearListenBackgroundImage() { listenBackgroundCleared = true }
        fun clearListenForegroundImage() { listenForegroundCleared = true }
        fun clearStoryBackgroundImage() { storyBackgroundCleared = true }
        fun clearStoryForegroundImage() { storyForegroundCleared = true }

        fun getUrl(): FakeStringValue = urlSlot
        fun getUrlV2(): FakeStringValue = urlV2Slot
        fun getGoto(): FakeStringValue = gotoSlot
        fun getGotoV2(): FakeInt64Value = gotoV2Slot
    }
}
