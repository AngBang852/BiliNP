package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 播放器底部 4 按钮的提交状态机单测（2026-11-01）。
 *
 * 对齐上游 `PlayerButtonGroupComponent.tsx` 的 5 个 show 表达式与
 * `startOrEndTimingNewSegment` 的标记语义。
 */
class SegmentDraftTest {

    @Before
    fun reset() {
        SegmentDraft.clear()
    }

    // ---- 标记流程 ------------------------------------------------------------

    @Test
    fun `first tap starts marking with a single timestamp`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        val d = SegmentDraft.get()
        assertNotNull(d)
        assertNull(d!!.endMs)          // 只有起点 = 标记中
        assertTrue(SegmentDraft.isMarking())
        assertFalse(SegmentDraft.hasPending())
    }

    @Test
    fun `second tap closes the segment`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        SegmentDraft.toggle(25_000L, "sponsor")
        val d = SegmentDraft.get()!!
        assertEquals(10_000L, d.startMs)
        assertEquals(25_000L, d.endMs)
        assertFalse(SegmentDraft.isMarking())
        assertTrue(SegmentDraft.hasPending())
    }

    @Test
    fun `reverse order is normalized`() {
        // 用户往回拖过：起点比终点晚，要自动纠正成 [小, 大]
        SegmentDraft.toggle(30_000L, "sponsor")
        SegmentDraft.toggle(12_000L, "sponsor")
        val d = SegmentDraft.get()!!
        assertEquals(12_000L, d.startMs)
        assertEquals(30_000L, d.endMs)
    }

    @Test
    fun `too short segment is discarded`() {
        // <1 秒多半是误触：丢弃，不留垃圾草稿
        SegmentDraft.toggle(10_000L, "sponsor")
        SegmentDraft.toggle(10_500L, "sponsor")
        assertNull(SegmentDraft.get())
        assertFalse(SegmentDraft.hasPending())
    }

    @Test
    fun `exactly one second is accepted`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        SegmentDraft.toggle(11_000L, "sponsor")
        assertTrue(SegmentDraft.hasPending())
    }

    // ---- 4 个按钮的显隐（与上游 show 表达式一一对应） -------------------------

    @Test
    fun `upload shows only when a complete draft exists`() {
        assertFalse(SegmentDraft.showUpload())
        SegmentDraft.toggle(10_000L, "sponsor")
        assertFalse("标记中不该显示提交", SegmentDraft.showUpload())
        SegmentDraft.toggle(20_000L, "sponsor")
        assertTrue(SegmentDraft.showUpload())
    }

    @Test
    fun `delete shows only when a complete draft exists`() {
        assertFalse(SegmentDraft.showDelete())
        SegmentDraft.toggle(10_000L, "sponsor")
        assertFalse("标记中不显示删除（此时该用取消）", SegmentDraft.showDelete())
        SegmentDraft.toggle(20_000L, "sponsor")
        assertTrue(SegmentDraft.showDelete())
    }

    @Test
    fun `cancel shows only while marking`() {
        assertFalse(SegmentDraft.showCancel())
        SegmentDraft.toggle(10_000L, "sponsor")
        assertTrue(SegmentDraft.showCancel())
        SegmentDraft.toggle(20_000L, "sponsor")
        assertFalse("标完了就不该有取消按钮", SegmentDraft.showCancel())
    }

    // ---- 取消 / 清空 ---------------------------------------------------------

    @Test
    fun `cancel drops only the in-progress draft`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        SegmentDraft.cancel()
        assertNull(SegmentDraft.get())
    }

    @Test
    fun `cancel on a complete draft does nothing`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        SegmentDraft.toggle(20_000L, "sponsor")
        SegmentDraft.cancel()
        // 完整的草稿不该被「取消」吃掉 —— 那要用删除
        assertNotNull(SegmentDraft.get())
        assertTrue(SegmentDraft.hasPending())
    }

    @Test
    fun `clear drops everything`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        SegmentDraft.toggle(20_000L, "sponsor")
        SegmentDraft.clear()
        assertNull(SegmentDraft.get())
    }

    // ---- 提交参数 ------------------------------------------------------------

    @Test
    fun `submitArgs returns null while marking`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        assertNull(SegmentDraft.submitArgs())
    }

    @Test
    fun `submitArgs returns null with no draft`() {
        assertNull(SegmentDraft.submitArgs())
    }

    @Test
    fun `submitArgs carries category and millis`() {
        SegmentDraft.toggle(10_000L, "intro")
        SegmentDraft.toggle(25_000L, "intro")
        val r = SegmentDraft.submitArgs()
        assertNotNull(r)
        assertEquals("intro", r!!.category)
        assertEquals(10_000, r.startMs)
        assertEquals(25_000, r.endMs)
    }

    @Test
    fun `clearAfterSubmit resets state`() {
        SegmentDraft.toggle(10_000L, "sponsor")
        SegmentDraft.toggle(20_000L, "sponsor")
        SegmentDraft.clearAfterSubmit()
        assertNull(SegmentDraft.get())
        assertFalse(SegmentDraft.showUpload())
    }

    // ---- 时间格式 ------------------------------------------------------------

    @Test
    fun `formatMs pads seconds`() {
        assertEquals("0:05", SegmentDraft.formatMs(5_000L))
        assertEquals("3:20", SegmentDraft.formatMs(200_000L))
        assertEquals("0:00", SegmentDraft.formatMs(0L))
        assertEquals("0:00", SegmentDraft.formatMs(-5_000L))
    }
}
