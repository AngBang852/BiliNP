package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「禁用免费试看大会员清晰度」的纯逻辑单测。
 * 上游 = `biliroaming\C0161h6.java:700-718` 挂 `C0549z0(11)`（恒返回 Boolean.FALSE）。
 */
class TryWatchPolicyTest {

    @Test
    fun `switch off keeps whatever the host said`() {
        assertTrue(TryWatchPolicy.trialAble(switchOn = false, hostTrialAble = true))
        assertFalse(TryWatchPolicy.trialAble(switchOn = false, hostTrialAble = false))
    }

    @Test
    fun `switch on always reports not trial-able`() {
        assertFalse(TryWatchPolicy.trialAble(switchOn = true, hostTrialAble = true))
        assertFalse(TryWatchPolicy.trialAble(switchOn = true, hostTrialAble = false))
    }

    @Test
    fun `never forges a membership answer`() {
        // 只把「可试看」压成 false：不开会员、不动剩余次数与倒计时参数（上游也只替换这一个判定）
        assertFalse(TryWatchPolicy.trialAble(true, true))
        assertEquals(1, TryWatchPolicy.describe(true, true).count { it == '-' })
    }

    @Test
    fun `anchors are pinned to the 740 protobuf evidence`() {
        // 证据：smali13\com\bapis\bilibili\pgc\gateway\player\v2\HighDefinitionTrialInfo.smali
        //       + smali15\com\bilibili\bangumi\player\resolver\j$a.smali 的第一个读取点
        assertEquals("com.bapis.bilibili.pgc.gateway.player.v2.HighDefinitionTrialInfo", TryWatchPolicy.HOST_TRIAL_INFO)
        assertEquals("getTrialAble", TryWatchPolicy.HOST_TRIAL_ABLE_METHOD)
        assertEquals("disable_try_watch_vip_quality", TryWatchPolicy.UPSTREAM_KEY)
        assertEquals(41, TryWatchFeature.SITE)
        assertEquals("roam.disable_try_watch(HighDefinitionTrialInfo.getTrialAble)", TryWatchFeature.SIG)
    }

    @Test
    fun `describe is a one line audit trail`() {
        assertEquals("trial switch=off host=true -> true", TryWatchPolicy.describe(false, true))
        assertEquals("trial switch=on host=true -> false", TryWatchPolicy.describe(true, true))
    }
}
