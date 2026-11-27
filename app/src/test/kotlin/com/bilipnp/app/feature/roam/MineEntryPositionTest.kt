package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「我的」页模块入口的插入位置（2026-10-21 用户：「模块入口插在设置下面后面不要在前面了」）。
 *
 * 历史：入口原本 `items.add(0, item)`（排在最前，后面又出现了频道中心），
 * 用户要求改成**排在宿主「设置」那一行后面**。
 */
class MineEntryPositionTest {

    /** 与宿主 `MenuGroup$Item` 同形的假类（public 字段名逐字对齐）。 */
    class FakeItem(@JvmField var title: String?)

    @Test
    fun `entry goes right after the host settings row`() {
        val items = listOf<Any?>(
            FakeItem("频道中心"),
            FakeItem("联系客服"),
            FakeItem("听视频"),
            FakeItem("设置"),
        )
        assertEquals(4, MineEntryFeature.insertionIndex(items))
    }

    @Test
    fun `entry goes after settings even when settings is in the middle`() {
        val items = listOf<Any?>(
            FakeItem("频道中心"),
            FakeItem("设置"),
            FakeItem("听视频"),
        )
        assertEquals(2, MineEntryFeature.insertionIndex(items))
    }

    @Test
    fun `entry is appended when there is no settings row`() {
        // 不退回 index 0 —— 那样又跑到最前面去了。
        val items = listOf<Any?>(FakeItem("频道中心"), FakeItem("联系客服"))
        assertEquals(2, MineEntryFeature.insertionIndex(items))
    }

    @Test
    fun `entry index is zero only for an empty list`() {
        assertEquals(0, MineEntryFeature.insertionIndex(emptyList()))
    }

    @Test
    fun `settings title matches host verbatim`() {
        assertEquals("设置", MineEntryFeature.HOST_SETTINGS_TITLE)
    }

    @Test
    fun `null entries are tolerated`() {
        val items = listOf<Any?>(null, FakeItem("设置"), null)
        assertEquals(2, MineEntryFeature.insertionIndex(items))
    }
}
