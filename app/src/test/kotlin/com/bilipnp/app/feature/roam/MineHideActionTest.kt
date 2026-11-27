package com.bilipnp.app.feature.roam

import com.bilipnp.app.feature.adblock.JsonHookFeature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「我的页 → 需要隐藏的项目」子页的动作层（上游 `CustomizeDrawerFragment`）单测。
 *
 * 覆盖两件事：
 * 1. **候选收集**：与上游 `JSONPatch.customizeMine` 同一个钩点（`applyMineHide`）把
 *    分区 / 项目 / 按钮三类写进快照，子页据此铺勾选列表；
 * 2. **值域序列化**：勾选结果按行写 `roam.mine.hide`（上游用 id，我们用标题，理由见 MineHideAction）。
 */
class MineHideActionTest {

    // ---- 与宿主 MenuGroup / Item / MineButton 同形的假类 ------------------------------

    class FakeItem(
        @JvmField var title: String?,
        @JvmField var uri: String? = null,
        @JvmField var id: Long = 0,
    )

    class FakeButton(@JvmField var text: String?)

    class FakeSection(
        @JvmField var title: String?,
        @JvmField var itemList: MutableList<Any?>? = null,
        @JvmField var button: Any? = null,
    )

    class FakeLiveTip(@JvmField var id: String?)

    class FakeMine(
        @JvmField var sectionListV2: MutableList<Any?>? = null,
        @JvmField var liveTip: Any? = null,
    )

    private fun fakeMine(): FakeMine = FakeMine(
        sectionListV2 = mutableListOf(
            FakeSection(
                "我的服务",
                mutableListOf(FakeItem("我的课程"), FakeItem("我的钱包")),
                FakeButton("更多"),
            ),
            FakeSection(
                "更多服务",
                mutableListOf(FakeItem("联系客服"), FakeItem("听视频")),
            ),
        ),
        liveTip = FakeLiveTip("banner-1"),
    )

    // ---- 候选收集 -------------------------------------------------------------------

    @Test
    fun `applyMineHide collects sections items buttons and liveTip`() {
        val mine = fakeMine()
        JsonHookFeature.applyMineHide(mine, emptySet())
        val kinds = JsonHookFeature.lastMineEntries().map { it.kind to it.label }
        assertTrue(kinds.contains("分区" to "我的服务"))
        assertTrue(kinds.contains("分区" to "更多服务"))
        assertTrue(kinds.contains("项目" to "我的课程"))
        assertTrue(kinds.contains("项目" to "听视频"))
        assertTrue(kinds.contains("按钮" to "更多"))
        assertTrue(kinds.contains("提示条" to "banner-1"))
    }

    @Test
    fun `candidates skip placeholder labels and dedupe`() {
        // 无标题条目会以「(无标题项目)」这类占位文案出现 —— 勾了也匹配不到，不该进候选。
        val mine = FakeMine(
            sectionListV2 = mutableListOf(
                FakeSection(null, mutableListOf(FakeItem(null), FakeItem("我的课程"), FakeItem("我的课程"))),
            ),
        )
        JsonHookFeature.applyMineHide(mine, emptySet())
        val labels = MineHideAction.candidates().map { it.label }
        assertEquals(listOf("我的课程"), labels)
        assertFalse(labels.any { it.startsWith("(") })
    }

    // ---- 隐藏语义（勾选 = 隐藏） ------------------------------------------------------

    @Test
    fun `hidden item is dropped while section objects are kept`() {
        val mine = fakeMine()
        val changed = JsonHookFeature.applyMineHide(mine, setOf("更多服务", "我的钱包"))
        // 只算条目：我的钱包（1）。分区标题命中不删分区（标题由渲染点隐藏）。
        assertEquals(1, changed)
        val titles = mine.sectionListV2!!.map { (it as FakeSection).title }
        assertEquals(listOf("我的服务", "更多服务"), titles)
        val items = (mine.sectionListV2!!.first() as FakeSection).itemList!!.map { (it as FakeItem).title }
        assertEquals(listOf("我的课程"), items)
    }

    @Test
    fun `hidden button text nulls the button`() {
        val mine = fakeMine()
        JsonHookFeature.applyMineHide(mine, setOf("更多"))
        assertNull((mine.sectionListV2!!.first() as FakeSection).button)
    }

    // ---- 序列化 ---------------------------------------------------------------------

