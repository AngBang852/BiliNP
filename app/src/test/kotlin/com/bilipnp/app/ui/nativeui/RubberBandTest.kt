package com.bilipnp.app.ui.nativeui

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 纯逻辑：橡皮筋阻尼、反函数、弹簧曲线、ScrollView 增量分配（不依赖 Android 运行时）。 */
class RubberBandTest {
    private val maxPull = 1120f // 320dp @ 3.5x

    @Test fun displacementFollowsFingerAtStartAndStaysBounded() {
        assertEquals(0f, RubberBand.displacement(0f, maxPull), 0f)
        assertEquals(RubberBand.INITIAL_SLOPE, RubberBand.displacement(1f, maxPull), 0.01f)
        var previous = 0f
        for (raw in 10..6000 step 10) {
            val d = RubberBand.displacement(raw.toFloat(), maxPull)
            assertTrue("monotonic at $raw", d > previous)
            assertTrue("bounded at $raw: $d", d < maxPull)
            assertTrue("sign follows drag", d > 0f)
            assertEquals(-d, RubberBand.displacement(-raw.toFloat(), maxPull), 0f)
            previous = d
        }
        // 拖出整整一屏（约 800dp = 2800px）时内容能多走 220dp（≈770px）以上，才叫“多一点距离”。
        val fullScreen = RubberBand.displacement(2800f, maxPull)
        assertTrue("full-screen drag displacement=$fullScreen px", fullScreen > 770f)
        // 越界 800px 时约 467px（≈133dp），第三轮比第一轮 236px 接近翻倍。
        val strongPull = RubberBand.displacement(800f, maxPull)
        assertTrue("800px drag displacement=$strongPull px", strongPull > 450f)
    }

    @Test fun rawForInvertsDisplacement() {
        for (raw in listOf(1f, 12f, 60f, 150f, 400f, 1200f, 5000f)) {
            for (sign in listOf(1f, -1f)) {
                val d = RubberBand.displacement(sign * raw, maxPull)
                val back = RubberBand.rawFor(d, maxPull)
                assertEquals("raw=$raw sign=$sign", sign * raw, back, abs(raw) * 0.001f + 0.01f)
            }
        }
        assertEquals(0f, RubberBand.rawFor(0f, maxPull), 0f)
    }

    @Test fun returnIsSlowMonotonicAndNeverOvershoots() {
        assertEquals(0f, RubberBand.returnFraction(0f), 0f)
        assertEquals(1f, RubberBand.returnFraction(1f), 0f)
        var previous = 0f
        for (i in 1..1000) {
            val f = RubberBand.returnFraction(i / 1000f)
            assertTrue("monotonic at ${i / 1000f}: $previous -> $f", f >= previous - 1e-6f)
            assertTrue("must never jump past the edge (no overshoot): $f", f <= 1f)
            previous = f
        }
        // 缓慢：不早退、不中途弹回；约 1/4 处回 39%，一半回 76%，3/4 回 93%。
        assertTrue("quarter=${RubberBand.returnFraction(0.25f)}", RubberBand.returnFraction(0.25f) in 0.34f..0.44f)
        assertTrue("half=${RubberBand.returnFraction(0.5f)}", RubberBand.returnFraction(0.5f) in 0.70f..0.82f)
        assertTrue("threeQuarters=${RubberBand.returnFraction(0.75f)}", RubberBand.returnFraction(0.75f) in 0.90f..0.96f)
        // 两端速度为零：从静止出发、到边缘也平稳停住（不是突然弹出/突然刹停）。
        val firstStep = RubberBand.returnFraction(0.001f)
        assertTrue("ease-in start, first 0.1% moves only $firstStep", firstStep < 0.001f)
        val lastStep = 1f - RubberBand.returnFraction(0.999f)
        assertTrue("ease-out landing, last 0.1% moves only $lastStep", lastStep < 0.001f)
        // 1100ms 太慢 → 850ms：仍是从静止缓起缓停的临界阻尼曲线，只是整体提速一点。
        assertTrue("total duration should stay gentle but not sluggish", RubberBand.RETURN_DURATION_MS in 800L..900L)
        assertTrue("clamped outside 0..1", RubberBand.returnFraction(-1f) == 0f && RubberBand.returnFraction(2f) == 1f)
    }

    @Test fun scrollViewDeltaIsReturnedUntouchedAwayFromEdges() {
        val c = RubberBandController(maxPull) {}
        assertEquals(-30, c.consume(-30, 500, 1000))
        assertEquals(0f, c.raw, 0f)
        assertEquals(40, c.consume(40, 500, 1000))
        assertEquals(0f, c.raw, 0f)
        assertEquals(0f, c.offset, 0f)
    }

