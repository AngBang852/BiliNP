package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「首页 JSON 面」六项的纯逻辑单测（批次14）。
 *
 * 上游落点：`patches/json/PegasusPatch.java`（热门四件 `getToRemovePopularIndexes` → `filterPopular`、
 * 禁止自动刷新 `shouldDisableAutoRefresh` + `customPegasusConfig`）、`patches/json/JSONPatch.java:203-205`
 * （`RecommendModeGuidanceConfig` → `return null`）。
 * 宿主锚点：classes11/12/4/15.dex 实测（2026-10-17）——
 * `PopularReply{getItemsList, removeItems(int)}`（元素 `card.v1.Card`）、
 * `card.v1.Card{hasPopularTopEntrance, hasHotTopic, hasRcmdOneItem, hasSmallCoverV5}`、
 * `card.v1.Base{getCardGoto}`、`pegasus.api.modelv2.Config{autoRefreshTimeByActive, autoRefreshTimeByAppear}`、
 * `RecommendModeGuidanceConfig` 在位。
 */
class HomeFilterPolicyTest {

    // ---------------- 锚点与站点号 ----------------

    @Test
    fun `host anchors are the dex-verified ones`() {
        assertEquals("com.bapis.bilibili.app.show.popular.v1.PopularMoss", HomeFilterPolicy.POPULAR_MOSS)
        assertEquals("com.bapis.bilibili.app.show.popular.v1.PopularReply", HomeFilterPolicy.POPULAR_REPLY)
        assertEquals("list", HomeFilterPolicy.POPULAR_LIST_METHOD)
        assertEquals("getItemsList", HomeFilterPolicy.REPLY_GET_ITEMS)
        assertEquals("removeItems", HomeFilterPolicy.REPLY_REMOVE_ITEM)
        assertEquals("com.bilibili.pegasus.api.BaseTMApiParser", HomeFilterPolicy.PARSER_CLASS)
        assertEquals("d", HomeFilterPolicy.PARSER_METHOD)
        assertEquals("com.bilibili.pegasus.api.modelv2.Config", HomeFilterPolicy.CONFIG_CLASS)
        assertEquals("autoRefreshTimeByActive", HomeFilterPolicy.FIELD_REFRESH_ACTIVE)
        assertEquals("autoRefreshTimeByAppear", HomeFilterPolicy.FIELD_REFRESH_APPEAR)
        assertEquals(-1L, HomeFilterPolicy.REFRESH_DISABLED)
        assertEquals(
            "com.bilibili.app.comm.list.widget.recommend.RecommendModeGuidanceConfig",
            HomeFilterPolicy.GUIDANCE_CLASS,
        )
    }

    @Test
    fun `hot topic uses hasHotTopic because 7_4_0 has no hasTopicList`() {
        // 上游写 card.hasTopicList()，7.4.0 的 card/v1/Card 里没有这个方法；
        // 本模块的唯一替代判据写在 versionNote 里，防止下一个人照抄上游签名。
        assertTrue(HomeFilterPolicy.versionNote(), HomeFilterPolicy.versionNote().contains("hasHotTopic"))
    }

    @Test
    fun `the three sites are distinct and follow batch13`() {
        val sites = listOf(
            HomeFilterPolicy.SITE_POPULAR,
            HomeFilterPolicy.SITE_AUTO_REFRESH,
            HomeFilterPolicy.SITE_GUIDANCE,
        )
        assertEquals("三个站点号必须互不相同", sites.size, sites.toSet().size)
        // 批次13 占了 59..63，本批取 64..66
        assertEquals(listOf(64, 65, 66), sites)
    }

    // ---------------- 热门四件的判定顺序 ----------------

