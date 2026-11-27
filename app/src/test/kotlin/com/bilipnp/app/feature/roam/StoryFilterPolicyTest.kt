package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「竖屏模式视频过滤」的纯逻辑单测（批次16）。
 *
 * 上游逐字：`patches/json/PegasusPatch.java:1339 filterStory(StoryFeedResponse)` →
 * `isTypeMatchedStory` 按 `story.getGoto()` 的**子串**命中过滤，类型集合为空 = 不过滤。
 *
 * 宿主锚点（dxq.py，classes6.dex）：`com.bilibili.video.story.api.StoryFeedResponse{getItems, getData}`、
 * `StoryFeedResponse$Data{getItems, setItems}`、`com.bilibili.video.story.StoryDetail{getGoto, getTitle}`。
 * 上游用的 `com.bilibili.pegasus.api.modelv2.StoryFeedResponse` 在 7.4.0 不存在（0 hit）。
 */
class StoryFilterPolicyTest {

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals(104, StoryFilterPolicy.SITE)
        assertEquals("com.bilibili.video.story.api.StoryFeedResponse", StoryFilterPolicy.HOST_CLASS)
        assertEquals("com.bilibili.video.story.api.StoryFeedResponse\$Data", StoryFilterPolicy.HOST_DATA_CLASS)
        assertEquals("com.bilibili.video.story.StoryDetail", StoryFilterPolicy.DETAIL_CLASS)
        assertEquals("getItems", StoryFilterPolicy.METHOD_ITEMS)
        assertEquals("getGoto", StoryFilterPolicy.DETAIL_GET_GOTO)
        assertEquals("roam.story_filter(StoryFeedResponse.getItems)", StoryFilterPolicy.SIG_ITEMS)
        assertEquals(
            "roam.story_filter(StoryFeedResponse\$Data.getItems)",
            StoryFilterPolicy.SIG_DATA_ITEMS,
        )
        assertTrue("两个钩点的 sig 必须不同", StoryFilterPolicy.SIG_ITEMS != StoryFilterPolicy.SIG_DATA_ITEMS)
    }

    @Test
    fun `version note records the missing upstream class`() {
        val note = StoryFilterPolicy.versionNote()
        assertTrue(note, note.contains(StoryFilterPolicy.HOST_CLASS))
        assertTrue(note, note.contains(StoryFilterPolicy.DETAIL_GET_GOTO))
        assertTrue(note, note.contains("com.bilibili.pegasus.api.modelv2.StoryFeedResponse"))
    }

    // ---------------- 类型清单解析 ----------------

    @Test
    fun `types are split on newline comma and full width separators`() {
        assertEquals(
            listOf("av", "live", "ogv"),
            StoryFilterPolicy.parseTypes("av\nlive,ogv"),
        )
        assertEquals(
            listOf("av", "live", "ogv"),
            StoryFilterPolicy.parseTypes("av，live、ogv；"),
        )
        assertEquals(listOf("av"), StoryFilterPolicy.parseTypes("  av  \n\n\n"))
        assertEquals(listOf("av"), StoryFilterPolicy.parseTypes("av,av,av"))
    }

    @Test
    fun `empty or blank config means no filtering`() {
        assertTrue(StoryFilterPolicy.parseTypes(null).isEmpty())
        assertTrue(StoryFilterPolicy.parseTypes("").isEmpty())
        assertTrue(StoryFilterPolicy.parseTypes("  \n , ; ").isEmpty())
        assertEquals("off", StoryFilterPolicy.describe(emptyList()))
    }

    // ---------------- 匹配语义（上游逐字） ----------------

    @Test
    fun `goto substring hit blocks the item`() {
        val types = listOf("av", "live")
        assertTrue(StoryFilterPolicy.isBlocked("av", types))
        assertTrue(StoryFilterPolicy.isBlocked("av_page", types))
        assertTrue(StoryFilterPolicy.isBlocked("live_room", types))
        assertFalse(StoryFilterPolicy.isBlocked("ogv", types))
        assertEquals("types=av|live", StoryFilterPolicy.describe(types))
    }

    @Test
    fun `empty goto or empty types never block`() {
        assertFalse(StoryFilterPolicy.isBlocked(null, listOf("av")))
        assertFalse(StoryFilterPolicy.isBlocked("", listOf("av")))
        assertFalse(StoryFilterPolicy.isBlocked("av", emptyList()))
    }

    // ---------------- 配置面 ----------------

    @Test
    fun `the key is whitelisted and namespaced`() {
        for (key in StoryFilterPolicy.KEYS) {
            assertTrue("$key 必须在 Prefs.KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(key))
        }
        assertEquals(listOf("roam.video.story_types"), StoryFilterPolicy.KEYS)
        assertTrue(StoryFilterPolicy.KEYS.all { it.startsWith("roam.video.") })
    }

    @Test
    fun `the key defaults to empty string`() {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>

        assertTrue("DEFAULTS 缺少 ${Prefs.K_VIDEO_STORY_TYPES}", defaults.containsKey(Prefs.K_VIDEO_STORY_TYPES))
        assertEquals("", defaults[Prefs.K_VIDEO_STORY_TYPES])
    }
}
