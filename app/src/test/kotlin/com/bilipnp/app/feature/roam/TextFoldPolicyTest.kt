package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [TextFoldPolicy] 的 JVM 单测（参考实现「文本折叠控制」的运行时等价实现）。
 *
 * 口径逐字对齐上游 `TextFoldPatch.java`：
 * - `commentMaxLines`：配置值 == 宿主默认 6 → 原值透传；
 * - `dynMaxLines`：**只有原值恰为 4** 且配置值 != 4 时才覆盖（新版宿主自己改过行数的不动）；
 * - `dynLinesToAll`：配置值 == 宿主默认 10 → 原值透传。
 */
class TextFoldPolicyTest {

    @Test
    fun `comment lines default passes original through`() {
        assertEquals(6L, TextFoldPolicy.commentMaxLines(6L, TextFoldPolicy.DEF_COMMENT_MAX_LINES))
        assertEquals(0L, TextFoldPolicy.commentMaxLines(0L, TextFoldPolicy.DEF_COMMENT_MAX_LINES))
        assertEquals(99L, TextFoldPolicy.commentMaxLines(99L, TextFoldPolicy.DEF_COMMENT_MAX_LINES))
    }

    @Test
    fun `comment lines configured overrides original`() {
        assertEquals(10L, TextFoldPolicy.commentMaxLines(6L, 10))
        assertEquals(10L, TextFoldPolicy.commentMaxLines(3L, 10))
        assertEquals(20L, TextFoldPolicy.commentMaxLines(0L, 20))
    }

    @Test
    fun `dyn lines overrides only when original is the host default`() {
        assertEquals(8, TextFoldPolicy.dynMaxLines(TextFoldPolicy.DEF_DYN_MAX_LINES, 8))
    }

    @Test
    fun `dyn lines leaves non-default originals alone`() {
        assertEquals(7, TextFoldPolicy.dynMaxLines(7, 8))
        assertEquals(0, TextFoldPolicy.dynMaxLines(0, 8))
    }

    @Test
    fun `dyn lines default passes original through`() {
        assertEquals(4, TextFoldPolicy.dynMaxLines(4, TextFoldPolicy.DEF_DYN_MAX_LINES))
        assertEquals(7, TextFoldPolicy.dynMaxLines(7, TextFoldPolicy.DEF_DYN_MAX_LINES))
    }

    @Test
    fun `dyn lines to all default passes original through`() {
        assertEquals(3, TextFoldPolicy.dynLinesToAll(3, TextFoldPolicy.DEF_DYN_LINES_TO_ALL))
        assertEquals(10, TextFoldPolicy.dynLinesToAll(10, TextFoldPolicy.DEF_DYN_LINES_TO_ALL))
    }

    @Test
    fun `dyn lines to all configured overrides original`() {
        assertEquals(5, TextFoldPolicy.dynLinesToAll(10, 5))
        assertEquals(5, TextFoldPolicy.dynLinesToAll(1, 5))
    }

    @Test
    fun `defaults match the host constants`() {
        assertEquals(6, TextFoldPolicy.DEF_COMMENT_MAX_LINES)
        assertEquals(4, TextFoldPolicy.DEF_DYN_MAX_LINES)
        assertEquals(10, TextFoldPolicy.DEF_DYN_LINES_TO_ALL)
    }
}
