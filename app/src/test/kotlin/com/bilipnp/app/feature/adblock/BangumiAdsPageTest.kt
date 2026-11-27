package com.bilipnp.app.feature.adblock

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BangumiAdsPage] 的纯逻辑单测 —— 逐条对照上游 `patches/okhttp/hooks/BangumiMaterial.kt`（35 行）。
 *
 * 上游可再读：`_scratch_brx\brx_src\integrations\app\src\main\java\app\revanced\bilibili\patches\okhttp\hooks\BangumiMaterial.kt`
 */
class BangumiAdsPageTest {

    @Test
    fun `isTarget hits the material receive path`() {
        assertTrue(BangumiAdsPage.isTarget("/pgc/activity/deliver/material/receive"))
    }

    @Test
    fun `isTarget also hits the receive-activity path via substring`() {
        assertTrue(BangumiAdsPage.isTarget("/pgc/activity/deliver/material/receive-activity"))
    }

    @Test
    fun `isTarget tolerates a trailing slash`() {
        assertTrue(BangumiAdsPage.isTarget("/pgc/activity/deliver/material/receive/"))
    }

    @Test
    fun `isTarget rejects unrelated paths and null`() {
        assertFalse(BangumiAdsPage.isTarget("/pgc/activity/deliver/material/other"))
        assertFalse(BangumiAdsPage.isTarget("/x/v2/feed/index"))
        assertFalse(BangumiAdsPage.isTarget(""))
        assertFalse(BangumiAdsPage.isTarget(null))
    }

    @Test
    fun `path fragment really covers both upstream branches`() {
        // 上游是 (contains(A) || contains(B))，本模块只留 A —— 必须断言 B 是 A 的超串，
        // 否则将来改 PATH_FRAGMENT 会静默丢掉 receive-activity 分支。
        assertTrue("/pgc/activity/deliver/material/receive-activity".contains(BangumiAdsPage.PATH_FRAGMENT))
    }

    @Test
    fun `rewriteBody returns null when code is not zero`() {
        assertNull(BangumiAdsPage.rewriteBody("""{"code":-400,"message":"bad"}"""))
        // 没有 code 字段 ⇒ optInt(默认 -1) != 0 ⇒ 不动
        assertNull(BangumiAdsPage.rewriteBody("""{"message":"no code"}"""))
    }

    @Test
    fun `rewriteBody clears container and keeps the upstream response shape`() {
        val out = BangumiAdsPage.rewriteBody(
            """{"code":0,"message":"0","data":{"container":[{"id":1},{"id":2}]}}""",
        )
        val json = JSONObject(out!!)
        assertEquals(0, json.getInt("code"))
        assertEquals("success", json.getString("message"))
        assertEquals(0, json.getJSONObject("data").getJSONArray("container").length())
    }

    @Test
    fun `rewriteBody preserves watch_count_down_cfg`() {
        val out = BangumiAdsPage.rewriteBody(
            """{"code":0,"data":{"container":[1],"watch_count_down_cfg":{"count_down":5,"end_time":99}}}""",
        )
        val cfg = JSONObject(out!!).getJSONObject("data").getJSONObject("watch_count_down_cfg")
        assertEquals(5, cfg.getInt("count_down"))
        assertEquals(99L, cfg.getLong("end_time"))
    }

    @Test
    fun `rewriteBody drops watch_count_down_cfg when absent`() {
        val out = BangumiAdsPage.rewriteBody("""{"code":0,"data":{"container":[1]}}""")
        assertFalse(JSONObject(out!!).getJSONObject("data").has("watch_count_down_cfg"))
    }

    @Test
    fun `rewriteBody works when data is missing entirely`() {
        val out = BangumiAdsPage.rewriteBody("""{"code":0}""")
        val data = JSONObject(out!!).getJSONObject("data")
        assertEquals(0, data.getJSONArray("container").length())
        assertFalse(data.has("watch_count_down_cfg"))
    }

    @Test
    fun `rewriteBody returns null on malformed json and null input`() {
        assertNull(BangumiAdsPage.rewriteBody("""{"code":0,"data":"""))
        assertNull(BangumiAdsPage.rewriteBody("not json"))
        assertNull(BangumiAdsPage.rewriteBody(null))
    }
}
