package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LinkClickPolicy] 的区间判定：这是「链接可点击」唯一可离线验证的部分。 */
class LinkClickPolicyTest {

    private fun slice(text: String, range: IntRange) = text.substring(range.first, range.last + 1)

    @Test
    fun plainHttpLinkIsFound() {
        val text = "简介里的链接 https://www.bilibili.com/video/BV1xx411c7mD 看看"
        val ranges = LinkClickPolicy.find(text)
        assertEquals(1, ranges.size)
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD", slice(text, ranges[0]))
    }

    @Test
    fun cjkTextRightAfterLinkDoesNotSwallowCharacters() {
        val text = "看这个https://b23.tv/abcdefg很好笑"
        val ranges = LinkClickPolicy.find(text)
        assertEquals(1, ranges.size)
        assertEquals("https://b23.tv/abcdefg", slice(text, ranges[0]))
    }

    @Test
    fun trailingAsciiPunctuationIsExcluded() {
        val text = "参考 https://example.com/a/b?x=1)。"
        val ranges = LinkClickPolicy.find(text)
        assertEquals(1, ranges.size)
        assertEquals("https://example.com/a/b?x=1", slice(text, ranges[0]))
    }

    @Test
    fun multipleLinksAreAllFound() {
        val text = "http://a.example.com/1 和 https://b.example.com/2"
        val ranges = LinkClickPolicy.find(text)
        assertEquals(2, ranges.size)
        assertEquals("http://a.example.com/1", slice(text, ranges[0]))
        assertEquals("https://b.example.com/2", slice(text, ranges[1]))
    }

    @Test
    fun bareDomainWithoutSchemeIsNotTreatedAsLink() {
        // 宿主里 www.bilibili.com 这种裸域名同样不可点；本功能只处理明确带协议的链接，
        // 避免把普通句子里的点号单词误判成链接。
        assertFalse(LinkClickPolicy.hasLink("访问 www.bilibili.com 看看"))
    }

    @Test
    fun shortOrEmptyTextIsIgnored() {
        assertFalse(LinkClickPolicy.hasLink(""))
        assertFalse(LinkClickPolicy.hasLink("http://a.b"))
    }

    @Test
    fun textWithoutLinkIsIgnored() {
        assertFalse(LinkClickPolicy.hasLink("这条评论没有任何网址，只是普通文字。"))
    }

    @Test
    fun overlongTextIsSkipped() {
        val text = "https://example.com/x " + "啊".repeat(LinkClickPolicy.MAX_SCAN)
        assertFalse(LinkClickPolicy.hasLink(text))
    }

    @Test
    fun chinesePunctuationStopsTheLink() {
        val text = "链接：https://example.com/path，后面是中文"
        val ranges = LinkClickPolicy.find(text)
        assertEquals(1, ranges.size)
        assertTrue(slice(text, ranges[0]).endsWith("/path"))
    }
}
