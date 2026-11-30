package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「按类型过滤」的纯逻辑测试：清单/展开表/序列化/与判定引擎的衔接。
 *
 * 锚点来源：`_upstream/settings-xml/arrays.xml`（16 项 entries/values）
 * 与 `PegasusPatch.java` 的 `filterTypesMap`（逐字抄进 [HomeRecommendTypePolicy.TOKENS]）。
 */
class HomeRecommendTypePolicyTest {

    @Test
    fun `seventeen curated entries are pinned`() {
        assertEquals(17, HomeRecommendTypePolicy.LABELS.size)
        assertEquals(17, HomeRecommendTypePolicy.VALUES.size)
        assertEquals(17, HomeRecommendTypePolicy.SUMMARIES.size)
        assertEquals("advertisement", HomeRecommendTypePolicy.VALUES.first().toString())
        assertEquals("cannot_play", HomeRecommendTypePolicy.VALUES.last().toString())
        assertEquals("广告", HomeRecommendTypePolicy.LABELS.first().toString())
        assertEquals("无权查看视频", HomeRecommendTypePolicy.LABELS.last().toString())
        assertEquals("customize_home_recommend", HomeRecommendTypePolicy.UPSTREAM_KEY)
        assertEquals("roam.home.types", HomeRecommendTypePolicy.KEY)
    }

    @Test
    fun `token expansion matches the curated filterTypesMap`() {
        assertEquals(listOf("ad", "cm", "special_s", "cm_v2", "cm_v3"), HomeRecommendTypePolicy.TOKENS["advertisement"])
        assertEquals(listOf("bangumi", "special", "pgc", "anime"), HomeRecommendTypePolicy.TOKENS["bangumi"])
        assertEquals(listOf("vertical", "story", "vertical_v2"), HomeRecommendTypePolicy.TOKENS["vertical"])
        assertEquals(listOf("notify_tunnel"), HomeRecommendTypePolicy.TOKENS["notify"])
        assertEquals(listOf("ketang"), HomeRecommendTypePolicy.TOKENS["course"])
        // 17 项每项都有展开表，一项不漏
        for (v in HomeRecommendTypePolicy.VALUES) {
            assertTrue(HomeRecommendTypePolicy.TOKENS.containsKey(v.toString()))
        }
    }

    @Test
    fun `parse splits on all separators and keeps unknown tokens`() {
        assertEquals(
            setOf("live", "article"),
            HomeRecommendTypePolicy.parse("live\narticle"),
        )
        assertEquals(
            setOf("live", "banner"),
            HomeRecommendTypePolicy.parse(" live , banner "),
        )
        // 老配置直接写宿主 token：保留，别丢
        assertEquals(setOf("cm"), HomeRecommendTypePolicy.parse("cm"))
        assertTrue(HomeRecommendTypePolicy.parse(null).isEmpty())
        assertTrue(HomeRecommendTypePolicy.parse("  ").isEmpty())
    }

    @Test
    fun `expand turns values into host tokens and passes unknown through`() {
        assertEquals(
            setOf("ad", "cm", "special_s", "cm_v2", "cm_v3"),
            HomeRecommendTypePolicy.expand(setOf("advertisement")),
        )
        assertEquals(
            setOf("live", "live_v2", "bangumi", "special", "pgc", "anime"),
            HomeRecommendTypePolicy.expand(setOf("live", "bangumi")),
        )
        // 未知项原样当 token（向后兼容）
        assertEquals(setOf("cm"), HomeRecommendTypePolicy.expand(setOf("cm")))
        assertTrue(HomeRecommendTypePolicy.expand(emptySet()).isEmpty())
    }

    @Test
    fun `serialize keeps upstream order and appends unknowns`() {
        assertEquals(
            "game\nlive",
            HomeRecommendTypePolicy.serialize(setOf("live", "game")),
        )
        assertEquals("banner", HomeRecommendTypePolicy.serialize(setOf("banner")))
        // 未知 token 排序后追加在末尾
        assertEquals("live\nzzz", HomeRecommendTypePolicy.serialize(setOf("zzz", "live")))
        assertEquals("", HomeRecommendTypePolicy.serialize(emptySet()))
    }

    @Test
    fun `summary is readable and defaults to nothing hidden`() {
        val empty = HomeRecommendTypePolicy.summary("")
        assertTrue(empty.contains("未隐藏任何类型"))

        val some = HomeRecommendTypePolicy.summary("advertisement\nlive")
        assertTrue(some.contains("已隐藏 2/17"))
        assertTrue(some.contains("广告"))
        assertTrue(some.contains("直播"))

        val withUnknown = HomeRecommendTypePolicy.summary("cm")
        assertTrue(withUnknown.contains("另有 1 项自定义类型"))
    }

    @Test
    fun `expanded types drive the filter engine`() {
        // 勾「广告」→ 展开 ad/cm/special_s → 卡片 card_goto=cm 必须被过滤
        val config = HomeCardFilter.Config(
            filterTypes = HomeRecommendTypePolicy.expand(setOf("advertisement")),
        )
        val regexes = HomeCardFilter.CompiledRegexes()
        assertTrue(
            HomeCardFilter.shouldFilter(
                HomeCardFilter.CardFacts(cardGoto = "cm"), config, regexes,
            ),
        )
        assertTrue(
            HomeCardFilter.shouldFilter(
                HomeCardFilter.CardFacts(cardGoto = "special_s"), config, regexes,
            ),
        )
        // 不含 token 的普通投稿卡不受影响
        assertFalse(
            HomeCardFilter.shouldFilter(
                HomeCardFilter.CardFacts(cardGoto = "av", cardType = "small_cover_v2"), config, regexes,
            ),
        )
        // 一项都不勾 ⇒ 零动作
        val off = HomeCardFilter.Config()
        assertFalse(
            HomeCardFilter.shouldFilter(
                HomeCardFilter.CardFacts(cardGoto = "cm"), off, regexes,
            ),
        )
    }

    @Test
    fun `describe logs counts only`() {
        val d = HomeRecommendTypePolicy.describe("live\nbangumi")
        assertTrue(d.contains("hidden=2"))
        assertTrue(d.contains("tokens=6")) // live/live_v2 + bangumi/special/pgc/anime
        assertFalse(d.contains("直播"))
    }
}
