package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「修复UP主空间」的纯逻辑单测（批次22）。
 *
 * 上游落点：`patches/okhttp/hooks/Space.kt:41-47`（`!respOk && Settings.FixSpace()` 分支）
 * + `api/BiliRoamingApi.kt:567-591 getSpace(mid)`（用公开账号卡
 * `https://account.bilibili.com/api/member/getCardByMid?mid=` 重建空间 JSON）。
 *
 * 宿主锚点（dxq.py，2026-10-17）：`/x/v2/space` 34 hit、`hidden_attribute` 1 hit（classes14.dex）。
 * ★ 该卡片接口不需要签名，所以本项与 `AppSigner` 无关。
 */
class SpaceFixPolicyTest {

    /** 账号卡接口的响应形状：`card` 在**顶层**（上游 `BiliRoamingApi.kt:568-572` 逐字如此）。 */
    private val cardJson = """
        {"code":0,"card":{
          "mid":"42","name":"示例UP","sex":"男","rank":"10000","face":"http://example/face.jpg",
          "fans":7,"friend":3,"attention":5,"sign":"简介原文",
          "level_info":{"current_level":6,"current_min":0,"current_exp":1000,"next_exp":2000},
          "official_verify":{"type":1,"desc":"认证说明"}
        }}
    """.trimIndent()

