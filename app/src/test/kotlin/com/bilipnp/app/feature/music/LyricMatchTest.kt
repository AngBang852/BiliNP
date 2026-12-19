package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricMatchTest {

    @Test
    fun exactTitleScoresHigh() {
        val s = LyricMatch.score(
            "Love Story", "Taylor Swift", 230_000L,
            "Love Story", listOf("Taylor Swift"), 235_000L,
        )
        assertTrue("score=$s", s >= LyricMatch.THRESHOLD)
        assertTrue("score=$s", s >= 90)
    }

    @Test
    fun noiseSuffixStillMatches() {
        // 常见 B 站标题：滚动歌词 / 4K 修复 / 完整版
        val s = LyricMatch.score(
            "Love Story 滚动歌词 (4K修复 完整版)", "熔岩之铠", 230_000L,
            "Love Story", listOf("Taylor Swift"), 235_000L,
        )
        assertTrue("score=$s", s >= LyricMatch.THRESHOLD)
    }

    @Test
    fun unrelatedSongRejected() {
        val s = LyricMatch.score(
            "怕受伤 失去没胆爱", "某UP主", 200_000L,
            "Love Story", listOf("Taylor Swift"), 235_000L,
        )
        assertTrue("score=$s", s < LyricMatch.THRESHOLD)
    }

    @Test
    fun titleContainsCandidateScoresModerate() {
        val s = LyricMatch.score(
            "周杰伦 晴天 官方MV", "某某音乐", 269_000L,
            "晴天", listOf("周杰伦"), 269_000L,
        )
        assertTrue("score=$s", s >= LyricMatch.THRESHOLD)
    }

    @Test
    fun artistMismatchStillPassesWhenTitleExact() {
        val s = LyricMatch.score(
            "晴天", "搬运号", 269_000L,
            "晴天", listOf("周杰伦"), 269_000L,
        )
        assertTrue("score=$s", s >= LyricMatch.THRESHOLD)
    }

    @Test
    fun durationMismatchPenalised() {
        val near = LyricMatch.score("晴天", "周杰伦", 269_000L, "晴天", listOf("周杰伦"), 270_000L)
        val far = LyricMatch.score("晴天", "周杰伦", 100_000L, "晴天", listOf("周杰伦"), 269_000L)
        assertTrue("near=$near far=$far", near > far)
    }

    @Test
    fun durationGateRejectsLongTeachingVideo() {
        // 23 分钟的教学视频不该硬匹 4 分钟的歌曲
        org.junit.Assert.assertFalse(LyricMatch.durationCompatible(23 * 60_000L, 4 * 60_000L))
        org.junit.Assert.assertTrue(LyricMatch.durationCompatible(4 * 60_000L, 4 * 60_000L + 5_000L))
        org.junit.Assert.assertTrue(LyricMatch.durationCompatible(0L, 4 * 60_000L))
        val s = LyricMatch.score(
            "Love Story 整首英文歌教唱", "某UP", 23 * 60_000L,
            "Love Story", listOf("Taylor Swift"), 242_000L,
        )
        assertEquals(0, s)
    }

    @Test
    fun durationGateAllowsShortIntro() {
        // 视频带 12 秒片头（4:14 vs 4:02）仍在 15% 容差内
        org.junit.Assert.assertTrue(LyricMatch.durationCompatible(254_000L, 242_000L))
    }

    @Test
    fun lcsWorks() {
        assertEquals(0, LyricMatch.lcs("abc", "xyz"))
        assertEquals(3, LyricMatch.lcs("abcdef", "zzcdezz"))
        assertEquals(1, LyricMatch.lcs("a", "a"))
        assertEquals(0, LyricMatch.lcs("", "abc"))
    }

    @Test
    fun queriesPrioritiseCleanedTitle() {
        val q = LyricMatch.queries("【4K修复】Love Story 中英字幕", "熔岩之铠")
        assertTrue("q=$q", q.isNotEmpty())
        assertTrue("q=$q", q[0].contains("Love Story"))
    }
}
