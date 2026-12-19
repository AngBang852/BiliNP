package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricRepoPolicyTest {

    private fun cand(source: String, score: Int, subtitle: Boolean = false) = LyricCandidate(
        source = if (subtitle) "B站字幕" else source,
        id = source,
        title = "t",
        artist = "a",
        durationMs = 200_000L,
        score = score,
    )

    @Test
    fun autoOrder_amllFirstThenPlatformBest() {
        val ncm = cand("网易云", 80)
        val qq = cand("QQ音乐", 70)
        val amll = cand("AMLL TTML", 85)
        val order = LyricRepo.autoLyricOrder(listOf(qq, ncm, amll))
        assertEquals(listOf("AMLL TTML", "网易云"), order.map { it.source })
    }

    @Test
    fun autoOrder_skipsSubtitleAndBelowThreshold() {
        val low = cand("网易云", 41)
        val sub = cand("B站字幕", 99, subtitle = true)
        assertTrue(LyricRepo.autoLyricOrder(listOf(low, sub)).isEmpty())
    }

    @Test
    fun sourcePref_filtersMutuallyExclusiveKinds() {
        assertTrue(LyricRepo.allowedBySourcePref("auto", "netease"))
        assertTrue(LyricRepo.allowedBySourcePref("auto", "qq"))
        assertTrue(LyricRepo.allowedBySourcePref("auto", "kugou"))
        assertTrue(LyricRepo.allowedBySourcePref("auto", "amll"))
        assertTrue(LyricRepo.allowedBySourcePref("auto", "subtitle"))

        assertTrue(LyricRepo.allowedBySourcePref("netease", "netease"))
        assertFalse(LyricRepo.allowedBySourcePref("netease", "qq"))
        assertFalse(LyricRepo.allowedBySourcePref("netease", "subtitle"))

        assertTrue(LyricRepo.allowedBySourcePref("qq", "qq"))
        assertFalse(LyricRepo.allowedBySourcePref("qq", "netease"))

        assertTrue(LyricRepo.allowedBySourcePref("subtitle", "subtitle"))
        assertFalse(LyricRepo.allowedBySourcePref("subtitle", "amll"))
    }
}
