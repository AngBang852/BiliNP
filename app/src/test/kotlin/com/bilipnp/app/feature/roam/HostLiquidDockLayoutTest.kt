package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostLiquidDockLayoutTest {
    @Test fun compactUsesHostWeightsIncludingPublishAndTracksHiddenTabs() {
        val first = requireNotNull(HostLiquidDockLayout.indicator(360, 56, 1f, 5, 0, true, false))
        val last = requireNotNull(HostLiquidDockLayout.indicator(360, 56, 1f, 5, 4, true, false))
        val following = requireNotNull(HostLiquidDockLayout.indicator(360, 56, 1f, 4, 1, true, false))
        assertEquals(36f, first.x, .01f)
        assertEquals(324f, last.x, .01f)
        assertEquals(135f, following.x, .01f)
        assertEquals(28f, first.y, .01f)
        assertEquals(60f, first.width, .01f)
        assertEquals(44f, first.height, .01f)
    }

    @Test fun wideCentersFixedCellsAndMirrorsRtl() {
        val first = requireNotNull(HostLiquidDockLayout.indicator(800, 56, 1f, 5, 0, false, false))
        val rtl = requireNotNull(HostLiquidDockLayout.indicator(800, 56, 1f, 5, 0, false, true))
        assertEquals(198f, first.x, .01f)
        assertEquals(602f, rtl.x, .01f)
        assertEquals(65f, first.width, .01f)
        assertEquals(36f, requireNotNull(HostLiquidDockLayout.indicator(360, 56, 1f, 5, 0, false, false)).x, .01f)
    }

    @Test fun missingSelectionKeepsOnlyTheShellAndZeroSizeDoesNotDraw() {
        assertNull(HostLiquidDockLayout.indicator(360, 56, 1f, 5, -1, true, false))
        assertNull(HostLiquidDockLayout.indicator(0, 56, 1f, 5, 0, true, false))
        assertNull(HostLiquidDockLayout.indicator(60, 56, 1f, 5, 0, true, false))
    }

    @Test fun nativePillFollowsMeasuredCellInsteadOfAssumingEqualWidths() {
        val box = requireNotNull(HostLiquidDockLayout.measuredIndicator(1440, 168, 3.5f, 1152, 0, 288, 168))
        assertEquals(1296f, box.x, .01f)
        assertEquals(84f, box.y, .01f)
        assertEquals(253f, box.width, .01f)
        assertEquals(133f, box.height, .01f)
        assertNull(HostLiquidDockLayout.measuredIndicator(1440, 168, 3.5f, 1440, 0, 288, 168))
    }

    @Test fun outerPillsHaveTheSameHorizontalAndVerticalInset() {
        val left = requireNotNull(HostLiquidDockLayout.measuredIndicator(1210, 224, 3.5f, 0, 0, 242, 224))
        val right = requireNotNull(HostLiquidDockLayout.measuredIndicator(1210, 224, 3.5f, 968, 0, 242, 224))
        assertEquals(left.y - left.height / 2f, left.x - left.width / 2f, .01f)
        assertEquals(224 - right.y - right.height / 2f, 1210 - right.x - right.width / 2f, .01f)
    }

    @Test fun allUnequalTabPairsAnimateButDuplicateLayoutKeepsTheInFlightCapsule() {
        val width = 1210
        val cells = listOf(0 to 303, 303 to 302, 605 to 302, 907 to 303)
        val pills = cells.map { (left, cellWidth) ->
            requireNotNull(HostLiquidDockLayout.measuredIndicator(width, 224, 3.5f, left, 0, cellWidth, 224))
        }
        assertTrue(pills.first().width - pills[1].width > pills.first().width * .035f)
        for (from in pills) for (to in pills) {
            assertEquals(if (from == to) HostLiquidDockLayout.Placement.KEEP else HostLiquidDockLayout.Placement.ANIMATE,
                HostLiquidDockLayout.placement(from, to))
        }
        assertEquals(HostLiquidDockLayout.Placement.KEEP, HostLiquidDockLayout.placement(pills.first(), null, transient = true))
        assertEquals(HostLiquidDockLayout.Placement.CLEAR, HostLiquidDockLayout.placement(pills.first(), null))
        assertEquals(HostLiquidDockLayout.Placement.SNAP, HostLiquidDockLayout.placement(null, pills.last()))
        assertEquals(HostLiquidDockLayout.Placement.SNAP, HostLiquidDockLayout.placement(pills.first(), pills.last(), motion = false))
    }

    @Test fun committedIndexUsesTheActualRowNotVisibleOrSelectableOrdinal() {
        // The host counts the publish cell and any GONE children; filtering first would shift index 3.
        val row = listOf("home", "hidden", "publish", "mine")
        assertEquals("mine", row[requireNotNull(HostLiquidDockLayout.committedChildIndex(3, row.size))])
        assertEquals(2, HostLiquidDockLayout.committedChildIndex(2, row.size))
        assertNull(HostLiquidDockLayout.committedChildIndex(3, 3))
        assertNull(HostLiquidDockLayout.committedChildIndex(0, 0))
        assertNull(HostLiquidDockLayout.committedChildIndex(-1, row.size))
    }

    @Test fun railOriginChangePreservesWindowSpaceAndDoesNotRestartAnUnchangedTarget() {
        val old = HostLiquidDockLayout.Indicator(180f, 55f, 120f, 50f)
        val rebased = HostLiquidDockLayout.translateX(old, formerOrigin = 24, currentOrigin = 80)
        assertEquals(old.x + 24f, rebased.x + 80f, 0f)
        assertEquals(old.copy(x = 124f), rebased)
        assertEquals(HostLiquidDockLayout.Placement.KEEP, HostLiquidDockLayout.placement(rebased, old.copy(x = 124f)))
        assertEquals(HostLiquidDockLayout.Placement.ANIMATE, HostLiquidDockLayout.placement(rebased, old.copy(x = 140f)))
    }

    @Test fun nativeRailNarrowsRaisesAndGrowsWithOriginalHeightAsFloor() {
        assertEquals(HostLiquidDockLayout.Rail(1210, 224, 42), HostLiquidDockLayout.nativeRail(1440, 3.5f, 5, 168))
        assertEquals(HostLiquidDockLayout.Rail(400, 75, 12), HostLiquidDockLayout.nativeRail(800, 1f, 5, 75))
        assertEquals(HostLiquidDockLayout.Rail(240, 64, 12), HostLiquidDockLayout.nativeRail(250, 1f, 5, 48))
        assertNull(HostLiquidDockLayout.nativeRail(0, 1f, 5, 48))
    }

    @Test fun railWidthShrinksAsHiddenTabsReduceTheTabCount() {
        // ★ 2026-12-13 v3：壳宽贴内容（格数 × 76.8dp + 16dp），但不超过满格 84% 屏宽。
        assertEquals(400, HostLiquidDockLayout.railContentWidth(5, 1f))  // 5×76.8+16
        assertEquals(170, HostLiquidDockLayout.railContentWidth(2, 1f))  // 2×76.8+16 = 169.6 → 170
        assertEquals(93, HostLiquidDockLayout.railContentWidth(1, 1f))
        assertEquals(93, HostLiquidDockLayout.railContentWidth(0, 1f))   // 公式兜底
        // 真机口径（1440px、4x 密度）：5 项 2000px < 84%×1440=1209？否 → 取 84%=1210（满格观感不变）；
        // 2 项 676px < 1210 → 贴内容生效。
        val full = requireNotNull(HostLiquidDockLayout.nativeRail(1440, 3.5f, 5, 168)).width
        val four = requireNotNull(HostLiquidDockLayout.nativeRail(1440, 3.5f, 4, 168)).width
        val three = requireNotNull(HostLiquidDockLayout.nativeRail(1440, 3.5f, 3, 168)).width
        val two = requireNotNull(HostLiquidDockLayout.nativeRail(1440, 3.5f, 2, 168)).width
        assertEquals(1210, full)  // 旧版同款满格宽（84%×1440=1209.6→1210）
        assertTrue(full > four); assertTrue(four > three); assertTrue(three > two)
        assertEquals(595, two)    // (2×76.8+16)dp=170dp ×3.5 = 595px，约屏宽 41%
        // 下限保护：内容宽不会小于 48dp×格数。
        assertTrue(requireNotNull(HostLiquidDockLayout.nativeRail(1440, 3.5f, 2, 48)).width >= 48 * 2 * 3.5f)
    }

    @Test fun featureIsOptInAndPersistable() {
        val key = Prefs.K_ROAM_BOTTOM_LIQUID_DOCK
        assertEquals("roam.bottom.liquid_dock", key)
        assertTrue(Prefs.isAllowedKey(key))
        assertFalse(Prefs.bool(key))
    }
}
