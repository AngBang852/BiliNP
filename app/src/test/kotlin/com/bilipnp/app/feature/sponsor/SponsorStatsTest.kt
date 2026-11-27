package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 本地统计「按分类分列」的纯逻辑单测（批次8 第五段）。
 *
 * 这一层刻意做成纯函数（编码/解码/累加/展示），因为键里的内容可能被推送通道写脏 ——
 * 任何脏数据都只能被**丢弃**，不能把宿主进程带崩。
 */
class SponsorStatsTest {

    // ---- decode -------------------------------------------------------------

    @Test
    fun `decode of empty or blank is empty`() {
        assertTrue(SponsorStats.decode("").isEmpty())
        assertTrue(SponsorStats.decode("   ").isEmpty())
        assertTrue(SponsorStats.decode(null).isEmpty())
    }

    @Test
    fun `decode drops garbage entries`() {
        val raw = listOf(
            "sponsor=3:45000",   // ok
            "noeq",              // 缺 =
            "=3:45000",          // 空 key
            "intro=x:1",         // count 非数字
            "intro=1:y",         // saved 非数字
            "intro=-1:5",        // 负数
            "intro=1:-5",        // 负数
            "nocolon=7",         // 缺 :
            ";sponsor=1:1000;",  // 前后空段
        ).joinToString(";")
        val map = SponsorStats.decode(raw)
        assertEquals(setOf("sponsor"), map.keys)
        assertEquals(4L, map.getValue("sponsor").count)
        assertEquals(46_000L, map.getValue("sponsor").savedMs)
    }

    @Test
    fun `decode sanitizes keys`() {
        val map = SponsorStats.decode("spon sor!=1:1000")
        assertEquals(setOf("sponsor"), map.keys)
    }

    @Test
    fun `decode drops entries with empty sanitized key`() {
        assertTrue(SponsorStats.decode("!!!=1:1000").isEmpty())
        assertTrue(SponsorStats.decode("   =1:1000").isEmpty())
    }

    @Test
    fun `decode caps entry count`() {
        val raw = (0 until SponsorStats.MAX_ENTRIES + 5).joinToString(SponsorStats.ENTRY_SEP) { "k$it=1:1000" }
        assertEquals(SponsorStats.MAX_ENTRIES, SponsorStats.decode(raw).size)
    }

    // ---- encode -------------------------------------------------------------

    @Test
    fun `encode decode round trip`() {
        val map = mapOf(
            "sponsor" to SponsorStats.Entry(3L, 45_000L),
            "intro" to SponsorStats.Entry(1L, 12_000L),
        )
        val raw = SponsorStats.encode(map)
        assertEquals("sponsor=3:45000;intro=1:12000", raw)
        assertEquals(map, SponsorStats.decode(raw))
    }

    @Test
    fun `encode skips empty keys`() {
        assertEquals("", SponsorStats.encode(mapOf("" to SponsorStats.Entry(1L, 1L))))
    }

    // ---- add ----------------------------------------------------------------

    @Test
    fun `add accumulates same category`() {
        val a = SponsorStats.add("", "sponsor", 5_000L)
        val b = SponsorStats.add(a, "sponsor", 7_000L)
        assertEquals(SponsorStats.Entry(2L, 12_000L), SponsorStats.decode(b).getValue("sponsor"))
    }

    @Test
    fun `add keeps other categories`() {
        val raw = SponsorStats.add(SponsorStats.add("", "sponsor", 5_000L), "intro", 1_000L)
        val map = SponsorStats.decode(raw)
        assertEquals(2, map.size)
        assertEquals(1L, map.getValue("intro").count)
    }

    @Test
    fun `add ignores non positive duration`() {
        assertEquals("", SponsorStats.add("", "sponsor", 0L))
        assertEquals("x=1:1", SponsorStats.add("x=1:1", "sponsor", -5L))
    }

    @Test
    fun `add ignores empty category`() {
        assertEquals("", SponsorStats.add("", "  ", 1_000L))
        assertEquals("", SponsorStats.add("", "!!!", 1_000L))
    }

    @Test
    fun `add saturates at long max`() {
        val raw = "sponsor=${Long.MAX_VALUE}:${Long.MAX_VALUE}"
        val out = SponsorStats.decode(SponsorStats.add(raw, "sponsor", 1_000L)).getValue("sponsor")
        assertEquals(Long.MAX_VALUE, out.count)
        assertEquals(Long.MAX_VALUE, out.savedMs)
    }

    // ---- total --------------------------------------------------------------

    @Test
    fun `total sums categories`() {
        val raw = SponsorStats.encode(
            mapOf(
                "sponsor" to SponsorStats.Entry(3L, 45_000L),
                "intro" to SponsorStats.Entry(1L, 12_000L),
            ),
        )
        assertEquals(SponsorStats.Entry(4L, 57_000L), SponsorStats.total(raw))
        assertEquals(SponsorStats.Entry(0L, 0L), SponsorStats.total(""))
    }

    // ---- format -------------------------------------------------------------

    @Test
    fun `format uses short labels for known categories`() {
        val raw = SponsorStats.encode(mapOf("sponsor" to SponsorStats.Entry(3L, 45_000L)))
        assertEquals("赞助：3 次 / 45 秒", SponsorStats.format(raw))
    }

    @Test
    fun `format keeps unknown keys verbatim`() {
        val raw = SponsorStats.encode(mapOf("weird" to SponsorStats.Entry(1L, 2_000L)))
        assertEquals("weird：1 次 / 2 秒", SponsorStats.format(raw))
    }

