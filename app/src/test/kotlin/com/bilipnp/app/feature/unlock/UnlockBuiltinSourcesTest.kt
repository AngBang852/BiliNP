package com.bilipnp.app.feature.unlock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置源清单的**运行时校验**（2026-11-05）。
 *
 * 为什么必须有这组：内置规则写在 Kotlin raw string 里，而 JSON 需要 `$` / `$$$` 这些
 * 分隔符；Kotlin 的 `$` 又是模板前缀，写错就变成空串或编译不过。
 * 这组测试直接解析那段字符串，确保：
 * 1. 规则条数正确；
 * 2. `roadSeparator` 真的是 `$$$`、`fieldSeparator` 真的是 `$`；
 * 3. JSONPath 里没有丢掉 `$.` 前缀。
 */
class UnlockBuiltinSourcesTest {

    private val dollar = 36.toChar().toString()

    @Test
    fun `builtin rules parse and are usable`() {
        val rules = UnlockSources.rules()
        assertTrue("内置源至少要有一条可用，实际 ${rules.size}", rules.isNotEmpty())
        assertTrue(rules.all { it.usable })
    }

    @Test
    fun `separators survive kotlin raw string`() {
        val rules = UnlockSources.rules()
        val first = rules.first()
        assertEquals(dollar + dollar + dollar, first.roadSeparator)
        assertEquals("#", first.episodeSeparator)
        assertEquals(dollar, first.fieldSeparator)
    }

    @Test
    fun `json paths keep root marker`() {
        val rules = UnlockSources.rules()
        val first = rules.first()
        assertTrue("listPath 应以 \$ 开头：${first.searchListPath}",
            first.searchListPath.startsWith(dollar + "."))
        assertTrue(first.searchListPath.endsWith("[*]"))
        assertTrue(first.roadEpisodesPath.startsWith(dollar + "."))
    }

    @Test
    fun `builtin rules hit maccms list and detail shape`() {
        val rules = UnlockSources.rules()
        val first = rules.first()
        assertEquals("list", first.search.query["ac"])
        assertEquals("{keyword}", first.search.query["wd"])
        assertEquals("detail", first.detail.query["ac"])
        assertEquals("{source}", first.detail.query["ids"])
    }
}
