package com.bilipnp.app.feature.quality

import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Account
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.MemberDecision
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.MemberReason
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Network
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Stream
import com.bilipnp.app.feature.quality.PlayerQuality921Policy.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerQuality921PolicyTest {
    private val anonymous = Account(false, false)
    private val logged = Account(true, false)
    private val vip = Account(true, true)
    private val streams = listOf(Stream(16, false, false, 0), Stream(32, false, false, 0),
        Stream(80, true, false, 0), Stream(112, true, true, 0), Stream(125, true, true, 22))
    private val available = listOf(15, 32, 80, 112, 125, 127)

    @Test fun fourProfilesAreIndependent() {
        fun target(surface: Surface, network: Network) = PlayerQuality921Policy.target(surface, network, "16", "80", "32", "6")
        assertEquals(16, target(Surface.HALF, Network.WIFI))
        assertEquals(80, target(Surface.FULL, Network.WIFI))
        assertEquals(32, target(Surface.FULL, Network.MOBILE))
        assertEquals(6, target(Surface.MINI, Network.MOBILE))
        assertNull(target(Surface.FULL, Network.UNKNOWN))
    }

    @Test fun followUsesCurrentFullscreenNetworkAndDefaultsRemainLocal() {
        with(PlayerQuality921Policy) {
            assertEquals(80, target(Surface.HALF, Network.WIFI, "1", "80", "64", "0"))
            assertEquals(64, target(Surface.MINI, Network.MOBILE, "0", "80", "64", "1"))
            assertNull(target(Surface.MINI, Network.UNKNOWN, "32", "80", "64", "1"))
            assertNull(target(Surface.FULL, Network.WIFI, "16", "1", "0", "32"))
            assertNull(target(Surface.HALF, Network.WIFI, "0", "80", "64", "32"))
            assertNull(target(Surface.MINI, Network.WIFI, "16", "80", "64", "21"))
        }
    }

    @Test fun manualAndMissingMetadataKeepTheHostChoice() {
        assertEquals(80, PlayerQuality921Policy.select(80, available, streams, vip, 16, true, explicit = true))
        assertEquals(80, PlayerQuality921Policy.select(80, available, null, vip, 16, true, explicit = false))
        assertEquals(80, PlayerQuality921Policy.select(80, emptyList(), streams, vip, 16, true, explicit = false))
    }

    @Test fun picksOnlyPresentAndEligibleStreamsBelowTheCap() {
        with(PlayerQuality921Policy) {
            assertEquals(16, select(80, available, streams, vip, 16, false, false))
            assertEquals(32, select(16, available, streams, anonymous, 127, false, false))
            assertEquals(80, select(16, available, streams, logged, 127, false, false))
            assertEquals(112, select(16, available, streams, vip, 127, false, false))
            assertEquals(80, select(16, listOf(80, 125), streams, vip, 127, false, false))
        }
    }

    @Test fun previewsAndLimitedStreamsAreNotPromoted() {
        val restricted = streams + listOf(Stream(116, false, false, 0, preview = true),
            Stream(120, false, false, 0, limited = true), Stream(127, false, false, 0, memberGrant = true))
        val provided = available + listOf(116, 120)
        assertEquals(80, PlayerQuality921Policy.select(80, provided, restricted, logged, 127, false, false))
        assertEquals(112, PlayerQuality921Policy.select(80, provided, restricted, vip, 120, false, false))
        assertEquals(127, PlayerQuality921Policy.select(80, provided, restricted, vip, null, true, false))
    }

    @Test fun legacyMemberPreferenceRespectsTheHostPlaybackRange() {
        with(PlayerQuality921Policy) {
            assertEquals(MemberDecision(112, MemberReason.SELECTED), preferMember(80, available, streams, vip, 116))
            assertEquals(MemberDecision(80, MemberReason.CAPPED), preferMember(80, available, streams, vip, 80))
            assertEquals(MemberDecision(80, MemberReason.UNVERIFIED_CAP), preferMember(80, available, streams, vip, 0))
            assertEquals(MemberDecision(112, MemberReason.ALREADY_AT_OR_ABOVE), preferMember(112, available, streams, vip))
            assertEquals(MemberDecision(80, MemberReason.ACCOUNT_INELIGIBLE), preferMember(80, available, streams, logged))
        }
    }

    @Test fun legacyAndModernMetadataDoNotTreatUnknownReasonsOrCutscenesAsMemberGrant() {
        with(PlayerQuality921Policy) {
            fun member(reason: String?, clear: Boolean = true, cutscene: Boolean = false) =
                fromHostMetadata(112, true, true, 0, reason, clear, cutscene)
            assertEquals(MemberReason.NO_METADATA, preferMember(80, available, null, vip).reason)
            assertEquals(MemberReason.NO_MEDIA, preferMember(80, listOf(0), streams, vip).reason)
            for (stream in listOf(member(null), member("CAN_WATCH_QN_REASON_VIP_QN_TRY_WATCH"),
                member("CAN_WATCH_QN_REASON_BIG_VIP", cutscene = true), member("CAN_WATCH_QN_REASON_BIG_VIP", clear = false))) {
                assertEquals(MemberReason.NO_ELIGIBLE, preferMember(80, available, listOf(stream), vip).reason)
            }
            val granted = fromHostMetadata(112, false, false, 0, "CAN_WATCH_QN_REASON_BIG_VIP", true, false)
            assertEquals(MemberDecision(112, MemberReason.SELECTED), preferMember(80, available, listOf(granted), vip))
            assertEquals(MemberReason.NO_ELIGIBLE, preferMember(80, listOf(80), listOf(granted), vip).reason)
        }
    }

    @Test fun memberPreferenceNeitherGrantsEntitlementsNorOverridesAnExplicitCap() {
        with(PlayerQuality921Policy) {
            assertEquals(32, select(32, available, streams, logged, null, true, false))
            assertEquals(112, select(32, available, streams, vip, null, true, false))
            assertEquals(32, select(80, available, streams, vip, 32, true, false))
            assertEquals(80, select(80, available, streams, vip, null, false, false))
        }
    }
}
