package com.bilipnp.app.feature.adblock

internal object P2pUpload921Policy {
    // The independent VOD download key and LIVE download+upload key are deliberately excluded.
    // The upstream ff_live_room_player_close_p2p closes the IJK LIVE P2P route itself.
    private const val IJK_UPLOAD = "ijkplayer.p2p_upload"
    private const val IJK_HOT_PUSH = "ijkplayer.p2p_hot_push"

    fun enabled(master: Boolean, roam: Boolean, setting: Boolean): Boolean = master && roam && setting

    fun isIjkUploadKey(key: String?): Boolean = key == IJK_UPLOAD || key == IJK_HOT_PUSH

    /** Null directs the interceptor to use the original host result. */
    fun ijkOverride(key: String?, enabled: Boolean): Boolean? =
        if (enabled && isIjkUploadKey(key)) false else null

    fun liveUploadAllowed(hostRequested: Boolean, enabled: Boolean): Boolean = hostRequested && !enabled
}
