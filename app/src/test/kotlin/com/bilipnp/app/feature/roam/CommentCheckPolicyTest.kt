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
 * 上游落点：`utils/CommentChecker.kt:21-73`（判定链）+ `patches/okhttp/hooks/ReplyAdd.kt`（调用点）。
 * 宿主锚点（dxq.py，2026-10-17，classes13.dex）：
 * `ReplyMoss#<init>()V`、`replyInfo(ReplyInfoReq)ReplyInfoReply`、`detailList(DetailListReq)DetailListReply`、
 * `ReplyInfoReq$Builder#setRpid(J)`、`ReplyInfoReply#getDefaultInstance()`、
 * `DetailListReq$Builder#setOid(J)/setRoot(J)/setType(J)`（**setType 收 J**）、
 * `com/bilibili/lib/moss/api/BusinessException#getCode()I`（classes3.dex）、
 * 发布路径 `POST /x/v2/reply/add`（classes5/classes15 命中）。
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
        assertEquals(
            "com.bapis.bilibili.main.community.reply.v1.ReplyInfoReq",
            CommentCheckPolicy.REQ_CLASS,
        )
        assertEquals(
            "com.bapis.bilibili.main.community.reply.v1.ReplyInfoReply",
            CommentCheckPolicy.REPLY_CLASS,
        )
        assertEquals(
            "com.bapis.bilibili.main.community.reply.v1.DetailListReq",
            CommentCheckPolicy.DETAIL_REQ_CLASS,
        )
        assertEquals("com.bilibili.lib.moss.api.BusinessException", CommentCheckPolicy.BUSINESS_EXCEPTION)
        assertEquals("replyInfo", CommentCheckPolicy.MOSS_REPLY_INFO)
        assertEquals("detailList", CommentCheckPolicy.MOSS_DETAIL_LIST)
        // 上游写死的两个异常码
        assertEquals(-404, CommentCheckPolicy.CODE_NOT_FOUND)
        assertEquals(12006, CommentCheckPolicy.CODE_DELETED)
        // 上游的两段延迟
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
        // 子串判定的正例：`contains` 不看边界，`/add/detail` 也算命中（与上游同语义）
        assertTrue(CommentCheckPolicy.isAddReply("/x/v2/reply/add/detail"))
        assertFalse(CommentCheckPolicy.isAddReply("/x/v2/reply"))
        assertFalse(CommentCheckPolicy.isAddReply(null))
    }

    @Test
    fun `response parsing takes code and rpid`() {
        val ok = """{"code":0,"data":{"rpid":123456789,"rp_id":0},"message":"0"}"""
        assertEquals(0, CommentCheckPolicy.codeOf(ok))
        assertEquals(123456789L, CommentCheckPolicy.rpidOf(ok))
        // 失败响应不带 rpid
        assertEquals(-404, CommentCheckPolicy.codeOf("""{"code":-404,"message":"啥都木有"}"""))
        assertNull(CommentCheckPolicy.rpidOf("""{"code":-404,"message":"啥都木有"}"""))
        // rpid 0 / 负数都不算「拿到 id」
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
        // URL 解码：「你好世界」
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
    fun `verdict follows the upstream three-branch logic`() {
        // replyInfo 抛 -404：视为有效（还没索引到不代表被吞）
        assertEquals(
            CommentCheckPolicy.Verdict.VALID,
            CommentCheckPolicy.verdict(replyIsDefault = true, notFound = true, deleted = false),
        )
        // 拿到真实 reply：有效
        assertEquals(
            CommentCheckPolicy.Verdict.VALID,
            CommentCheckPolicy.verdict(replyIsDefault = false, notFound = false, deleted = false),
        )
        // 默认实例 + detailList 抛 12006：删除
        assertEquals(
            CommentCheckPolicy.Verdict.DELETED,
            CommentCheckPolicy.verdict(replyIsDefault = true, notFound = false, deleted = true),
        )
        // 默认实例 + detailList 正常：折叠
        assertEquals(
            CommentCheckPolicy.Verdict.BLOCKED,
            CommentCheckPolicy.verdict(replyIsDefault = true, notFound = false, deleted = false),
        )
        // 默认实例 + 没有 oid：只能报「无效」，不细分
        assertEquals(
            CommentCheckPolicy.Verdict.BLOCKED,
            CommentCheckPolicy.verdict(replyIsDefault = true, notFound = false, deleted = true, oidKnown = false),
        )
    }

    @Test
    fun `recheck delay depends on pictures`() {
        assertEquals(8_000L, CommentCheckPolicy.normalDelayMs(false))
        assertEquals(15_000L, CommentCheckPolicy.normalDelayMs(true))
    }

    @Test
    fun `describe and version note keep the degradation on record`() {
        assertEquals("off", CommentCheckPolicy.describe(false))
        assertTrue(CommentCheckPolicy.describe(true).contains("/x/v2/reply/add"))

        val note = CommentCheckPolicy.versionNote()
        assertTrue(note, note.contains("CommentChecker"))
        assertTrue(note, note.contains("replyInfo"))
        assertTrue(note, note.contains("detailList"))
        assertTrue(note, note.contains("12006"))
        // setType 收 J 是本模块反射实现的坑，必须写在差异说明里
        assertTrue(note, note.contains("setType 收 J"))
        assertTrue(note, note.contains("Toast"))
        assertTrue(note, note.contains("半装"))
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
