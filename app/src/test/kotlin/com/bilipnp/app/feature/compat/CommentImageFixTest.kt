package com.bilipnp.app.feature.compat

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CommentImageFix 纯逻辑守护：升级提示识别/剥离、reply/detail JSON 解析。
 * 锚点常量同步 7.4.0 dump 实测值（c13.cls.txt:63082=comments/model? 否——
 * 实测为 comment2/model；classes3_dump.txt:220967=ImageViewerModel，2026-10-14）。
 */
class CommentImageFixTest {

    // ---------- containsUpgradeMarker ----------

    @Test
    fun `marker - exact core phrase`() {
        assertTrue(CommentImageFix.containsUpgradeMarker("请升级到App最新版本查看图文评论"))
    }

    @Test
    fun `marker - collapsed bracket form`() {
        assertTrue(CommentImageFix.containsUpgradeMarker("[请升级，以查看图文评论]"))
    }

    @Test
    fun `marker - generic upgrade plus picture phrase`() {
        assertTrue(CommentImageFix.containsUpgradeMarker("请升级后查看图文评论内容"))
    }

    @Test
    fun `marker - generic upgrade without picture phrase is not a marker`() {
        assertFalse(CommentImageFix.containsUpgradeMarker("请升级客户端获得更好体验"))
    }

    @Test
    fun `marker - normal comment text`() {
        assertFalse(CommentImageFix.containsUpgradeMarker("前方高能 23333"))
        assertFalse(CommentImageFix.containsUpgradeMarker(""))
    }

    // ---------- stripUpgradeMarker（经 markerRange 纯逻辑） ----------

    @Test
    fun `range - core phrase deletes to end of text (upstream unbracketed semantics)`() {
        val range = CommentImageFix.markerRange("23333 请升级到App最新版本查看图文评论")
        assertEquals(5, range!!.first)
        assertEquals("23333".length, range.first)
    }

    @Test
    fun `range - core phrase alone deletes everything`() {
        val range = CommentImageFix.markerRange("请升级到App最新版本查看图文评论")
        assertEquals(0, range!!.first)
        assertEquals("请升级到App最新版本查看图文评论".length, range.last + 1)
    }

    @Test
    fun `range - collapsed form removes brackets`() {
        val text = "[请升级，以查看图文评论]"
        val range = CommentImageFix.markerRange(text)
        assertEquals(0, range!!.first)
        assertEquals(text.length, range.last + 1)
    }

    @Test
    fun `range - collapsed short fragment with expand tail`() {
        val range = CommentImageFix.markerRange("[请升\n展开")
        assertEquals(0, range!!.first)
        // 与上游一致：只吞「[请升」，紧邻「展开」的前置空白也一并回收，但保留「展开」两字。
        assertEquals("[请升".length, range.last + 1)
    }

    @Test
    fun `range - keeps text when no marker`() {
        assertNull(CommentImageFix.markerRange("普通评论"))
        assertNull(CommentImageFix.markerRange(""))
        assertNull(CommentImageFix.markerRange("请升级客户端获得更好体验"))
    }

    // ---------- parsePictures ----------

    @Test
    fun `parsePictures - full content`() {
        val json = """
            {"replies":[
                {"rpid":111,"content":{"pictures":[
                    {"img_src":"https://i0.hdslb.com/a.jpg","img_width":800,"img_height":600},
                    {"img_src":"https://i0.hdslb.com/b.jpg","img_width":100,"img_height":100}
                ]}},
                {"rpid":222,"content":{"message":"没有图"}}
            ]}
        """.trimIndent()
        val result = CommentImageFix.parsePictures(JSONObject(json), 111)
        assertEquals(
            listOf("https://i0.hdslb.com/a.jpg", "https://i0.hdslb.com/b.jpg"),
            result.map { it.url },
        )
        assertEquals(800, result[0].width)
        assertEquals(600, result[0].height)
    }

    @Test
    fun `parsePictures - recursive search hits nested reply`() {
        val json = """
            {"replies":[
                {"rpid":1,"content":{"message":"占位"}},
                {"rpid":2,"content":{"pictures":[{"img_src":"https://i0.hdslb.com/c.jpg","img_width":10,"img_height":20}]}}
            ]}
        """.trimIndent()
        val result = CommentImageFix.parsePictures(JSONObject(json), 2)
        assertEquals("https://i0.hdslb.com/c.jpg", result.single().url)
    }

