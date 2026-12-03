package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pUpload921PolicyTest {
    @Test
    fun `master roam and player preference must all be on`() {
        for (master in listOf(false, true)) for (roam in listOf(false, true)) for (setting in listOf(false, true)) {
            assertEquals(master && roam && setting, P2pUpload921Policy.enabled(master, roam, setting))
        }
    }

    @Test
    fun `restricts only IJK VOD upload and hot push with the switch on`() {
        for (key in listOf("ijkplayer.p2p_upload", "ijkplayer.p2p_hot_push")) {
            assertEquals(false, P2pUpload921Policy.ijkOverride(key, enabled = true))
            assertNull(P2pUpload921Policy.ijkOverride(key, enabled = false))
        }
    }

    @Test
    fun `leaves peer download live route and unrelated options untouched`() {
        for (key in listOf(null, "ijkplayer.p2p_download", "ijkplayer.p2p_live_download_upload",
            "ff_live_room_player_close_p2p", "ijkplayer.p2p-disable-whitelist", "p2p_can_upload",
            "ijkplayer.p2p_upload_overload", "IJKPLAYER.P2P_UPLOAD")) {
            assertNull(key, P2pUpload921Policy.ijkOverride(key, enabled = true))
        }
    }

    @Test
    fun `only restricts host live upload permission and never enables it`() {
        assertTrue(P2pUpload921Policy.liveUploadAllowed(hostRequested = true, enabled = false))
        assertFalse(P2pUpload921Policy.liveUploadAllowed(hostRequested = true, enabled = true))
        assertFalse(P2pUpload921Policy.liveUploadAllowed(hostRequested = false, enabled = false))
        assertFalse(P2pUpload921Policy.liveUploadAllowed(hostRequested = false, enabled = true))
    }
}
