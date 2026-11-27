package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「生成简中字幕」的纯逻辑单测（清单 A 区行 197）。
 *
 * 上游取证：`_scratch\biliNP_rev\repos\Sakura2222_BiliRoamingX\app\src\main\java\me\iacn\biliroaming\hook\SubtitleHook.kt:350-363`
 * 与 `docs\评审-字幕两项-2026-10-15.md` §4.1。
 *
 * 本套件守两条最容易被写错的线：① 判定行（有繁中、无简中才补）；② URL 追加参数的口径
 * （幂等、片段留最后、`?`/`&` 选对）。
 */
class SubtitleInjectPolicyTest {

    // ---- 语言码：zh-CN 而不是 zh-Hans -------------------------------------------

    @Test
    fun `host language code is zh-CN not zh-Hans`() {
        assertEquals("zh-CN", SubtitleInjectPolicy.LAN_CN)
        assertEquals("zh-Hant", SubtitleInjectPolicy.LAN_HANT)
        assertNotEquals(
            "7.4.0 字符串池里没有 zh-Hans，写错就永远匹配不到轨道",
            "zh-Hans",
            SubtitleInjectPolicy.LAN_CN,
        )
        assertNotEquals(SubtitleInjectPolicy.LAN_CN, SubtitleInjectPolicy.LAN_HANT)
    }

    // ---- 判定行（上游 SubtitleHook.kt:350）--------------------------------------

    @Test
    fun `inject only when hant present and cn absent`() {
        assertTrue(SubtitleInjectPolicy.needsInjection(listOf("zh-Hant")))
        assertTrue(SubtitleInjectPolicy.needsInjection(listOf("en-US", "zh-Hant", "ja-JP")))
    }

    @Test
    fun `no inject when cn already there or hant missing`() {
        assertFalse("已有简中：用户自己能选，不该多造一条", SubtitleInjectPolicy.needsInjection(listOf("zh-CN")))
        assertFalse(
            "繁简都有：上游判定行同样不动",
            SubtitleInjectPolicy.needsInjection(listOf("zh-CN", "zh-Hant")),
        )
        assertFalse(SubtitleInjectPolicy.needsInjection(listOf("en-US", "ja-JP")))
        assertFalse(SubtitleInjectPolicy.needsInjection(emptyList()))
    }

    @Test
    fun `judgement is order independent`() {
        assertEquals(
            SubtitleInjectPolicy.needsInjection(listOf("zh-Hant", "en-US")),
            SubtitleInjectPolicy.needsInjection(listOf("en-US", "zh-Hant")),
        )
    }

    @Test
    fun `pick the first hant track`() {
        assertEquals(1, SubtitleInjectPolicy.pickHantIndex(listOf("en-US", "zh-Hant", "zh-Hant")))
        assertEquals(0, SubtitleInjectPolicy.pickHantIndex(listOf("zh-Hant")))
        assertEquals(-1, SubtitleInjectPolicy.pickHantIndex(listOf("zh-CN", "en-US")))
        assertEquals(-1, SubtitleInjectPolicy.pickHantIndex(emptyList()))
    }

    // ---- 伪造轨的 id（上游 origSub.id + 1）--------------------------------------

    @Test
    fun `fake id is source id plus one`() {
        assertEquals(8L, SubtitleInjectPolicy.nextId(7L))
        assertEquals(0L, SubtitleInjectPolicy.nextId(-1L))
        assertEquals("8", SubtitleInjectPolicy.nextIdStr(7L))
        assertEquals(SubtitleInjectPolicy.nextId(7L).toString(), SubtitleInjectPolicy.nextIdStr(7L))
    }

    // ---- URL 追加 zh_converter=t2cn ---------------------------------------------

    @Test
    fun `append converter picks the right separator`() {
        assertEquals(
            "https://x/y.json?zh_converter=t2cn",
            SubtitleInjectPolicy.withConverter("https://x/y.json"),
        )
        assertEquals(
            "https://x/y.json?a=1&zh_converter=t2cn",
            SubtitleInjectPolicy.withConverter("https://x/y.json?a=1"),
        )
    }

    @Test
    fun `append converter keeps the fragment last`() {
        assertEquals(
            "https://x/y.json?a=1&zh_converter=t2cn#frag",
            SubtitleInjectPolicy.withConverter("https://x/y.json?a=1#frag"),
        )
        assertEquals(
            "https://x/y.json?zh_converter=t2cn#frag",
            SubtitleInjectPolicy.withConverter("https://x/y.json#frag"),
        )
    }

    @Test
    fun `append converter is idempotent`() {
        val once = SubtitleInjectPolicy.withConverter("https://x/y.json?a=1")
        assertEquals("第二次追加必须原样返回", once, SubtitleInjectPolicy.withConverter(once))
        assertEquals(
            "用户自己贴的参数也不该被再加一次",
            "https://x/y.json?zh_converter=t2cn&a=1",
            SubtitleInjectPolicy.withConverter("https://x/y.json?zh_converter=t2cn&a=1"),
        )
    }

    @Test
    fun `empty url stays empty`() {
        assertEquals("", SubtitleInjectPolicy.withConverter(""))
    }

