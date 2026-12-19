package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Test

class TitleCleanTest {

    @Test
    fun removesEmTagsAndNoise() {
        assertEquals(
            "周杰伦 晴天",
            TitleClean.clean("<em class=\"keyword\">周杰伦</em> - 晴天 (官方MV 4K修复)"),
        )
    }

    @Test
    fun keepsNonNoiseBracketContent() {
        assertEquals("周杰伦 晴天", TitleClean.clean("【周杰伦】晴天"))
    }

    @Test
    fun stripsSuffixNoise() {
        assertEquals("晴天", TitleClean.clean("晴天 完整版 高音质 无损"))
    }

    @Test
    fun plainTitleUnchanged() {
        assertEquals("晴天", TitleClean.clean("晴天"))
    }

    @Test
    fun blankFallsBackToRaw() {
        assertEquals("", TitleClean.clean("   "))
    }

    @Test
    fun songTitleAndArtistFromDash() {
        assertEquals("Love Story", TitleClean.songTitle("Love Story-Taylor Swift"))
        assertEquals("Taylor Swift", TitleClean.songArtist("Love Story-Taylor Swift"))
        assertEquals("晴天", TitleClean.songTitle("晴天 - 周杰伦"))
        assertEquals("周杰伦", TitleClean.songArtist("晴天 - 周杰伦"))
    }

    @Test
    fun songTitlePrefersQuotedName() {
        assertEquals("起风了", TitleClean.songTitle("【4K】《起风了》官方MV"))
    }

    @Test
    fun songTitleStripsBracketNoise() {
        // 括号里是噪声时先删掉，再取「X - Y」左半
        assertEquals("Love Story", TitleClean.songTitle("【4K修复】Love Story|Taylor Swift"))
    }

    @Test
    fun songArtistEmptyWhenNoSeparator() {
        assertEquals("", TitleClean.songArtist("Taylor Swift Love Story 整首英文歌学发音"))
        assertEquals("Taylor Swift Love Story 整首英文歌学发音", TitleClean.songTitle("Taylor Swift Love Story 整首英文歌学发音"))
    }
}
