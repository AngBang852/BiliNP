package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SegmentParser] 的 JVM 单测。
 *
 * 重点覆盖**远端数据收敛**：响应来自第三方、内容社区可提交，
 * 任何"看起来正常"的解析都可能被构造数据打穿（安全评审 B8）。
 */
class SegmentParserTest {

    private val bvid = "BV1Q541167Qg"
    private val cid = 455017605L
    private val durationMs = 600_000L   // 10 分钟

    /** 构造一条响应；`seg` 是 segments 数组的原始 JSON。 */
    private fun body(videoID: String = bvid, seg: String): String =
        """[{"videoID":"$videoID","segments":[$seg]}]"""

    private fun seg(
        start: String = "12.5",
        end: String = "34.0",
        category: String = "sponsor",
        actionType: String = "skip",
        segCid: String = cid.toString(),
        videoDuration: String = "600",
        uuid: String = "u-1",
    ) = """{"segment":[$start,$end],"cid":$segCid,"UUID":"$uuid","category":"$category",
        "actionType":"$actionType","locked":false,"votes":1,"videoDuration":$videoDuration}"""

    @Test
    fun `parses a normal skip segment and converts seconds to millis`() {
        val r = SegmentParser.parse(body(seg = seg()), bvid, cid, durationMs)
        assertEquals(1, r.size)
        assertEquals(12_500L, r[0].startMs)
        assertEquals(34_000L, r[0].endMs)
        assertEquals(21_500L, r[0].durationMs)
        assertEquals("sponsor", r[0].category)
        assertEquals("u-1", r[0].uuid)
        assertTrue(!r[0].locked)
    }

    @Test
    fun `hash prefix hits several videos so other bvids are filtered out`() {
        val json = """[
            {"videoID":"BV1aaaaaaaaa","segments":[${seg(uuid = "wrong")}]},
            {"videoID":"$bvid","segments":[${seg(uuid = "right")}]}
        ]"""
        val r = SegmentParser.parse(json, bvid, cid, durationMs)
        assertEquals(1, r.size)
        assertEquals("right", r[0].uuid)
    }

    @Test
    fun `non skip action types are kept and classified`() {
        // ★ 2026-10-31 行为变更：原来这里断言「非 skip 一律丢弃」，
        //   那是错的 —— 丢弃 mute/full/poi 等于「有标注却什么都不做」。
        //   现在按 ActionType 分流：保留 + 打上类型，由 SkipController 决定怎么用。
        assertEquals(ActionType.MUTE, parseOne(actionType = "mute")?.action)
        assertEquals(ActionType.FULL, parseOne(actionType = "full")?.action)
        assertEquals(ActionType.POI, parseOne(actionType = "poi")?.action)
        // 空/未知 actionType 回落 SKIP（服务端将来加新类型时不至于整条丢）
        assertEquals(ActionType.SKIP, parseOne(actionType = "")?.action)
        assertEquals(ActionType.SKIP, parseOne(actionType = "unknown_future")?.action)
    }

    @Test
    fun `poi allows zero length but skip does not`() {
        // poi 的 segment 可以是 [t, t]（跳到那个点），skip 必须 end > start
        val poi = SegmentParser.parse(
            body(seg = seg(actionType = "poi", start = "10.0", end = "10.0")), bvid, cid, durationMs,
        )
        assertEquals(1, poi.size)
        assertEquals(ActionType.POI, poi[0].action)
        assertFalse(poi[0].isRange)

        val skip = SegmentParser.parse(
            body(seg = seg(actionType = "skip", start = "10.0", end = "10.0")), bvid, cid, durationMs,
        )
        assertTrue(skip.isEmpty())
    }

    private fun parseOne(actionType: String): SkipSegment? =
        SegmentParser.parse(body(seg = seg(actionType = actionType)), bvid, cid, durationMs).firstOrNull()

    @Test
    fun `other cid is dropped but unknown cid is accepted`() {
        val other = SegmentParser.parse(body(seg = seg(segCid = "999")), bvid, cid, durationMs)
        assertTrue(other.isEmpty())

        // cid <= 0 表示调用方不知道当前分 P，此时不做过滤（不应误杀）
        val unknown = SegmentParser.parse(body(seg = seg(segCid = "999")), bvid, 0L, durationMs)
        assertEquals(1, unknown.size)

        // 片段自身 cid 为 0 同样视为未知，不参与过滤
        val segUnknown = SegmentParser.parse(body(seg = seg(segCid = "0")), bvid, cid, durationMs)
        assertEquals(1, segUnknown.size)
    }

    @Test
    fun `end is clamped to the real duration`() {
        val r = SegmentParser.parse(
            body(seg = seg(start = "590.0", end = "900.0")),
            bvid, cid, durationMs,
        )
        assertEquals(1, r.size)
        assertEquals(590_000L, r[0].startMs)
        assertEquals(durationMs, r[0].endMs)   // 900s 被夹到 600s
    }

    @Test
    fun `segment starting past the end of the video is dropped`() {
        val r = SegmentParser.parse(body(seg = seg(start = "700.0", end = "800.0")), bvid, cid, durationMs)
        assertTrue(r.isEmpty())
    }

