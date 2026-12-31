package com.bilipnp.app.feature.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MusicQueue] 的回归测试（2026-12-31 状态归属重构第 1 步）。
 *
 * 这些分支以前只能靠真机点歌验证：四种播放模式下「下一首」的不同走向、删除当前项后的下标修正、
 * 随机不撞当前项、空队列的各种返回值。搬成纯类后逐条钉住。
 */
class MusicQueueTest {

    private fun t(bvid: String) = MusicTrack(bvid = bvid, cid = 1L, title = bvid)

    private fun queueOf(vararg ids: String, start: Int = 0): MusicQueue = MusicQueue().apply {
        setAll(ids.map { t(it) }, start)
    }

    @Test
    fun `setAll clamps start index and handles empty`() {
        val q = MusicQueue()
        q.setAll(emptyList(), 3)
        assertEquals(-1, q.index)
        assertTrue(q.isEmpty)

        q.setAll(listOf(t("a"), t("b")), 9)
        assertEquals(1, q.index)
        q.setAll(listOf(t("a"), t("b")), -5)
        assertEquals(0, q.index)
    }

    @Test
    fun `append keeps current index and moves -1 to 0`() {
        val q = MusicQueue()
        q.append(listOf(t("a"), t("b")))
        assertEquals(0, q.index)
        q.moveTo(1)
        q.append(listOf(t("c")))
        assertEquals(1, q.index)
        assertEquals(3, q.size)
        q.append(emptyList())
        assertEquals(3, q.size)
    }

    @Test
    fun `moveTo rejects out of range`() {
        val q = queueOf("a", "b")
        assertTrue(q.moveTo(1))
        assertEquals(1, q.index)
        assertFalse(q.moveTo(5))
        assertFalse(q.moveTo(-1))
        assertEquals(1, q.index)
    }

    @Test
    fun `remove current item keeps a valid index`() {
        val q = queueOf("a", "b", "c", start = 2)
        val r = q.removeAt(2)!!
        assertTrue(r.wasCurrent)
        assertFalse(r.empty)
        assertEquals(1, q.index)          // 删掉末项 → 落到新的末尾
        assertEquals("b", q.current()!!.bvid)
    }

    @Test
    fun `remove before current shifts index down`() {
        val q = queueOf("a", "b", "c", start = 2)
        val r = q.removeAt(0)!!
        assertFalse(r.wasCurrent)
        assertEquals(1, q.index)
        assertEquals("c", q.current()!!.bvid)
    }

    @Test
    fun `remove after current keeps index`() {
        val q = queueOf("a", "b", "c", start = 0)
        val r = q.removeAt(2)!!
        assertFalse(r.wasCurrent)
        assertEquals(0, q.index)
        assertEquals(2, q.size)
    }

    @Test
    fun `remove last item empties queue`() {
        val q = queueOf("a")
        val r = q.removeAt(0)!!
        assertTrue(r.empty)
        assertEquals(-1, q.index)
        assertNull(q.current())
        assertNull(q.removeAt(0))
    }

    @Test
    fun `sequence mode stops at end when auto advancing`() {
        val q = queueOf("a", "b", start = 1)
        q.setMode(PlayMode.SEQUENCE)
        assertNull(q.nextIndex(auto = true))
        assertEquals(0, q.nextIndex(auto = false))     // 手动下一首仍环形
    }

    @Test
    fun `list loop wraps around`() {
        val q = queueOf("a", "b", start = 1)
        q.setMode(PlayMode.LIST_LOOP)
        assertEquals(0, q.nextIndex(auto = true))
        assertEquals(0, q.prevIndex())     // 上一首同样环形：1 → 0
    }

    @Test
    fun `single loop stays on current`() {
        val q = queueOf("a", "b", start = 0)
        q.setMode(PlayMode.SINGLE_LOOP)
        assertEquals(0, q.nextIndex(auto = true))
        assertEquals(0, q.nextIndex(auto = false))
    }

    @Test
    fun `shuffle never returns current when several tracks`() {
        val q = queueOf("a", "b", "c", start = 1)
        q.setMode(PlayMode.SHUFFLE)
        assertEquals(2, q.randomOther(random = { 1 }))   // 撞当前 → 顺延
        assertEquals(0, q.randomOther(random = { 0 }))
    }

    @Test
    fun `empty queue next prev are null`() {
        val q = MusicQueue()
        assertNull(q.nextIndex(auto = true))
        assertNull(q.nextIndex(auto = false))
        assertNull(q.prevIndex())
        assertEquals(0, q.randomOther())
    }

    @Test
    fun `cycle mode walks the enum`() {
        val q = MusicQueue()
        q.setMode(PlayMode.SEQUENCE)
        assertEquals(PlayMode.LIST_LOOP, q.cycleMode())
        assertEquals(PlayMode.SINGLE_LOOP, q.cycleMode())
        assertEquals(PlayMode.SHUFFLE, q.cycleMode())
        assertEquals(PlayMode.SEQUENCE, q.cycleMode())
    }

    @Test
    fun `replace keeps position and updates fields`() {
        val q = queueOf("a", "b")
        assertTrue(q.replaceAt(0, t("a").copy(title = "新标题")))
        assertEquals("新标题", q.get(0)!!.title)
        assertTrue(q.replaceByBvid("b", t("b").copy(title = "B2")))
        assertEquals("B2", q.get(1)!!.title)
        assertFalse(q.replaceByBvid("zzz", t("zzz")))
    }
}
