package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「需要隐藏的顶部标签」纯逻辑测试。
 *
 * 锁的是**上游那套固定 7 项的映射关系**：`customize_home_tab` 的
 * `biliroaming_home_tab_values` = `live/promo/hottopic/bangumi/movie/korea/other_tabs`，
 * 运行期在 `JSONPatch.customizeHomeTab` 里按 `tab.uri` 精确等值分到某一类再删。
 *
 * 这里刻意**不**测「用户敲了什么文本」（那一版自由文本已被用户 m03237 否掉），
 * 只测 7 项映射、解析/序列化的稳定性，以及「全勾时拒绝」由装钩层（[HomeTabAction]）负责这一点。
 */
class HomeTabPolicyTest {

    @Test
    fun `upstream anchors are pinned`() {
        // 改名会让 docs 里的对照表与审计脚本（_scratch/audit_v3.py）对不上。
        assertEquals("customize_home_tab", HomeTabPolicy.UPSTREAM_KEY)
        assertEquals("HidedHomeTab", HomeTabPolicy.UPSTREAM_PROP)
        assertEquals("roam.hide_top_tabs", HomeTabPolicy.KEY)
        assertEquals("需要隐藏的顶部标签", HomeTabPolicy.TITLE)
        assertEquals("other_tabs", HomeTabPolicy.OTHER)
    }

    @Test
    fun `seven entries align with upstream arrays`() {
        // arrays.xml 的 7 项 + 2026-10-20 用户要求追加的「新征程」（按名字匹配，无固定 uri）
        assertEquals(
            listOf("直播", "推荐", "热门", "番剧", "影视", "韩综", "新征程", "其它"),
            HomeTabPolicy.LABELS.map { it.toString() },
        )
        // values 顺序必须与 labels 一一对应
        assertEquals(
            listOf("live", "promo", "hottopic", "bangumi", "movie", "korea", "新征程", "other_tabs"),
            HomeTabPolicy.VALUES.map { it.toString() },
        )
        assertEquals(setOf("新征程"), HomeTabPolicy.NAME_MATCH_VALUES)
        // 未知 uri 不再被当「其它」删掉（2026-10-20 分区页加载失败的真因）
        assertFalse(HomeTabPolicy.shouldHideKnown("bilibili://unknown/entry", null, setOf("other_tabs")))
        assertTrue(HomeTabPolicy.shouldHideKnown(null, "新征程", setOf("新征程")))
        assertEquals(HomeTabPolicy.LABELS.size, HomeTabPolicy.VALUES.size)
    }

    @Test
    fun `uri maps to the upstream key one by one`() {
        // 逐字照抄 JSONPatch.customizeHomeTab 的 switch 分支
        assertEquals("live", HomeTabPolicy.keyOf("bilibili://live/home"))
        assertEquals("promo", HomeTabPolicy.keyOf("bilibili://pegasus/promo"))
        assertEquals("hottopic", HomeTabPolicy.keyOf("bilibili://pegasus/hottopic"))
        assertEquals("bangumi", HomeTabPolicy.keyOf("bilibili://pgc/home"))
        assertEquals("bangumi", HomeTabPolicy.keyOf("bilibili://following/home_activity_tab/6544"))
        assertEquals("movie", HomeTabPolicy.keyOf("bilibili://pgc/home?home_flow_type=2"))
        assertEquals("movie", HomeTabPolicy.keyOf("bilibili://pgc/cinema-tab"))
        assertEquals("movie", HomeTabPolicy.keyOf("bilibili://pgc/cinema_v2"))
        assertEquals("movie", HomeTabPolicy.keyOf("bilibili://following/home_activity_tab/168644"))
        assertEquals("korea", HomeTabPolicy.keyOf("bilibili://following/home_activity_tab/95636"))
        assertEquals("korea", HomeTabPolicy.keyOf("bilibili://following/home_activity_tab/163541"))
    }

    @Test
    fun `unknown and blank uris fall into other tabs`() {
        assertEquals("other_tabs", HomeTabPolicy.keyOf(null))
        assertEquals("other_tabs", HomeTabPolicy.keyOf(""))
        assertEquals("other_tabs", HomeTabPolicy.keyOf("   "))
        assertEquals("other_tabs", HomeTabPolicy.keyOf("bilibili://unknown/tab"))
        // 带 query 的 pgc/home 不会被当成 bangumi（上游是精确等值，本模块不改成 startsWith）
        assertEquals("other_tabs", HomeTabPolicy.keyOf("bilibili://pgc/home?from=1"))
    }

