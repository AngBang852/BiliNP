package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SkipController] 的 JVM 单测。
 *
 * 这个类决定了"什么时候跳"，所以它的边界就是模块的**行为基线**：
 * 误跳一次比不跳更伤 —— 用户会立刻卸载模块。
 */
class SkipControllerTest {

    private var modes = mutableMapOf<SponsorCategory, CategoryMode>()

    private fun controller(
        minSegmentMs: Long = SkipController.DEFAULT_MIN_SEGMENT_MS,
        skipWhenEnteringMiddle: Boolean = true,
    ) = SkipController(
        modeOf = { modes[it] ?: CategoryMode.DISABLED },
        minSegmentMs = minSegmentMs,
        skipWhenEnteringMiddle = skipWhenEnteringMiddle,
    )

    private fun seg(
        start: Long,
        end: Long,
        category: String = SponsorCategory.SPONSOR.key,
        uuid: String = "u-$start",
    ) = SkipSegment(start, end, category, uuid, false)

    private fun autoSkipSponsor() {
        modes[SponsorCategory.SPONSOR] = CategoryMode.AUTO_SKIP
    }

    /**
     * 片段命中区间是 `[start, end)`，且**同一片段只跳一次**。
     * 所以这里对每个位置都用一个全新 controller —— 复用同一个会把片段提前消费掉。
     */
    private fun decideAt(positionMs: Long, vararg segs: SkipSegment): SkipDecision {
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(segs.toList())
        return c.decide(positionMs)
    }

    @Test
    fun `auto skip segment triggers a seek to its end`() {
        autoSkipSponsor()
        val s = seg(10_000, 20_000)

        assertEquals(SkipDecision.None, decideAt(9_999, s))            // 片段之前
        assertEquals(SkipDecision.Skip(20_000, s), decideAt(10_000, s)) // 恰在起点
        assertEquals(SkipDecision.Skip(20_000, s), decideAt(19_999, s)) // 片段内部
        assertEquals(SkipDecision.None, decideAt(20_000, s))            // 到达末尾
    }

    @Test
    fun `updated minimum applies without rebuilding the controller`() {
        autoSkipSponsor()
        var limit = 5_000L
        val c = SkipController(modeOf = { modes[it] ?: CategoryMode.DISABLED }, minimumDuration = { limit })
        val s = seg(10_000, 13_000)
        c.onSegments(listOf(s))
        assertEquals(SkipDecision.None, c.decide(10_000))
        limit = 2_000L
        assertEquals(SkipDecision.Skip(13_000, s), c.decide(10_200))
    }

    @Test
    fun `manual offer follows actual position even when arriving inside a segment`() {
        modes[SponsorCategory.SPONSOR] = CategoryMode.MANUAL_SKIP
        val c = controller(skipWhenEnteringMiddle = false)
        val ad = seg(10_000, 20_000)
        c.onSegments(listOf(ad))
        assertEquals(null, c.manualCandidate(16_000))
        assertEquals(ad, c.manualCandidate(16_000, includeSeekInside = true))
        assertEquals(null, c.manualCandidate(20_000, includeSeekInside = true))
        assertEquals(SkipDecision.None, c.decide(16_000))
    }

    @Test
    fun `non auto skip modes never cause a seek`() {
        modes[SponsorCategory.SPONSOR] = CategoryMode.MANUAL_SKIP
        val manual = controller()
        manual.onVideoChanged("BV1", 1L)
        manual.onSegments(listOf(seg(10_000, 20_000)))
        assertEquals(SkipDecision.None, manual.decide(15_000))
        // 但仍应画在进度条上，供用户手动点
        assertEquals(1, manual.overlaySegments().size)

        modes[SponsorCategory.SPONSOR] = CategoryMode.SHOW_OVERLAY
        val overlay = controller()
        overlay.onVideoChanged("BV1", 1L)
        overlay.onSegments(listOf(seg(10_000, 20_000)))
        assertEquals(SkipDecision.None, overlay.decide(15_000))
        assertEquals(1, overlay.overlaySegments().size)

        modes[SponsorCategory.SPONSOR] = CategoryMode.DISABLED
        val disabled = controller()
        disabled.onVideoChanged("BV1", 1L)
        disabled.onSegments(listOf(seg(10_000, 20_000)))
        assertEquals(SkipDecision.None, disabled.decide(15_000))
        // DISABLED 连标注都不画
        assertTrue(disabled.overlaySegments().isEmpty())
    }

