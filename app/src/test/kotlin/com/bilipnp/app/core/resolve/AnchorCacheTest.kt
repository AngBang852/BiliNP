package com.bilipnp.app.core.resolve

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 锚点缓存的编解码单测（不碰 Android Context）。
 *
 * 缓存是「装钩结论」的持久化，坏数据必须安静地退化成「没有缓存」——
 * 不能因为一份写坏的 JSON 让整轮装钩失败。
 */
class AnchorCacheTest {

    private fun snapshot(): AnchorCache.Snapshot = AnchorCache.Snapshot(
        hostCode = 9210300L,
        hostSig = "93ba270f5521139e",
        specVersion = 1,
        moduleCode = 11,
        entries = linkedMapOf(
            "adblock.splash.model" to AnchorCache.Entry(
                className = "tv.danmaku.bili.ui.splash.brand.model.BrandShowInfo",
                candidateIndex = 0,
                via = "cand0",
            ),
            "roam.speed.player" to AnchorCache.Entry(
                className = "com.bilibili.player.tangram.basic.PlaySpeedManagerImpl",
                candidateIndex = 0,
                via = "cache",
            ),
        ),
    )

    @Test
    fun `round trip keeps every field`() {
        val s = snapshot()
        val back = AnchorCache.decode(AnchorCache.encode(s))
        assertNotNull(back)
        assertEquals(s.hostCode, back!!.hostCode)
        assertEquals(s.hostSig, back.hostSig)
        assertEquals(s.specVersion, back.specVersion)
        assertEquals(s.moduleCode, back.moduleCode)
        assertEquals(s.entries.size, back.entries.size)
        assertEquals(s.entries.getValue("adblock.splash.model"), back.entries.getValue("adblock.splash.model"))
    }

    @Test
    fun `entries are sorted for stable output`() {
        val text = AnchorCache.encode(snapshot())
        val first = text.indexOf("adblock.splash.model")
        val second = text.indexOf("roam.speed.player")
        assertTrue("stable ordering expected", first in 0 until second)
    }

    @Test
    fun `bad json decodes to null`() {
        assertNull(AnchorCache.decode("{not json"))
        assertNull(AnchorCache.decode(""))
    }

    @Test
    fun `unknown schema decodes to null`() {
        assertNull(AnchorCache.decode("""{"schema":999,"entries":[]}"""))
    }

    @Test
    fun `entries with blank id or class are dropped`() {
        val text = """{"schema":1,"hostCode":1,"hostSig":"s","specVersion":1,"moduleCode":1,
            "entries":[{"id":"","cls":"x"},{"id":"a","cls":""},{"id":"ok","cls":"C","idx":0,"via":"cand0"}]}"""
        val s = AnchorCache.decode(text)
        assertNotNull(s)
        assertEquals(1, s!!.entries.size)
        assertTrue(s.entries.containsKey("ok"))
    }

    @Test
    fun `empty entries round trip`() {
        val s = AnchorCache.Snapshot(1L, "s", 1, 1, emptyMap())
        val back = AnchorCache.decode(AnchorCache.encode(s))
        assertNotNull(back)
        assertEquals(0, back!!.entries.size)
    }
}