    @Test
    fun `format sorts by saved time desc`() {
        val raw = SponsorStats.encode(
            mapOf(
                "intro" to SponsorStats.Entry(9L, 1_000L),
                "sponsor" to SponsorStats.Entry(1L, 60_000L),
            ),
        )
        val lines = SponsorStats.format(raw).split("\n")
        assertEquals(2, lines.size)
        assertTrue(lines[0].startsWith("赞助"))
        assertTrue(lines[1].startsWith("开场动画"))
    }

    @Test
    fun `format of empty is empty`() {
        assertEquals("", SponsorStats.format(""))
        assertEquals("", SponsorStats.format(null))
    }

    @Test
    fun `format floors seconds`() {
        val raw = SponsorStats.encode(mapOf("sponsor" to SponsorStats.Entry(1L, 999L)))
        assertEquals("赞助：1 次 / 0 秒", SponsorStats.format(raw))
    }

    // ---- sanitizeKey / seconds ----------------------------------------------

    @Test
    fun `sanitize key strips separators and truncates`() {
        assertEquals("music_offtopic", SponsorStats.sanitizeKey("music_offtopic"))
        assertEquals("ab-cd", SponsorStats.sanitizeKey("ab-cd"))
        assertEquals("abcdef", SponsorStats.sanitizeKey("a;b=c:d e!!f"))
        assertEquals(SponsorStats.MAX_KEY_LEN, SponsorStats.sanitizeKey("z".repeat(50)).length)
        assertEquals("", SponsorStats.sanitizeKey(null))
    }

    @Test
    fun `seconds never negative`() {
        assertEquals(0L, SponsorStats.seconds(-1L))
        assertEquals(0L, SponsorStats.seconds(999L))
        assertEquals(1L, SponsorStats.seconds(1_000L))
    }

    @Test
    fun `add sanitizes dirty category before encoding`() {
        // 回归钉子：脏分类名必须在**写入前**规整，否则会破坏 `;`/`:`/`=` 编码。
        assertEquals(setOf("sponsor"), SponsorStats.decode(SponsorStats.add("", "spon sor!", 1_000L)).keys)
        // 注入式键名不能凭空多出一条分类来。
        assertEquals(1, SponsorStats.decode(SponsorStats.add("", "sponsor;x=1:2", 1_000L)).size)
        assertEquals(1, SponsorStats.decode(SponsorStats.add("", "a:b", 1_000L)).size)
    }

    // ---- 淘汰顺序与长度预算（对抗审查 F3 的回归钉子）----------------------------

    @Test
    fun `encode keeps known categories when unknown keys flood the slots`() {
        // 早期实现按**插入序** take：未知分类写满 16 槽后真实分类被永久饿死且无日志。
        val entries = LinkedHashMap<String, SponsorStats.Entry>()
        entries["sponsor"] = SponsorStats.Entry(3L, 45_000L)
        repeat(SponsorStats.MAX_ENTRIES + 4) { entries["junk$it"] = SponsorStats.Entry(1L, 1_000L) }

        val decoded = SponsorStats.decode(SponsorStats.encode(entries))

        assertTrue("known category got evicted", decoded.containsKey("sponsor"))
        assertEquals(3L, decoded["sponsor"]?.count)
        assertEquals(SponsorStats.MAX_ENTRIES, decoded.size)
    }

    @Test
    fun `encode prefers the longer saved time inside the same tier`() {
        val entries = LinkedHashMap<String, SponsorStats.Entry>()
        entries["sponsor"] = SponsorStats.Entry(1L, 1_000L)
        entries["intro"] = SponsorStats.Entry(1L, 90_000L)
        repeat(SponsorStats.MAX_ENTRIES) { entries["junk$it"] = SponsorStats.Entry(1L, 500L) }

        val decoded = SponsorStats.decode(SponsorStats.encode(entries))

        assertTrue(decoded.containsKey("intro"))
        assertTrue(decoded.containsKey("sponsor"))
    }

    @Test
    fun `encode never builds a string above the write budget`() {
        // 超长会让 Prefs 整体拒写（F2 的分叉来源）——所以编码必须自己先削到预算内。
        val entries = LinkedHashMap<String, SponsorStats.Entry>()
        repeat(SponsorStats.MAX_ENTRIES) { i ->
            entries[("k$i").padEnd(SponsorStats.MAX_KEY_LEN, 'x')] =
                SponsorStats.Entry(Long.MAX_VALUE, Long.MAX_VALUE)
        }

        val encoded = SponsorStats.encode(entries)

        assertTrue(encoded.isNotEmpty())
        assertTrue("encoded ${encoded.length} chars > budget", encoded.length <= SponsorStats.MAX_ENCODED_LEN)
        // 削掉的是最低优先级条目，剩下的依然可解码。
        assertTrue(SponsorStats.decode(encoded).size in 1 until SponsorStats.MAX_ENTRIES)
    }

    @Test
    fun `encode is order independent for the same content`() {
        val a = mapOf("intro" to SponsorStats.Entry(1L, 2_000L), "sponsor" to SponsorStats.Entry(1L, 1_000L))
        val b = mapOf("sponsor" to SponsorStats.Entry(1L, 1_000L), "intro" to SponsorStats.Entry(1L, 2_000L))
        assertEquals(SponsorStats.encode(a), SponsorStats.encode(b))
    }
}
