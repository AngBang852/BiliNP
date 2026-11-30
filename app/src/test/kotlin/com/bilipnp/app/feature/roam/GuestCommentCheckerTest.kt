package com.bilipnp.app.feature.roam

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestCommentCheckerTest {

    private val target = GuestCommentChecker.Target(oid = 170001, type = 1, rpid = 1353872650)

    @Test
    fun `detail url carries exact params including next`() {
        val url = GuestCommentChecker.detailUrl(target)
        assertTrue(url.startsWith("https://api.bilibili.com/x/v2/reply/detail?"))
        assertTrue(url.contains("type=1"))
        assertTrue(url.contains("oid=170001"))
        assertTrue(url.contains("root=1353872650"))
        assertTrue(url.contains("&next=0"))
    }

    @Test
    fun `visible only when guest sees the exact rpid`() {
        val json = JSONObject("""{"code":0,"data":{"root":{"rpid":1353872650}}}""")
        assertEquals(GuestCommentChecker.Result.VISIBLE, GuestCommentChecker.classify(json, target))
    }

    @Test
    fun `code zero without exact root is not visible`() {
        assertEquals(
            GuestCommentChecker.Result.NOT_VISIBLE,
            GuestCommentChecker.classify(JSONObject("""{"code":0,"data":{}}"""), target),
        )
        assertEquals(
            GuestCommentChecker.Result.NOT_VISIBLE,
            GuestCommentChecker.classify(JSONObject("""{"code":0,"data":{"root":{"rpid":999}}}"""), target),
        )
    }

    @Test
    fun `deleted and not found are not visible but risk control is retry`() {
        assertEquals(
            GuestCommentChecker.Result.NOT_VISIBLE,
            GuestCommentChecker.classify(JSONObject("""{"code":-404}"""), target),
        )
        assertEquals(
            GuestCommentChecker.Result.NOT_VISIBLE,
            GuestCommentChecker.classify(JSONObject("""{"code":12006}"""), target),
        )
        assertEquals(
            GuestCommentChecker.Result.RETRY,
            GuestCommentChecker.classify(JSONObject("""{"code":-352,"message":"-352"}"""), target),
        )
        assertEquals(
            GuestCommentChecker.Result.RETRY,
            GuestCommentChecker.classify(JSONObject("""{"code":-403,"message":"访问权限不足"}"""), target),
        )
        assertEquals(GuestCommentChecker.Result.RETRY, GuestCommentChecker.classify(null, target))
    }
}
