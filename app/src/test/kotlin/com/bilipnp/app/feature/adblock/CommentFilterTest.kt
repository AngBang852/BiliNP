package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CommentFilter] 的 JVM 单测。
 *
 * 判定面 = 行为基线：误杀正常评论是回归，漏放广告评论是缺陷。
 */
class CommentFilterTest {

    // ---- 只含@ ----

    @Test
    fun `only at comments are detected`() {
        assertTrue(CommentFilter.isOnlyAtMessage("@某人"))
        assertTrue(CommentFilter.isOnlyAtMessage("@某人 @某人2"))
        assertTrue(CommentFilter.isOnlyAtMessage("  @某人  "))
    }

    @Test
    fun `comments with real content after at are kept`() {
        assertFalse(CommentFilter.isOnlyAtMessage("@某人 你好"))
        assertFalse(CommentFilter.isOnlyAtMessage("你好 @某人"))
        assertFalse(CommentFilter.isOnlyAtMessage("@某人。")) // 标点残留 → 保留（从严）
        assertFalse(CommentFilter.isOnlyAtMessage("@某人，你好")) // 紧跟的逗号不吞正文
        assertFalse(CommentFilter.isOnlyAtMessage("@某人 http://x.com"))
    }

    @Test
    fun `blank and null are never only-at`() {
        assertFalse(CommentFilter.isOnlyAtMessage(null))
        assertFalse(CommentFilter.isOnlyAtMessage(""))
        assertFalse(CommentFilter.isOnlyAtMessage("   "))
    }

    // ---- 关键词 ----

    @Test
    fun `plain keyword matches case insensitively`() {
        assertTrue(CommentFilter.matchesKeyword("加Q 123", setOf("加q"), false))
        assertTrue(CommentFilter.matchesKeyword("低价代刷", setOf("代刷"), false))
        assertTrue(CommentFilter.matchesKeyword("ABC", setOf("abc"), false))
    }

    @Test
    fun `regex mode compiles each keyword and skips invalid`() {
        assertTrue(CommentFilter.matchesKeyword("加薇信 xx9", setOf("薇信", "["), true))
        assertTrue(CommentFilter.matchesKeyword("电话 13800001111", setOf("""1[38]\d{9}"""), true))
        // 非法正则跳过，不抛异常；另一条合法的仍然生效
        assertFalse(CommentFilter.matchesKeyword("正常评论", setOf("["), true))
    }

    @Test
    fun `empty keywords or empty message never match`() {
        assertFalse(CommentFilter.matchesKeyword("评论", emptySet(), false))
        assertFalse(CommentFilter.matchesKeyword(null, setOf("kw"), false))
        assertFalse(CommentFilter.matchesKeyword("", setOf("kw"), false))
        // 纯空白关键词跳过
        assertFalse(CommentFilter.matchesKeyword("评论", setOf("  "), false))
    }

    // ---- 等级 ----

    @Test
    fun `level filter drops below threshold`() {
        assertTrue(CommentFilter.isBelowLevel(1L, 3))
        assertTrue(CommentFilter.isBelowLevel(0L, 3))
        assertFalse(CommentFilter.isBelowLevel(3L, 3)) // 等于阈值保留
        assertFalse(CommentFilter.isBelowLevel(4L, 3))
    }

    @Test
    fun `level filter disabled or unknown level keeps comment`() {
        assertFalse(CommentFilter.isBelowLevel(0L, 0)) // 关闭
        assertFalse(CommentFilter.isBelowLevel(-1L, 3)) // 取不到等级 → fail-open
    }

    // ---- 组合 ----

    @Test
    fun `shouldDrop combines all three filters`() {
        val kws = setOf("代刷")
        assertTrue(CommentFilter.shouldDrop("低价代刷", kws, false, false))
        assertTrue(CommentFilter.shouldDrop("@某人", kws, false, true))
        assertTrue(CommentFilter.shouldDrop("内容", kws, false, false, authorLevel = 1, levelThreshold = 3))
        // 全关时正常评论不过滤
        assertFalse(CommentFilter.shouldDrop("正常内容", emptySet(), false, false, authorLevel = 6, levelThreshold = 0))
        // 判定冲突时任一命中即过滤
        assertTrue(CommentFilter.shouldDrop("@某人 代刷", kws, false, true))
    }

    // ---- 带货评论（上游 ReplyListBase.needRemove(goods)，2026-10-16） ----

