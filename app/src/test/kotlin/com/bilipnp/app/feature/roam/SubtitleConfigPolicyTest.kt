package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「字幕语言控制」（site46，键值半边）的纯逻辑层测试。
 *
 * 上游 `auto_generate_subtitle` 在本模块被拆成两个半边：site49（[SubtitleInjectFeature]）
 * 负责在有繁中无简中时补一条合成轨，本类负责把宿主设置里的语言键读成 `zh-CN`。
 * 测试重点 = 只改这四个键、其它键一律放行，以及「有轨才改语言」的门控。
 */
class SubtitleConfigPolicyTest {

    @Test
    fun `main language key is forced to simplified chinese`() {
        // 只动「主字幕语言」这一个键；即便开关开着也不碰副语言。
        // ★ 值必须是宿主真实语言代码 zh-CN：7.4.0 全 dex 无 zh-Hans，且匹配点是精确匹配，
        //   写 zh-Hans 会让这个开关形同虚设（批次8 第五段字幕复评）。
        assertEquals("zh-CN", SubtitleConfigPolicy.overrideString(SubtitleConfigPolicy.KEY_LAN_MAIN, forceHans = true))
        assertNull(SubtitleConfigPolicy.overrideString(SubtitleConfigPolicy.KEY_LAN_VICE, forceHans = true))
        assertNull(SubtitleConfigPolicy.overrideString(SubtitleConfigPolicy.KEY_MULTI, forceHans = true))
    }

    @Test
    fun `string override stays off until the switch is on`() {
        // 默认关 ⇒ 一律返回 null（= 不改写，宿主原值透传）。
        assertNull(SubtitleConfigPolicy.overrideString(SubtitleConfigPolicy.KEY_LAN_MAIN, forceHans = false))
        assertNull(SubtitleConfigPolicy.overrideString(null, forceHans = true))
    }

    @Test
    fun `boolean override only touches multi and drag keys`() {
        // 双语开关：只在开了「强制双语」时改 true；拖拽开关：只在「锁定位置」时改 false。
        assertEquals(true, SubtitleConfigPolicy.overrideBoolean(SubtitleConfigPolicy.KEY_MULTI, forceMulti = true, lockPosition = false))
        assertEquals(false, SubtitleConfigPolicy.overrideBoolean(SubtitleConfigPolicy.KEY_DRAG, forceMulti = false, lockPosition = true))
        assertNull(SubtitleConfigPolicy.overrideBoolean(SubtitleConfigPolicy.KEY_MULTI, forceMulti = false, lockPosition = true))
        assertNull(SubtitleConfigPolicy.overrideBoolean(SubtitleConfigPolicy.KEY_DRAG, forceMulti = true, lockPosition = false))
        assertNull(SubtitleConfigPolicy.overrideBoolean(SubtitleConfigPolicy.KEY_LAN_MAIN, forceMulti = true, lockPosition = true))
        assertNull(SubtitleConfigPolicy.overrideBoolean(null, forceMulti = true, lockPosition = true))
    }

    @Test
    fun `both switches can be on at once without crossing keys`() {
        // 三个开关互相独立：强制双语 + 锁定位置 同时开时各改各的键。
        assertEquals(true, SubtitleConfigPolicy.overrideBoolean(SubtitleConfigPolicy.KEY_MULTI, forceMulti = true, lockPosition = true))
        assertEquals(false, SubtitleConfigPolicy.overrideBoolean(SubtitleConfigPolicy.KEY_DRAG, forceMulti = true, lockPosition = true))
    }

    @Test
    fun `describe reports the three switches and hook state`() {
        // 日志只写三个开关与是否装钩，不含用户字幕选择等运行时信息。
        assertEquals(
            "subtitle hans=true multi=false lock=false hooks=armed",
            SubtitleConfigPolicy.describe(forceHans = true, forceMulti = false, lockPosition = false, any = true),
        )
        assertEquals(
            "subtitle hans=false multi=false lock=false hooks=none",
            SubtitleConfigPolicy.describe(forceHans = false, forceMulti = false, lockPosition = false, any = false),
        )
    }

    @Test
    fun `anchors are pinned to the 740 evidence`() {
        // 宿主实现类/接口与四个键名逐字稳定，改动即意味着宿主版本变更。
        assertEquals("tv.danmaku.biliplayerimpl.setting.b", SubtitleConfigPolicy.HOST_IMPL_CLASS)
        assertEquals("tv.danmaku.biliplayerv2.service.setting.c", SubtitleConfigPolicy.HOST_INTERFACE)
        assertEquals("getString", SubtitleConfigPolicy.METHOD_GET_STRING)
        assertEquals("getBoolean", SubtitleConfigPolicy.METHOD_GET_BOOLEAN)
        assertEquals("danmaku_subtitle_lan_main", SubtitleConfigPolicy.KEY_LAN_MAIN)
        assertEquals("danmaku_subtitle_lan_vice", SubtitleConfigPolicy.KEY_LAN_VICE)
        assertEquals("danmaku_subtitle_multi", SubtitleConfigPolicy.KEY_MULTI)
        assertEquals("danmaku_subtitle_drag", SubtitleConfigPolicy.KEY_DRAG)
        assertEquals("zh-CN", SubtitleConfigPolicy.ZH_CN)
        assertEquals(46, SubtitleConfigFeature.SITE)
    }

