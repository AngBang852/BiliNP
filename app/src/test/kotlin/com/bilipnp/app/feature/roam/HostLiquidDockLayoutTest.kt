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
        assertEquals(239f, box.width, .01f)
        assertEquals(133f, box.height, .01f)
        assertNull(HostLiquidDockLayout.measuredIndicator(1440, 168, 3.5f, 1440, 0, 288, 168))
    }

    @Test fun nativeRailNarrowsRaisesAndGrowsWithOriginalHeightAsFloor() {
        assertEquals(HostLiquidDockLayout.Rail(1210, 224, 42), HostLiquidDockLayout.nativeRail(1440, 3.5f, 5, 168))
        assertEquals(HostLiquidDockLayout.Rail(400, 75, 12), HostLiquidDockLayout.nativeRail(800, 1f, 5, 75))
        assertEquals(HostLiquidDockLayout.Rail(240, 64, 12), HostLiquidDockLayout.nativeRail(250, 1f, 5, 48))
        assertNull(HostLiquidDockLayout.nativeRail(0, 1f, 5, 48))
    }

    @Test fun featureIsOptInAndPersistable() {
        val key = Prefs.K_ROAM_BOTTOM_LIQUID_DOCK
        assertEquals("roam.bottom.liquid_dock", key)
        assertTrue(Prefs.isAllowedKey(key))
        assertFalse(Prefs.bool(key))
    }
}
