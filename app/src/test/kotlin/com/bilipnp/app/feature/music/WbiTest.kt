package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Test

class WbiTest {

    @Test
    fun mixinKey_matchesKnownVector() {
        assertEquals(
            "ea1db124af3c7062474693fa704f4ff8",
            Wbi.mixinKey(
                "7cd084941338484aae1ad9425b84077c",
                "4932caff0ff746eab6f01bf08b70ac45",
            ),
        )
    }

    @Test
    fun sign_matchesKnownVector() {
        val q = Wbi.sign(
            mapOf("foo" to "114", "bar" to "514", "zab" to "1919810"),
            "ea1db124af3c7062474693fa704f4ff8",
            1_702_204_169_000L,
        )
        assertEquals(
            "bar=514&foo=114&wts=1702204169&zab=1919810&w_rid=8f6f2b5b3d485fe1886cec6a0be8c5d4",
            q,
        )
    }

    @Test
    fun encode_spacesStarTilde() {
        assertEquals("a%20b%2A~", Wbi.encode("a b*~"))
    }

    @Test
    fun keyFromUrl_takesFileStem() {
        assertEquals("abc123", Wbi.keyFromUrl("https://i0.hdslb.com/bfs/wbi/abc123.png"))
    }
}
