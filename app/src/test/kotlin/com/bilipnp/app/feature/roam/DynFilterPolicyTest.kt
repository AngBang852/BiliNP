package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「关注页」两项过滤的纯逻辑单测（2026-10-22 用户定案后只剩这两项）。
 *
 * 上游依据：`patches/protobuf/hooks/DynListBase.kt#getToRemoveIdxList`
 * （类型按 `item.cardTypeValue` 判定、关键词按 `moduleDesc.text` / `extend.origDescList` 文本判定）。
 * 类型表来自上游 `settings-xml/arrays.xml` 的 `biliroaming_dynamic_type_entries/_values`。
 */
class DynFilterPolicyTest {

    // ---- 类型表契约（与上游 arrays.xml 逐字对齐） -------------------------------------

    @Test
    fun `type table size matches upstream arrays`() {
        assertEquals(26, DynFilterPolicy.TYPE_LABELS.size)
        assertEquals(26, DynFilterPolicy.TYPE_VALUES.size)
    }

    @Test
    fun `type values match upstream order`() {
        // 上游 values 顺序（注意 14 在 4 之后、21 在 17 之后、18..20 在 21 之后）
        assertEquals(
            listOf(1, 2, 3, 4, 14, 5, 6, 7, 8, 9, 10, 11, 12, 13, 15, 16, 17, 21, 18, 19, 20, 22, 23, 24, 25, 26),
            DynFilterPolicy.TYPE_VALUES,
        )
    }

    @Test
    fun `type labels spot check`() {
        assertEquals("转发", DynFilterPolicy.labelOf(1))
        assertEquals("投稿视频", DynFilterPolicy.labelOf(2))
        assertEquals("付费内容 2", DynFilterPolicy.labelOf(14))
        assertEquals("直播", DynFilterPolicy.labelOf(12))
        assertEquals("广告", DynFilterPolicy.labelOf(15))
        assertEquals("新订阅", DynFilterPolicy.labelOf(21))
        assertEquals("通知", DynFilterPolicy.labelOf(26))
        assertNull(DynFilterPolicy.labelOf(999))
    }

    // ---- 解析 / 序列化 ---------------------------------------------------------------

    @Test
    fun `parse types accepts separators and drops junk`() {
        assertEquals(setOf(1, 12, 26), DynFilterPolicy.parseTypes("1,12\n26"))
        assertEquals(setOf(1, 12), DynFilterPolicy.parseTypes("1、12"))
        assertEquals(setOf(2), DynFilterPolicy.parseTypes(" 2 ， abc "))
        assertEquals(emptySet<Int>(), DynFilterPolicy.parseTypes(""))
        assertEquals(emptySet<Int>(), DynFilterPolicy.parseTypes(null))
    }

    @Test
    fun `serialize types keeps upstream order and round trips`() {
        assertEquals("1,12,26", DynFilterPolicy.serializeTypes(setOf(26, 1, 12)))
        val picked = setOf(2, 21, 5)
        assertEquals(picked, DynFilterPolicy.parseTypes(DynFilterPolicy.serializeTypes(picked)))
    }

    // ---- 判定 -----------------------------------------------------------------------

    @Test
    fun `type filter only fires on picked values`() {
        val picked = setOf(1, 12)
        assertTrue(DynFilterPolicy.shouldFilterByType(1, picked))
        assertTrue(DynFilterPolicy.shouldFilterByType(12, picked))
        assertFalse(DynFilterPolicy.shouldFilterByType(2, picked))
        assertFalse("没勾任何类型 = 不过滤", DynFilterPolicy.shouldFilterByType(1, emptySet()))
    }

    @Test
    fun `keyword filter substring and regex modes`() {
        val kw = setOf("抽奖", "广告")
        assertTrue(DynFilterPolicy.shouldFilterByKeyword("今天有个抽奖活动", kw, false))
        assertTrue("忽略大小写", DynFilterPolicy.shouldFilterByKeyword("AD钙奶", setOf("ad"), false))
        assertFalse(DynFilterPolicy.shouldFilterByKeyword("普通动态", kw, false))
        assertFalse(DynFilterPolicy.shouldFilterByKeyword(null, kw, false))
        assertFalse(DynFilterPolicy.shouldFilterByKeyword("随便", emptySet(), false))
        // 正则模式
        assertTrue(DynFilterPolicy.shouldFilterByKeyword("第 123 期", setOf("\\d{3}"), true))
        assertFalse(DynFilterPolicy.shouldFilterByKeyword("第 12 期", setOf("\\d{3}"), true))
    }

