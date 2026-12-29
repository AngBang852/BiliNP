package com.bilipnp.app.feature.roam

import com.bilipnp.app.feature.roam.HomeCardFilter.CardFacts
import com.bilipnp.app.feature.roam.HomeCardFilter.CompiledRegexes
import com.bilipnp.app.feature.roam.HomeCardFilter.Config
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 宁漏勿误杀：判定异常/字段缺失一律不过滤（有测试固化）。
 */
class HomeCardFilterTest {

    private val NONE = CompiledRegexes.NONE

    private fun facts(
        cardGoto: String? = "av",
        title: String? = null,
        reason: String? = null,
        upName: String? = null,
        uid: Long = 0L,
        coverLeftText: String? = null,
        coverRightText: String? = null,
        durationSec: Int = 0,
        category: String? = null,
        channel: String? = null,
    ) = CardFacts(
        cardGoto = cardGoto, cardType = null, goTo = null,
        title = title, reason = reason, upName = upName, uid = uid,
        coverLeftText = coverLeftText, coverRightText = coverRightText, durationSec = durationSec,
        category = category, channel = channel,
    )

    // ---- 类型 ----

    @Test
    fun `type matched in any of three fields`() {
        val cfg = Config(filterTypes = setOf("live"))
        assertTrue(HomeCardFilter.shouldFilter(facts(cardGoto = "live"), cfg, NONE))
        assertTrue(HomeCardFilter.shouldFilter(facts(cardGoto = "av", title = null), Config(filterTypes = setOf("av")), NONE))
        // 三字段为空 → 不按类型过滤
        assertFalse(HomeCardFilter.shouldFilter(CardFacts(), cfg, NONE))
    }

    @Test
    fun `type token uses segment match not raw substring`() {
        // mall 不能命中 small_cover_v2（sMALL）——这是整页普通视频被误删的根因。
        assertFalse(HomeCardFilter.typeTokenMatch("small_cover_v2", "mall"))
        assertTrue(HomeCardFilter.typeTokenMatch("pgc_mall", "mall"))
        assertTrue(HomeCardFilter.typeTokenMatch("ad_web_s", "ad"))
        assertTrue(HomeCardFilter.typeTokenMatch("vertical_av", "vertical"))
        assertFalse(HomeCardFilter.typeTokenMatch("av", "ad"))
        assertFalse(HomeCardFilter.typeTokenMatch("small_cover_v2", "tv"))
        assertTrue(HomeCardFilter.typeTokenMatch("cm_v2", "cm"))
    }

    /**
     * 2026-12-29 真机 9.25 单列模式：普通投稿卡是 cardGoto=av / cardType=large_cover_single_v9 /
     * goTo=vertical_av（详情页走竖屏播放），不是「竖屏视频」。此前 goTo 参与类型判定时
     * 整页普通视频全被 vertical token 命中 → 触发「整页清空就放行」→ 单列模式过滤完全失效。
     */
    @Test
    fun `single column av card with vertical_av goto is not filtered as vertical video`() {
        val cfg = Config(filterTypes = HomeRecommendTypePolicy.expand(setOf("banner", "vertical", "live")))
        val normal = CardFacts(
            cardGoto = "av", cardType = "large_cover_single_v9", goTo = "vertical_av",
        )
        assertFalse(HomeCardFilter.shouldFilter(normal, cfg, NONE))
        // 同页的 banner / live 仍要照常命中（过滤后页面不空，不会走整页放行）
        assertTrue(
            HomeCardFilter.shouldFilter(
                CardFacts(cardGoto = "banner", cardType = "banner_single_v8", goTo = null), cfg, NONE,
            ),
        )
        assertTrue(
            HomeCardFilter.shouldFilter(
                CardFacts(cardGoto = "live", cardType = "large_cover_single_v8", goTo = "live"), cfg, NONE,
            ),
        )
        // 真正的竖屏卡（cardGoto 本身就是 vertical_av）照旧被过滤
        assertTrue(
            HomeCardFilter.shouldFilter(
                CardFacts(cardGoto = "vertical_av", cardType = "large_cover_single_v9", goTo = "vertical_av"),
                cfg, NONE,
            ),
        )
    }

    // ---- 低播放 ----

    // 播放量区间（-19 结论：开关 + 上限/下限）----

