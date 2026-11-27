package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页缩略图标签的纯逻辑单测（2026-11-01）。
 *
 * 重点全在**「宁可不标，不可错标」** —— 首页卡片上贴错分类比没有角标糟得多。
 */
class HomeFeedLabelsTest {

    private fun card(bvid: String, title: String) = HomeFeedLabels.FeedCard(bvid, title)

    // ---- 标题前缀校验 --------------------------------------------------------

    @Test
    fun `shown title truncated with ellipsis matches full title`() {
        // 列表里标题会被 ellipsize 截断
        assertTrue(HomeFeedLabels.titleMatches("这是一个很长的视频标题会被…", "这是一个很长的视频标题会被截断"))
    }

    @Test
    fun `identical titles match`() {
        assertTrue(HomeFeedLabels.titleMatches("原神新版本前瞻", "原神新版本前瞻"))
    }

    @Test
    fun `completely different titles do not match`() {
        assertFalse(HomeFeedLabels.titleMatches("原神新版本前瞻", "崩坏星穹铁道攻略"))
    }

    @Test
    fun `empty inputs never match`() {
        assertFalse(HomeFeedLabels.titleMatches("", "某个标题"))
        assertFalse(HomeFeedLabels.titleMatches("某个标题", ""))
        assertFalse(HomeFeedLabels.titleMatches("", ""))
        // 只有省略号也算空
        assertFalse(HomeFeedLabels.titleMatches("…", "某个标题"))
    }

    // ---- bvidAt 的两道校验 ---------------------------------------------------

    @Test
    fun `item count mismatch rejects everything`() {
        HomeFeedLabels.clear()
        HomeFeedLabels.update(listOf(card("BV1xx411c7mD", "标题一"), card("BV1yy411c7mE", "标题二")))
        // adapter 报 20 条，我们只记了 2 条 ⇒ 不是同一个 feed
        assertNull(HomeFeedLabels.bvidAt(20, 0, "标题一"))
        // 完全相等才通过
        assertEquals("BV1xx411c7mD", HomeFeedLabels.bvidAt(2, 0, "标题一"))
        HomeFeedLabels.clear()
    }

    @Test
    fun `title mismatch rejects`() {
        HomeFeedLabels.clear()
        HomeFeedLabels.update(listOf(card("BV1xx411c7mD", "正确的标题内容")))
        assertNull(HomeFeedLabels.bvidAt(1, 0, "完全不同的内容"))
        HomeFeedLabels.clear()
    }

    @Test
    fun `position out of range rejects`() {
        HomeFeedLabels.clear()
        HomeFeedLabels.update(listOf(card("BV1xx411c7mD", "标题一")))
        assertNull(HomeFeedLabels.bvidAt(1, 5, "标题一"))
        assertNull(HomeFeedLabels.bvidAt(1, -1, "标题一"))
        HomeFeedLabels.clear()
    }

    @Test
    fun `empty bvid entry is skipped`() {
        HomeFeedLabels.clear()
        // 广告卡等没有 bvid 的条目会存成空串，这种不能标
        HomeFeedLabels.update(listOf(card("", "广告卡的标题")))
        assertNull(HomeFeedLabels.bvidAt(1, 0, "广告卡的标题"))
        HomeFeedLabels.clear()
    }

    @Test
    fun `empty order table rejects`() {
        HomeFeedLabels.clear()
        assertNull(HomeFeedLabels.bvidAt(0, 0, "任意标题"))
    }

    // ---- generation ----------------------------------------------------------

    @Test
    fun `update bumps generation`() {
        HomeFeedLabels.clear()
        val g0 = HomeFeedLabels.generation()
        HomeFeedLabels.update(listOf(card("BV1xx411c7mD", "标题")))
        assertTrue(HomeFeedLabels.generation() > g0)
        val g1 = HomeFeedLabels.generation()
        HomeFeedLabels.clear()
        assertTrue(HomeFeedLabels.generation() > g1)
    }
}

/**
 * 缩略图标签缓存的行为（不起网络，只测缓存本身）。
 */
class VideoLabelCacheTest {

    @Test
    fun `put then get returns the block`() {
        VideoLabelCache.clear()
        VideoLabelCache.put("7520", mapOf("BV1bY4y1v7Mb" to "sponsor"))
        assertEquals("sponsor", VideoLabelCache.get("7520")?.get("BV1bY4y1v7Mb"))
        VideoLabelCache.clear()
    }

    @Test
    fun `empty block is still cached`() {
        // 「这个前缀下确实没有标注」也必须缓存，否则每次滚动都会重查
        VideoLabelCache.clear()
        VideoLabelCache.put("0000", emptyMap())
        assertTrue(VideoLabelCache.contains("0000"))
        assertEquals(0, VideoLabelCache.get("0000")?.size)
        VideoLabelCache.clear()
    }

    @Test
    fun `missing prefix returns null`() {
        VideoLabelCache.clear()
        assertNull(VideoLabelCache.get("ffff"))
        assertFalse(VideoLabelCache.contains("ffff"))
    }

    @Test
    fun `prefix length matches upstream`() {
        // 上游就是 slice(0, 4)；改大只会让命中率骤降
        assertEquals(4, VideoLabelCache.LABEL_PREFIX_LEN)
    }
}