    @Test
    fun `keyword parse trims blanks and caps at 64`() {
        assertEquals(setOf("A", "B"), DynFilterPolicy.parseKeywords(" A \n\n B \n"))
        assertEquals(emptySet<String>(), DynFilterPolicy.parseKeywords("   \n  "))
        val many = (1..80).joinToString("\n") { "kw$it" }
        assertEquals(64, DynFilterPolicy.parseKeywords(many).size)
    }

    // ---- 键契约 ---------------------------------------------------------------------

    @Test
    fun `dyn keys are whitelisted with expected defaults`() {
        assertEquals("roam.dyn.types", Prefs.K_ROAM_DYN_TYPES)
        assertEquals("roam.dyn.keywords", Prefs.K_ROAM_DYN_KEYWORDS)
        assertEquals("roam.dyn.regex", Prefs.K_ROAM_DYN_REGEX)
        for (k in listOf(Prefs.K_ROAM_DYN_TYPES, Prefs.K_ROAM_DYN_KEYWORDS, Prefs.K_ROAM_DYN_REGEX)) {
            assertTrue("$k 必须在白名单里", Prefs.KEY_WHITELIST.contains(k))
        }
    }

    @Test
    fun `removed dyn keys are gone`() {
        // 2026-10-22 用户要求：除「按类型过滤」「按关键词过滤」外的动态开关整块删除。
        val removed = listOf(
            "roam.dyn.rm_blocked", "roam.dyn.rm_adlink", "roam.dyn.rm_up_reservation",
            "roam.dyn.rm_cm", "roam.dyn.rm_story", "roam.dyn.prefer_video_tab",
            "roam.dyn.purify_city", "roam.dyn.purify_campus", "roam.dyn.rm_topic_all",
            "roam.dyn.rm_up_all", "roam.dyn.rm_up_video", "roam.dyn.force_old_tab",
            "roam.dyn.no_up_recall",
        )
        for (k in removed) {
            assertFalse("$k 应已下线", Prefs.KEY_WHITELIST.contains(k))
        }
    }

    @Test
    fun `menu titles match user wording`() {
        assertEquals("按类型过滤", DynFilterPolicy.TYPE_TITLE)
        assertEquals("按关键词过滤", DynFilterPolicy.KEYWORD_TITLE)
    }

    // ---- 区间过滤（照「首页 → 过滤推荐内容」铺开，2026-10-22） -------------------------

    @Test
    fun `range keys follow home filter shape`() {
        assertEquals("roam.dyn.dur_filter", DynFilterPolicy.KEY_DUR_FILTER)
        assertEquals("roam.dyn.dur_range", DynFilterPolicy.KEY_DUR_RANGE)
        assertEquals("roam.dyn.play_filter", DynFilterPolicy.KEY_PLAY_FILTER)
        assertEquals("roam.dyn.play_range", DynFilterPolicy.KEY_PLAY_RANGE)
        assertEquals("roam.dyn.comment_filter", DynFilterPolicy.KEY_COMMENT_FILTER)
        assertEquals("roam.dyn.comment_range", DynFilterPolicy.KEY_COMMENT_RANGE)
        assertEquals("roam.dyn.like_filter", DynFilterPolicy.KEY_LIKE_FILTER)
        assertEquals("roam.dyn.like_range", DynFilterPolicy.KEY_LIKE_RANGE)
        assertEquals("roam.dyn.types_enabled", DynFilterPolicy.KEY_TYPES_ENABLED)
        // 三道区间按「时长 / 播放量 / 评论数」的顺序，与判定取值顺序一致
        assertEquals(
            listOf(
                DynFilterPolicy.KEY_DUR_FILTER, DynFilterPolicy.KEY_PLAY_FILTER,
                DynFilterPolicy.KEY_COMMENT_FILTER, DynFilterPolicy.KEY_LIKE_FILTER,
            ),
            DynFilterPolicy.RANGE_KEYS.map { it.first },
        )
    }

