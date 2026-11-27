package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 私有 ID / 公开 ID 的纯逻辑单测（批次8 第五段）。
 *
 * 公开 ID 的那条金标准向量是**用另一套实现（.NET `SHA256`）独立算出来的**，
 * 不是本实现自证：`ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789` 迭代 5000 次 →
 * `4006b0d3…908eeeba`。它同时钉死了「每轮迭代的是上一轮的十六进制串」这个口径 ——
 * 如果哪天有人把迭代口径改成原始摘要字节，这条会立刻炸。
 */
class SponsorIdentityTest {

    private val seed = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private val goldenRound1 = "2d18c15e22115104be36dd6a16fc170a3385e6e879e76fb91bf9fdb4d3f38243"
    private val goldenRound5000 = "4006b0d3d8e6fd1aba5ada96cbbd035c225e4c982b8ca9e56fcbe315908eeeba"

    // ---- generate -----------------------------------------------------------

    @Test
    fun `generates 36 chars by default`() {
        val id = SponsorIdentity.generate()
        assertEquals(36, id.length)
        assertTrue(SponsorIdentity.isValid(id))
    }

    @Test
    fun `generates requested length`() {
        assertEquals(8, SponsorIdentity.generate(8).length)
        assertEquals(0, SponsorIdentity.generate(0).length)
    }

    @Test
    fun `generated id only uses declared charset`() {
        repeat(50) {
            val id = SponsorIdentity.generate()
            assertTrue("bad char in $id", id.all { c -> SponsorIdentity.CHARACTERS.indexOf(c) >= 0 })
        }
    }

    @Test
    fun `generated ids differ`() {
        val a = SponsorIdentity.generate()
        val b = SponsorIdentity.generate()
        assertNotEquals(a, b)
    }

    // ---- isValid ------------------------------------------------------------

    @Test
    fun `validity is length at least 32`() {
        assertTrue(SponsorIdentity.isValid("A".repeat(32)))
        assertTrue(SponsorIdentity.isValid("A".repeat(36)))
        assertTrue(SponsorIdentity.isValid("  " + "A".repeat(32) + "  "))
        assertFalse(SponsorIdentity.isValid("A".repeat(31)))
        assertFalse(SponsorIdentity.isValid(""))
        assertFalse(SponsorIdentity.isValid("   "))
        assertFalse(SponsorIdentity.isValid(null))
    }

    // ---- mask / describe ----------------------------------------------------

    @Test
    fun `mask keeps four chars on both sides`() {
        assertEquals("ABCD…WXYZ", SponsorIdentity.mask("ABCD0123456789WXYZ"))
    }

    @Test
    fun `mask hides short values entirely`() {
        assertEquals("…", SponsorIdentity.mask("ABC"))
        assertEquals("…", SponsorIdentity.mask("A".repeat(8)))
    }

    @Test
    fun `mask of empty is empty`() {
        assertEquals("", SponsorIdentity.mask(""))
        assertEquals("", SponsorIdentity.mask("   "))
        assertEquals("", SponsorIdentity.mask(null))
    }

    @Test
    fun `describe appends length`() {
        assertEquals("ABCD…WXYZ（18 位）", SponsorIdentity.describe("ABCD0123456789WXYZ"))
        assertEquals("", SponsorIdentity.describe(""))
        assertEquals("", SponsorIdentity.describe(null))
    }

    // ---- publicId -----------------------------------------------------------

    @Test
    fun `public id matches independent golden vector`() {
        assertEquals(goldenRound5000, SponsorIdentity.publicId(seed))
        assertEquals(64, SponsorIdentity.publicId(seed).length)
    }

    @Test
    fun `public id really iterates 5000 rounds`() {
        // 只迭代一轮会得到 goldenRound1；断言不相等即证明迭代确实发生了。
        assertNotEquals(goldenRound1, SponsorIdentity.publicId(seed))
    }

    @Test
    fun `public id is lowercase hex`() {
        val v = SponsorIdentity.publicId(seed)
        assertTrue(v.all { it in "0123456789abcdef" })
    }

    @Test
    fun `public id is deterministic and trims input`() {
        assertEquals(SponsorIdentity.publicId(seed), SponsorIdentity.publicId("  $seed  "))
    }

    @Test
    fun `public id of empty is empty`() {
        assertEquals("", SponsorIdentity.publicId(""))
        assertEquals("", SponsorIdentity.publicId("   "))
        assertEquals("", SponsorIdentity.publicId(null))
    }

    @Test
    fun `public id short is first 16 hex chars`() {
        assertEquals(16, SponsorIdentity.publicIdShort(seed).length)
        assertEquals(goldenRound5000.take(16), SponsorIdentity.publicIdShort(seed))
        assertEquals("", SponsorIdentity.publicIdShort(null))
    }

    // ---- hex ----------------------------------------------------------------

    @Test
    fun `hex pads single digit bytes`() {
        assertEquals("000f10ff", SponsorIdentity.hex(byteArrayOf(0x00, 0x0F, 0x10, 0xFF.toByte())))
        assertEquals("", SponsorIdentity.hex(ByteArray(0)))
    }
}
