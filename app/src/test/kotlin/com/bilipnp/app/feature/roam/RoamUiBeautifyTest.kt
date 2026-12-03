package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 批次5 界面美化纯逻辑 + 宿主锚点常量守护（RoamUiBeautify）。
 *
 * 2026-12-03：原生音乐通知、净化分享、去你大爷的小程序三项已删除，
 * 对应的 BV→av / 短链解析 / query 重写测试随实现一并移除。
 */
class RoamUiBeautifyTest {

    // ---- dim 联动（漫游 Sj 同义） ----------------------------------------------

    @Test
    fun dimAmount_matchesUpstream() {
        assertEquals(0.1f, RoamUiBeautify.dimAmountFor(true))
        assertEquals(0.6f, RoamUiBeautify.dimAmountFor(false))
    }

    // ---- 宿主锚点常量守护 ------------------------------------------------------

    @Test
    fun anchorConstants_matchHost() {
        assertEquals(
            "com.bilibili.teenagersmode.ui.TeenagersModeDialogActivity",
            RoamUiBeautify.TEENAGERS_DIALOG_ACTIVITY,
        )
        // ★ 2026-11-22 9.20 适配：门控从 `teenagersmode.l#Z` 迁到 `teenagersmode.c#r`
        assertEquals("com.bilibili.teenagersmode.c", RoamUiBeautify.TEENAGERS_GATE)
        assertEquals("r", RoamUiBeautify.TEENAGERS_GATE_METHOD)
        assertEquals("t", RoamUiBeautify.TEENAGERS_DIALOG_METHOD)
        assertEquals("onCreate", RoamUiBeautify.ON_CREATE)
    }
}
