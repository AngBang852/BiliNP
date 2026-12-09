package com.bilipnp.app.feature.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 视频补帧的**纯逻辑**单测（不依赖 Android 运行时、不碰 GL）。
 *
 * 覆盖三块：档位解析、单帧闸门、帧率估计。这三块出错的后果分别是
 * 「强度读成 0 看着像没开」「HDR 片源被混成灰」「拖进度条后永久判成低帧率」，
 * 都能在没有设备的情况下测出来。
 */
class FxMemcPolicyTest {

    // ---- 档位解析 ------------------------------------------------------------

    @Test
    fun `parseAlpha maps percent strings`() {
        assertEquals(0f, FxMemcPolicy.parseAlpha("0"), 1e-6f)
        assertEquals(0.25f, FxMemcPolicy.parseAlpha("25"), 1e-6f)
        assertEquals(0.35f, FxMemcPolicy.parseAlpha("35"), 1e-6f)
        assertEquals(0.5f, FxMemcPolicy.parseAlpha("50"), 1e-6f)
    }

    @Test
    fun `parseAlpha falls back to default on garbage`() {
        assertEquals(0.35f, FxMemcPolicy.parseAlpha(""), 1e-6f)
        assertEquals(0.35f, FxMemcPolicy.parseAlpha(null), 1e-6f)
        assertEquals(0.35f, FxMemcPolicy.parseAlpha("abc"), 1e-6f)
    }

    @Test
    fun `parseAlpha clamps above 50 percent`() {
        // 再高就不是补帧，是把画面糊成一坨 —— 配置被手改成 90 也只按 50 走。
        assertEquals(0.5f, FxMemcPolicy.parseAlpha("90"), 1e-6f)
        assertEquals(0f, FxMemcPolicy.parseAlpha("-20"), 1e-6f)
    }

    @Test
    fun `parseFps clamps to sane range`() {
        assertEquals(0, FxMemcPolicy.parseFps("0"))
        assertEquals(20, FxMemcPolicy.parseFps("20"))
        assertEquals(120, FxMemcPolicy.parseFps("999"))
        assertEquals(0, FxMemcPolicy.parseFps("x"))
    }

    @Test
    fun `parseMode accepts flow and blend only`() {
        assertEquals(FxMemcPolicy.MODE_FLOW, FxMemcPolicy.parseMode("flow"))
        assertEquals(FxMemcPolicy.MODE_BLEND, FxMemcPolicy.parseMode("blend"))
        // 脏值/空值一律回落到光流：宁可画质优先，也不在用户不知情时降档
        assertEquals(FxMemcPolicy.MODE_FLOW, FxMemcPolicy.parseMode(""))
        assertEquals(FxMemcPolicy.MODE_FLOW, FxMemcPolicy.parseMode(null))
        assertEquals(FxMemcPolicy.MODE_FLOW, FxMemcPolicy.parseMode("nope"))
    }

    @Test
    fun `parseMode is case and whitespace tolerant`() {
        assertEquals(FxMemcPolicy.MODE_BLEND, FxMemcPolicy.parseMode("  BLEND  "))
        assertEquals(FxMemcPolicy.MODE_FLOW, FxMemcPolicy.parseMode(" Flow "))
    }

    // ---- 闸门 ----------------------------------------------------------------

    @Test
    fun `gate off when switch closed`() {
        assertEquals(
            FxMemcPolicy.Gate.OFF,
            FxMemcPolicy.gate(enabled = false, alpha = 0.35f, srcFps = 30f, minFps = 20, hdr = false),
        )
    }

    @Test
    fun `gate skips hdr before anything else`() {
        // HDR 优先于其它判断：哪怕强度是 0、帧率没测出来，结论也该是 HDR，
        // 因为这是「这条链根本不该混」的硬约束。
        assertEquals(
            FxMemcPolicy.Gate.HDR,
            FxMemcPolicy.gate(enabled = true, alpha = 0f, srcFps = 0f, minFps = 20, hdr = true),
        )
    }

    @Test
    fun `gate skips zero alpha`() {
        assertEquals(
            FxMemcPolicy.Gate.ALPHA_ZERO,
            FxMemcPolicy.gate(enabled = true, alpha = 0f, srcFps = 30f, minFps = 20, hdr = false),
        )
    }