    @Test
    fun `parsePictures - empty pictures list`() {
        val json = """{"replies":[{"rpid":9,"content":{"pictures":[]}}]}"""
        assertTrue(CommentImageFix.parsePictures(JSONObject(json), 9).isEmpty())
    }

    @Test
    fun `parsePictures - missing pictures array`() {
        val json = """{"replies":[{"rpid":9,"content":{"message":"x"}}]}"""
        assertTrue(CommentImageFix.parsePictures(JSONObject(json), 9).isEmpty())
    }

    @Test
    fun `parsePictures - cap at nine`() {
        val pics = (1..15).joinToString(",") {
            """{"img_src":"https://i0.hdslb.com/$it.jpg","img_width":1,"img_height":1}"""
        }
        val json = """{"replies":[{"rpid":5,"content":{"pictures":[$pics]}}]}"""
        assertEquals(9, CommentImageFix.parsePictures(JSONObject(json), 5).size)
    }

    @Test
    fun `parsePictures - drops non-http img_src`() {
        val json = """
            {"replies":[{"rpid":7,"content":{"pictures":[
                {"img_src":"ftp://x/y.jpg","img_width":1,"img_height":1},
                {"img_src":"https://i0.hdslb.com/ok.jpg","img_width":2,"img_height":2}
            ]}}]}
        """.trimIndent()
        assertEquals(listOf("https://i0.hdslb.com/ok.jpg"), CommentImageFix.parsePictures(JSONObject(json), 7).map { it.url })
    }

    // ---------- normalizeUrl ----------

    @Test
    fun `normalizeUrl - http to https`() {
        assertEquals("https://i0.hdslb.com/a.jpg", CommentImageFix.normalizeUrl("http://i0.hdslb.com/a.jpg"))
        assertEquals("https://i0.hdslb.com/a.jpg", CommentImageFix.normalizeUrl("https://i0.hdslb.com/a.jpg"))
        assertEquals("", CommentImageFix.normalizeUrl(null))
    }

    // ---------- 锚点常量契约（7.4.0 dump 实测值） ----------

    @Test
    fun `anchor constants match 7_4_0 dump values`() {
        assertEquals("com.bilibili.app.comm.comment2.comments.viewmodel.v0", CommentImageFix.VIEW_MODEL)
        assertEquals("com.bilibili.app.comm.comment2.model.BiliComment", CommentImageFix.BILI_COMMENT)
        assertEquals(
            "com.bilibili.app.comm.comment2.comments.view.viewholder.PrimaryCommentNormalViewHolder",
            CommentImageFix.NORMAL_HOLDER,
        )
        assertEquals(
            "com.bilibili.app.comm.comment2.comments.view.viewholder.PrimaryCommentNormalWithReplyViewHolder",
            CommentImageFix.REPLY_HOLDER,
        )
        assertEquals("com.bilibili.app.comm.comment2.comments.vvmadapter.v1", CommentImageFix.ADAPTER)
        assertEquals("com.bilibili.app.comment2.databinding.w", CommentImageFix.BINDING)
        assertEquals("com.bilibili.lib.image2.view.BiliImageView", CommentImageFix.BILI_IMAGE_VIEW)
        assertEquals("com.bilibili.lib.image2.BiliImageLoader", CommentImageFix.BILI_IMAGE_LOADER)
        assertEquals("com.bilibili.lib.imageviewer.ImageViewerModel", CommentImageFix.IMAGE_VIEWER_MODEL)
        assertEquals("com.bilibili.lib.imageviewer.data.ImageItem", CommentImageFix.IMAGE_ITEM)
        assertEquals("com.bilibili.app.comm.comment2.CommentContext", CommentImageFix.CONTEXT_CLASS)
        assertEquals("comment_message", CommentImageFix.MESSAGE_ID)
        assertEquals(
            listOf("pre_triple_image_first", "pre_triple_image_second", "pre_triple_image_third"),
            CommentImageFix.SLOT_NAMES.toList(),
        )
    }
}
