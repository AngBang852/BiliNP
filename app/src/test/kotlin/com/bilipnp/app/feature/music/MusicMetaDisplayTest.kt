package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Test

/** 2026-12-28：展示优先级——手动 > 标题/简介的明确推断 > 歌词源回填 > 兜底。 */
class MusicMetaDisplayTest {

    private val summer = MusicTrack(
        bvid = "BV1b44y1m76z",
        title = "【4K顶级修复】李玖哲 - 夏天 MV Flac无损音质封装！",
        artist = "唯一8090",
        desc = "转载为自我修复\r\n伪4K版《夏天MV》修复素材来源于qq音乐mv档《不到40兆》---\r\n喜欢看我视频的小伙伴们！要记得 “关注我” 哦！！",
        durationMs = 227000,
    )

    private val susan = MusicTrack(
        bvid = "BV1Zh411k72Q",
        title = "【4K修复】陶喆《susan说》MV（三剑合璧《京剧、国风、R&B》完美结合~）爷青回系列~~",
        artist = "唯一8090",
        desc = "2023.9.16\n重制修复4K版！\n《Susan说》MV由邝盛导演执导。",
        durationMs = 283000,
        // 真机 queue.json 里的现状：歌词源匹配错了歌
        songTitle = "飞机场的10:30",
        songArtist = "陶喆",
    )

    @Test
    fun summerTrackInfersRightSongAndArtist() {
        assertEquals("夏天", summer.shownTitle)
        assertEquals("李玖哲", summer.shownArtist)
    }

    @Test
    fun wrongLyricSourceMetaDoesNotOverrideClearTitleInference() {
        assertEquals("Susan说", susan.shownTitle)
        assertEquals("陶喆", susan.shownArtist)
    }

    @Test
    fun manualEditAlwaysWins() {
        val t = susan.copy(songTitle = "我手改的歌名", songArtist = "我手改的歌手", metaManual = true)
        assertEquals("我手改的歌名", t.shownTitle)
        assertEquals("我手改的歌手", t.shownArtist)
    }

    @Test
    fun lyricMetaStillUsedWhenTitleHasNoEvidence() {
        val t = MusicTrack(
            bvid = "BV1xx", title = "一首好听的歌 完整版", artist = "搬运号",
            songTitle = "晴天", songArtist = "周杰伦",
        )
        assertEquals("晴天", t.shownTitle)
        assertEquals("周杰伦", t.shownArtist)
    }

    @Test
    fun queryUsesInferenceNotLyricBackfill() {
        assertEquals("Susan说", susan.queryTitle)
        assertEquals("陶喆", susan.queryArtist)
        assertEquals("夏天", summer.queryTitle)
        assertEquals("李玖哲", summer.queryArtist)
    }

    @Test
    fun resetToAutoFallsBackToInference() {
        val t = summer.copy(songTitle = "", songArtist = "", metaManual = false)
        assertEquals("夏天", t.shownTitle)
        assertEquals("李玖哲", t.shownArtist)
    }

    @Test
    fun staleLyricBackfillClearedOnLoad() {
        val t = susan.withStaleLyricMetaCleared()
        assertEquals("", t.songTitle)
        assertEquals("", t.songArtist)
        assertEquals("Susan说", t.shownTitle)
        assertEquals("陶喆", t.shownArtist)
    }

    @Test
    fun matchingLyricBackfillKept() {
        val t = summer.copy(songTitle = "夏天", songArtist = "李玖哲")
        assertEquals("夏天", t.withStaleLyricMetaCleared().songTitle)
        assertEquals("李玖哲", t.withStaleLyricMetaCleared().songArtist)
    }

    @Test
    fun manualMetaNeverCleared() {
        val t = susan.copy(songTitle = "我手改的歌名", songArtist = "我手改的歌手", metaManual = true)
        assertEquals("我手改的歌名", t.withStaleLyricMetaCleared().songTitle)
    }
}