    @Test fun pullingPastTopBecomesOverscrollAndReversalScrollsOnlyTheRemainder() {
        val c = RubberBandController(maxPull) {}
        assertEquals(-10, c.consume(-30, 10, 1000)) // 先把 10px 正常滚到顶，余下 20px 越界
        assertEquals(20f, c.raw, 0f)
        assertEquals(0, c.consume(-40, 0, 1000))
        assertEquals(60f, c.raw, 0f)
        assertTrue(c.offset > 0f)
        // 往回推 30px：全部用来抵消越界，原生一点不动
        assertEquals(0, c.consume(30, 0, 1000))
        assertEquals(30f, c.raw, 0f)
        // 再往回推 80px：30px 抵消越界，剩下 50px 交给原生滚动
        assertEquals(50, c.consume(80, 0, 1000))
        assertEquals(0f, c.raw, 0f)
        assertEquals(0f, c.offset, 0f)
    }

    @Test fun pullingPastBottomBehavesSymmetrically() {
        val c = RubberBandController(maxPull) {}
        assertEquals(10, c.consume(30, 990, 1000)) // 10px 滚到底，余下 20px 越界
        assertEquals(-20f, c.raw, 0f)
        assertEquals(0, c.consume(50, 1000, 1000))
        assertEquals(-70f, c.raw, 0f)
        assertTrue(c.offset < 0f)
        assertEquals(0, c.consume(-40, 1000, 1000))
        assertEquals(-30f, c.raw, 0f)
        assertEquals(-60, c.consume(-90, 1000, 1000))
        assertEquals(0f, c.raw, 0f)
    }

    @Test fun shortContentCrossesFromBottomOverscrollToTopOverscroll() {
        val c = RubberBandController(maxPull) {}
        assertEquals(0, c.consume(40, 0, 0))   // 手指上推 → 底部越界（负）
        assertEquals(-40f, c.raw, 0f)
        assertEquals(0, c.consume(-30, 0, 0))  // 往回推 30px → 只剩 -10
        assertEquals(-10f, c.raw, 0f)
        assertEquals(0, c.consume(-25, 0, 0))  // 再推 25px：10px 抵消，余下 15px 反向越界到顶部（正）
        assertEquals(15f, c.raw, 0f)
        assertEquals(0, c.consume(15, 0, 0))   // 手指往下 15px 抵消回 0
        assertEquals(0f, c.raw, 0f)
    }

    @Test fun shortPagePullAccumulatesRawFingerDistance() {
        val c = RubberBandController(maxPull) {}
        c.pullBy(100f)
        c.pullBy(-40f)
        assertEquals(60f, c.raw, 0f)
        assertEquals(RubberBand.displacement(60f, maxPull), c.offset, 0f)
        c.pullBy(-60f)
        assertEquals(0f, c.raw, 0f)
        assertEquals(0f, c.offset, 0f)
    }

    @Test fun offsetCallbackFiresOnlyWhenDisplacementActuallyChanges() {
        var calls = 0
        var last = 0f
        val c = RubberBandController(maxPull) { calls++; last = it }
        c.consume(-30, 0, 1000)
        val afterPull = calls
        assertTrue(afterPull >= 1)
        assertEquals(c.offset, last, 0f)
        c.consume(10, 0, 1000) // 抵消中位移仍在变
        assertTrue(calls > afterPull)
        val beforeNoop = calls
        c.consume(0, 0, 1000)
        assertEquals(beforeNoop, calls) // 没有变化不回调
    }

    /** 液态底栏投影（DockPageStrip）靠这个计数发现越界位移变化；正常滚动不应打扰它。 */
    @Test fun offsetChangesBumpTheOverscrollSignalForDockProjection() {
        val before = OverscrollSignal.generation
        val c = RubberBandController(maxPull) {}
        c.consume(-40, 0, 1000) // 进入越界：位移变化 → +1
        val afterPull = OverscrollSignal.generation
        assertTrue("pull should bump signal", afterPull > before)
        c.consume(0, 0, 1000) // 没有位移变化 → 不 +1
        assertEquals(afterPull, OverscrollSignal.generation)
        c.consume(40, 0, 1000) // 抵消回 0 → 再 +1
        assertTrue(OverscrollSignal.generation > afterPull)
        val atZero = OverscrollSignal.generation
        c.consume(25, 500, 1000) // 正常滚动（raw 保持 0、位移不变）→ 不 +1
        assertEquals(atZero, OverscrollSignal.generation)
        c.pullBy(30f) // 短页面直接累积越界 → +1
        assertTrue(OverscrollSignal.generation > atZero)
        val beforeCancel = OverscrollSignal.generation
        c.cancel() // 清空 → 回到 0 → +1
        assertEquals(0f, c.offset, 0f)
        assertTrue(OverscrollSignal.generation > beforeCancel)
    }
}