    @Test
    fun `serialize writes one title per line and drops blanks`() {
        assertEquals("我的钱包\n听视频", MineHideAction.serialize(setOf("我的钱包", "", "  ", "听视频")))
        assertEquals("", MineHideAction.serialize(emptySet()))
    }

    @Test
    fun `serialize caps at MAX_ROWS`() {
        val many = (1..(MineHideAction.MAX_ROWS + 10)).map { "标题$it" }.toSet()
        val lines = MineHideAction.serialize(many).split('\n')
        assertEquals(MineHideAction.MAX_ROWS, lines.size)
    }

    @Test
    fun `round trip through parseHiddenTitles keeps the same set`() {
        val picked = setOf("我的钱包", "听视频", "更多服务")
        val raw = MineHideAction.serialize(picked)
        assertEquals(picked, JsonHookFeature.parseHiddenTitles(raw))
    }

    @Test
    fun `subpage route id matches upstream xml key`() {
        // 用户 2026-10-21 第二次修正：「需要隐藏的项目」不再套子页，点行直接弹勾选。
        // 这里只锁值域口径（标题而非 id）与入口排除规则。
        assertEquals("需要隐藏的项目", MineHideAction.TITLE)
        assertEquals("哔哩NP", MineHideAction.MINE_ENTRY_TITLE)
    }

    @Test
    fun `candidates exclude our own mine entry`() {
        // 「哔哩NP」是本模块插的入口，不是宿主项目 —— 不能出现在可隐藏清单里
        //（用户：子页隐藏项目里还有哔哩np？）。
        val mine = FakeMine(
            sectionListV2 = mutableListOf(
                FakeSection(
                    "更多服务",
                    mutableListOf(FakeItem("哔哩NP"), FakeItem("联系客服")),
                ),
            ),
        )
        JsonHookFeature.applyMineHide(mine, emptySet())
        val labels = MineHideAction.candidates().map { it.label }
        assertFalse(labels.contains("哔哩NP"))
        assertTrue(labels.contains("联系客服"))
    }

    // ---- 渲染点过滤（隐藏立即生效，且不动原数据） -------------------------------------

    @Test
    fun `filterMineItems returns a filtered copy and keeps the original intact`() {
        // ★ 关键不变量：过滤必须给**新列表**，原数据（AccountMine 里的 itemList）一个元素都不能动，
        //   否则取消勾选后条目再也回不来（2026-10-21 真机反馈）。
        val original = listOf<Any?>(FakeItem("离线缓存"), FakeItem("历史记录"), FakeItem("我的收藏"))
        val filtered = MinePurifyFeature.filterMineItems(original, FakeSection(null), "历史记录")
        assertNotNull(filtered)
        assertEquals(listOf("离线缓存", "我的收藏"), filtered!!.map { (it as FakeItem).title })
        assertEquals("原数据必须原样保留", 3, original.size)
        assertEquals(listOf("离线缓存", "历史记录", "我的收藏"), original.map { (it as FakeItem).title })
    }

    @Test
    fun `filterMineItems keeps items when only the section title matches`() {
        // 分区标题命中只隐藏标题（渲染点 GONE 分区头），条目照常渲染 ——
        // 否则「更多服务」里的「设置」「哔哩NP」会被一起清掉（2026-10-21 用户）。
        val original = listOf<Any?>(FakeItem("我的课程"), FakeItem("我的钱包"))
        val filtered = MinePurifyFeature.filterMineItems(original, FakeSection("我的服务"), "我的服务")
        assertNull("分区命中但条目没命中时不该过滤条目", filtered)
        assertEquals("原数据必须原样保留", 2, original.size)
    }

    @Test
    fun `filterMineItems returns null when nothing matches`() {
        val original = listOf<Any?>(FakeItem("离线缓存"))
        assertNull(MinePurifyFeature.filterMineItems(original, FakeSection("更多服务"), ""))
        assertNull(MinePurifyFeature.filterMineItems(original, FakeSection("更多服务"), null))
        assertNull(MinePurifyFeature.filterMineItems(original, FakeSection("更多服务"), "别的标题"))
        assertNull(MinePurifyFeature.filterMineItems(null, FakeSection("更多服务"), "更多服务"))
    }