    @Test
    fun `the three switches are whitelisted distinct keys`() {
        // 三个键都必须在白名单里，且互不相同（否则两个开关会互相覆盖）。
        val keys = listOf(
            Prefs.K_ROAM_SUBTITLE_FORCE_HANS,
            Prefs.K_ROAM_SUBTITLE_FORCE_MULTI,
            Prefs.K_ROAM_SUBTITLE_LOCK_POSITION,
        )
        assertEquals(3, keys.toSet().size)
        keys.forEach { assertTrue("$it must be whitelisted", Prefs.KEY_WHITELIST.contains(it)) }
        assertEquals("roam.subtitle_force_hans", Prefs.K_ROAM_SUBTITLE_FORCE_HANS)
        assertEquals("roam.subtitle_force_multi", Prefs.K_ROAM_SUBTITLE_FORCE_MULTI)
        assertEquals("roam.subtitle_lock_position", Prefs.K_ROAM_SUBTITLE_LOCK_POSITION)
        keys.forEach { assertFalse(Prefs.bool(it)) }
    }

    @Test
    fun `summary names the cooperating site instead of calling itself a stub`() {
        // 曾经这里断言摘要里写着「7.4.0 无锚点」——那是误判（详见 SubtitleConfigPolicy 头部）。
        // 现在本类只是上游 auto_generate_subtitle 的键值半边，「生成」由 site49 承担，
        // 摘要必须把这一点说出来，否则用户会以为打开本开关就有简中字幕。
        assertTrue(SubtitleConfigPolicy.SUMMARY.contains("site49"))
        assertTrue(SubtitleConfigPolicy.SUMMARY.contains("zh-CN"))
        assertFalse(SubtitleConfigPolicy.SUMMARY.contains("无锚点"))
        assertFalse(SubtitleConfigPolicy.TITLE.contains("替代实现"))
    }

    @Test
    fun `language override needs both the switch and a real zh-CN track`() {
        // ★ 这是本轮（批次8 第六段）补的门控：只有英文字幕的视频，把语言键改成 zh-CN
        //   会让播放器选到一条不存在的轨道（空字幕），上游从不改设置读值所以没这个坑。
        assertTrue(SubtitleConfigPolicy.effectiveForceHans(switchOn = true, zhCnSeen = true))
        assertFalse(SubtitleConfigPolicy.effectiveForceHans(switchOn = true, zhCnSeen = false))
        assertFalse(SubtitleConfigPolicy.effectiveForceHans(switchOn = false, zhCnSeen = true))
        assertFalse(SubtitleConfigPolicy.effectiveForceHans(switchOn = false, zhCnSeen = false))
    }

    @Test
    fun `language override is fed by the effective flag not the raw switch`() {
        // 接线断言：门控关掉时 overrideString 必须原样放行（返回 null）。
        val raw = SubtitleConfigPolicy.overrideString(
            SubtitleConfigPolicy.KEY_LAN_MAIN,
            forceHans = SubtitleConfigPolicy.effectiveForceHans(switchOn = true, zhCnSeen = false),
        )
        assertNull(raw)
        val gated = SubtitleConfigPolicy.overrideString(
            SubtitleConfigPolicy.KEY_LAN_MAIN,
            forceHans = SubtitleConfigPolicy.effectiveForceHans(switchOn = true, zhCnSeen = true),
        )
        assertEquals("zh-CN", gated)
    }

    @Test
    fun `summary distinguishes not observed from observed without a track`() {
        // 菜单摘要三态：没进过视频 / 本条有轨 / 本条无轨，文案必须互不相同且都能读懂。
        val notObserved = SubtitleConfigPolicy.summaryOf(
            forceHans = true, observed = false, zhCnSeen = false, forceMulti = false, lockPosition = false,
        )
        val observedNoTrack = SubtitleConfigPolicy.summaryOf(
            forceHans = true, observed = true, zhCnSeen = false, forceMulti = false, lockPosition = false,
        )
        val observedWithTrack = SubtitleConfigPolicy.summaryOf(
            forceHans = true, observed = true, zhCnSeen = true, forceMulti = false, lockPosition = false,
        )
        assertEquals(3, setOf(notObserved, observedNoTrack, observedWithTrack).size)
        assertTrue(notObserved.contains("进入视频后"))
        assertTrue(observedWithTrack.contains("有 zh-CN 轨"))
        assertTrue(observedNoTrack.contains("没有 zh-CN 轨"))

        val off = SubtitleConfigPolicy.summaryOf(
            forceHans = false, observed = true, zhCnSeen = true, forceMulti = true, lockPosition = true,
        )
        assertTrue(off.contains("强制简中：关"))
        assertTrue(off.contains("强制双语：开"))
        assertTrue(off.contains("锁定字幕位置：开"))
        assertFalse(off.contains("进入视频后"))
    }
}