    @Test
    fun `stale segment whose submitted duration differs by more than the tolerance is dropped`() {
        // ★ 2026-11-01 容差从「固定 ±2s」改成 `max(2s, 总长的 0.5%)`。
        //   本用例 durationMs = 600s ⇒ 容差 = max(2000, 3000) = 3000ms。
        //   599s / 601.9s（差 1s / 1.9s）算新鲜；
        //   596s（差 4s）与 650s 判定过期。
        for (ok in listOf("599", "601.9")) {
            assertEquals(1, SegmentParser.parse(body(seg = seg(videoDuration = ok)), bvid, cid, durationMs).size)
        }
        for (stale in listOf("596", "650")) {
            assertTrue(SegmentParser.parse(body(seg = seg(videoDuration = stale)), bvid, cid, durationMs).isEmpty())
        }
    }

    @Test
    fun `long videos get a wider tolerance than two seconds`() {
        // 真实案例 BV1rCxe6wEN9：总长 1745.45s，手机端报的 timelength 与提交值差几秒。
        // 旧口径（固定 ±2s）会把它误杀；新口径给到 max(2s, 1745s*0.5%) ≈ 8.7s。
        val dur = 1745_450L
        for (ok in listOf("1745.45", "1742", "1749")) {
            assertEquals(
                "videoDuration=$ok should be fresh for a ${dur}ms video",
                1,
                SegmentParser.parse(body(seg = seg(videoDuration = ok)), bvid, cid, dur).size,
            )
        }
        // 差 30 秒仍然要判过期（真被重新剪辑过）
        assertTrue(SegmentParser.parse(body(seg = seg(videoDuration = "1715")), bvid, cid, dur).isEmpty())
    }

    @Test
    fun `duration is not consulted when the caller does not know it`() {
        // durationMs <= 0：既不做夹取也不做过期判定
        val r = SegmentParser.parse(body(seg = seg(end = "900.0", videoDuration = "597")), bvid, cid, 0L)
        assertEquals(1, r.size)
        assertEquals(900_000L, r[0].endMs)
    }

    @Test
    fun `degenerate ranges are dropped`() {
        assertTrue(SegmentParser.parse(body(seg = seg(start = "30.0", end = "30.0")), bvid, cid, durationMs).isEmpty())
        assertTrue(SegmentParser.parse(body(seg = seg(start = "30.0", end = "10.0")), bvid, cid, durationMs).isEmpty())
        assertTrue(SegmentParser.parse(body(seg = seg(start = "-1.0", end = "10.0")), bvid, cid, durationMs).isEmpty())
    }

    @Test
    fun `absurd values cannot saturate into Int MAX`() {
        // 未收敛时 (9e15 * 1000).toInt() 会饱和成 Int.MAX_VALUE，
        // 表现是"一进视频就跳到结尾"。这里必须整条丢弃。
        val huge = SegmentParser.parse(body(seg = seg(start = "0.0", end = "9000000000000000")), bvid, cid, durationMs)
        assertTrue(huge.isEmpty())

        // 超过 1 小时的片段同样视为脏数据
        val over = SegmentParser.parse(body(seg = seg(start = "0.0", end = "4000.0")), bvid, cid, 7_200_000L)
        assertTrue(over.isEmpty())
    }

    @Test
    fun `segment count is capped`() {
        val many = (0 until 200).joinToString(",") { seg(start = "${it * 2}.0", end = "${it * 2 + 1}.0") }
        val r = SegmentParser.parse(body(seg = many), bvid, cid, 0L)
        assertEquals(SegmentParser.MAX_SEGMENTS, r.size)
    }

    @Test
    fun `missing or empty category is dropped`() {
        val noCat = """{"segment":[10.0,20.0],"cid":$cid,"UUID":"u","actionType":"skip","videoDuration":600}"""
        assertTrue(SegmentParser.parse(body(seg = noCat), bvid, cid, durationMs).isEmpty())
        assertTrue(SegmentParser.parse(body(seg = seg(category = "")), bvid, cid, durationMs).isEmpty())
    }

    @Test
    fun `malformed or hostile bodies yield an empty list and never throw`() {
        val bad = listOf(
            null,
            "",
            "   ",
            "not json at all",
            "<html><body>502 Bad Gateway</body></html>",
            "{}",
            """{"code":404}""",
            "[",
            "[1,2,3]",
            """[{"videoID":"$bvid"}]""",
            """[{"videoID":"$bvid","segments":"nope"}]""",
            """[{"videoID":"$bvid","segments":[null]}]""",
            """[{"videoID":"$bvid","segments":[{"segment":[1.0]}]}]""",
            """[{"videoID":"$bvid","segments":[{"segment":"x","cid":$cid,"category":"c","actionType":"skip"}]}]""",
        )
        for (b in bad) {
            val r = SegmentParser.parse(b, bvid, cid, durationMs)
            assertTrue("body=$b should be empty, got $r", r.isEmpty())
        }
    }

    @Test
    fun `nan in range is dropped`() {
        // JSON 里出现 NaN 属于非法 JSON，整体应被判为不可解析而不是产出脏片段
        val json = """[{"videoID":"$bvid","segments":[{"segment":[NaN,20.0],"cid":$cid,"category":"c","actionType":"skip"}]}]"""
        assertTrue(SegmentParser.parse(json, bvid, cid, durationMs).isEmpty())
    }

    @Test
    fun `multiple valid segments keep their order`() {
        val json = body(seg = "${seg(start = "10.0", end = "20.0", uuid = "a")},${seg(start = "100.0", end = "120.0", uuid = "b")}")
        val r = SegmentParser.parse(json, bvid, cid, durationMs)
        assertEquals(2, r.size)
        assertEquals("a", r[0].uuid)
        assertEquals("b", r[1].uuid)
        assertEquals(10_000L, r[0].startMs)
        assertEquals(100_000L, r[1].startMs)
    }
}