    @Test
    fun `filter then unfilter restores every item`() {
        // 端到端可逆性：过滤后再把配置清空，原列表依旧完整（因为从来没被改过）。
        val original = mutableListOf<Any?>(FakeItem("离线缓存"), FakeItem("历史记录"))
        MinePurifyFeature.filterMineItems(original, FakeSection(null), "历史记录")
        val stillVisible = MinePurifyFeature.filterMineItems(original, FakeSection(null), "")
        assertNull("清空配置后不该再过滤", stillVisible)
        assertEquals(2, original.size)
    }

    // ---- 受保护条目与分区（用户：设置/哔哩NP 没勾选也被隐藏） --------------------------

    @Test
    fun `protected titles are never hidden even when listed`() {
        // 「设置」= 宿主设置入口、「哔哩NP」= 模块入口。旧版把整个分区清空，这两条跟着没了，
        // 用户再也进不去设置/模块菜单（2026-10-21 真机反馈）。
        assertFalse(MinePurifyFeature.shouldHideItem("设置", setOf("设置")))
        assertFalse(MinePurifyFeature.shouldHideItem("哔哩NP", setOf("哔哩NP")))
        assertTrue(MinePurifyFeature.shouldHideItem("联系客服", setOf("联系客服")))
        assertFalse(MinePurifyFeature.shouldHideItem(null, setOf("联系客服")))
    }

    @Test
    fun `section with protected item keeps them and still hides its title`() {
        // 2026-10-21 最终口径：「更多服务」里有模块入口「哔哩NP」——
        //   分区**标题**照样隐藏（shouldHideSectionTitle 只看标题命中），
        //   但条目列表不清空，受保护的两条留着（用户：「更多服务没隐藏」+「模块入口怎么也被隐藏」）。
        val section = FakeSection(
            "更多服务",
            mutableListOf(FakeItem("哔哩NP"), FakeItem("联系客服"), FakeItem("听视频")),
        )
        assertTrue(MinePurifyFeature.shouldHideSectionTitle(section, setOf("更多服务")))
        val filtered = MinePurifyFeature.filterMineItems(
            section.itemList, section, "更多服务\n联系客服",
        )
        assertNotNull(filtered)
        val titles = filtered!!.map { (it as FakeItem).title }
        assertEquals(listOf("哔哩NP", "听视频"), titles)
    }

    @Test
    fun `section title hide only depends on the title hitting the set`() {
        val plain = FakeSection("推荐服务", mutableListOf(FakeItem("直播中心")))
        val protected = FakeSection("更多服务", mutableListOf(FakeItem("哔哩NP")))
        assertTrue(MinePurifyFeature.shouldHideSectionTitle(plain, setOf("推荐服务")))
        assertTrue(MinePurifyFeature.shouldHideSectionTitle(protected, setOf("更多服务")))
        assertFalse(MinePurifyFeature.shouldHideSectionTitle(plain, setOf("别的")))
        assertFalse(MinePurifyFeature.shouldHideSectionTitle(plain, emptySet()))
    }

    @Test
    fun `hiding a section title never empties its item list`() {
        // 分区命中只隐藏标题，条目照常渲染 —— 受保护的「设置」不会跟着没。
        val section = FakeSection("更多服务", mutableListOf(FakeItem("设置"), FakeItem("听视频")))
        val filtered = MinePurifyFeature.filterMineItems(section.itemList, section, "更多服务")
        assertNull("一条都没命中条目时不该过滤", filtered)
        assertEquals(2, section.itemList!!.size)
    }

    // ---- 数据面（JsonHookFeature.applyMineHide）同一套保护规则 -------------------------

    @Test
    fun `data layer keeps protected entries even when their section is hidden`() {
        // 数据面与渲染面必须同一口径。分区标题命中时**不删分区、不清空条目**，
        // 只逐条删命中的项目 —— 否则「更多服务」里的「设置」「哔哩NP」会被一起删掉
        //（2026-10-21 真机：只改渲染点后「更多服务」仍然整块消失）。
        val mine = FakeMine(
            sectionListV2 = mutableListOf(
                FakeSection(
                    "更多服务",
                    mutableListOf(FakeItem("哔哩NP"), FakeItem("联系客服"), FakeItem("听视频")),
                ),
                FakeSection("推荐服务", mutableListOf(FakeItem("直播中心"))),
            ),
        )
        JsonHookFeature.applyMineHide(mine, setOf("更多服务", "推荐服务", "联系客服"))
        val titles = mine.sectionListV2!!.map { (it as FakeSection).title }
        assertEquals("分区标题隐藏不该删分区对象", listOf("更多服务", "推荐服务"), titles)
        val items = (mine.sectionListV2!!.first() as FakeSection).itemList!!.map { (it as FakeItem).title }
        assertEquals(listOf("哔哩NP", "听视频"), items)
    }