    // ---------------- 锚点 ----------------

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals(112, SpaceFixPolicy.SITE)
        assertEquals("/x/v2/space", SpaceFixPolicy.PATH_SPACE)
        assertEquals(
            "https://account.bilibili.com/api/member/getCardByMid",
            SpaceFixPolicy.CARD_URL,
        )
        assertTrue(SpaceFixPolicy.SIG, SpaceFixPolicy.SIG.contains("fix_space"))
        val note = SpaceFixPolicy.versionNote()
        assertTrue(note, note.contains(SpaceFixPolicy.CARD_URL))
        assertTrue(note, note.contains(SpaceFixPolicy.MARK))
        assertTrue("必须写明不需要签名", note.contains("不需要签名"))
    }

    @Test
    fun `path matching is path-level and tolerant of query`() {
        assertTrue(SpaceFixPolicy.isSpace("/x/v2/space"))
        assertTrue(SpaceFixPolicy.isSpace("/x/v2/space?mid=1"))
        assertTrue(SpaceFixPolicy.isSpace("/x/v2/space/detail"))
        // 反例必须真的不含子串（批次17/21 教训）
        assertFalse(SpaceFixPolicy.isSpace("/x/v2/spac"))
        assertFalse(SpaceFixPolicy.isSpace("/x/v2/account/space"))
        assertFalse(SpaceFixPolicy.isSpace(null))
        assertFalse(SpaceFixPolicy.isSpace(""))
    }

    // ---------------- vmid 与卡片 URL ----------------

    @Test
    fun `vmid is read from the query and must be positive`() {
        assertEquals(42L, SpaceFixPolicy.vmidOf("vmid=42&platform=android"))
        assertEquals(42L, SpaceFixPolicy.vmidOf("platform=android&vmid=42"))
        assertEquals(7L, SpaceFixPolicy.vmidOf("vmid=7"))
        assertNull("vmid=0 不算", SpaceFixPolicy.vmidOf("vmid=0"))
        assertNull("非数字不算", SpaceFixPolicy.vmidOf("vmid=abc"))
        assertNull("别的参数名不算", SpaceFixPolicy.vmidOf("mid=42"))
        assertNull(SpaceFixPolicy.vmidOf(""))
    }

    @Test
    fun `card url carries the mid`() {
        assertEquals(
            "https://account.bilibili.com/api/member/getCardByMid?mid=42",
            SpaceFixPolicy.cardUrl(42L),
        )
    }

    // ---------------- 什么时候才修 ----------------

    @Test
    fun `only broken responses are considered fixable`() {
        assertFalse(SpaceFixPolicy.shouldFix("""{"code":0,"data":{}}"""))
        assertTrue(SpaceFixPolicy.shouldFix("""{"code":-404,"message":"啥都木有"}"""))
        assertTrue(SpaceFixPolicy.shouldFix("""{"code":-352}"""))
        // 解析失败 / null：上游同样会走重建分支
        assertTrue(SpaceFixPolicy.shouldFix("not json at all"))
        assertTrue(SpaceFixPolicy.shouldFix(null))
    }

    // ---------------- 重建 ----------------

    @Test
    fun `rebuild produces a minimal usable space payload`() {
        val out = SpaceFixPolicy.rebuild(cardJson, 42L)
        assertNotNull(out)
        val root = JSONObject(requireNotNull(out))
        assertEquals(0, root.optInt("code"))
        val data = root.getJSONObject("data")
        assertEquals(-999, data.optInt("relation"))
        assertEquals(-999, data.optInt("guest_relation"))
        assertEquals("video", data.optString("default_tab"))
        assertTrue(data.optBoolean("is_params"))
        assertEquals(1, data.getJSONObject("setting").optInt("live_playback"))
        assertTrue(data.getJSONObject("tab").optBoolean("archive"))
        val card = data.getJSONObject("card")
        assertEquals("42", card.optString("mid"))
        assertEquals("示例UP", card.optString("name"))
        assertEquals(6, card.getJSONObject("level_info").optInt("current_level"))
        assertEquals(1, card.getJSONObject("official_verify").optInt("type"))
        // 来源标记必须落在 description 与 sign 上（便于用户辨认）
        assertTrue(card.optString("description"), card.optString("description").contains(SpaceFixPolicy.MARK))
        assertTrue(card.optString("sign"), card.optString("sign").contains(SpaceFixPolicy.MARK))
        assertTrue(card.optString("sign"), card.optString("sign").contains("简介原文"))
        // 空板块与 tab2 的形态
        assertEquals(9999, data.getJSONObject("archive").optInt("count"))
        assertEquals(0, data.getJSONObject("series").optInt("count"))
        assertEquals(0, data.getJSONObject("ugc_season").optInt("count"))
        assertEquals(0, data.getJSONObject("article").optInt("lists_count"))
        assertEquals(2, data.getJSONArray("tab2").length())
    }

    @Test
    fun `rebuild refuses unusable cards`() {
        assertNull("null 输入", SpaceFixPolicy.rebuild(null, 42L))
        assertNull("非 JSON", SpaceFixPolicy.rebuild("not json", 42L))
        assertNull("code 非 0", SpaceFixPolicy.rebuild("""{"code":-1,"card":{}}""", 42L))
        assertNull("缺 card（顶层没有 card 就不行）", SpaceFixPolicy.rebuild("""{"code":0}""", 42L))
        assertNull(
            "card 裹在 data 里不算（接口是顶层 card）",
            SpaceFixPolicy.rebuild("""{"code":0,"data":{"card":{"name":"x"}}}""", 42L),
        )
        assertNull(
            "缺 level_info",
            SpaceFixPolicy.rebuild("""{"code":0,"card":{"name":"x","official_verify":{}}}""", 42L),
        )
        assertNull(
            "缺 official_verify",
            SpaceFixPolicy.rebuild("""{"code":0,"card":{"name":"x","level_info":{}}}""", 42L),
        )
    }

    // ---------------- 配置面 ----------------

    @Test
    fun `describe covers both states`() {
        assertEquals("off", SpaceFixPolicy.describe(false))
        assertEquals("rebuild from getCardByMid", SpaceFixPolicy.describe(true))
    }

    @Test
    fun `the key is whitelisted namespaced and defaults to off`() {
        assertEquals(listOf(Prefs.K_ROAM_FIX_SPACE), SpaceFixPolicy.KEYS)
        assertTrue("必须在 Prefs.KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_FIX_SPACE))
        assertEquals("roam.fix_space", Prefs.K_ROAM_FIX_SPACE)
        assertTrue(Prefs.K_ROAM_FIX_SPACE.startsWith("roam."))

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少该键", defaults.containsKey(Prefs.K_ROAM_FIX_SPACE))
        assertFalse("默认值必须是 false（装上即无行为变化）", defaults[Prefs.K_ROAM_FIX_SPACE] == true)
    }
}
