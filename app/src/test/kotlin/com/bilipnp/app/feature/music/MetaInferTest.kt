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

    // ---------------------------------------------------------------- 2026-12-28「歌手 - 歌名」类标题

    private val summerDesc =
        "转载为自我修复\r\n伪4K版《夏天MV》修复素材来源于qq音乐mv档《不到40兆》---\r\n" +
            "喜欢看我视频的小伙伴们！要记得 “关注我” 哦！！"

    @Test
    fun artistDashSongWithNoiseBracket() {
        // 真机队列原题：以前识别成「顶级 李玖哲 / 唯一8090」，点「用标题推断」「用简介推断」都是这个错结果
        val r = MetaInfer.infer("【4K顶级修复】李玖哲 - 夏天 MV Flac无损音质封装！", summerDesc, "唯一8090")
        assertEquals("夏天", r.title)
        assertEquals("李玖哲", r.artist)
        assertTrue(r.confident)
    }

    @Test
    fun dashDirectionFromDescQuote() {
        // 简介里的《夏天MV》是判断哪边是歌名的证据
        val r = MetaInfer.infer("李玖哲 - 夏天 MV", "伪4K版《夏天MV》修复素材", "唯一8090")
        assertEquals("夏天", r.title)
        assertEquals("李玖哲", r.artist)
        assertTrue(r.confident)
    }

    @Test
    fun neverReturnsNoiseBracketAsSong() {
        val r = MetaInfer.infer("【4K顶级修复】李玖哲 - 夏天 MV Flac无损音质封装！", "", "搬运号")
        assertTrue(r.title.isNotBlank())
        assertTrue(!r.title.contains("顶级") && !r.title.contains("修复"))
    }

    @Test
    fun quotedSongWithArtistPrefixAndTailJunk() {
        val desc = "2023.9.16\n重制修复4K版！\n《Susan说》MV由邝盛导演执导。"
        val r = MetaInfer.infer(
            "【4K修复】陶喆《susan说》MV（三剑合璧《京剧、国风、R&B》完美结合~）爷青回系列~~",
            desc, "唯一8090",
        )
        assertEquals("Susan说", r.title)   // 大小写沿用简介里的写法
        assertEquals("陶喆", r.artist)
        assertTrue(r.confident)
    }

    @Test
    fun listenPrefixBeforeQuotedSong() {
        val r = MetaInfer.infer("在百万豪装录音棚大声听 银临& Aki阿杰《牵丝戏》【Hi-res】", "", "JLRS-LeoFM")
        assertEquals("牵丝戏", r.title)
        assertEquals("银临& Aki阿杰", r.artist)
    }

    @Test
    fun studioPrefixWithSongOnly() {
        val r = MetaInfer.infer("王力宏《爱错》百万豪装录音棚大声听【Hi-res】", "", "JLRS-LeoFM")
        assertEquals("爱错", r.title)
        assertEquals("王力宏", r.artist)
    }

    @Test
    fun artistAfterQuotedSong() {
        val r = MetaInfer.infer(
            "百万级装备听《The Other Side Of Paradise》- Glass Animals【Hi-Res】", "", "JLRS日落fm",
        )
        assertEquals("The Other Side Of Paradise", r.title)
        assertEquals("Glass Animals", r.artist)
    }

    @Test
    fun twoArtistsAfterQuotedSong() {
        val r = MetaInfer.infer(
            "百万级装备听《We Don't Talk Anymore》- Charlie Puth，Selena Gomez【Hi-Res】", "", "JLRS日落fm",
        )
        assertEquals("We Don't Talk Anymore", r.title)
        assertEquals("Charlie Puth，Selena Gomez", r.artist)
    }

    @Test
    fun trialListenPrefixAndMovieQuoteIgnored() {
        val r = MetaInfer.infer(
            "用百万级豪华装备试听Adele《Young And Beautiful》【Hi-Res】，电影《了不起的盖茨比》插曲",
            "", "JLRS日落fm",
        )
        assertEquals("Young And Beautiful", r.title)
        assertEquals("Adele", r.artist)
    }

    @Test
    fun koreanSongKeepsInnerParens() {
        val r = MetaInfer.infer("BESTie《연애의 조건 (LOVE OPTIONS)》百万豪装录音棚大声听", "", "JLRS-LeoFM")
        assertEquals("연애의 조건 (LOVE OPTIONS)", r.title)
        assertEquals("BESTie", r.artist)
    }

    @Test
    fun laterWorkQuoteSkipped() {
        val r = MetaInfer.infer("《明日方舟》OST《孤勇者》- 陈奕迅", "", "搬运号")
        assertEquals("孤勇者", r.title)
        assertEquals("陈奕迅", r.artist)
    }

    @Test
    fun lowEvidenceKeepsUpFallbackAndNotConfident() {
        val r = MetaInfer.infer("Taylor Swift Love Story 整首英文歌", "", "nono麻麻Mia")
        assertTrue(!r.confident)
        assertEquals("nono麻麻Mia", r.artist)
    }
}
