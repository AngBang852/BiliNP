package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「跳过激励视频」的纯逻辑层测试。
 *
 * 本项是批次8 里**唯一会主动损害用户利益**的功能（结束页面 = 放弃该次奖励），
 * 因此测试的重点是：判据必须窄（只认激励视频那两个名字），且默认关。
 */
class RewardAdPolicyTest {

    @Test
    fun `only the reward video family is matched`() {
        // 类名后缀命中（随包 dex 无此类，由运行时广告 SDK 装配，故用后缀匹配）。
        assertTrue(RewardAdPolicy.isRewardAdActivity("com.bilibili.adcommon.sdk.rewardvideo.view.GameAdVideoActivity"))
        assertTrue(RewardAdPolicy.isRewardAdActivity("GameAdVideoActivity"))
        // 包名片段命中：rewardvideo 包下的其它页面也算激励视频链路。
        assertTrue(RewardAdPolicy.isRewardAdActivity("com.bilibili.adcommon.sdk.rewardvideo.RewardVideoAdListenerService"))
    }

    @Test
    fun `ordinary ad pages and lookalikes are left alone`() {
        // 误杀普通广告页或业务页的代价远大于本功能收益，故判据宁窄勿宽。
        assertFalse(RewardAdPolicy.isRewardAdActivity("com.bilibili.ad.adview.imax.AdIMaxActivity"))
        assertFalse(RewardAdPolicy.isRewardAdActivity("com.x.GameAdVideoActivityX"))
        assertFalse(RewardAdPolicy.isRewardAdActivity("com.x.reward_video.Other"))
        assertFalse(RewardAdPolicy.isRewardAdActivity(null))
        assertFalse(RewardAdPolicy.isRewardAdActivity(""))
        assertFalse(RewardAdPolicy.isRewardAdActivity("   "))
    }

    @Test
    fun `finish requires the switch, a match and no earlier handling`() {
        // 真值表：默认关 ⇒ 永不结束；同一实例只处理一次（防重复 finish 抖动）。
        assertFalse(RewardAdPolicy.shouldFinish(enabled = false, className = "x.GameAdVideoActivity", alreadyHandled = false))
        assertTrue(RewardAdPolicy.shouldFinish(enabled = true, className = "x.GameAdVideoActivity", alreadyHandled = false))
        assertFalse(RewardAdPolicy.shouldFinish(enabled = true, className = "x.GameAdVideoActivity", alreadyHandled = true))
        assertFalse(RewardAdPolicy.shouldFinish(enabled = true, className = "x.AdIMaxActivity", alreadyHandled = false))
    }

    @Test
    fun `describe keeps only the class tail`() {
        // 日志写短类名即可定位，不落全限定名（避免把整条广告链路写进日志）。
        assertEquals(
            "reward_ad enabled=true class=GameAdVideoActivity finished=true",
            RewardAdPolicy.describe(true, "com.a.b.GameAdVideoActivity", true),
        )
        assertEquals("reward_ad enabled=false class=none finished=false", RewardAdPolicy.describe(false, null, false))
        assertFalse(RewardAdPolicy.describe(true, "com.a.b.GameAdVideoActivity", true).contains("com.a.b"))
    }

    @Test
    fun `summary tells the user the reward is forfeited`() {
        // 开关开着时摘要必须明说「放弃该次奖励」，不能只写「已启用」。
        assertTrue(RewardAdPolicy.summary(true).contains("放弃"))
        assertTrue(RewardAdPolicy.summary(false).contains("默认关闭"))
        assertTrue(RewardAdPolicy.summary(false).isNotEmpty())
    }

    @Test
    fun `anchors and site are pinned`() {
        // Feature 只用框架锚（Activity#onCreate）+ 类名匹配，锚点串必须与审计文档一致。
        assertEquals("skip_reward_ad", RewardAdPolicy.UPSTREAM_KEY)
        assertEquals("GameAdVideoActivity", RewardAdPolicy.AD_CLASS_SUFFIX)
        assertEquals(".rewardvideo.", RewardAdPolicy.AD_PACKAGE_HINT)
        assertEquals("roam.skip_reward_ad(Activity.onCreate rewardvideo)", RewardAdPolicy.SIG)
        assertEquals("onCreate", RewardAdPolicy.HOST_METHOD)
        assertEquals(45, RewardAdFeature.SITE)
        assertEquals(RewardAdPolicy.SIG, RewardAdFeature.SIG)
    }

    @Test
    fun `the toggle key is whitelisted and off by default`() {
        // 默认关 + 白名单：装完不点它，模块行为与批次7 完全一致。
        assertEquals("roam.skip_reward_ad", Prefs.K_ROAM_SKIP_REWARD_AD)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_SKIP_REWARD_AD))
        assertFalse(Prefs.bool(Prefs.K_ROAM_SKIP_REWARD_AD))
    }
}
