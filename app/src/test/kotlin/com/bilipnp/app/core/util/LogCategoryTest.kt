package com.bilipnp.app.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日志分类映射（2026-11-10 用户：「看看日志还需不需要优化分类更直观？」）。
 *
 * 钉三件事：
 * 1. 模块里**实际用到的每一个 tag** 都能落到一个具名分类上（不能悄悄掉进兜底）；
 * 2. 兜底行为明确（未知 tag / 空 tag → `core` / `legacy`，绝不丢）；
 * 3. 分类清单里 key 唯一、label 非空（页面直接拿它渲染胶囊）。
 */
class LogCategoryTest {

    /** 从 `Logger.PLAIN_TAGS` 抄下来的全集（改那边记得同步）。 */
    private val usedTags = listOf(
        "gate", "lifecycle", "resolve", "config", "hook",
        "entry", "sponsor", "quality", "adblock", "roam", "compat", "ui",
        "unlock", "unlock.proxy", "unlock.parse", "webui", "parse", "crash",
    )

    @Test
    fun every_used_tag_maps_to_a_known_category() {
        val keys = LogCategory.all.map { it.key }.toSet()
        for (t in usedTags) {
            val cat = LogCategory.of(t)
            assertTrue("tag=$t -> ${cat.key} 不在分类清单里", cat.key in keys)
        }
    }

    @Test
    fun functional_tags_are_not_swallowed_by_fallback() {
        // 用户最关心的几个功能域，必须各有自己的分类
        assertEquals("unlock", LogCategory.of("unlock").key)
        assertEquals("unlock", LogCategory.of("unlock.proxy").key)
        assertEquals("unlock", LogCategory.of("unlock.parse").key)
        assertEquals("sponsor", LogCategory.of("sponsor").key)
        assertEquals("adblock", LogCategory.of("adblock").key)
        assertEquals("roam", LogCategory.of("roam").key)
        assertEquals("roam", LogCategory.of("quality").key)
        assertEquals("compat", LogCategory.of("compat").key)
        assertEquals("entry", LogCategory.of("entry").key)
        assertEquals("ui", LogCategory.of("ui").key)
        assertEquals("ui", LogCategory.of("webui").key)
    }

    @Test
    fun framework_tags_go_to_core() {
        for (t in listOf("gate", "hook", "resolve", "lifecycle", "config", "parse", "crash")) {
            assertEquals("tag=$t", "core", LogCategory.of(t).key)
        }
    }

    @Test
    fun empty_and_unknown_tags_have_explicit_fallbacks() {
        // 老格式行（没有 tag）：标成「旧记录」，不丢
        assertEquals("legacy", LogCategory.of("").key)
        assertEquals("legacy", LogCategory.of(null).key)
        assertEquals("legacy", LogCategory.of("   ").key)
        // 未来新增的 tag：落到内核，而不是消失
        assertEquals("core", LogCategory.of("brand.new.tag").key)
    }

    @Test
    fun tag_matching_is_case_insensitive_and_trimmed() {
        assertEquals("unlock", LogCategory.of("  UnLock.Proxy ").key)
        assertEquals("roam", LogCategory.of("ROAM").key)
    }

    @Test
    fun category_list_is_unique_and_labelled() {
        val all = LogCategory.all
        assertEquals(all.size, all.map { it.key }.toSet().size)
        assertTrue(all.isNotEmpty())
        for (c in all) {
            assertTrue("key 空", c.key.isNotBlank())
            assertTrue("label 空：${c.key}", c.label.isNotBlank())
        }
    }

    @Test
    fun labels_are_the_expected_user_facing_names() {
        val byKey = LogCategory.all.associate { it.key to it.label }
        assertEquals("菜单", byKey["entry"])
        assertEquals("界面", byKey["ui"])
        assertEquals("漫游", byKey["roam"])
        assertEquals("解锁", byKey["unlock"])
        assertEquals("净化", byKey["adblock"])
        assertEquals("空降", byKey["sponsor"])
        assertEquals("兼容", byKey["compat"])
        assertEquals("内核", byKey["core"])
        assertEquals("旧记录", byKey["legacy"])
    }
}
