package com.bilipnp.app.feature.video

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 帧差闸门（2026-12-21）：静态帧 / 场景切换时跳过插帧。
 * 输入是帧差 shader 的输出：scaledMean = luma 均值 × 4（R/255），maxDiff = 最大单点差（B/255）。
 */
class FxMemcFrameDiffTest {

    @Test
    fun `near identical frames are static`() {
        assertEquals(FxMemcPolicy.FrameDiff.STATIC, FxMemcPolicy.classifyFrameDiff(0.01f, 0.03f))
        assertEquals(FxMemcPolicy.FrameDiff.STATIC, FxMemcPolicy.classifyFrameDiff(0.0f, 0.0f))
    }

    @Test
    fun `static needs low max diff too`() {
        // 均值很低但有一个局部亮点变化（光标/弹幕）→ 不当静态帧，照常插帧
        assertEquals(FxMemcPolicy.FrameDiff.NORMAL, FxMemcPolicy.classifyFrameDiff(0.01f, 0.07f))
    }

    @Test
    fun `ordinary motion is normal`() {
        assertEquals(FxMemcPolicy.FrameDiff.NORMAL, FxMemcPolicy.classifyFrameDiff(0.2f, 0.3f))
        assertEquals(FxMemcPolicy.FrameDiff.NORMAL, FxMemcPolicy.classifyFrameDiff(0.3f, 0.6f))
    }

    @Test
    fun `hard cut is cut`() {
        assertEquals(FxMemcPolicy.FrameDiff.CUT, FxMemcPolicy.classifyFrameDiff(0.7f, 0.9f))
        assertEquals(FxMemcPolicy.FrameDiff.CUT, FxMemcPolicy.classifyFrameDiff(FxMemcPolicy.DIFF_CUT_MEAN, 0.5f))
    }

    @Test
    fun `boundaries and negative are safe`() {
        // 静态阈值边界：>= 0.02 不算静态
        assertEquals(FxMemcPolicy.FrameDiff.NORMAL, FxMemcPolicy.classifyFrameDiff(FxMemcPolicy.DIFF_STATIC_MEAN, 0.01f))
        // 未测到（负值）按 NORMAL，不拦插帧
        assertEquals(FxMemcPolicy.FrameDiff.NORMAL, FxMemcPolicy.classifyFrameDiff(-1f, 0f))
    }

    // ---- 静态帧休眠状态机（2026-12-21）--------------------------------------

    @Test
    fun `sleep starts only after a full static streak`() {
        val g = FxMemcPolicy.StaticSleepGate()
        repeat(FxMemcPolicy.STATIC_SLEEP_STREAK - 1) {
            g.onMeasured(FxMemcPolicy.FrameDiff.STATIC)
            assertEquals(false, g.shouldSleep())
        }
        g.onMeasured(FxMemcPolicy.FrameDiff.STATIC)
        // 进入休眠：前 PROBE_EVERY-1 帧都直接睡，下一帧才探测
        repeat(FxMemcPolicy.STATIC_PROBE_EVERY - 1) { assertEquals(true, g.shouldSleep()) }
        assertEquals(false, g.shouldSleep())
    }

    @Test
    fun `motion or cut wakes the gate immediately`() {
        val g = FxMemcPolicy.StaticSleepGate()
        repeat(FxMemcPolicy.STATIC_SLEEP_STREAK) { g.onMeasured(FxMemcPolicy.FrameDiff.STATIC) }
        assertEquals(true, g.shouldSleep())
        g.onMeasured(FxMemcPolicy.FrameDiff.NORMAL)
        assertEquals(false, g.shouldSleep())
        assertEquals(0, g.streak)
        repeat(FxMemcPolicy.STATIC_SLEEP_STREAK) { g.onMeasured(FxMemcPolicy.FrameDiff.STATIC) }
        g.onMeasured(FxMemcPolicy.FrameDiff.CUT)
        assertEquals(false, g.shouldSleep())
    }

    @Test
    fun `reset clears both streak and countdown`() {
        val g = FxMemcPolicy.StaticSleepGate()
        repeat(FxMemcPolicy.STATIC_SLEEP_STREAK) { g.onMeasured(FxMemcPolicy.FrameDiff.STATIC) }
        g.reset()
        assertEquals(false, g.shouldSleep())
        assertEquals(0, g.countdown)
    }
}
