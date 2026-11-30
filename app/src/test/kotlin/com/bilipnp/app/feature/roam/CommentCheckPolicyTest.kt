package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「报告评论审查结果」的纯逻辑单测（批次20）。
 *
 * 判定链已改为游客视角：匿名设备标识 → `/x/v2/reply/detail` 精确匹配 rpid。
 * 只在「游客可见」与「连续三次游客不可见」之间下结论；接口异常只算 RETRY。
 */
class CommentCheckPolicyTest {

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals(110, CommentCheckPolicy.SITE)
        assertEquals("/x/v2/reply/add", CommentCheckPolicy.PATH_ADD)
        assertEquals(
            "com.bapis.bilibili.main.community.reply.v1.ReplyMoss",
            CommentCheckPolicy.MOSS_CLASS,
        )
        assertEquals(-404, CommentCheckPolicy.CODE_NOT_FOUND)
        assertEquals(12006, CommentCheckPolicy.CODE_DELETED)
        assertEquals(500L, CommentCheckPolicy.QUICK_DELAY_MS)
        assertEquals(8_000L, CommentCheckPolicy.NORMAL_DELAY_MS)
        assertEquals(15_000L, CommentCheckPolicy.NORMAL_DELAY_PICTURE_MS)
        assertTrue(CommentCheckPolicy.SIG.contains("comment_check"))
    }

    @Test
    fun `path matching is path-level`() {
        assertTrue(CommentCheckPolicy.isAddReply("/x/v2/reply/add"))
        assertTrue(CommentCheckPolicy.isAddReply("/x/v2/reply/add?"))
        assertTrue(CommentCheckPolicy.isAddReply("/x/v2/reply/addV2"))
        assertTrue(CommentCheckPolicy.isAddReply("/x/v2/reply/add/detail"))
        assertFalse(CommentCheckPolicy.isAddReply("/x/v2/reply"))
        assertFalse(CommentCheckPolicy.isAddReply(null))
    }

    @Test
    fun `response parsing takes code and rpid`() {
        val ok = """{"code":0,"data":{"rpid":123456789,"rp_id":0},"message":"0"}"""
        assertEquals(0, CommentCheckPolicy.codeOf(ok))
        assertEquals(123456789L, CommentCheckPolicy.rpidOf(ok))
        assertEquals(-404, CommentCheckPolicy.codeOf("""{"code":-404,"message":"啥都木有"}"""))
        assertNull(CommentCheckPolicy.rpidOf("""{"code":-404,"message":"啥都木有"}"""))
        assertNull(CommentCheckPolicy.rpidOf("""{"code":0,"data":{"rpid":0}}"""))
        assertNull(CommentCheckPolicy.codeOf(null))
        assertNull(CommentCheckPolicy.rpidOf(null))
        assertNull(CommentCheckPolicy.codeOf("not json"))
    }

    @Test
    fun `form body fields are url-decoded`() {
        val body = "oid=114514&type=1&message=%E4%BD%A0%E5%A5%BD%E4%B8%96%E7%95%8C&pictures=%5B%5D"
        assertEquals("114514", CommentCheckPolicy.formField(body, "oid"))
        assertEquals("1", CommentCheckPolicy.formField(body, "type"))
        assertEquals("你好世界", CommentCheckPolicy.formField(body, "message"))
        assertNull(CommentCheckPolicy.formField(body, "nope"))
        assertNull(CommentCheckPolicy.formField(null, "oid"))
        assertNull(CommentCheckPolicy.formField("garbage", "oid"))
    }

    @Test
    fun `picture detection follows the upstream delay switch`() {
        assertFalse(CommentCheckPolicy.hasPicture("oid=1&message=hi"))
        assertFalse(CommentCheckPolicy.hasPicture("oid=1&pictures=%5B%5D"))
        assertTrue(CommentCheckPolicy.hasPicture("oid=1&pictures=%5B%7B%22img_src%22%3A%22x%22%7D%5D"))
        assertFalse(CommentCheckPolicy.hasPicture(null))
    }

    @Test
    fun `recheck delay depends on pictures and attempt`() {
        assertEquals(8_000L, CommentCheckPolicy.recheckDelayMs(attempt = 0, picture = false))
        assertEquals(15_000L, CommentCheckPolicy.recheckDelayMs(attempt = 0, picture = true))
        assertEquals(10_000L, CommentCheckPolicy.recheckDelayMs(attempt = 1, picture = false))
        assertEquals(10_000L, CommentCheckPolicy.recheckDelayMs(attempt = 5, picture = true))
    }

    @Test
    fun `three clean misses are required before blocked`() {
        // 第 0 次快查的不可见不算证据
        assertEquals(0, CommentCheckPolicy.nextMisses(attempt = 0, misses = 0))
        assertEquals(1, CommentCheckPolicy.nextMisses(attempt = 1, misses = 0))
        assertEquals(2, CommentCheckPolicy.nextMisses(attempt = 2, misses = 1))
        assertEquals(3, CommentCheckPolicy.nextMisses(attempt = 3, misses = 2))
        assertFalse(CommentCheckPolicy.shouldBlock(0))
        assertFalse(CommentCheckPolicy.shouldBlock(2))
        assertTrue(CommentCheckPolicy.shouldBlock(3))
    }

    @Test
    fun `verdict messages are definite and never guess`() {
        assertEquals(2, CommentCheckPolicy.Verdict.values().size)
        assertEquals("评论通过：游客可见", CommentCheckPolicy.message(CommentCheckPolicy.Verdict.VALID))
        assertEquals("评论被屏蔽：仅自己可见", CommentCheckPolicy.message(CommentCheckPolicy.Verdict.BLOCKED))
        // 不允许出现「可能 / 未知」这类不可验收的措辞
        for (verdict in CommentCheckPolicy.Verdict.values()) {
            val msg = CommentCheckPolicy.message(verdict)
            assertFalse(msg, msg.contains("可能"))
            assertFalse(msg, msg.contains("未知"))
        }
    }

    @Test
    fun `describe and version note keep the guest-view chain on record`() {
        assertEquals("off", CommentCheckPolicy.describe(false))
        assertTrue(CommentCheckPolicy.describe(true).contains("/x/v2/reply/add"))
        val note = CommentCheckPolicy.versionNote()
        assertTrue(note, note.contains("/x/v2/reply/detail"))
        assertTrue(note, note.contains("buvid3"))
        assertTrue(note, note.contains("RETRY"))
        assertTrue(note, note.contains("ReplyMoss.replyInfo"))
    }

    @Test
    fun `the key is whitelisted namespaced and defaults to off`() {
        assertEquals("roam.comment_check", Prefs.K_ROAM_COMMENT_CHECK)
        assertEquals(Prefs.K_ROAM_COMMENT_CHECK, CommentCheckPolicy.KEY)
        assertTrue(Prefs.K_ROAM_COMMENT_CHECK.startsWith("roam."))
        assertEquals(listOf(Prefs.K_ROAM_COMMENT_CHECK), CommentCheckPolicy.KEYS)
        assertTrue(
            "必须在 Prefs.KEY_WHITELIST 里",
            Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_COMMENT_CHECK),
        )
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少该键", defaults.containsKey(Prefs.K_ROAM_COMMENT_CHECK))
        assertFalse(
            "默认值必须是 false（装上即无行为变化）",
            defaults[Prefs.K_ROAM_COMMENT_CHECK] == true,
        )
    }
}
