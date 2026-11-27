package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「视频详情页 okhttp JSON 面」两项的纯逻辑单测（批次16）。
 *
 * 上游落点：`patches/okhttp/hooks/ViewLikeTriple.kt`（屏蔽关注UP主引导）、
 * `patches/okhttp/BangumiSeasonHook.kt:92`（隐藏活动标签，路径判定同族见 `patches/okhttp/hooks/Season.kt:10-11`）。
 *
 * 宿主锚点（dxq.py，2026-10-17，18 个 classes*.dex）：
 * `str "/x/v2/view/like/triple"` → 1 hit、`str "/pgc/view/v2/app/season"` → 1 hit。
 */
class VideoJsonPolicyTest {

    // ---------------- 锚点与路径 ----------------

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals("/x/v2/view/like/triple", VideoJsonPolicy.PATH_LIKE_TRIPLE)
        assertEquals("/pgc/view/v2/app/season", VideoJsonPolicy.PATH_SEASON)
        assertEquals("/pgc/view/v2/app/fav/season", VideoJsonPolicy.PATH_SEASON_FAV)
        assertEquals("data", VideoJsonPolicy.FIELD_DATA)
        assertEquals("prompt", VideoJsonPolicy.FIELD_PROMPT)
        assertEquals("activity_tab", VideoJsonPolicy.FIELD_ACTIVITY_TAB)
        // 版本说明必须点名两个上游路径（宿主事实不许静默漂移）
        val note = VideoJsonPolicy.versionNote()
        assertTrue(note, note.contains(VideoJsonPolicy.PATH_LIKE_TRIPLE))
        assertTrue(note, note.contains(VideoJsonPolicy.PATH_SEASON))
    }

    @Test
    fun `path matching is path-level and tolerant of query`() {
        assertTrue(VideoJsonPolicy.isLikeTriple("/x/v2/view/like/triple"))
        assertTrue(VideoJsonPolicy.isLikeTriple("/x/v2/view/like/triple?platform=android"))
        assertFalse(VideoJsonPolicy.isLikeTriple("/x/v2/view/like"))
        // 子串语义：更长的同前缀路径也算命中（上游同样是整条 contains）
        assertTrue(VideoJsonPolicy.isLikeTriple("/x/v2/view/like/triple/extra-deep"))
        assertFalse(VideoJsonPolicy.isLikeTriple("/x/v2/view/like_triple"))
        assertFalse(VideoJsonPolicy.isLikeTriple(null))
        assertFalse(VideoJsonPolicy.isLikeTriple(""))

        assertTrue(VideoJsonPolicy.isSeason("/pgc/view/v2/app/season"))
        assertTrue(VideoJsonPolicy.isSeason("/pgc/view/v2/app/fav/season"))
        assertTrue(VideoJsonPolicy.isSeason("/pgc/view/v2/app/season?season_id=1"))
        assertTrue(VideoJsonPolicy.isSeason("/pgc/view/v2/app/season2"))
        assertFalse(VideoJsonPolicy.isSeason("/x/v2/view/like/triple"))
        assertFalse(VideoJsonPolicy.isSeason(null))
    }

    // ---------------- 点赞三联的 prompt ----------------

    @Test
    fun `like triple prompt is only rewritten when it is truly on`() {
        assertNull(VideoJsonPolicy.rewriteLikeTriple(null))
        assertNull(VideoJsonPolicy.rewriteLikeTriple(""))
        assertNull(VideoJsonPolicy.rewriteLikeTriple("not json at all"))
        // 没有 data：不是我们要改的响应
        assertNull(VideoJsonPolicy.rewriteLikeTriple("""{"code":0,"message":"0"}"""))
        // data 不是对象
        assertNull(VideoJsonPolicy.rewriteLikeTriple("""{"data":[]}"""))
        // 没有 prompt 键：不需要改
        assertNull(VideoJsonPolicy.rewriteLikeTriple("""{"data":{"triple":1}}"""))
        // 上游可能下发 prompt=false，此时重建对宿主无意义
        assertNull(VideoJsonPolicy.rewriteLikeTriple("""{"data":{"prompt":false}}"""))
    }

    @Test
    fun `like triple prompt true becomes false and other fields survive`() {
        val out = VideoJsonPolicy.rewriteLikeTriple(
            """{"code":0,"data":{"prompt":true,"tripleCount":3},"message":"0"}""",
        )
        assertNotNull(out)
        requireNotNull(out)
        assertTrue(out, out.contains("\"prompt\":false"))
        assertTrue(out, out.contains("\"tripleCount\":3"))
        assertTrue(out, out.contains("\"code\":0"))
    }

    // ---------------- 番剧 season 的 activity_tab ----------------

    @Test
    fun `season activity tab is removed only when present`() {
        assertNull(VideoJsonPolicy.rewriteSeason(null))
        assertNull(VideoJsonPolicy.rewriteSeason("not json"))
        assertNull(VideoJsonPolicy.rewriteSeason("""{"code":0,"data":{"other":1}}"""))
        assertNull(VideoJsonPolicy.rewriteSeason("""{"data":[]}"""))
    }

    @Test
    fun `season activity tab removal keeps the rest of data`() {
        val out = VideoJsonPolicy.rewriteSeason(
            """{"code":0,"data":{"activity_tab":{"title":"一起聊"},"activity_entrance":[],"title":"番剧"}}""",
        )
        assertNotNull(out)
        requireNotNull(out)
        assertFalse(out, out.contains("activity_tab"))
        assertTrue(out, out.contains("\"title\":\"番剧\""))
        assertTrue(out, out.contains("activity_entrance"))
    }

    @Test
    fun `describe covers the four states`() {
        assertEquals("off", VideoJsonPolicy.describe(false, false))
        assertEquals("like/triple", VideoJsonPolicy.describe(true, false))
        assertEquals("season", VideoJsonPolicy.describe(false, true))
        assertEquals("like/triple + season", VideoJsonPolicy.describe(true, true))
    }

    // ---------------- 配置面：白名单 + 默认值 ----------------

    @Test
    fun `both keys are whitelisted and namespaced`() {
        for (key in VideoJsonPolicy.KEYS) {
            assertTrue("$key 必须在 Prefs.KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(key))
        }
        assertEquals("清单不能有重复", 2, VideoJsonPolicy.KEYS.toSet().size)
        assertTrue(VideoJsonPolicy.KEYS.all { it.startsWith("roam.video.") })
        assertTrue(
            VideoJsonPolicy.KEYS.containsAll(
                listOf("roam.video.block_fan_guide", "roam.video.hide_activity_tab"),
            ),
        )
    }

    @Test
    fun `batch16 relate and story keys are whitelisted too`() {
        val keys = listOf(
            Prefs.K_VIDEO_RELATE_ONLY_AV,
            Prefs.K_VIDEO_RELATE_NOTHING,
            Prefs.K_VIDEO_STORY_TYPES,
        )
        for (key in keys) {
            assertTrue("$key 必须在 Prefs.KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(key))
        }
        assertEquals(listOf("roam.video.relate_only_av", "roam.video.relate_nothing", "roam.video.story_types"), keys)
    }

    @Test
    fun `all batch16 keys default to off`() {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>

        for (key in VideoJsonPolicy.KEYS + StoryFilterPolicy.KEYS) {
            assertTrue("DEFAULTS 缺少 $key", defaults.containsKey(key))
            assertFalse("$key 的默认值必须是 false（装上即无行为变化）", defaults[key] == true)
        }
        assertTrue("DEFAULTS 缺少 ${Prefs.K_VIDEO_RELATE_ONLY_AV}", defaults.containsKey(Prefs.K_VIDEO_RELATE_ONLY_AV))
        assertTrue("DEFAULTS 缺少 ${Prefs.K_VIDEO_RELATE_NOTHING}", defaults.containsKey(Prefs.K_VIDEO_RELATE_NOTHING))
        assertEquals(false, defaults[Prefs.K_VIDEO_RELATE_ONLY_AV])
        assertEquals(false, defaults[Prefs.K_VIDEO_RELATE_NOTHING])
        assertEquals("", defaults[Prefs.K_VIDEO_STORY_TYPES])
    }
}