    @Test
    fun `gate waits for fps estimate`() {
        assertEquals(
            FxMemcPolicy.Gate.NO_FPS,
            FxMemcPolicy.gate(enabled = true, alpha = 0.35f, srcFps = 0f, minFps = 20, hdr = false),
        )
    }

    @Test
    fun `gate rejects low fps source`() {
        assertEquals(
            FxMemcPolicy.Gate.LOW_FPS,
            FxMemcPolicy.gate(enabled = true, alpha = 0.35f, srcFps = 12f, minFps = 20, hdr = false),
        )
    }

    @Test
    fun `gate applies at or above floor`() {
        assertEquals(
            FxMemcPolicy.Gate.APPLY,
            FxMemcPolicy.gate(enabled = true, alpha = 0.35f, srcFps = 24f, minFps = 24, hdr = false),
        )
        // 下限 0 = 不限制，多低的帧率都放行
        assertEquals(
            FxMemcPolicy.Gate.APPLY,
            FxMemcPolicy.gate(enabled = true, alpha = 0.35f, srcFps = 5f, minFps = 0, hdr = false),
        )
    }

    @Test
    fun `gate skips high fps source`() {
        // 60fps 片源再插一次 = 120 次/秒 swap，BufferQueue 会堵 ⇒ 掉帧。
        assertEquals(
            FxMemcPolicy.Gate.HIGH_FPS,
            FxMemcPolicy.gate(enabled = true, alpha = 0.35f, srcFps = 60f, minFps = 20, hdr = false),
        )
        assertEquals(
            FxMemcPolicy.Gate.APPLY,
            FxMemcPolicy.gate(enabled = true, alpha = 0.35f, srcFps = 30f, minFps = 20, hdr = false),
        )
    }

    @Test
    fun `gate applying flag only true for apply`() {
        assertTrue(FxMemcPolicy.Gate.APPLY.applying)
        for (g in FxMemcPolicy.Gate.values()) {
            if (g != FxMemcPolicy.Gate.APPLY) assertTrue("$g 不该是 applying", !g.applying)
        }
    }

    // ---- 帧率估计 ------------------------------------------------------------

    @Test
    fun `nextFps returns instant value on first sample`() {
        // 33333us ≈ 30fps
        val fps = FxMemcPolicy.nextFps(0f, 1_000_000L, 1_033_333L)
        assertEquals(30f, fps, 0.5f)
    }

    @Test
    fun `nextFps smooths toward new sample`() {
        val smoothed = FxMemcPolicy.nextFps(30f, 1_000_000L, 1_016_666L)
        // 0.8*30 + 0.2*60 ≈ 36：一次样本只拉动一小步，不会跳变
        assertEquals(36f, smoothed, 0.5f)
    }

    @Test
    fun `nextFps ignores seek jumps`() {
        // 拖进度条 → PTS 跳 8 秒 → 瞬时 0.125fps → 必须原样返回
        assertEquals(30f, FxMemcPolicy.nextFps(30f, 1_000_000L, 9_000_000L), 1e-6f)
        // 反向（PTS 变小）也一样
        assertEquals(30f, FxMemcPolicy.nextFps(30f, 5_000_000L, 1_000_000L), 1e-6f)
    }

    @Test
    fun `nextFps ignores non-positive pts`() {
        assertEquals(30f, FxMemcPolicy.nextFps(30f, 0L, 0L), 1e-6f)
        assertEquals(30f, FxMemcPolicy.nextFps(30f, -1L, 1_000_000L), 1e-6f)
    }

    // ---- 文案 ----------------------------------------------------------------

    @Test
    fun `labelOf falls back to first label on unknown value`() {
        assertEquals(
            "关闭混合",
            FxMemcPolicy.labelOf(
                FxMemcPolicy.ALPHA_VALUES, FxMemcPolicy.ALPHA_LABELS, "没这个值",
            ),
        )
        assertEquals(
            "标准 35%",
            FxMemcPolicy.labelOf(
                FxMemcPolicy.ALPHA_VALUES, FxMemcPolicy.ALPHA_LABELS, "35",
            ),
        )
    }
}
