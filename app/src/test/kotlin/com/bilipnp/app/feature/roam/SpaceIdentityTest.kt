package com.bilipnp.app.feature.roam

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * [SpaceIdentity] 的 JVM 单测。
 *
 * 这层是「纯 Compose 空间页长按自由复制」的唯一数据来源（见类 KDoc），
 * 三个接口的字段位置各不相同，任何一处解析错都会让弹框给出别人的昵称 ——
 * 所以三个结构各钉一条用例。
 */
class SpaceIdentityTest {

    @Before
    fun setUp() = SpaceIdentity.clear()

    @After
    fun tearDown() = SpaceIdentity.clear()

    @Test
    fun `parses wbi acc info`() {
        SpaceIdentity.observe(
            """{"code":0,"data":{"mid":2,"name":"碧诗","sign":"We Are Star Dust"}}""",
            now = 1_000L,
        )
        assertEquals("碧诗\n\nWe Are Star Dust", SpaceIdentity.text(now = 1_000L))
    }

    @Test
    fun `parses legacy v2 space`() {
        SpaceIdentity.observe(
            """{"code":0,"data":{"name":"某人","sign":"简介一句"}}""",
            now = 2_000L,
        )
        assertEquals("某人\n\n简介一句", SpaceIdentity.text(now = 2_000L))
    }

    @Test
    fun `parses web interface card nested under card`() {
        // `/x/web-interface/card` 把用户信息放在 data.card 下（2026-11-13 交接文档同款结构）
        SpaceIdentity.observe(
            """{"code":0,"data":{"card":{"mid":"2","name":"碧诗","sign":"签名"},"archive_count":3}}""",
            now = 3_000L,
        )
        assertEquals("碧诗\n\n签名", SpaceIdentity.text(now = 3_000L))
    }

    @Test
    fun `only one field present still works`() {
        SpaceIdentity.observe("""{"data":{"name":"只有昵称"}}""", now = 1_000L)
        assertEquals("只有昵称", SpaceIdentity.text(now = 1_000L))
    }

    @Test
    fun `empty or non space body is ignored`() {
        SpaceIdentity.observe(null, now = 1_000L)
        SpaceIdentity.observe("", now = 1_000L)
        SpaceIdentity.observe("not json", now = 1_000L)
        SpaceIdentity.observe("""{"code":0}""", now = 1_000L)
        SpaceIdentity.observe("""{"data":{"unrelated":1}}""", now = 1_000L)
        assertNull(SpaceIdentity.text(now = 1_000L))
        assertFalse(SpaceIdentity.fresh(now = 1_000L))
    }

    @Test
    fun `cache expires after ttl`() {
        SpaceIdentity.observe("""{"data":{"name":"昵称","sign":"签名"}}""", now = 10_000L)
        assertTrue(SpaceIdentity.fresh(now = 10_000L + SpaceIdentity.TTL_MS))
        assertNull(
            "TTL 之后必须失效，不能把上一个空间页的昵称贴到新页面上",
            SpaceIdentity.text(now = 10_000L + SpaceIdentity.TTL_MS + 1),
        )
    }

    @Test
    fun `later observation replaces earlier one`() {
        SpaceIdentity.observe("""{"data":{"name":"A","sign":"a"}}""", now = 1_000L)
        SpaceIdentity.observe("""{"data":{"name":"B","sign":"b"}}""", now = 2_000L)
        assertEquals("B\n\nb", SpaceIdentity.text(now = 2_000L))
    }
}
