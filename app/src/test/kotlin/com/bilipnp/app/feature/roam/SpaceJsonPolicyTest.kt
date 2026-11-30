package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「用户空间页 okhttp JSON 面」一项的纯逻辑单测（批次17）：
 * 「允许查看拉黑你的UP主空间」。
 *
 * 上游落点：`patches/okhttp/hooks/Space.kt` 的黑名单分支
 * （`optJSONObject("data")?.remove("hidden_attribute")`）。
 *
 * 宿主锚点（dxq.py，2026-10-17，18 个 classes*.dex）：
 * `str "/x/v2/space?"` → 0 hit、`str "/x/v2/space"` → 34 hit、`str "hidden_attribute"` → 1 hit。
 */
class SpaceJsonPolicyTest {

    // ---------------- 锚点与路径 ----------------

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals(105, SpaceJsonPolicy.SITE)
        assertEquals("/x/v2/space", SpaceJsonPolicy.PATH_SPACE)
        assertEquals("data", SpaceJsonPolicy.FIELD_DATA)
        assertEquals("hidden_attribute", SpaceJsonPolicy.FIELD_HIDDEN)
        assertTrue(SpaceJsonPolicy.SIG, SpaceJsonPolicy.SIG.contains("space_ignore_blacklist"))
        // 版本说明必须点名宿主实测事实（不许静默漂移）
        val note = SpaceJsonPolicy.versionNote()
        assertTrue(note, note.contains(SpaceJsonPolicy.PATH_SPACE))
        assertTrue(note, note.contains(SpaceJsonPolicy.FIELD_HIDDEN))
    }

    @Test
    fun `path matching is exact and tolerant of query`() {
        assertTrue(SpaceJsonPolicy.isSpace("/x/v2/space"))
        // 入参约定是 encodedPath（不含 query）；带 query 的整串不是路径，不能命中。
        assertFalse(SpaceJsonPolicy.isSpace("/x/v2/space?mid=1&platform=android"))
        assertFalse(SpaceJsonPolicy.isSpace("/x/v2/space/detail"))
        // 子路径（archive/cursor 等）不能按主空间接口改写。
        assertFalse(SpaceJsonPolicy.isSpace("/x/v2/spacex"))
        assertFalse(SpaceJsonPolicy.isSpace("/x/v2/account"))
        assertFalse(SpaceJsonPolicy.isSpace("/x/v2/space_no"))
        assertFalse(SpaceJsonPolicy.isSpace("/x/v2/spac"))
        assertFalse(SpaceJsonPolicy.isSpace("/x/v2/account/space"))
        assertFalse(SpaceJsonPolicy.isSpace(null))
        assertFalse(SpaceJsonPolicy.isSpace(""))
    }

    // ---------------- hidden_attribute 的移除 ----------------

    @Test
    fun `nothing is rewritten when the response is not ours`() {
        assertNull(SpaceJsonPolicy.rewrite(null))
        assertNull(SpaceJsonPolicy.rewrite(""))
        assertNull(SpaceJsonPolicy.rewrite("not json at all"))
        // 没有 data：不是我们要改的响应
        assertNull(SpaceJsonPolicy.rewrite("""{"code":0,"message":"0"}"""))
        // data 不是对象
        assertNull(SpaceJsonPolicy.rewrite("""{"code":0,"data":[]}"""))
        // 本来就没有 hidden_attribute：重建对宿主无意义
        assertNull(SpaceJsonPolicy.rewrite("""{"code":0,"data":{"mid":42,"name":"up"}}"""))
    }

    @Test
    fun `hidden attribute is removed and the rest of data survives`() {
        val out = SpaceJsonPolicy.rewrite(
            """{"code":0,"message":"0","data":{"mid":42,"name":"up","hidden_attribute":1,"follower":7}}""",
            ignoreBlacklist = true,
        )
        assertNotNull(out)
        requireNotNull(out)
        assertFalse(out, out.contains(SpaceJsonPolicy.FIELD_HIDDEN))
        assertTrue(out, out.contains("\"mid\":42"))
        assertTrue(out, out.contains("\"name\":\"up\""))
        assertTrue(out, out.contains("\"follower\":7"))
        assertTrue(out, out.contains("\"code\":0"))
    }

    @Test
    fun `hidden attribute removal works for object and array shapes`() {
        // 上游不关心该字段的值形态：只要在 data 里就去掉
        val obj = SpaceJsonPolicy.rewrite("""{"data":{"hidden_attribute":{"why":"黑名单"}}}""", ignoreBlacklist = true)
        assertNotNull(obj)
        requireNotNull(obj)
        assertFalse(obj, obj.contains(SpaceJsonPolicy.FIELD_HIDDEN))

        val arr = SpaceJsonPolicy.rewrite("""{"data":{"hidden_attribute":[1,2,3]}}""", ignoreBlacklist = true)
        assertNotNull(arr)
        requireNotNull(arr)
        assertFalse(arr, arr.contains(SpaceJsonPolicy.FIELD_HIDDEN))

        // 顶层有 hidden_attribute 而 data 里没有：不碰（上游只动 data）
        assertNull(SpaceJsonPolicy.rewrite("""{"data":{"mid":1},"hidden_attribute":1}"""))
    }

    // ---------------- 描述与配置面 ----------------

    @Test
    fun `describe covers both states`() {
        assertEquals("off", SpaceJsonPolicy.describe(false))
        assertEquals("ignore_blacklist", SpaceJsonPolicy.describe(true))
    }

    @Test
    fun `the key is whitelisted namespaced and defaults to off`() {
        assertEquals(listOf(Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST), SpaceJsonPolicy.KEYS)
        assertTrue(
            "必须在 Prefs.KEY_WHITELIST 里",
            Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST),
        )
        assertEquals("roam.space.ignore_blacklist", Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST)
        assertTrue(Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST.startsWith("roam.space."))

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少该键", defaults.containsKey(Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST))
        assertFalse(
            "默认值必须是 false（装上即无行为变化）",
            defaults[Prefs.K_ROAM_SPACE_IGNORE_BLACKLIST] == true,
        )
    }
}
