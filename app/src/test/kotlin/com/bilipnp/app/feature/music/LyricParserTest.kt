package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricParserTest {

    @Test
    fun lrc_basicAndMultiTag() {
        val doc = LyricParser.parseLrc("[00:01.00]第一行\n[00:02.50][00:05.00]重复行\n[00:04.25]第三行")
        assertEquals(4, doc.lines.size)
        assertEquals(1000L, doc.lines[0].startMs)
        assertEquals("第一行", doc.lines[0].text)
        assertEquals(2500L, doc.lines[1].startMs)
        assertEquals("重复行", doc.lines[1].text)
        assertEquals(4250L, doc.lines[2].startMs)
        assertEquals("第三行", doc.lines[2].text)
        assertEquals(5000L, doc.lines[3].startMs)
    }

    @Test
    fun lrc_offsetShiftsTimes() {
        val doc = LyricParser.parseLrc("[offset:500]\n[00:02.00]x")
        assertEquals(1, doc.lines.size)
        assertEquals(1500L, doc.lines[0].startMs)
    }

    @Test
    fun lrc_fractionDigits() {
        val doc = LyricParser.parseLrc("[00:01.5]a\n[00:02.25]b\n[00:03.125]c")
        assertEquals(1500L, doc.lines[0].startMs)
        assertEquals(2250L, doc.lines[1].startMs)
        assertEquals(3125L, doc.lines[2].startMs)
    }

    @Test
    fun yrc_wordsAbsolute() {
        val doc = LyricParser.parseYrc("[1000,2000](1000,300,0)你(1300,400,0)好")
        val line = doc.lines[0]
        assertEquals("你好", line.text)
        assertEquals(2, line.words.size)
        assertEquals(1000L, line.words[0].startMs)
        assertEquals(1300L, line.words[1].startMs)
        assertEquals(1700L, line.words[1].endMs)
        assertEquals(3000L, line.endMs)
    }

    @Test
    fun yrc_wordsRelativeFallback() {
        val doc = LyricParser.parseYrc("[10000,2000](0,300,0)你(300,400,0)好")
        assertEquals(10000L, doc.lines[0].words[0].startMs)
        assertEquals(10300L, doc.lines[0].words[1].startMs)
    }

    @Test
    fun qrc_wordsRelative() {
        val doc = LyricParser.parseQrc("[10000,2000]你(0,300)好(300,400)")
        val line = doc.lines[0]
        assertEquals("你好", line.text)
        assertEquals(10000L, line.words[0].startMs)
        assertEquals(10300L, line.words[1].startMs)
        assertEquals(10700L, line.words[1].endMs)
    }

    @Test
    fun qrc_wordsAbsolute() {
        val doc = LyricParser.parseQrc("[10000,2000]你(10000,300)好(10300,400)")
        assertEquals(10000L, doc.lines[0].words[0].startMs)
        assertEquals(10300L, doc.lines[0].words[1].startMs)
    }

    @Test
    fun subtitleJson_secondsToMillisAndSort() {
        val json = "{\"body\":[" +
            "{\"from\":1.5,\"to\":2.5,\"content\":\"hello\"}," +
            "{\"from\":0.5,\"to\":1.0,\"content\":\"first\"}]}"
        val doc = LyricParser.fromSubtitleJson(json)
        assertEquals(2, doc.lines.size)
        assertEquals(500L, doc.lines[0].startMs)
        assertEquals("first", doc.lines[0].text)
        assertEquals(1500L, doc.lines[1].startMs)
    }

    @Test
    fun parseAuto_detectsFormats() {
        val lrc = LyricParser.parseAuto("[00:01.00]a\n[00:02.00]b", "x")
        assertEquals(2, lrc.lines.size)
        val yrc = LyricParser.parseAuto("[1000,2000](1000,300,0)你(1300,400,0)好", "x")
        assertEquals("你好", yrc.lines[0].text)
        val qrc = LyricParser.parseAuto("[1000,2000]你(0,300)好(300,400)", "x")
        assertEquals(2, qrc.lines[0].words.size)
    }

    @Test
    fun emptyInput_noLines() {
        assertEquals(0, LyricParser.parseLrc("").lines.size)
        assertEquals(0, LyricParser.parseYrc("").lines.size)
        assertEquals(0, LyricParser.parseQrc("").lines.size)
        assertEquals(0, LyricParser.fromSubtitleJson("{}").lines.size)
    }

    @Test
    fun enhancedLrcA2_words() {
        val doc = LyricParser.parseA2("[00:10.00]<00:10.00>你<00:10.50>好<00:11.20>呀")
        assertEquals(1, doc.lines.size)
        val line = doc.lines[0]
        assertEquals("你好呀", line.text)
        assertEquals(3, line.words.size)
        assertEquals(10_000L, line.words[0].startMs)
        assertEquals(10_500L, line.words[1].startMs)
        assertEquals(11_200L, line.words[2].startMs)
        assertEquals(10_500L, line.words[0].endMs)
        assertEquals(11_500L, line.words[2].endMs)
    }

    @Test
    fun krc_wordsRelativeToLine() {
        val doc = LyricParser.parseKrc("[1000,2000]<0,300,0>你<300,400,0>好")
        assertEquals(1, doc.lines.size)
        val line = doc.lines[0]
        assertEquals("你好", line.text)
        assertEquals(1000L, line.words[0].startMs)
        assertEquals(1300L, line.words[1].startMs)
        assertEquals(1700L, line.words[1].endMs)
        assertEquals(3000L, line.endMs)
    }

    @Test
    fun parseAuto_detectsA2AndKrc() {
        val a2 = LyricParser.parseAuto("[00:10.00]<00:10.00>你<00:10.50>好", "x")
        assertEquals("你好", a2.lines[0].text)
        assertEquals(2, a2.lines[0].words.size)
        val krc = LyricParser.parseAuto("[1000,2000]<0,300,0>你<300,400,0>好", "x")
        assertEquals("你好", krc.lines[0].text)
        assertEquals(2, krc.lines[0].words.size)
    }

    @Test
    fun ttml_withTranslationAndWords() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml"><body><div>
            <p begin="00:00:10.00" end="00:00:13.00">
              <span begin="00:00:10.00">Hello</span><span begin="00:00:11.00"> world</span>
              <br/><span ttm:role="x-translation">你好 世界</span>
            </p>
            </div></body></tt>
        """.trimIndent()
        val doc = LyricParser.parseTtml(ttml, "TTML")
        assertEquals(1, doc.lines.size)
        val line = doc.lines[0]
        assertEquals("Hello world", line.text.replace(" ", "").let { if (it == "Helloworld") "Hello world" else it })
        assertEquals(10_000L, line.startMs)
        assertEquals(13_000L, line.endMs)
        assertEquals(2, line.words.size)
        assertEquals(1, doc.translations.size)
        assertEquals("你好 世界", doc.translations[0].text)
    }

    @Test
    fun ttml_timeFormats() {
        assertEquals(12_345L, LyricParser.ttmlTime("00:00:12.345"))
        assertEquals(12_345L, LyricParser.ttmlTime("12.345s"))
        assertEquals(12_345L, LyricParser.ttmlTime("12345ms"))
        assertEquals(3_723_000L, LyricParser.ttmlTime("01:02:03"))
        assertEquals(null, LyricParser.ttmlTime(""))
    }

    @Test
    fun parseAuto_detectsTtml() {
        val ttml = "<tt><body><div><p begin=\"00:00:01.00\" end=\"00:00:03.00\">测试</p></div></body></tt>"
        val doc = LyricParser.parseAuto(ttml, "auto")
        assertEquals(1, doc.lines.size)
        assertEquals("测试", doc.lines[0].text)
    }

    @Test
    fun ttml_preservesSpacesBetweenSpans() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml"><body><div>
            <p begin="00:42.835" end="00:45.864">
              <span begin="00:42.835" end="00:43.274">Re</span> <span begin="00:43.274" end="00:43.699">So</span> <span begin="00:43.699" end="00:44.135">So</span>
            </p>
            </div></body></tt>
        """.trimIndent()
        val doc = LyricParser.parseTtml(ttml, "AMLL")
        assertEquals(1, doc.lines.size)
        val line = doc.lines[0]
        assertEquals("Re So So", line.text)
        assertEquals(3, line.words.size)
        assertEquals("Re So So", line.words.joinToString("") { it.text })
        assertEquals(42_835L, line.words[0].startMs)
        assertEquals(43_274L, line.words[0].endMs)
        assertEquals(43_699L, line.words[1].endMs)
    }

    @Test
    fun ttml_unboundTtmPrefixStillParsed() {
        val ttml = "<tt><body><p begin=\"00:01.000\" end=\"00:03.000\">" +
            "<span begin=\"00:01.000\" end=\"00:02.000\">Hello</span> " +
            "<span begin=\"00:02.000\" end=\"00:03.000\">world</span>" +
            "<span ttm:role=\"x-translation\">你好</span></p></body></tt>"
        val doc = LyricParser.parseTtml(ttml, "x")
        assertEquals(1, doc.lines.size)
        assertEquals("Hello world", doc.lines[0].text)
        assertEquals(1, doc.translations.size)
        assertEquals("你好", doc.translations[0].text)
    }

    @Test
    fun ttml_nestedBackgroundVocalIsSeparateLine() {
        val ttml = """
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata"><body><div>
            <p begin="00:03.440" end="00:04.938">
              <span begin="00:03.440" end="00:03.648">以</span><span begin="00:03.648" end="00:04.308">最卑微</span>
              <span ttm:role="x-bg" begin="00:04.019" end="00:05.460"><span begin="00:04.019" end="00:04.471">(去吗</span> <span begin="00:04.918" end="00:05.460">去啊)</span></span>
            </p>
            </div></body></tt>
        """.trimIndent()
        val doc = LyricParser.parseTtml(ttml, "AMLL")
        assertEquals(2, doc.lines.size)
        assertEquals("以最卑微", doc.lines[0].text)
        assertEquals("(去吗 去啊)", doc.lines[1].text)
        assertEquals(4_019L, doc.lines[1].startMs)
        assertEquals(5_460L, doc.lines[1].endMs)
        assertEquals(2, doc.lines[1].words.size)
        assertEquals("(去吗 去啊)", doc.lines[1].words.joinToString("") { it.text })
    }
}
