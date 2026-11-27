package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 批次3 UI 层纯逻辑单测：时间解析/格式化 + 分类色表（上游对齐项）。
 * 设备层（View 树遍历、Drawable 绘制、Dialog）不属于 JVM 单测范围。
 */
class SponsorUiTest {

    // ---- parseTime ----------------------------------------------------------

    @Test
    fun `parses mm_ss`() {
        assertEquals(83_000L, SponsorUi.parseTime("01:23"))
        assertEquals(83_000L, SponsorUi.parseTime("1:23"))
    }

    @Test
    fun `parses h_mm_ss`() {
        assertEquals(3_723_000L, SponsorUi.parseTime("1:02:03"))
    }

    @Test
    fun `parses bare seconds`() {
        assertEquals(45_000L, SponsorUi.parseTime("45"))
        assertEquals(0L, SponsorUi.parseTime("0"))
    }

    @Test
    fun `trims whitespace`() {
        assertEquals(83_000L, SponsorUi.parseTime(" 01:23 "))
    }

    @Test
    fun `rejects garbage`() {
        assertNull(SponsorUi.parseTime(""))
        assertNull(SponsorUi.parseTime("   "))
        assertNull(SponsorUi.parseTime("abc"))
        assertNull(SponsorUi.parseTime("1:2:3:4"))
        assertNull(SponsorUi.parseTime(":30"))
        assertNull(SponsorUi.parseTime("1:xx"))
    }

    @Test
    fun `rejects negative times`() {
        assertNull(SponsorUi.parseTime("-1:00"))
        assertNull(SponsorUi.parseTime("-5"))
    }

    // ---- formatTime ---------------------------------------------------------

    @Test
    fun `formats minutes and seconds`() {
        assertEquals("00:00", SponsorUi.formatTime(0L))
        assertEquals("01:23", SponsorUi.formatTime(83_000L))
        assertEquals("10:00", SponsorUi.formatTime(600_000L))
        assertEquals("60:00", SponsorUi.formatTime(3_600_000L))
    }

    @Test
    fun `formats negative as zero`() {
        assertEquals("00:00", SponsorUi.formatTime(-5L))
    }

    @Test
    fun `format and parse roundtrip`() {
        val ms = 754_000L
        assertEquals(ms, SponsorUi.parseTime(SponsorUi.formatTime(ms)))
    }

    // ---- categoryColor ------------------------------------------------------

    private fun argb(hex: String): Int = ((0xFF shl 24) or hex.toLong(16).toInt())

    @Test
    fun `category colors match the upstream table`() {
        assertEquals(argb("00d400"), SponsorUi.categoryColor("sponsor"))
        assertEquals(argb("ffff00"), SponsorUi.categoryColor("selfpromo"))
        assertEquals(argb("cc00ff"), SponsorUi.categoryColor("interaction"))
        assertEquals(argb("00ffff"), SponsorUi.categoryColor("intro"))
        assertEquals(argb("0202ed"), SponsorUi.categoryColor("outro"))
        assertEquals(argb("008fd6"), SponsorUi.categoryColor("preview"))
        assertEquals(argb("ff9900"), SponsorUi.categoryColor("music_offtopic"))
        assertEquals(argb("7300ff"), SponsorUi.categoryColor("filler"))
        assertEquals(argb("222222"), SponsorUi.categoryColor("padding"))
    }

    @Test
    fun `unknown category falls back to grey`() {
        assertEquals(argb("999999"), SponsorUi.categoryColor("mystery"))
        assertEquals(argb("999999"), SponsorUi.categoryColor(""))
    }

    // ---- 锚常量契约 ----------------------------------------------------------

    @Test
    fun `seekbar resource ids match the upstream list`() {
        assertEquals(
            listOf(
                "bbplayer_halfscreen_seekbar",
                "bbplayer_fullscreen_seekbar",
                "gemini_halfscreen_seekbar",
            ),
            SponsorUi.PROGRESS_ID_NAMES,
        )
    }

    @Test
    fun `seek widget class names match the upstream list`() {
        // ★ 2026-11-01 行为变更（用户：「视频下方显示的章节显示错位了」）：
        //   `HighEnergySeekWidget` 是播放器**下方**那条「高能进度条」（弹幕热度曲线），
        //   **不是**播放器里的 seek 条。把分类色块画到它上面，看起来就像「章节错位」。
        //   ⇒ 从 seek 名单里移除，`isSeekView` 另外还有一道 `HighEnergy` 排除。
        assertEquals(
            setOf(
                "com.bilibili.playerbizcommonv2.widget.seek.v3.PlayerSeekWidget3",
                "com.bilibili.video.story.view.StorySeekBar",
            ),
            SponsorUi.SEEK_CLASS_NAMES,
        )
        // 高能条绝不能出现在 seek 名单里
        assertFalse(
            SponsorUi.SEEK_CLASS_NAMES.any { it.contains("HighEnergy", ignoreCase = true) },
        )
    }
}
