package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 清单行 235「强制旧版直播间样式」的纯逻辑测试（site 51）。
 *
 * 这一项是本批 7 项里唯一**逐字复刻上游判据**的：上游 `C0308o0.java:113-127` 就是
 * 「入参 String == live_new_room_setting → 把结果 JSON 的 all_new_room_enable 从 "2" 改成 "0"」。
 * 所以测试也按这个口径写：只改这一个键的结果、只改这一个值、其余字节一个不动。
 */
class LiveRoomLegacyPolicyTest {

    @Test
    fun `only the new room setting key is handled`() {
        assertTrue(LiveRoomLegacyPolicy.shouldHandle("live_new_room_setting"))
        assertFalse(LiveRoomLegacyPolicy.shouldHandle("live_new_room_setting_v2"))
        assertFalse(LiveRoomLegacyPolicy.shouldHandle("other_key"))
        assertFalse(LiveRoomLegacyPolicy.shouldHandle(""))
        assertFalse(LiveRoomLegacyPolicy.shouldHandle(null))
    }

    @Test
    fun `quoted value is rewritten in place and keeps the rest of the json`() {
        val input = """{"a":1,"all_new_room_enable":"2","b":"x"}"""
        val out = LiveRoomLegacyPolicy.rewrite(input)
        assertEquals("""{"a":1,"all_new_room_enable":"0","b":"x"}""", out)
    }

    @Test
    fun `bare numeric value is rewritten too`() {
        assertEquals(
            """{"all_new_room_enable":0}""",
            LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":2}"""),
        )
    }

    @Test
    fun `whitespace around the colon is preserved`() {
        assertEquals(
            "{\"all_new_room_enable\" :  \"0\" }",
            LiveRoomLegacyPolicy.rewrite("{\"all_new_room_enable\" :  \"2\" }"),
        )
    }

    @Test
    fun `already legacy value needs no change`() {
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":"0"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":0}"""))
    }

    @Test
    fun `missing key or non json input needs no change`() {
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"other":"2"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite(""))
        assertNull(LiveRoomLegacyPolicy.rewrite(null))
        assertNull(LiveRoomLegacyPolicy.rewrite("not json at all"))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":"unterminated}"""))
    }

    @Test
    fun `other keys that merely contain the target text are untouched`() {
        val input = """{"x_all_new_room_enable":"2"}"""
        assertNull(LiveRoomLegacyPolicy.rewrite(input))
    }

    @Test
    fun `a second key with the same name only gets the first occurrence rewritten`() {
        val input = """{"all_new_room_enable":"2","all_new_room_enable":"2"}"""
        val out = LiveRoomLegacyPolicy.rewrite(input)
        assertEquals("""{"all_new_room_enable":"0","all_new_room_enable":"2"}""", out)
    }

    @Test
    fun `describe distinguishes the two states`() {
        val on = LiveRoomLegacyPolicy.describe(true)
        val off = LiveRoomLegacyPolicy.describe(false)
        assertTrue(on.contains("live_new_room_setting"))
        assertTrue(on.contains("all_new_room_enable"))
        assertTrue(off.contains("原样返回"))
        assertEquals(false, on == off)
    }

    // ---- 对抗审查 E3：只改数字字面量，非数字/结构化值一律原样返回（绝不产出坏 JSON）----

    @Test
    fun `non numeric values are left alone`() {
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":true}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":false}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":null}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":"abc"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":"0x2"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":""}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":"2a"}"""))
    }

    @Test
    fun `object and array values are left alone instead of truncated`() {
        // 早前实现会在这里产出 `"all_new_room_enable":0,1}` 这种语法损坏的 JSON。
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":{"a":1},"b":"x"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":[1,2],"b":"x"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":{},"b":"x"}"""))
        assertNull(LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":[1,2}"""))
    }

    @Test
    fun `negative and decimal numeric literals still count`() {
        assertEquals("""{"all_new_room_enable":"0"}""", LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":"-1"}"""))
        assertEquals("""{"all_new_room_enable":0}""", LiveRoomLegacyPolicy.rewrite("""{"all_new_room_enable":2.5}"""))
    }

    @Test
    fun `numeric literal helper rejects everything that is not a number`() {
        assertTrue(LiveRoomLegacyPolicy.isNumericLiteral("0"))
        assertTrue(LiveRoomLegacyPolicy.isNumericLiteral("-12"))
        assertTrue(LiveRoomLegacyPolicy.isNumericLiteral("2.5"))
        assertFalse(LiveRoomLegacyPolicy.isNumericLiteral(""))
        assertFalse(LiveRoomLegacyPolicy.isNumericLiteral("-"))
        assertFalse(LiveRoomLegacyPolicy.isNumericLiteral("."))
        assertFalse(LiveRoomLegacyPolicy.isNumericLiteral("1.2.3"))
        assertFalse(LiveRoomLegacyPolicy.isNumericLiteral("1e3"))
        assertFalse(LiveRoomLegacyPolicy.isNumericLiteral("true"))
    }

    @Test
    fun `anchor constants match the audited 7_4_0 evidence`() {
        assertEquals(51, LiveRoomLegacyPolicy.SITE)
        assertEquals("com.bilibili.bililive.tec.kvfactory.a", LiveRoomLegacyPolicy.HOST_CLASS)
        assertEquals("y", LiveRoomLegacyPolicy.METHOD_GET_STRING)
        assertEquals("live_new_room_setting", LiveRoomLegacyPolicy.KEY_LIVE_NEW_ROOM)
        assertEquals("all_new_room_enable", LiveRoomLegacyPolicy.JSON_KEY)
        assertEquals("0", LiveRoomLegacyPolicy.LEGACY_VALUE)
        assertTrue(LiveRoomLegacyPolicy.SIG.contains("kvfactory.a.y"))
    }
}