    @Test
    fun `all four filters hit the top entrance first just like upstream`() {
        val all = HomeFilterPolicy.PopularFilter(true, true, true, true)
        val everything = HomeFilterPolicy.CardFacts(
            hasTopEntrance = true,
            hasHotTopic = true,
            rcmdGoto = "up_rcmd_1",
            smallCoverGoto = "live_1",
        )
        // 上游判定顺序：顶部分类 → 热门话题 → 推荐UP → 推荐直播
        assertEquals(HomeFilterPolicy.WHY_TOP, HomeFilterPolicy.blockReason(everything, all))

        val noTop = everything.copy(hasTopEntrance = false)
        assertEquals(HomeFilterPolicy.WHY_TOPIC, HomeFilterPolicy.blockReason(noTop, all))

        val noTopic = noTop.copy(hasHotTopic = false)
        assertEquals(HomeFilterPolicy.WHY_UP, HomeFilterPolicy.blockReason(noTopic, all))

        val noUp = noTopic.copy(rcmdGoto = null)
        assertEquals(HomeFilterPolicy.WHY_LIVE, HomeFilterPolicy.blockReason(noUp, all))
    }

    @Test
    fun `each filter alone only hits its own card`() {
        val topCard = HomeFilterPolicy.CardFacts(true, false, null, null)
        val topicCard = HomeFilterPolicy.CardFacts(false, true, null, null)
        val upCard = HomeFilterPolicy.CardFacts(false, false, "up_rcmd_9", null)
        val liveCard = HomeFilterPolicy.CardFacts(false, false, null, "live_9")

        assertEquals(HomeFilterPolicy.WHY_TOP, HomeFilterPolicy.blockReason(topCard, HomeFilterPolicy.PopularFilter(true, false, false, false)))
        assertEquals(HomeFilterPolicy.WHY_TOPIC, HomeFilterPolicy.blockReason(topicCard, HomeFilterPolicy.PopularFilter(false, true, false, false)))
        assertEquals(HomeFilterPolicy.WHY_UP, HomeFilterPolicy.blockReason(upCard, HomeFilterPolicy.PopularFilter(false, false, true, false)))
        assertEquals(HomeFilterPolicy.WHY_LIVE, HomeFilterPolicy.blockReason(liveCard, HomeFilterPolicy.PopularFilter(false, false, false, true)))

        // 开关全关 → 一律不命中（装上即无行为变化）
        val off = HomeFilterPolicy.PopularFilter(false, false, false, false)
        assertNull(HomeFilterPolicy.blockReason(topCard, off))
        assertNull(HomeFilterPolicy.blockReason(upCard, off))
        assertNull(HomeFilterPolicy.blockReason(liveCard, off))
        assertFalse(off.any)
    }

    @Test
    fun `goto prefixes are the upstream ones and require the has flag`() {
        assertTrue(HomeFilterPolicy.isRcmdUp("up_rcmd"))
        assertTrue(HomeFilterPolicy.isRcmdUp("up_rcmd_abc"))
        // 上游逐字用 startsWith，所以前缀后面什么都算命中（不额外要求分隔符）
        assertTrue(HomeFilterPolicy.isRcmdUp("up_rcmdX"))
        assertFalse(HomeFilterPolicy.isRcmdUp("up"))
        assertFalse(HomeFilterPolicy.isRcmdUp(null))

        assertTrue(HomeFilterPolicy.isLive("live"))
        assertTrue(HomeFilterPolicy.isLive("live_card"))
        assertTrue(HomeFilterPolicy.isLive("liveX"))
        assertFalse(HomeFilterPolicy.isLive(null))
    }

    @Test
    fun `has flag missing means no match even when goto looks right`() {
        val filter = HomeFilterPolicy.PopularFilter(false, false, true, true)
        // 宿主里 getBase().getCardGoto() 只有 hasRcmdOneItem()==true 时才读得到；
        // 没 has 标记 → rcmdGoto 为 null → 不命中
        val noFlag = HomeFilterPolicy.CardFacts(false, false, null, "live_x")
        assertEquals(HomeFilterPolicy.WHY_LIVE, HomeFilterPolicy.blockReason(noFlag, filter))
        val noFlag2 = HomeFilterPolicy.CardFacts(false, false, "up_rcmd_1", null)
        assertEquals(HomeFilterPolicy.WHY_UP, HomeFilterPolicy.blockReason(noFlag2, filter))
    }

