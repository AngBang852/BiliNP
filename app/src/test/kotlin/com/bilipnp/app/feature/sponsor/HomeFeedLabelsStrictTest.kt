package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「标题 → bvid」严格反查的单测（2026-11-05，用户：「还是乱标的」）。
 *
 * 这组测试锁的就是**乱标的防线**：
 * 1. 完全相同才算命中；
 * 2. 截断标题只接受 ≥85% 重合；
 * 3. **有歧义（两个候选）就不标**；
 * 4. 贴标前还要用 `bvidMatchesCardTexts` 再核一次「这条 bvid 登记的标题」与卡片文本。
 *
 * 都是纯内存逻辑（不碰 Prefs），可以在 JVM 上跑。
 */
class HomeFeedLabelsStrictTest {

    private fun reset() {
        // object 是单例，测试之间要清干净（用公开 API 清：重新登记同标题会覆盖）
        HomeFeedLabels.clearTitlesForTest()
    }

    @Test
    fun `exact title hits`() {
        reset()
        HomeFeedLabels.rememberTitle("【鼠标推荐】开年就是大小王", "BV1gEzCBqEvT")
        assertEquals("BV1gEzCBqEvT", HomeFeedLabels.bvidByUniqueTitle("【鼠标推荐】开年就是大小王"))
    }

    @Test
    fun `truncated title with high overlap hits`() {
        reset()
        HomeFeedLabels.rememberTitle("vivo X300 全系五款机型大乱斗，谁才是真旗舰", "BV1aa411c7mD")
        // 列表里被截断成 80% 左右
        assertEquals("BV1aa411c7mD", HomeFeedLabels.bvidByUniqueTitle("vivo X300 全系五款机型大乱斗，谁才是真"))
    }

    @Test
    fun `low overlap does not hit`() {
        reset()
        HomeFeedLabels.rememberTitle("vivo X300 全系五款机型大乱斗，谁才是真旗舰", "BV1aa411c7mD")
        // 只重合一小段（<85%）⇒ 不能猜
        assertNull(HomeFeedLabels.bvidByUniqueTitle("vivo X300"))
    }

    @Test
    fun `ambiguous candidates are rejected`() {
        reset()
        HomeFeedLabels.rememberTitle("vivo X300 全系五款机型大乱斗旗舰", "BV1WkxP6nEho")
        HomeFeedLabels.rememberTitle("vivo X300 全系五款机型大乱斗标准", "BV1gEzCBqEvT")
        // 这段文本同时是两个标题的 95% 前缀 ⇒ 有歧义 ⇒ 必须返回 null（宁可不标）
        assertNull(HomeFeedLabels.bvidByUniqueTitle("vivo X300 全系五款机型大乱斗"))
    }

    @Test
    fun `short text is never matched`() {
        reset()
        HomeFeedLabels.rememberTitle("科技美学", "BV1xx411c7mD")
        assertNull(HomeFeedLabels.bvidByUniqueTitle("科技"))
    }

    @Test
    fun `identity check accepts matching card texts`() {
        reset()
        HomeFeedLabels.rememberTitle("外观小改，影像更强？vivo X300 Pro上手", "BV1Rc4mz3EHy")
        assertTrue(
            HomeFeedLabels.bvidMatchesCardTexts(
                "BV1Rc4mz3EHy",
                listOf("TESTV官方频道", "外观小改，影像更强？vivo X300 Pro", "11:42"),
            ),
        )
    }

    @Test
    fun `identity check rejects foreign card texts`() {
        reset()
        HomeFeedLabels.rememberTitle("外观小改，影像更强？vivo X300 Pro上手", "BV1Rc4mz3EHy")
        assertFalse(
            HomeFeedLabels.bvidMatchesCardTexts(
                "BV1Rc4mz3EHy",
                listOf("三家旗舰手机摄影对比，谁能胜出", "「小白」vivo X300测评"),
            ),
        )
    }

    @Test
    fun `identity check passes when bvid has no registered title`() {
        reset()
        // 没登记过标题的 bvid（如空间页 View tag 来源）不应被这道闸挡住
        assertTrue(HomeFeedLabels.bvidMatchesCardTexts("BV1unknown001", listOf("任意标题文本")))
    }

    @Test
    fun `titleOf returns registered title`() {
        reset()
        HomeFeedLabels.rememberTitle("测试标题一二三四五", "BV1zz411c7mD")
        assertEquals("测试标题一二三四五", HomeFeedLabels.titleOf("BV1zz411c7mD"))
        assertEquals("", HomeFeedLabels.titleOf("BV1none"))
    }
}