    @Test
    fun `play range keeps inside and drops outside`() {
        val cfg = Config(playRange = HomeRangeFilter.parse("1-500"))
        assertTrue(HomeCardFilter.shouldFilter(facts(coverLeftText = "1万播放"), cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilter(facts(coverLeftText = "200播放"), cfg, NONE))
        // 区间为 null = 不过滤
        assertFalse(HomeCardFilter.shouldFilter(facts(coverLeftText = "1万播放"), Config(), NONE))
        // 解析不出（-1）不判
        assertFalse(HomeCardFilter.shouldFilter(facts(coverLeftText = "直播中"), cfg, NONE))
        // 角标缺失不判
        assertFalse(HomeCardFilter.shouldFilter(facts(coverLeftText = null), cfg, NONE))
    }

    @Test
    fun `comment range uses the right cover badge`() {
        val cfg = Config(commentRange = HomeRangeFilter.parse("500-"))
        assertTrue(HomeCardFilter.shouldFilter(facts(coverRightText = "12"), cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilter(facts(coverRightText = "3000"), cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilter(facts(coverRightText = null), cfg, NONE))
    }

    @Test
    fun `play count parses wan and yi units`() {
        assertEquals(2333L, HomeCardFilter.toPlayCount("2333播放"))
        assertEquals(56_000L, HomeCardFilter.toPlayCount("5.6万播放"))
        assertEquals(300_000_000L, HomeCardFilter.toPlayCount("3亿"))
        assertEquals(-1L, HomeCardFilter.toPlayCount("N/A"))
        assertEquals(-1L, HomeCardFilter.toPlayCount(null))
    }

    // ---- 时长 ----

    @Test
    fun `duration range filters outside only`() {
        val cfg = Config(durationRange = HomeRangeFilter.parse("30-3600"))
        assertTrue(HomeCardFilter.shouldFilter(facts(durationSec = 10), cfg, NONE))
        assertTrue(HomeCardFilter.shouldFilter(facts(durationSec = 4000), cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilter(facts(durationSec = 600), cfg, NONE))
    }

    @Test
    fun `duration range off by default`() {
        assertFalse(HomeCardFilter.shouldFilter(facts(durationSec = 10), Config(), NONE))
    }

    /**
     * 时长读不出来（0）时**不再**被下限误杀 —— 宁漏勿误杀，也避免直播卡/无时长卡被整批清掉。
     */
    @Test
    fun `missing duration is not filtered by range`() {
        val cfg = Config(durationRange = HomeRangeFilter.parse("30-"))
        assertFalse(HomeCardFilter.shouldFilter(facts(durationSec = 0), cfg, NONE))
    }

    // ---- 关键词 ----

    @Test
    fun `plain keyword contains match`() {
        val cfg = Config(titleKeywords = setOf("广告", "代言"))
        assertTrue(HomeCardFilter.shouldFilter(facts(title = "新品代言发布会"), cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilter(facts(title = "日常杂谈"), cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilter(facts(title = null), cfg, NONE))
    }

    @Test
    fun `regex mode matches and skips invalid patterns`() {
        val cfg = Config(titleKeywords = setOf("代[言购]", "["), titleRegex = true)
        val regexes = CompiledRegexes(HomeCardFilter.compile(cfg.titleKeywords, true))
        assertTrue(HomeCardFilter.shouldFilter(facts(title = "新品代言"), cfg, regexes))
        assertTrue(HomeCardFilter.shouldFilter(facts(title = "开箱代购"), cfg, regexes))
        assertFalse(HomeCardFilter.shouldFilter(facts(title = "日常"), cfg, regexes))
        // 非法正则被跳过，不抛异常
        assertEquals(1, HomeCardFilter.compile(cfg.titleKeywords, true).size)
    }

    @Test
    fun `reason and up name filters`() {
        val reasonCfg = Config(reasonKeywords = setOf("恰饭"))
        assertTrue(HomeCardFilter.shouldFilter(facts(reason = "这是恰饭视频"), reasonCfg, NONE))
        val upCfg = Config(upNames = setOf("某UP"))
        assertTrue(HomeCardFilter.shouldFilter(facts(upName = "某UP主"), upCfg, NONE))
    }

    // ---- UID / 分类 / 分区 ----

    @Test
    fun `uid category channel set filters`() {
        val cfg = Config(uids = setOf(42L), categories = setOf("美食"), channels = setOf("游戏"))
        assertTrue(HomeCardFilter.shouldFilter(facts(uid = 42L), cfg, NONE))
        assertTrue(HomeCardFilter.shouldFilter(facts(category = "美食"), cfg, NONE))
        assertTrue(HomeCardFilter.shouldFilter(facts(channel = "游戏"), cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilter(facts(uid = 43L), cfg, NONE))
        // uid=0（未知）不过滤
        assertFalse(HomeCardFilter.shouldFilter(CardFacts(), cfg, NONE))
    }

    // ---- 综合与"宁漏勿误杀" ----

    @Test
    fun `empty config never filters`() {
        assertFalse(HomeCardFilter.shouldFilter(facts(title = "任意"), Config(), NONE))
    }

    @Test
    fun `first hit wins`() {
        val cfg = Config(filterTypes = setOf("live"), playRange = HomeRangeFilter.parse("10000-"))
        assertTrue(HomeCardFilter.shouldFilter(facts(cardGoto = "live", coverLeftText = "1播放"), cfg, NONE))
    }

    // ---- relate 联动（同时应用于视频下方推荐） ----

    @Test
    fun `relate keyword hit and miss`() {
        val cfg = Config(titleKeywords = setOf("广告"))
        assertTrue(HomeCardFilter.shouldFilterRelate("这期视频恰了个广告", cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilterRelate("正常标题", cfg, NONE))
    }

    @Test
    fun `relate regex mode`() {
        val cfg = Config(titleKeywords = setOf("免\\d+金币"), titleRegex = true)
        val re = HomeCardFilter.compile(cfg.titleKeywords, true)
        assertTrue(HomeCardFilter.shouldFilterRelate("免100金币看全集", cfg, CompiledRegexes(title = re)))
        assertFalse(HomeCardFilter.shouldFilterRelate("不匹配", cfg, CompiledRegexes(title = re)))
    }

    @Test
    fun `relate null or empty title never filters`() {
        val cfg = Config(titleKeywords = setOf("广告"))
        assertFalse(HomeCardFilter.shouldFilterRelate(null, cfg, NONE))
        assertFalse(HomeCardFilter.shouldFilterRelate("", cfg, NONE))
    }

    @Test
    fun `relate ignores non-title dimensions`() {
        // 低播放/时长/UID 等维度不适用于 relate 域（未做字段核验，不上）
        val cfg = Config(playRange = HomeRangeFilter.parse("100000-"), durationRange = HomeRangeFilter.parse("60-"), uids = setOf(1L))
        assertFalse(HomeCardFilter.shouldFilterRelate("任意标题", cfg, NONE))
    }
}
