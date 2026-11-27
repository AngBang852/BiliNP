package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 弹幕空降的纯逻辑单测（2026-11-01 第二批）。
 *
 * 重点是**不要把普通弹幕当成跳转指令** —— 「这歌 3:45 开始」这种不该跳。
 */
class DanmakuSkipPolicyTest {

    // ---- 单条命中/不命中 ------------------------------------------------------

    @Test
    fun `keyword plus timestamp yields a hint`() {
        val h = DanmakuSkipPolicy.hintOf("空降 03:20")
        assertNotNull(h)
        assertEquals((3 * 60 + 20) * 1000L, h!!.toMs)
    }

    @Test
    fun `supports minute-second chinese form`() {
        val h = DanmakuSkipPolicy.hintOf("正片开始 5分12秒")
        assertEquals((5 * 60 + 12) * 1000L, h!!.toMs)
    }

    @Test
    fun `supports hour form`() {
        val h = DanmakuSkipPolicy.hintOf("空降 1:02:30")
        assertEquals(((1 * 60 + 2) * 60 + 30) * 1000L, h!!.toMs)
    }

    @Test
    fun `timestamp without keyword is not a hint`() {
        // 这是最容易误伤的一类：弹幕里到处都是时间点，但没有一个是在指路
        assertNull(DanmakuSkipPolicy.hintOf("这歌 3:45 开始好听"))
        assertNull(DanmakuSkipPolicy.hintOf("2:30 那个是谁"))
        assertNull(DanmakuSkipPolicy.hintOf("3:45"))
    }

    @Test
    fun `keyword without timestamp is not a hint`() {
        assertNull(DanmakuSkipPolicy.hintOf("空降成功！"))
        assertNull(DanmakuSkipPolicy.hintOf("前方高能"))
    }

    @Test
    fun `too early targets are rejected`() {
        // 0:02 跳过去等于没跳
        assertNull(DanmakuSkipPolicy.hintOf("空降 0:02"))
        assertNotNull(DanmakuSkipPolicy.hintOf("空降 0:05"))
    }

    @Test
    fun `invalid seconds are rejected`() {
        assertNull(DanmakuSkipPolicy.hintOf("空降 3:99"))
    }

    @Test
    fun `overlong text is ignored`() {
        val long = "空降 03:20 " + "啊".repeat(200)
        assertNull(DanmakuSkipPolicy.hintOf(long))
    }

    // ---- 整批投票 ------------------------------------------------------------

    @Test
    fun `most mentioned target wins`() {
        val hint = DanmakuSkipPolicy.bestTarget(
            listOf("空降 03:20", "空降 03:20", "空降 05:00", "正片 03:20", "这歌 1:00 好听"),
        )
        assertEquals((3 * 60 + 20) * 1000L, hint!!.toMs)
    }

    @Test
    fun `ties go to the earlier target`() {
        // 「空降 0:15」比「空降 45:00」更可能是「正片开始」
        val hint = DanmakuSkipPolicy.bestTarget(listOf("空降 45:00", "空降 0:15"))
        assertEquals(15_000L, hint!!.toMs)
    }

    @Test
    fun `empty batch yields nothing`() {
        assertNull(DanmakuSkipPolicy.bestTarget(emptyList()))
        assertNull(DanmakuSkipPolicy.bestTarget(listOf(null, "", "无意义的弹幕")))
    }

    // ---- 只跳一次 ------------------------------------------------------------

    @Test
    fun `take consumes the target`() {
        DanmakuSkipPolicy.clear()
        DanmakuSkipPolicy.remember(123L, listOf("空降 01:30"))
        assertNotNull(DanmakuSkipPolicy.take(123L))
        // 第二次取不到 —— 保证只跳一次
        assertNull(DanmakuSkipPolicy.take(123L))
    }

    @Test
    fun `targets are per cid`() {
        DanmakuSkipPolicy.clear()
        DanmakuSkipPolicy.remember(1L, listOf("空降 01:00"))
        DanmakuSkipPolicy.remember(2L, listOf("空降 02:00"))
        assertEquals(60_000L, DanmakuSkipPolicy.take(1L)!!.toMs)
        assertEquals(120_000L, DanmakuSkipPolicy.take(2L)!!.toMs)
    }

    @Test
    fun `formatTime pads seconds`() {
        assertEquals("0:05", DanmakuSkipPolicy.formatTime(5_000L))
        assertEquals("3:20", DanmakuSkipPolicy.formatTime(200_000L))
        assertEquals("62:30", DanmakuSkipPolicy.formatTime(3_750_000L))
    }
}
