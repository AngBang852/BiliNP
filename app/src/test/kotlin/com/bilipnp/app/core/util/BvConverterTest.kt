package com.bilipnp.app.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BvConverter 的 JVM 单测。
 *
 * 这是纯函数，不依赖 Android 运行时，因此可以在无设备环境下完整验证 —— 对应验收清单里
 * 「不需要真机即可判定的项必须自动化」的要求。
 */
class BvConverterTest {

    /** 公开已知的 aid / bvid 对照，用来钉住算法常量（而不是只做自洽往返）。 */
    private val known = listOf(
        2L to "BV1xx411c7mD",
        170001L to "BV17x411w7KC",
        455017605L to "BV1Q541167Qg",
        882584971L to "BV1mK4y1C7Bz",
    )

    @Test
    fun `toBvid matches known pairs`() {
        for ((aid, bvid) in known) {
            assertEquals("aid=$aid", bvid, BvConverter.toBvid(aid))
        }
    }

    @Test
    fun `toAid matches known pairs`() {
        for ((aid, bvid) in known) {
            assertEquals("bvid=$bvid", aid, BvConverter.toAid(bvid))
        }
    }

    @Test
    fun `round trip is stable over a range`() {
        var aid = 1L
        while (aid <= 200000L) {
            val bvid = BvConverter.toBvid(aid)
            assertEquals("aid=$aid bvid=$bvid", aid, BvConverter.toAid(bvid))
            aid += 997L
        }
        for (aid in longArrayOf(1L, 999_999_999L, 1_000_000_000L, 5_000_000_000L)) {
            val bvid = BvConverter.toBvid(aid)
            assertEquals("aid=$aid bvid=$bvid", aid, BvConverter.toAid(bvid))
        }
    }

    @Test
    fun `invalid input returns null`() {
        assertNull(BvConverter.toBvid(0L))
        assertNull(BvConverter.toBvid(-1L))
        assertNull(BvConverter.toAid(null))
        assertNull(BvConverter.toAid(""))
        assertNull(BvConverter.toAid("BV1xx411c7m"))     // 11 chars
        assertNull(BvConverter.toAid("BV1xx411c7mDD"))   // 13 chars
        assertNull(BvConverter.toAid("AV1xx411c7mD"))    // wrong prefix
        assertNull(BvConverter.toAid("BV1xx411c7m0"))    // '0' not in table
    }

    @Test
    fun `looksLikeBvid accepts real bvids and rejects junk`() {
        for ((_, bvid) in known) assertTrue(bvid, BvConverter.looksLikeBvid(bvid))
        assertTrue(!BvConverter.looksLikeBvid(null))
        assertTrue(!BvConverter.looksLikeBvid("BV1xx411c7m0"))
        assertTrue(!BvConverter.looksLikeBvid("hello world!"))
    }
}
