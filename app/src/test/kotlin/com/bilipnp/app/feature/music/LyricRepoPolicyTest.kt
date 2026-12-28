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
    fun autoPick_platformBeatsSubtitle_subtitleOnlyAsFallback() {
        // 2026-12-28：B 站 AI 字幕是整条视频的语音识别（会混进闲聊/听错字），只能兜底
        val ncm = cand("网易云", 80)
        val sub = cand("B站字幕", 0, subtitle = true)
        assertEquals(listOf("网易云", "B站字幕"), LyricRepo.autoPickOrder(listOf(sub, ncm), 200_000L).map { it.source })
        // 平台候选没过门槛 → 才轮到字幕
        val low = cand("网易云", 41)
        assertEquals(listOf("B站字幕"), LyricRepo.autoPickOrder(listOf(low, sub), 200_000L).map { it.source })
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