    private fun probe(
        schema: String? = null,
        hasExtra: Boolean = false,
        cm: Long = 0L,
        item: Long = 0L,
        cacheEmpty: Boolean = true,
    ) = CommentFilter.UrlProbe(schema, hasExtra, cm, item, cacheEmpty)

    @Test
    fun `goods via message url prefix`() {
        assertTrue(
            CommentFilter.isGoodsComment(
                "点这里 https://gaoneng.bilibili.com/tetris/detail?id=1", emptyList(),
            ),
        )
    }

    @Test
    fun `goods via appUrlSchema prefix`() {
        assertTrue(CommentFilter.isGoodsComment("好物", listOf(probe(schema = "${CommentFilter.GOODS_URL_PREFIX}/x"))))
    }

    @Test
    fun `goods via extra fields`() {
        assertTrue(CommentFilter.isGoodsComment("好物", listOf(probe(hasExtra = true, cm = 1L))))
        assertTrue(CommentFilter.isGoodsComment("好物", listOf(probe(hasExtra = true, item = 12345L))))
        assertTrue(CommentFilter.isGoodsComment("好物", listOf(probe(hasExtra = true, cacheEmpty = false))))
    }

    @Test
    fun `extra without goods fields is not goods`() {
        assertFalse(CommentFilter.isGoodsComment("好物", listOf(probe(hasExtra = true))))
    }

    @Test
    fun `hasExtra false ignores extra fields`() {
        assertFalse(
            CommentFilter.isGoodsComment(
                "好物", listOf(probe(hasExtra = false, cm = 1L, item = 9L, cacheEmpty = false)),
            ),
        )
    }

    @Test
    fun `ordinary comment is not goods`() {
        assertFalse(
            CommentFilter.isGoodsComment(
                "普通评论 https://www.bilibili.com/video/BV1xx", listOf(probe(schema = "bilibili://video/1")),
            ),
        )
        assertFalse(CommentFilter.isGoodsComment(null, emptyList()))
        assertFalse(CommentFilter.isGoodsComment("", emptyList()))
    }

    @Test
    fun `shouldDrop honours goods switch`() {
        val p = listOf(probe(hasExtra = true, item = 7L))
        assertTrue(CommentFilter.shouldDrop("好物", emptySet(), false, false, goods = true, probes = p))
        assertFalse(CommentFilter.shouldDrop("好物", emptySet(), false, false, goods = false, probes = p))
        assertFalse(CommentFilter.shouldDrop("好物", emptySet(), false, false, goods = true, probes = emptyList()))
    }

    // ---- 评论氛围反馈（上游 ReplyMainList.kt:50） ----

    @Test
    fun `feedback qoe only matches type 3`() {
        assertTrue(CommentFilter.isFeedbackQoe(CommentFilter.QOE_TYPE_FEEDBACK))
        assertTrue(CommentFilter.isFeedbackQoe(3))
        assertFalse(CommentFilter.isFeedbackQoe(0))
        assertFalse(CommentFilter.isFeedbackQoe(1))
        assertFalse(CommentFilter.isFeedbackQoe(2))
        assertFalse(CommentFilter.isFeedbackQoe(4))
        // 取不到时调用方传 -1 → 不清（fail-open）
        assertFalse(CommentFilter.isFeedbackQoe(-1))
    }

    // ---- 正则模式：编译缓存与输入上限（2026-11-08 审核 L-2） ----

    @Test
    fun `regex mode still matches and skips invalid patterns`() {
        assertTrue(CommentFilter.matchesKeyword("加聊天应用 abc123", setOf("""加聊天应用\s*\w+"""), true))
        assertFalse(CommentFilter.matchesKeyword("正常评论", setOf("""加聊天应用\s*\w+"""), true))
        // 非法正则跳过，不抛（用户手写正则写错是常态）
        assertFalse(CommentFilter.matchesKeyword("正常评论", setOf("[unclosed"), true))
    }

    @Test
    fun `plain mode is case insensitive`() {
        assertTrue(CommentFilter.matchesKeyword("Hello World", setOf("hello"), false))
    }

    @Test
    fun `regex mode caps the input length but plain mode does not`() {
        // B 站评论上限 1000 字，2048 的截断对真实数据没有影响；
        // 这里验证的是「正则不再吃整段长文本」这条保护确实生效。
        val long = "x".repeat(3000) + "needle"
        assertFalse(CommentFilter.matchesKeyword(long, setOf("needle"), true))
        assertTrue(CommentFilter.matchesKeyword(long, setOf("needle"), false))
    }
}