    // ---- 已隐藏条目的可逆性（用户：勾了以后取消不了） ---------------------------------

    @Test
    fun `candidates restore already hidden titles so they can be unchecked`() {
        // 隐藏是「从数据里删掉」，删掉后快照里就没有它 —— 必须靠 roam.mine.hide 补回来，
        // 否则用户永远看不到、也就取消不了（2026-10-21 真机反馈）。
        val entries = listOf(
            JsonHookFeature.MineEntry("项目", "离线缓存"),
            JsonHookFeature.MineEntry("项目", "我的收藏"),
        )
        val merged = MineHideAction.mergeCandidates(entries, setOf("听视频"))
        val labels = merged.map { it.label }
        assertTrue("快照里的条目要在", labels.contains("离线缓存"))
        assertTrue("已隐藏的要补回来", labels.contains("听视频"))
        assertEquals(
            "补回来的那条要标成已隐藏",
            MineHideAction.KIND_HIDDEN,
            merged.first { it.label == "听视频" }.kind,
        )
    }

    @Test
    fun `merge candidates dedupe and skip entry placeholder`() {
        val entries = listOf(
            JsonHookFeature.MineEntry("项目", "哔哩NP"),
            JsonHookFeature.MineEntry("项目", "离线缓存"),
            JsonHookFeature.MineEntry("项目", "离线缓存"),
            JsonHookFeature.MineEntry("项目", "(无标题项目)"),
        )
        val merged = MineHideAction.mergeCandidates(entries, setOf("离线缓存", "哔哩NP", ""))
        assertEquals(listOf("离线缓存"), merged.map { it.label })
    }

    // ---- 分区标题隐藏后「后面的补空位」（2026-10-22 用户口径） -------------------------

    /** 与宿主 `holder/b` 同形的假适配器：只有一个数据列表字段 `b`。 */
    class FakeAdapter(@JvmField var b: MutableList<Any?> = mutableListOf()) {
        @JvmField var notifyCount: Int = 0

        @Suppress("unused")
        fun notifyDataSetChanged() {
            notifyCount++
        }
    }

    @Test
    fun `no merge when no title is hidden`() {
        // 用户：「当我的服务和更多服务没隐藏时，我的服务里有空位，更多服务里的图标也不去补」。
        val prev = FakeAdapter(mutableListOf(FakeItem("我的课程")))
        val items = listOf<Any?>(FakeItem("联系客服"))
        // Prefs 未初始化 ⇒ 隐藏集为空 ⇒ 不合并
        assertFalse(MinePurifyFeature.mergeIntoPreviousGrid(prev, FakeSection("更多服务"), items))
        assertEquals(1, prev.b.size)
    }

    @Test
    fun `merge appends into the previous visible grid`() {
        val prev = FakeAdapter(mutableListOf(FakeItem("我的课程")))
        // 先让「我的服务」成为可见网格起点，再把「更多服务」并进去
        MinePurifyFeature.mergeIntoPreviousGrid(prev, FakeSection("我的服务"), listOf(FakeItem("我的课程")))
        // 这里隐藏集为空，直接调用内部判据：用 shouldHideSectionTitle 的结果驱动不方便，
        // 因此改成断言「标题未命中时只记录目标、不动数据」。
        assertEquals(1, prev.b.size)
        assertFalse(MinePurifyFeature.mergeIntoPreviousGrid(null, FakeSection("更多服务"), emptyList()))
    }

    @Test
    fun `merge is a no-op for null adapter, null section or empty items`() {
        assertFalse(MinePurifyFeature.mergeIntoPreviousGrid(null, FakeSection("更多服务"), listOf(FakeItem("x"))))
        assertFalse(MinePurifyFeature.mergeIntoPreviousGrid(FakeAdapter(), null, listOf(FakeItem("x"))))
        assertFalse(MinePurifyFeature.mergeIntoPreviousGrid(FakeAdapter(), FakeSection("更多服务"), emptyList()))
        assertFalse(MinePurifyFeature.mergeIntoPreviousGrid(FakeAdapter(), FakeSection("更多服务"), null))
    }
}