    @Test
    fun `range filter drops values outside and keeps unknowns`() {
        val ranges = listOf(
            HomeRangeFilter.parse("60-600"), // 时长 60~600 秒
            HomeRangeFilter.parse("1000-"),  // 播放 ≥1000
            null,                            // 评论不限
            HomeRangeFilter.parse("50-"),    // 点赞 ≥50
        )
        // 全部落在区间内 → 不过滤
        assertFalse(DynFilterPolicy.shouldFilterByRange(listOf(120L, 5000L, 3L, 100L), ranges))
        // 时长太短 → 过滤
        assertTrue(DynFilterPolicy.shouldFilterByRange(listOf(10L, 5000L, 3L, 100L), ranges))
        // 播放不够 → 过滤
        assertTrue(DynFilterPolicy.shouldFilterByRange(listOf(120L, 10L, 3L, 100L), ranges))
        // 数值读不出来 → 不参与判定（宁漏勿误杀）
        assertFalse(DynFilterPolicy.shouldFilterByRange(listOf(null, null, null, null), ranges))
        assertFalse(DynFilterPolicy.shouldFilterByRange(listOf(-1L, -1L, -1L, -1L), ranges))
        // 三道全不限 → 永不过滤
        assertFalse(DynFilterPolicy.shouldFilterByRange(listOf(1L, 1L, 1L, 1L), listOf(null, null, null, null)))
    }

    @Test
    fun `new dyn keys are whitelisted with sane defaults`() {
        // 关键词四组是**子页四个输入项**（2026-10-22 用户：按关键词过滤不带开关）
        assertTrue(Prefs.KEY_WHITELIST.contains(DynFilterPolicy.KEY_TYPES_ENABLED))
        for ((switchKey, rangeKey, _) in DynFilterPolicy.RANGE_KEYS) {
            assertTrue("$switchKey 必须在白名单", Prefs.KEY_WHITELIST.contains(switchKey))
            assertTrue("$rangeKey 必须在白名单", Prefs.KEY_WHITELIST.contains(rangeKey))
        }
    }

    @Test
    fun `like range filters low like counts`() {
        // 2026-10-22 用户新增「按点赞数过滤」——只保留 ≥100 赞。
        val ranges = listOf(
            null, null, null, HomeRangeFilter.parse("100-"),
        )
        assertFalse(DynFilterPolicy.shouldFilterByRange(listOf(60L, 1000L, 5L, 500L), ranges))
        assertTrue(DynFilterPolicy.shouldFilterByRange(listOf(60L, 1000L, 5L, 10L), ranges))
        // 点赞读不到（-1）→ 不参与
        assertFalse(DynFilterPolicy.shouldFilterByRange(listOf(60L, 1000L, 5L, -1L), ranges))
    }

    // ---- 关键词四组（内容 / UP主名 / UID / 话题），2026-10-22 ----------------------

    @Test
    fun `keyword rules cover four groups`() {
        val rules = DynFilterPolicy.KeywordRules(
            content = setOf("抽奖"),
            up = setOf("某UP"),
            uid = setOf("12345"),
            topic = setOf("话题"),
            contentRegex = false,
        )
        assertFalse(rules.isEmpty)
        assertTrue(DynFilterPolicy.shouldFilterByKeywords(rules, "今晚抽奖", null, null, null))
        assertTrue(DynFilterPolicy.shouldFilterByKeywords(rules, null, "某UP", null, null))
        assertTrue(DynFilterPolicy.shouldFilterByKeywords(rules, null, null, 12345L, null))
        assertTrue(DynFilterPolicy.shouldFilterByKeywords(rules, null, null, null, "热门话题榜"))
        assertFalse(
            // 注意：话题是「包含」匹配，所以这里不能写「别的话题」（它含「话题」）
            DynFilterPolicy.shouldFilterByKeywords(rules, "普通动态", "别的UP", 999L, "别的领域"),
        )
    }

    @Test
    fun `empty keyword rules never filter`() {
        val rules = DynFilterPolicy.KeywordRules()
        assertTrue(rules.isEmpty)
        assertFalse(DynFilterPolicy.shouldFilterByKeywords(rules, "任意文本", "任意UP", 1L, "任意话题"))
    }

    @Test
    fun `up name matches exactly while topic matches by contains`() {
        val rules = DynFilterPolicy.KeywordRules(up = setOf("张三"), topic = setOf("原神"))
        assertTrue(DynFilterPolicy.shouldFilterByKeywords(rules, null, "张三", null, null))
        assertFalse("UP 主名是全等", DynFilterPolicy.shouldFilterByKeywords(rules, null, "张三丰", null, null))
        assertTrue(DynFilterPolicy.shouldFilterByKeywords(rules, null, null, null, "原神4.0版本"))
    }

    @Test
    fun `four keyword keys are whitelisted`() {
        for (k in DynFilterPolicy.KEYWORD_KEYS) {
            assertTrue("$k 必须在白名单", Prefs.KEY_WHITELIST.contains(k))
        }
        assertEquals(
            listOf("roam.dyn.keywords", "roam.dyn.up", "roam.dyn.uid", "roam.dyn.topic"),
            DynFilterPolicy.KEYWORD_KEYS,
        )
    }
}
