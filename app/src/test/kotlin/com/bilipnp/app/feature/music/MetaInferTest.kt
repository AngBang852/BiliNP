package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MetaInferTest {

    @Test
    fun descLabelsWin() {
        val r = MetaInfer.infer(
            "【4K修复】超好听现场 完整版",
            "歌名：晴天\n歌手：周杰伦\n作词：周杰伦",
            "搬运号",
        )
        assertEquals("晴天", r.title)
        assertEquals("周杰伦", r.artist)
    }

    @Test
    fun quotedTitle() {
        val r = MetaInfer.infer("【4K】《起风了》官方MV", "", "音乐UP")
        assertEquals("起风了", r.title)
    }

    @Test
    fun dashSplitsSongAndArtist() {
        val r = MetaInfer.infer("Love Story - Taylor Swift", "", "搬运号")
        assertEquals("Love Story", r.title)
        assertEquals("Taylor Swift", r.artist)
    }

    @Test
    fun artistFirstStillGetsTwoParts() {
        // 「Taylor Swift - Love Story」这种反写：歌名/歌手都可能，交给歌词搜索两边都试
        val r = MetaInfer.infer("Taylor Swift - Love Story", "", "搬运号")
        assertTrue(r.title.isNotBlank())
        assertTrue(r.artist.isNotBlank())
    }

    @Test
    fun quotedAtRightSwaps() {
        val r = MetaInfer.infer("周杰伦 - 《晴天》", "", "UP")
        assertEquals("晴天", r.title)
        assertEquals("周杰伦", r.artist)
    }

    @Test
    fun upNameFallback() {
        val r = MetaInfer.infer("Taylor Swift Love Story 整首英文歌", "", "nono麻麻Mia")
        assertTrue(r.title.contains("Love Story"))
        assertEquals("nono麻麻Mia", r.artist)
    }

    @Test
    fun coverLabelInDesc() {
        val r = MetaInfer.infer("一首好听的歌", "原唱：王菲\n翻唱：某某", "翻唱UP")
        assertEquals("王菲", r.artist)
    }

    @Test
    fun htmlStripped() {
        val r = MetaInfer.infer("<em class=\"keyword\">晴天</em> - 周杰伦", "", "UP")
        assertEquals("晴天", r.title)
        assertEquals("周杰伦", r.artist)
    }
}