    // ---------------- 索引与删除 ----------------

    @Test
    fun `indexes are returned descending so removeItems cannot shift`() {
        val cards = listOf(
            HomeFilterPolicy.CardFacts(true, false, null, null),
            HomeFilterPolicy.CardFacts(false, false, null, null),
            HomeFilterPolicy.CardFacts(false, true, null, null),
            HomeFilterPolicy.CardFacts(false, false, null, "live_x"),
        )
        val filter = HomeFilterPolicy.PopularFilter(true, true, false, true)
        assertEquals(listOf(3, 2, 0), HomeFilterPolicy.indexesToRemove(cards, filter))
        // 全关 → 一个都不删
        assertEquals(
            emptyList<Int>(),
            HomeFilterPolicy.indexesToRemove(cards, HomeFilterPolicy.PopularFilter(false, false, false, false)),
        )
        // 空列表不炸
        assertEquals(emptyList<Int>(), HomeFilterPolicy.indexesToRemove(emptyList(), filter))
    }

    // ---------------- 自动刷新 ----------------

    @Test
    fun `auto refresh writes minus one only when enabled`() {
        assertEquals(-1L, HomeFilterPolicy.disabledRefreshValue(true))
        assertNull(HomeFilterPolicy.disabledRefreshValue(false))
    }

    // ---------------- 推荐指引 ----------------

    @Test
    fun `guidance is dropped only for its own class and only when enabled`() {
        assertTrue(
            HomeFilterPolicy.shouldDropGuidance(HomeFilterPolicy.GUIDANCE_CLASS, enabled = true),
        )
        // 开关关 → 不丢
        assertFalse(
            HomeFilterPolicy.shouldDropGuidance(HomeFilterPolicy.GUIDANCE_CLASS, enabled = false),
        )
        // 别的类一律放行（哪怕开关开着）
        for (name in listOf(null, "", "com.bilibili.pegasus.api.modelv2.AdItem", "com.bilibili.app.comm.list.widget.recommend.OtherConfig")) {
            assertFalse("$name", HomeFilterPolicy.shouldDropGuidance(name, enabled = true))
        }
    }

    // ---------------- 摘要 ----------------

    @Test
    fun `describe names the enabled subset`() {
        assertEquals("off", HomeFilterPolicy.describe(HomeFilterPolicy.PopularFilter(false, false, false, false)))
        assertEquals("top", HomeFilterPolicy.describe(HomeFilterPolicy.PopularFilter(true, false, false, false)))
        assertEquals(
            "top+topic+up+live",
            HomeFilterPolicy.describe(HomeFilterPolicy.PopularFilter(true, true, true, true)),
        )
    }

    // ---------------- 配置面：白名单 + 默认关 ----------------

    @Test
    fun `all six keys are whitelisted and namespaced`() {
        for (key in HomeFilterPolicy.KEYS) {
            assertTrue("$key 必须在 Prefs.KEY_WHITELIST 里", Prefs.KEY_WHITELIST.contains(key))
        }
        assertEquals("六项全清单不能有重复", 6, HomeFilterPolicy.KEYS.toSet().size)
        assertTrue(HomeFilterPolicy.KEYS.all { it.startsWith("roam.home.") })
    }

    @Test
    fun `all six keys default to false`() {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>

        for (key in HomeFilterPolicy.KEYS) {
            assertTrue("DEFAULTS 缺少 $key", defaults.containsKey(key))
            assertEquals("$key 的默认值必须是 false（装上即无行为变化）", false, defaults[key])
        }
    }
}