    @Test
    fun `parse splits sanitizes and dedupes`() {
        assertEquals(
            setOf("live", "movie"),
            HomeTabPolicy.parse("live\nmovie"),
        )
        // 逗号、中文逗号、顿号都要吃（手抄/导入配置都可能出现）
        assertEquals(
            setOf("promo", "hottopic", "korea"),
            HomeTabPolicy.parse("promo,hottopic，korea、"),
        )
        // 非法值直接丢，避免脏配置把顶部标签全删掉
        assertEquals(setOf("live"), HomeTabPolicy.parse("live\nbilibili://live/home\n0\n"))
        assertEquals(emptySet<String>(), HomeTabPolicy.parse(null))
        assertEquals(emptySet<String>(), HomeTabPolicy.parse("   "))
        // 去重
        assertEquals(setOf("live"), HomeTabPolicy.parse("live\nlive\nlive"))
    }

    @Test
    fun `serialize keeps the upstream order`() {
        // 与勾选顺序无关，输出顺序恒定，这样摘要与配置 diff 才可读
        assertEquals("live\nmovie", HomeTabPolicy.serialize(listOf("movie", "live")))
        assertEquals(
            "live\npromo\nhottopic\nbangumi\nmovie\nkorea\nother_tabs",
            HomeTabPolicy.serialize(
                listOf("other_tabs", "korea", "movie", "bangumi", "hottopic", "promo", "live"),
            ),
        )
        assertEquals("", HomeTabPolicy.serialize(emptyList()))
        // 非法值不写出去
        assertEquals("live", HomeTabPolicy.serialize(listOf("live", "bogus")))
    }

    @Test
    fun `shouldHide only matches the mapped key`() {
        val hidden = setOf("movie", "korea")
        assertTrue(HomeTabPolicy.shouldHide("bilibili://pgc/cinema-tab", hidden))
        assertTrue(HomeTabPolicy.shouldHide("bilibili://following/home_activity_tab/95636", hidden))
        assertFalse(HomeTabPolicy.shouldHide("bilibili://live/home", hidden))
        // 空配置 = 一个都不隐藏（上游默认）
        assertFalse(HomeTabPolicy.shouldHide("bilibili://live/home", emptySet()))
        // 未知 uri 归到 other_tabs，只有勾了「其它」才隐藏
        assertFalse(HomeTabPolicy.shouldHide("bilibili://whatever", hidden))
        assertTrue(HomeTabPolicy.shouldHide("bilibili://whatever", setOf("other_tabs")))
    }

    @Test
    fun `summary and describe are stable`() {
        assertEquals("未隐藏任何顶部标签（点此勾选）", HomeTabPolicy.summary(""))
        assertEquals("未隐藏任何顶部标签（点此勾选）", HomeTabPolicy.summary(null))
        assertEquals("已隐藏 2/7：影视、韩综", HomeTabPolicy.summary("movie\nkorea"))
        assertEquals("已隐藏 1/7：直播", HomeTabPolicy.summary("live"))

        assertEquals("top_tabs hidden=0 []", HomeTabPolicy.describe(""))
        // describe 走 sorted()（字典序），只记数量与取值，不记用户输入原文
        assertEquals("top_tabs hidden=2 [korea, movie]", HomeTabPolicy.describe("korea\nmovie"))
    }

    @Test
    fun `the key is whitelisted namespaced and defaults to empty`() {
        assertTrue(
            "必须在 Prefs.KEY_WHITELIST 里，否则 putLocal 会被拒",
            Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_HIDE_TOP_TABS),
        )
        assertEquals("roam.hide_top_tabs", Prefs.K_ROAM_HIDE_TOP_TABS)
        assertTrue(Prefs.K_ROAM_HIDE_TOP_TABS.startsWith("roam."))

        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(Prefs) as Map<String, Any>
        assertTrue("DEFAULTS 缺少该键", defaults.containsKey(Prefs.K_ROAM_HIDE_TOP_TABS))
        // 默认空串 = 一个都不隐藏（装上即无行为变化）
        assertEquals("", defaults[Prefs.K_ROAM_HIDE_TOP_TABS])
        // 与按 tabId 管底栏的旧键必须分开，两者的作用对象不同
        assertFalse(Prefs.K_ROAM_HIDE_TOP_TABS == Prefs.K_ADBLOCK_HOME_TABS)
    }
}
