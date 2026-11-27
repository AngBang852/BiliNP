package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「开启会员音频」（杜比 + Hi-Res）的纯逻辑测试。
 *
 * 核心事实（dexsql 实证，见 [MemberAudioPolicy] 文件头）：
 * - 杜比的 `DashItem` **没有** needVip 字段 ⇒ 只能放开能力位，不能标记免费；
 * - Hi-Res 的 `LossLessItem` **有** `setNeedVip` ⇒ 与视频流一样直接置 false。
 */
class MemberAudioPolicyTest {

    @Test
    fun `key is whitelisted with default off`() {
        assertEquals("roam.member_audio", MemberAudioPolicy.KEY)
        assertEquals("roam.member_audio", Prefs.K_ROAM_MEMBER_AUDIO)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_MEMBER_AUDIO))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals(false, defaults[Prefs.K_ROAM_MEMBER_AUDIO])
    }

    @Test
    fun `dolby capability bits only open when unsupported or disabled`() {
        // 开关关：一律不动
        assertFalse(MemberAudioPolicy.shouldEnable(switchOn = false, isSupport = false, disabled = true))
        assertFalse(MemberAudioPolicy.shouldEnable(switchOn = false, isSupport = true, disabled = false))
        // 开关开 + 原本不支持 → 要改
        assertTrue(MemberAudioPolicy.shouldEnable(switchOn = true, isSupport = false, disabled = false))
        // 开关开 + 原本被禁用 → 要改
        assertTrue(MemberAudioPolicy.shouldEnable(switchOn = true, isSupport = true, disabled = true))
        // 开关开 + 本来就支持且没禁用 → 不改（幂等，少一次写）
        assertFalse(MemberAudioPolicy.shouldEnable(switchOn = true, isSupport = true, disabled = false))
    }

    @Test
    fun `hi-res is freed only when it really is vip-gated`() {
        assertTrue(MemberAudioPolicy.shouldFreeHiRes(switchOn = true, hasAudio = true, needVip = true))
        assertFalse("没有音频本体不动", MemberAudioPolicy.shouldFreeHiRes(switchOn = true, hasAudio = false, needVip = true))
        assertFalse("本来就免费不动", MemberAudioPolicy.shouldFreeHiRes(switchOn = true, hasAudio = true, needVip = false))
        assertFalse("开关关不动", MemberAudioPolicy.shouldFreeHiRes(switchOn = false, hasAudio = true, needVip = true))
    }

    @Test
    fun `enhancement need-vip flag is cleared only when set`() {
        // AudioEnhancementResource.c：audio.impl.j#f 里那个「需要大会员」判定的源头
        assertTrue(MemberAudioPolicy.shouldClearEnhNeedVip(switchOn = true, needVip = true))
        assertFalse("本来就 false 不动（少一次写）", MemberAudioPolicy.shouldClearEnhNeedVip(switchOn = true, needVip = false))
        assertFalse("开关关不动", MemberAudioPolicy.shouldClearEnhNeedVip(switchOn = false, needVip = true))
    }

    @Test
    fun `describe distinguishes no-conf from no-stream`() {
        assertTrue(MemberAudioPolicy.describe(false, 0, 0, 0).startsWith("未启用"))
        assertTrue(
            "该视频没有会员音频时要能说出来",
            MemberAudioPolicy.describe(true, 0, 0, 0).contains("没有可放开"),
        )
        val ok = MemberAudioPolicy.describe(true, 2, 1, 1)
        assertTrue(ok, ok.contains("2 处"))
        assertTrue(ok, ok.contains("Hi-Res"))
    }

    @Test
    fun `empty stream list must not be treated as playable`() {
        // 真机日志：`l={type=2 needVip=false streams=0}` —— 服务端下发了 DolbyItem，
        // 但 getAudioList() 是空的。此时 V1 会误置 operating 标记 + 标成「已开启」，
        // 却切不到任何流 ⇒ 必须按「无流」拦掉。
        assertFalse(MemberAudioPolicy.shouldAttemptSwitch(switchOn = true, streams = 0))
        assertTrue(MemberAudioPolicy.shouldAttemptSwitch(switchOn = true, streams = 1))
        assertFalse(MemberAudioPolicy.shouldAttemptSwitch(switchOn = false, streams = 1))
        // -1 = 未知（反射探测失败），保守当作「可以试」，不误拦
        assertTrue(MemberAudioPolicy.shouldAttemptSwitch(switchOn = true, streams = -1))
    }

    @Test
    fun `version note admits both gaps`() {
        val note = MemberAudioPolicy.versionNote()
        assertTrue("必须写明杜比没有 needVip", note.contains("没有 needVip"))
        assertTrue("必须写明 Hi-Res 可置 false", note.contains("LossLessItem"))
        assertTrue("必须写明不伪造 URL", note.contains("不伪造 URL"))
        assertTrue("必须写明设备解码限制", note.contains("enableDolbyHDR"))
    }

    @Test
    fun `audio signatures do not collide with the video ones`() {
        // 两者挂的是同一批 playurl 方法，HookRegistry 的 id 靠 sig 区分，绝不能重名。
        assertEquals(3, listOf(
            TrialVipPolicy.SIG_UGC_AUDIO, TrialVipPolicy.SIG_PGC_AUDIO, TrialVipPolicy.SIG_PGC_COMIC_AUDIO,
        ).toSet().size)
        assertTrue(TrialVipPolicy.SIG_UGC_AUDIO.contains("member_audio"))
        assertTrue(TrialVipPolicy.SIG_UGC.contains("trial_vip"))
    }
}