    @Test
    fun `segments shorter than the minimum are ignored`() {
        autoSkipSponsor()
        val c = controller(minSegmentMs = 1_000)
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(seg(10_000, 10_999)))
        assertEquals(SkipDecision.None, c.decide(10_500))
    }

    @Test
    fun `the same segment is skipped only once`() {
        autoSkipSponsor()
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(seg(10_000, 20_000, uuid = "once")))

        assertTrue(c.decide(12_000) is SkipDecision.Skip)
        // seek 若被宿主拒绝，位置仍在片段内 —— 不能因此反复 seek
        assertTrue(c.decide(12_000) is SkipDecision.None)
        assertTrue(c.decide(13_000) is SkipDecision.None)
    }

    @Test
    fun `markFailed allows a retry after a rejected seek`() {
        autoSkipSponsor()
        val c = controller()
        val s = seg(10_000, 20_000, uuid = "retry")
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(s))

        assertTrue(c.decide(12_000) is SkipDecision.Skip)
        c.markFailed(s)
        assertTrue(c.decide(12_000) is SkipDecision.Skip)
    }

    @Test
    fun `segments without uuid are never latched`() {
        // 上游数据可能缺 UUID；此时退化为"位置离开片段就不再命中"，仍不应死循环
        autoSkipSponsor()
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(seg(10_000, 20_000, uuid = "")))
        assertTrue(c.decide(12_000) is SkipDecision.Skip)
        assertTrue(c.decide(12_000) is SkipDecision.Skip)
        assertEquals(SkipDecision.None, c.decide(20_000))
    }

    @Test
    fun `entering a segment in the middle can be configured not to skip`() {
        autoSkipSponsor()
        val c = controller(skipWhenEnteringMiddle = false)
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(seg(10_000, 20_000)))

        // 恰好在起点：跳
        assertTrue(c.decide(10_000) is SkipDecision.Skip)

        val c2 = controller(skipWhenEnteringMiddle = false)
        c2.onVideoChanged("BV1", 1L)
        c2.onSegments(listOf(seg(10_000, 20_000)))
        // 拖进片段中间：不跳（避免"我只是想拖到这里"被强行弹走）
        assertEquals(SkipDecision.None, c2.decide(15_000))
    }

    @Test
    fun `unknown categories are ignored rather than defaulted on`() {
        modes[SponsorCategory.SPONSOR] = CategoryMode.AUTO_SKIP
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        // 上游随时可能新增分类
        c.onSegments(listOf(seg(10_000, 20_000, category = "brand_new_category")))
        assertEquals(SkipDecision.None, c.decide(12_000))
        assertTrue(c.overlaySegments().isEmpty())
    }

    @Test
    fun `switching video resets consumed state`() {
        autoSkipSponsor()
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(seg(10_000, 20_000, uuid = "shared")))
        assertTrue(c.decide(12_000) is SkipDecision.Skip)

        // 换分 P：同一个 UUID 应当可以再次跳（上游 UUID 在分 P 间可能复用）
        c.onVideoChanged("BV1", 2L)
        c.onSegments(listOf(seg(10_000, 20_000, uuid = "shared")))
        assertTrue(c.decide(12_000) is SkipDecision.Skip)
    }

    @Test
    fun `same video and cid is not treated as a switch`() {
        autoSkipSponsor()
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(seg(10_000, 20_000, uuid = "x")))
        assertTrue(c.decide(12_000) is SkipDecision.Skip)
        // 同视频重复上报（宿主会反复回调）不能清掉状态
        c.onVideoChanged("BV1", 1L)
        assertTrue(c.decide(12_000) is SkipDecision.None)
    }

    @Test
    fun `negative position is never a skip`() {
        autoSkipSponsor()
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(listOf(seg(0, 20_000)))
        assertEquals(SkipDecision.None, c.decide(-1))
    }

    @Test
    fun `overlapping segments chain forward instead of stranding the viewer`() {
        autoSkipSponsor()
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(
            listOf(
                seg(0, 5_000, uuid = "a"),
                seg(10_000, 20_000, uuid = "b"),
                seg(15_000, 30_000, uuid = "c"),
            ),
        )
        // 位置 15s 同时落在 b 与 c 内：命中先出现的 b
        val d = c.decide(15_000)
        assertTrue(d is SkipDecision.Skip)
        assertEquals("b", (d as SkipDecision.Skip).segment.uuid)

        // b 已消费，落点 20s 仍在 c 内 => 继续跳到 c 的末尾。
        // 不能在这里返回 None：否则用户会被丢在广告正中间。
        val d2 = c.decide(20_000)
        assertTrue(d2 is SkipDecision.Skip)
        assertEquals("c", (d2 as SkipDecision.Skip).segment.uuid)
        assertEquals(30_000L, (d2 as SkipDecision.Skip).toMs)

        // c 也消费完之后，重叠区不再产生跳转
        assertTrue(c.decide(25_000) is SkipDecision.None)
    }

    @Test
    fun `disabled categories are excluded from the overlay`() {
        modes[SponsorCategory.SPONSOR] = CategoryMode.AUTO_SKIP
        modes[SponsorCategory.INTRO] = CategoryMode.SHOW_OVERLAY
        val c = controller()
        c.onVideoChanged("BV1", 1L)
        c.onSegments(
            listOf(
                seg(0, 5_000, category = SponsorCategory.SPONSOR.key),
                seg(10_000, 20_000, category = SponsorCategory.INTRO.key),
                seg(30_000, 40_000, category = SponsorCategory.OUTRO.key),   // 未配置 => DISABLED
            ),
        )
        val overlay = c.overlaySegments()
        assertEquals(2, overlay.size)
        assertFalse(overlay.any { it.category == SponsorCategory.OUTRO.key })
    }
}
