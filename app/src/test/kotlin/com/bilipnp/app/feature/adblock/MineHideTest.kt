package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 自定义「我的」页面（`roam.mine.hide` ↔ 上游 `customize_drawer` / `hided_drawer_items`）测试。
 *
 * 上游 C0012ab L132-248：同一个标题集合匹配四处 ——
 * ①分区 `title`（命中即整块移除）②项目 `itemList[].title` ③`button.text`（命中即 `button=null`）
 * ④`liveTip.id`（命中即 `liveTip=null`）。
 *
 * 7.4.0 实测：`AccountMine.sectionListV2` 元素为 `com.bilibili.lib.homepage.mine.MenuGroup`
 * （`title`/`itemList`/`button`），`AccountMine.liveTip` 为 `AccountMine$LiveTip`（`text`/`id`/`url`）。
 */
class MineHideTest {

    // ---- 纯逻辑：隐藏集解析 ------------------------------------------------------------

    @Test
    fun parseHiddenTitlesSplitsTrimsAndDropsBlanks() {
        assertEquals(setOf("分区A", "项目1", "按钮X"), JsonHookFeature.parseHiddenTitles("分区A\n项目1, 按钮X"))
        assertEquals(setOf("甲", "乙"), JsonHookFeature.parseHiddenTitles("甲、乙"))
        assertEquals(setOf("甲", "乙"), JsonHookFeature.parseHiddenTitles(" 甲 ， 乙 "))
        assertEquals(emptySet<String>(), JsonHookFeature.parseHiddenTitles("\n\n , 、"))
        assertEquals(emptySet<String>(), JsonHookFeature.parseHiddenTitles(null))
        assertEquals(emptySet<String>(), JsonHookFeature.parseHiddenTitles(""))
    }

    @Test
    fun `parseHiddenTitlesCapsAtSixtyFour`() {
        // 2026-11-28 上限 32 → 64：与 `MineHideAction.MAX_ROWS = 64` 对齐
        // （旧值 32 会让候选列表里勾得上、存不下的项静默丢失，见 JsonHookFeature 的 KDoc）。
        val raw = (1..80).joinToString("\n") { "标题$it" }
        val parsed = JsonHookFeature.parseHiddenTitles(raw)
        assertEquals(64, parsed.size)
        assertTrue(parsed.contains("标题1"))
        assertFalse(parsed.contains("标题65"))
    }

    @Test
    fun shouldHideByTitleNeedsExactMatch() {
        assertTrue(JsonHookFeature.shouldHideByTitle("项目1", setOf("项目1")))
        assertFalse(JsonHookFeature.shouldHideByTitle("项目1", setOf("项目")))
        assertFalse(JsonHookFeature.shouldHideByTitle(null, setOf("项目1")))
        assertFalse(JsonHookFeature.shouldHideByTitle("项目1", emptySet()))
    }

    @Test
    fun kindConstantsAndKeyAreStable() {
        assertEquals("分区", JsonHookFeature.KIND_SECTION)
        assertEquals("项目", JsonHookFeature.KIND_ITEM)
        assertEquals("按钮", JsonHookFeature.KIND_BUTTON)
        assertEquals("提示条", JsonHookFeature.KIND_LIVE_TIP)
        assertEquals("roam.mine.hide", Prefs.K_ROAM_MINE_HIDE)
    }

    // ---- 真反射路径：分区 / 项目 / 按钮 / 提示条 ------------------------------------------

    @Test
    fun emptyHiddenSetChangesNothingButFillsSnapshot() {
        val section = FakeMineSection(title = "分区A", items = mutableListOf(FakeMineItem("项目1")))
        val mine = FakeMineWithTip(mutableListOf(section), FakeLiveTip("tip1"))
        assertEquals(0, JsonHookFeature.applyMineHide(mine, emptySet()))
        assertEquals(1, mine.sectionListV2.size)
        assertEquals(1, section.itemList.size)
        assertNull(JsonHookFeature.parseHiddenTitles(Prefs.string(Prefs.K_ROAM_MINE_HIDE)).firstOrNull())
        val kinds = JsonHookFeature.lastMineEntries().map { it.kind }
        assertTrue(kinds.contains(JsonHookFeature.KIND_SECTION))
        assertTrue(kinds.contains(JsonHookFeature.KIND_ITEM))
        assertTrue(kinds.contains(JsonHookFeature.KIND_LIVE_TIP))
    }