    @Test
    fun `hasConverter does not match a lookalike parameter`() {
        assertTrue(SubtitleInjectPolicy.hasConverter("https://x?zh_converter=t2cn"))
        assertTrue(SubtitleInjectPolicy.hasConverter("https://x?a=1&zh_converter=t2cn"))
        assertFalse("前缀相同的别的参数不算", SubtitleInjectPolicy.hasConverter("https://x?zh_converterX=t2cn"))
        assertFalse(SubtitleInjectPolicy.hasConverter("https://x?a=1"))
        assertFalse(SubtitleInjectPolicy.hasConverter(""))
    }

    // ---- 展示名与摘要 -----------------------------------------------------------

    @Test
    fun `track doc strings match upstream`() {
        assertEquals("简中（生成）", SubtitleInjectPolicy.DOC_CN)
        assertEquals("简中", SubtitleInjectPolicy.DOC_CN_BRIEF)
    }

    @Test
    fun `describe reflects the gate`() {
        assertTrue(SubtitleInjectPolicy.describe(true).startsWith("已启用"))
        assertTrue(SubtitleInjectPolicy.describe(true).contains(SubtitleInjectPolicy.DOC_CN))
        assertEquals("未启用", SubtitleInjectPolicy.describe(false))
    }

    @Test
    fun `describe with runtime state separates not observed from no track`() {
        // 三态摘要给 site46 的菜单行用：没进过视频 / 最近一条有轨 / 最近一条无轨。
        val notObserved = SubtitleInjectPolicy.describe(active = true, observed = false, zhCnSeen = false)
        val withTrack = SubtitleInjectPolicy.describe(active = true, observed = true, zhCnSeen = true)
        val noTrack = SubtitleInjectPolicy.describe(active = true, observed = true, zhCnSeen = false)
        assertEquals(3, setOf(notObserved, withTrack, noTrack).size)
        assertTrue(notObserved.contains("还没进过视频"))
        assertTrue(withTrack.contains("zh-CN 轨"))
        assertTrue(noTrack.contains("未补轨"))
        // 关掉开关时三态一律是「未启用」，不泄漏运行状态。
        assertEquals("未启用", SubtitleInjectPolicy.describe(active = false, observed = true, zhCnSeen = true))
        assertEquals("未启用", SubtitleInjectPolicy.describe(active = false, observed = false, zhCnSeen = false))
    }

    @Test
    fun `the observe flag is independent of the seen flag`() {
        // 「看过视频但没轨」必须能被表达出来，否则菜单会把「本条没有」说成「还没进视频」。
        val noTrack = SubtitleInjectPolicy.describe(active = true, observed = true, zhCnSeen = false)
        assertFalse(noTrack.contains("还没进过视频"))
        assertTrue(noTrack.contains("没有 zh-CN 轨"))
    }

    // ---- 「生成字幕」开关（2026-10-30 用户 m00001）-------------------------------

    @Test
    fun `generate gate is or of the new switch and force hans`() {
        // 新键与老键取 OR：老用户只开强制简中的配置升级后行为不变，
        // 新开关单独也能把 site49 拉起来。
        assertFalse(SubtitleInjectPolicy.gate(generate = false, forceHans = false))
        assertTrue(SubtitleInjectPolicy.gate(generate = true, forceHans = false))
        assertTrue(SubtitleInjectPolicy.gate(generate = false, forceHans = true))
        assertTrue(SubtitleInjectPolicy.gate(generate = true, forceHans = true))
    }

    @Test
    fun `generate switch is whitelisted with default false`() {
        assertEquals("roam.subtitle_generate", Prefs.K_ROAM_SUBTITLE_GENERATE)
        assertTrue(
            "新键必须在白名单里，否则菜单写不进去",
            Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_SUBTITLE_GENERATE),
        )
        assertNotEquals(
            "不能与老键同键，否则两个开关互相覆盖",
            Prefs.K_ROAM_SUBTITLE_FORCE_HANS,
            Prefs.K_ROAM_SUBTITLE_GENERATE,
        )
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertEquals(false, defaults[Prefs.K_ROAM_SUBTITLE_GENERATE])
    }

    // ---- 站点登记常量 -----------------------------------------------------------

    @Test
    fun `site id and signature are stable`() {
        assertEquals(49, SubtitleInjectPolicy.SITE)
        assertEquals("com.bapis.bilibili.community.service.dm.v1.DMMoss", SubtitleInjectPolicy.DM_MOSS_CLASS)
        assertEquals("dmView", SubtitleInjectPolicy.METHOD_DM_VIEW)
        assertEquals(
            "com.bapis.bilibili.community.service.dm.v1.VideoSubtitle",
            SubtitleInjectPolicy.VIDEO_SUBTITLE_CLASS,
        )
        assertEquals(
            "com.bapis.bilibili.community.service.dm.v1.SubtitleItem",
            SubtitleInjectPolicy.SUBTITLE_ITEM_CLASS,
        )
        assertEquals("roam.subtitle_hans(DMMoss.dmView)", SubtitleInjectPolicy.SIG_DM_VIEW)
        assertNotEquals(
            "site48 已被自定义字幕样式占用",
            SubtitleStylePolicy.SITE,
            SubtitleInjectPolicy.SITE,
        )
        assertEquals("zh_converter", SubtitleInjectPolicy.CONVERTER_PARAM)
        assertEquals("t2cn", SubtitleInjectPolicy.CONVERTER_VALUE)
    }
}
