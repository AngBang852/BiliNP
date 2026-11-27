package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「无限试用会员画质」（上游 `trial_vip_quality`）的纯逻辑测试。
 *
 * 事故背景：2026-10-30 用户反馈「开了无限试用会员画质也不生效」——
 * 查证发现菜单那行**绑错了键**（绑到 `roam.disable_try_watch_vip_quality`），
 * 而 `trial_vip_quality` 从未实现。本套件守住三件事：
 * ① 新键与老键互不重叠且都在白名单里；② 判定行逐字对齐上游 `makeVipFree`；
 * ③ 上游的锚点常量（类名/方法名）别被随手改掉。
 */
class TrialVipPolicyTest {

    @Test
    fun `key is whitelisted with default off and distinct from disable try watch`() {
        assertEquals("roam.trial_vip_quality", TrialVipPolicy.KEY)
        assertEquals("roam.trial_vip_quality", Prefs.K_ROAM_TRIAL_VIP_QUALITY)
        assertTrue(
            "新键必须在白名单里，否则菜单写不进去",
            Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_TRIAL_VIP_QUALITY),
        )
        assertNotEquals(
            "不能与「禁用免费试看」同键 —— 事故根因就是这两项被混成了一个",
            Prefs.K_ROAM_DISABLE_TRY_WATCH_VIP,
            Prefs.K_ROAM_TRIAL_VIP_QUALITY,
        )
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals(false, defaults[Prefs.K_ROAM_TRIAL_VIP_QUALITY])
        assertEquals(false, defaults[Prefs.K_ROAM_DISABLE_TRY_WATCH_VIP])
    }

    @Test
    fun `needMark mirrors upstream makeVipFree predicate`() {
        // 保留这条：BiliRoamingX 那条路线（改响应 needVip）的判定行仍然记录在案，
        // 只是 7.4.0 上不成立 —— 见 versionNote 的说明。
        assertTrue(TrialVipPolicy.needMark(hasDashVideo = true, needVip = true))
        assertFalse("非 DASH 视频流不动", TrialVipPolicy.needMark(hasDashVideo = false, needVip = true))
        assertFalse("本来就免费的流不动", TrialVipPolicy.needMark(hasDashVideo = true, needVip = false))
        assertFalse(TrialVipPolicy.needMark(hasDashVideo = false, needVip = false))
    }

    @Test
    fun `rememberValue drops anything below the premium floor`() {
        // bili-hook：quality >= 112 ? quality : 0
        assertEquals(0, TrialVipPolicy.rememberValue(0))
        assertEquals(0, TrialVipPolicy.rememberValue(80))
        assertEquals(0, TrialVipPolicy.rememberValue(111))
        assertEquals(112, TrialVipPolicy.rememberValue(112))
        assertEquals(120, TrialVipPolicy.rememberValue(120))
        assertEquals(127, TrialVipPolicy.rememberValue(127))
        assertEquals(112, TrialVipPolicy.PREMIUM_QUALITY_MIN)
        assertEquals(120, TrialVipPolicy.FOURK_MIN)
    }

    @Test
    fun `rewrite gates follow bili-hook thresholds`() {
        assertFalse(TrialVipPolicy.shouldRewriteQn(80, loggedIn = true))
        assertFalse("未登录不伪造", TrialVipPolicy.shouldRewriteQn(112, loggedIn = false))
        assertTrue(TrialVipPolicy.shouldRewriteQn(112, loggedIn = true))
        assertFalse("1080P 高码率不需要 fourk", TrialVipPolicy.shouldSetFourk(112, loggedIn = true))
        assertTrue(TrialVipPolicy.shouldSetFourk(120, loggedIn = true))
        assertFalse(TrialVipPolicy.shouldSetFourk(120, loggedIn = false))
    }

    @Test
    fun `toast patch only fires for a fake-success message on a non vip account`() {
        // bili-hook hookPremiumQualityToast 的判定行
        assertTrue(
            TrialVipPolicy.shouldPatchToast(
                TrialVipPolicy.EXTRA_TITLE, "成功切换至4K", realVipObserved = true, realVipEffective = false,
            ),
        )
        assertTrue(
            TrialVipPolicy.shouldPatchToast(
                TrialVipPolicy.EXTRA_TITLE, "成功切换至1080P 高码率", realVipObserved = true, realVipEffective = false,
            ),
        )
        assertFalse(
            "真大会员不动",
            TrialVipPolicy.shouldPatchToast(
                TrialVipPolicy.EXTRA_TITLE, "成功切换至4K", realVipObserved = true, realVipEffective = true,
            ),
        )
        assertFalse(
            "没观测到真实身份不动",
            TrialVipPolicy.shouldPatchToast(
                TrialVipPolicy.EXTRA_TITLE, "成功切换至4K", realVipObserved = false, realVipEffective = false,
            ),
        )
        assertFalse(
            "别的 extra key 不动",
            TrialVipPolicy.shouldPatchToast("extra_x", "成功切换至4K", realVipObserved = true, realVipEffective = false),
        )
        assertFalse(
            "别的文案不动",
            TrialVipPolicy.shouldPatchToast(
                TrialVipPolicy.EXTRA_TITLE, "已切换到360P", realVipObserved = true, realVipEffective = false,
            ),
        )
    }

    @Test
    fun `desired quality key is whitelisted`() {
        assertEquals("roam.trial_vip_desired", Prefs.K_ROAM_TRIAL_VIP_DESIRED)
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_TRIAL_VIP_DESIRED))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals(0, defaults[Prefs.K_ROAM_TRIAL_VIP_DESIRED])
    }

    @Test
    fun `anchors match the dex verified 7_4_0 classes`() {
        assertEquals("com.bapis.bilibili.app.playurl.v1.PlayURLMoss", TrialVipPolicy.UGC_MOSS)
        assertEquals("com.bapis.bilibili.app.playurl.v1.PlayViewReq", TrialVipPolicy.UGC_REQ)
        assertEquals("com.bapis.bilibili.pgc.gateway.player.v2.PlayURLMoss", TrialVipPolicy.PGC_MOSS)
        assertEquals("com.bapis.bilibili.pgc.gateway.player.v2.PlayViewReq", TrialVipPolicy.PGC_REQ)
        assertEquals("playView", TrialVipPolicy.METHOD_PLAY)
        assertEquals("playViewComic", TrialVipPolicy.METHOD_COMIC)
        // site 41 已被「禁用免费试看」占用；本功能用 59..64 号段
        assertTrue(TryWatchFeature.SITE < 59)
        assertTrue(TrialVipPolicy.SIG_REMEMBER.contains("trial_vip"))
        assertTrue(TrialVipPolicy.SIG_QN.contains("trial_vip"))
        assertTrue(TrialVipPolicy.SIG_TOAST.contains("trial_vip"))
    }

    @Test
    fun `describe reports switch state and target quality`() {
        assertTrue(TrialVipPolicy.describe(switchOn = false, desired = 0, served = 0).startsWith("未启用"))
        assertTrue(
            "没选档时要告诉用户怎么用",
            TrialVipPolicy.describe(switchOn = true, desired = 0, served = 0).contains("画质面板"),
        )
        assertTrue(
            "服务端降级要说出来",
            TrialVipPolicy.describe(switchOn = true, desired = 127, served = 80).contains("已降级"),
        )
        assertTrue(
            TrialVipPolicy.describe(switchOn = true, desired = 112, served = 112).contains("目标 qn=112"),
        )
    }

    @Test
    fun `frame gate only opens when a premium tier is selected`() {
        // 平时番剧页不该看到伪造的会员身份 —— 只有用户选了会员档才开帧
        assertFalse(TrialVipPolicy.shouldFrameVip(0))
        assertFalse(TrialVipPolicy.shouldFrameVip(80))
        assertTrue(TrialVipPolicy.shouldFrameVip(112))
        assertTrue(TrialVipPolicy.shouldFrameVip(127))
    }

    @Test
    fun `both routes are covered by distinct signatures`() {
        // UGC 走响应侧改 needVip；PGC 走解析器 VIP 窗口。两条都必须登记，不能只留一条。
        assertTrue(TrialVipPolicy.SIG_UGC.contains("reply"))
        assertTrue(TrialVipPolicy.SIG_PGC.contains("reply"))
        assertTrue(TrialVipPolicy.SIG_PGC_COMIC.contains("reply"))
        assertTrue(TrialVipPolicy.SIG_OGV_RESOLVER.contains("OGVResolver"))
        assertNotEquals(TrialVipPolicy.SIG_UGC, TrialVipPolicy.SIG_OGV_RESOLVER)
    }

    @Test
    fun `version note admits the gaps`() {
        val note = TrialVipPolicy.versionNote()
        assertTrue("必须写明路线来源", note.contains("bili-hook"))
        assertTrue("必须写明不改响应", note.contains("不改 playurl 响应"))
        assertTrue("必须写明 j2 与 setRealQuality 缺失", note.contains("j2"))
        assertTrue("必须写明 VIP 谓词只在帧内伪造", note.contains("决策帧"))
        assertTrue("必须写明 7.42.0 那套不移植", note.contains("PremiumQualityState"))
    }
}