    @Test
    fun sectionTitleHitKeepsSectionAndItsItems() {
        // ★ 2026-10-21 用户三次反馈后的最终口径：分区标题命中**不删分区、不清空条目**。
        //   标题的隐藏交给渲染点（只 GONE 分区头容器 `b`），条目照常渲染 ——
        //   否则「更多服务」里的「设置」「哔哩NP」会被一起删掉，用户再也进不了模块菜单。
        val a = FakeMineSection(title = "分区A", items = mutableListOf(FakeMineItem("项目1")))
        val b = FakeMineSection(title = "分区B", items = mutableListOf(FakeMineItem("项目2")))
        val mine = FakeMineWithTip(mutableListOf(a, b))
        assertEquals(0, JsonHookFeature.applyMineHide(mine, setOf("分区A")))
        assertEquals(listOf<Any?>(a, b), mine.sectionListV2)
        assertEquals(1, a.itemList.size)
    }

    @Test
    fun itemTitleHitRemovesOnlyThatItem() {
        val section = FakeMineSection(
            title = "分区A",
            items = mutableListOf(FakeMineItem("项目1"), FakeMineItem("项目2"), FakeMineItem("项目3")),
        )
        val mine = FakeMineWithTip(mutableListOf(section))
        assertEquals(1, JsonHookFeature.applyMineHide(mine, setOf("项目2")))
        assertEquals(listOf("项目1", "项目3"), section.itemList.map { (it as FakeMineItem).title })
    }

    @Test
    fun buttonTextHitNullsButton() {
        val section = FakeMineSection(title = "分区A", button = FakeMineButton("开通大会员"))
        val mine = FakeMineWithTip(mutableListOf(section))
        assertEquals(1, JsonHookFeature.applyMineHide(mine, setOf("开通大会员")))
        assertNull(section.button)
    }

    @Test
    fun buttonTextMissKeepsButton() {
        val section = FakeMineSection(title = "分区A", button = FakeMineButton("开通大会员"))
        val mine = FakeMineWithTip(mutableListOf(section))
        assertEquals(0, JsonHookFeature.applyMineHide(mine, setOf("别的东西")))
        assertTrue(section.button is FakeMineButton)
    }

    @Test
    fun liveTipIdHitNullsLiveTip() {
        val mine = FakeMineWithTip(mutableListOf(FakeMineSection(title = "分区A")), FakeLiveTip("tip1"))
        assertEquals(1, JsonHookFeature.applyMineHide(mine, setOf("tip1")))
        assertNull(mine.liveTip)
    }

    @Test
    fun multipleHitsCountEveryRemoval() {
        val a = FakeMineSection(
            title = "分区A",
            items = mutableListOf(FakeMineItem("项目1"), FakeMineItem("项目2")),
            button = FakeMineButton("按钮X"),
        )
        val b = FakeMineSection(title = "分区B", items = mutableListOf(FakeMineItem("项目3")))
        val mine = FakeMineWithTip(mutableListOf(a, b), FakeLiveTip("tip1"))
        // 命中：项目2（1）+ 按钮X（1）+ tip1（1）= 3
        // 分区B 标题命中不计改动（标题由渲染点隐藏，数据面不删分区）
        assertEquals(3, JsonHookFeature.applyMineHide(mine, setOf("项目2", "按钮X", "分区B", "tip1")))
        assertEquals(listOf<Any?>(a, b), mine.sectionListV2)
        assertEquals(listOf("项目1"), a.itemList.map { (it as FakeMineItem).title })
        assertNull(a.button)
        assertNull(mine.liveTip)
    }

    @Test
    fun toleratesMissingStructure() {
        assertEquals(0, JsonHookFeature.applyMineHide(Any(), setOf("项目1")))
        assertEquals(0, JsonHookFeature.applyMineHide(FakeMineWithTip(mutableListOf()), setOf("项目1")))
        // sectionListV2 含 null 元素：跳过而非抛出
        val section = FakeMineSection(title = "分区A")
        val mine = FakeMineWithTip(mutableListOf(null, section))
        assertEquals(0, JsonHookFeature.applyMineHide(mine, setOf("别的东西")))
        assertTrue(mine.sectionListV2.contains(section))
    }

    // ---- 夹具（与 7.4.0 同形：公字段 + 可变列表） ----------------------------------------

    class FakeMineItem(@JvmField var title: String = "项目")

    class FakeMineButton(
        @JvmField var text: String = "按钮",
        @JvmField var jumpUrl: String = "bilibili://x",
    )

    class FakeLiveTip(@JvmField var id: String = "tip", @JvmField var text: String = "提示")

    class FakeMineSection(
        @JvmField var title: String = "分区",
        items: MutableList<Any?> = ArrayList(),
        @JvmField var button: Any? = null,
    ) {
        @JvmField var itemList: MutableList<Any?> = items
    }

    class FakeMineWithTip(
        @JvmField var sectionListV2: MutableList<Any?>,
        @JvmField var liveTip: Any? = null,
    )
}
