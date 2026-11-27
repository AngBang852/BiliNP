package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [GifReplyPage] 的纯逻辑单测 —— 逐条对照上游 okhttp 侧两个文件：
 * `patches/okhttp/hooks/VipPrivilegeInfo.kt`（23 行）与 `patches/okhttp/hooks/ReplyAdd.kt`（41 行）。
 *
 * 上游可再读：`_scratch_brx\brx_src\integrations\app\src\main\java\app\revanced\bilibili\patches\okhttp\hooks\`
 */
class GifReplyPageTest {

    private val privilegeQuery = "privilege_key=vip_pick_up_animated_image_in_reply"

    @Test
    fun `actionFor matches vip privilege only with the privilege key query`() {
        assertEquals(
            GifReplyPage.Action.VIP_PRIVILEGE,
            GifReplyPage.actionFor("/x/vip/vip_privilege/info", privilegeQuery),
        )
        assertEquals(
            GifReplyPage.Action.NONE,
            GifReplyPage.actionFor("/x/vip/vip_privilege/info", "privilege_key=something_else"),
        )
        assertEquals(GifReplyPage.Action.NONE, GifReplyPage.actionFor("/x/vip/vip_privilege/info", null))
    }

    @Test
    fun `actionFor matches the reply add path`() {
        assertEquals(GifReplyPage.Action.REPLY_ADD, GifReplyPage.actionFor("/x/v2/reply/add", null))
    }

    @Test
    fun `actionFor stays strict about both paths`() {
        assertEquals(GifReplyPage.Action.NONE, GifReplyPage.actionFor("/x/v2/reply/add/", null))
        assertEquals(GifReplyPage.Action.NONE, GifReplyPage.actionFor("/x/v2/reply/del", null))
        assertEquals(GifReplyPage.Action.NONE, GifReplyPage.actionFor("/x/vip/vip_privilege/info/", privilegeQuery))
        assertEquals(GifReplyPage.Action.NONE, GifReplyPage.actionFor(null, null))
    }

    @Test
    fun `isNearMiss flags look-alike paths for the diagnostic log`() {
        assertTrue(GifReplyPage.isNearMiss("/x/vip/vip_privilege/info/"))
        assertTrue(GifReplyPage.isNearMiss("/x/v2/reply/add/extra"))
        assertFalse(GifReplyPage.isNearMiss("/x/v2/feed/index"))
        assertFalse(GifReplyPage.isNearMiss(null))
    }

    @Test
    fun `rewriteVipPrivilege forces allow and is_vip`() {
        val out = GifReplyPage.rewriteVipPrivilege("""{"code":0,"data":{"allow":false,"is_vip":0}}""")
        val data = JSONObject(out!!).getJSONObject("data")
        assertTrue(data.getBoolean("allow"))
        assertTrue(data.getBoolean("is_vip"))
    }

    @Test
    fun `rewriteVipPrivilege returns null without a data object`() {
        assertNull(GifReplyPage.rewriteVipPrivilege("""{"code":0}"""))
        assertNull(GifReplyPage.rewriteVipPrivilege("""{"data":null}"""))
        assertNull(GifReplyPage.rewriteVipPrivilege("not json"))
        assertNull(GifReplyPage.rewriteVipPrivilege(null))
    }

    @Test
    fun `rewriteReplyAdd unwraps gif thumbnails on every picture`() {
        val out = GifReplyPage.rewriteReplyAdd(
            """{"code":0,"data":{"success_action":0,"reply":{"content":{"message":"hi","pictures":[{"top_right_icon":"vip","url":"a"},{"url":"b"}]}}}}""",
        )
        val content = JSONObject(out!!)
            .getJSONObject("data")
            .getJSONObject("reply")
            .getJSONObject("content")
        assertEquals(GifReplyPage.PICTURE_SCALE, content.getDouble("picture_scale"), 0.0)
        val pictures = content.getJSONArray("pictures")
        assertEquals(2, pictures.length())
        for (i in 0 until pictures.length()) {
            val picture = pictures.getJSONObject(i)
            assertFalse(picture.has("top_right_icon"))
            assertTrue(picture.getBoolean("play_gif_thumbnail"))
        }
    }

    @Test
    fun `rewriteReplyAdd returns null when success_action is not zero`() {
        assertNull(
            GifReplyPage.rewriteReplyAdd(
                """{"code":0,"data":{"success_action":1,"reply":{"content":{"pictures":[]}}}}""",
            ),
        )
        // success_action 缺失 ⇒ optInt(默认 -1) != 0 ⇒ 不动
        assertNull(GifReplyPage.rewriteReplyAdd("""{"code":0,"data":{"reply":{"content":{}}}}"""))
    }

    @Test
    fun `rewriteReplyAdd returns null when reply or content is missing`() {
        assertNull(GifReplyPage.rewriteReplyAdd("""{"code":0,"data":{"success_action":0}}"""))
        assertNull(GifReplyPage.rewriteReplyAdd("""{"code":0,"data":{"success_action":0,"reply":{}}}"""))
        assertNull(GifReplyPage.rewriteReplyAdd("not json"))
        assertNull(GifReplyPage.rewriteReplyAdd(null))
    }

    @Test
    fun `rewriteReplyAdd still scales when pictures are absent`() {
        // 上游对 picture_scale 是无条件写的 —— 只在有 content 时；无 pictures 也要写。
        val out = GifReplyPage.rewriteReplyAdd(
            """{"code":0,"data":{"success_action":0,"reply":{"content":{"message":"hi"}}}}""",
        )
        val content = JSONObject(out!!)
            .getJSONObject("data")
            .getJSONObject("reply")
            .getJSONObject("content")
        assertEquals(GifReplyPage.PICTURE_SCALE, content.getDouble("picture_scale"), 0.0)
        assertFalse(content.has("pictures"))
    }

    @Test
    fun `picture scale matches the upstream literal`() {
        assertEquals(1.5, GifReplyPage.PICTURE_SCALE, 0.0)
    }

    @Test
    fun `path and query constants match the upstream fragments`() {
        assertEquals("/x/vip/vip_privilege/info", GifReplyPage.PATH_VIP_PRIVILEGE)
        assertEquals("/x/v2/reply/add", GifReplyPage.PATH_REPLY_ADD)
        assertEquals("privilege_key=vip_pick_up_animated_image_in_reply", GifReplyPage.PRIVILEGE_KEY)
    }
}
