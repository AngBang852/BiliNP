package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 我的页面样式（`roam.drawer.style`）与我的页面红点清零的纯逻辑 + 真反射路径测试。
 *
 * 上游依据（参考实现 C0012ab L223-224 / C0078db）：
 * - `drawer_style_switch` 开时 `setIntField(section,"style", drawer_style ? 2 : 0)`，
 *   设置页字符串 summary「开启改为列表，关闭改为按钮」⇒ 2=列表、0=按钮；
 * - `purify_drawer_reddot`（「净化我的页面红点」，summary「净化【我的】页面下方项目红点」）
 *   对 `itemList` 项 `setIntField(obj,"redDot",0)`。
 *
 * 7.4.0 实测：`AccountMine.sectionListV2` 泛型为 `List<com.bilibili.lib.homepage.mine.MenuGroup>`，
 * `MenuGroup` 有 `public int style`、`MenuGroup$Item` 有 `redDot`/`localRedDot`/`globalRedDot`。
 */
class MineDrawerStyleTest {

    // ---- 纯逻辑：模式 → style 值 -------------------------------------------------------

    @Test
    fun listModeMapsToStyleTwo() {
        assertEquals(2, JsonHookFeature.drawerStyleValue("list"))
        assertEquals(2, JsonHookFeature.drawerStyleValue("LIST"))
        assertEquals(2, JsonHookFeature.drawerStyleValue("  List  "))
    }

    @Test
    fun buttonModeMapsToOne() {
        // 2026-10-20 改判：7.4.0 的 0/2 落在同一渲染分支（单列），四列必须用 1 或 3。
        assertEquals(1, JsonHookFeature.drawerStyleValue("button"))
        assertEquals(1, JsonHookFeature.drawerStyleValue("BUTTON"))
        assertEquals(1, JsonHookFeature.drawerStyleValue(" button "))
    }

    @Test
    fun offAndUnknownModesChangeNothing() {
        assertNull(JsonHookFeature.drawerStyleValue("off"))
        assertNull(JsonHookFeature.drawerStyleValue("OFF"))
        assertNull(JsonHookFeature.drawerStyleValue(""))
        assertNull(JsonHookFeature.drawerStyleValue(null))
        assertNull(JsonHookFeature.drawerStyleValue("2"))
        assertNull(JsonHookFeature.drawerStyleValue("列表"))
    }

    @Test
    fun styleValuesFollowUpstreamMapping() {
        // 上游 `drawer_style ? 2 : 0` + summary「开启改为列表，关闭改为按钮」
        assertEquals(2, JsonHookFeature.STYLE_VALUE_LIST)
        assertEquals(1, JsonHookFeature.STYLE_VALUE_BUTTON) // 7.4.0：四列用 1（见 holder/t.smali:445-482）
    }

    // ---- 常量契约 ----------------------------------------------------------------------

    @Test
    fun modeConstantsAreStable() {
        assertEquals("off", JsonHookFeature.DRAWER_STYLE_OFF)
        assertEquals("list", JsonHookFeature.DRAWER_STYLE_LIST)
        assertEquals("button", JsonHookFeature.DRAWER_STYLE_BUTTON)
    }

    @Test
    fun redDotCarriersAndSectionFieldAreStable() {
        assertEquals(listOf("redDot", "localRedDot", "globalRedDot"), JsonHookFeature.REDDOT_FIELDS)
        assertEquals("sectionListV2", JsonHookFeature.SECTIONS_FIELD)
        assertEquals("roam.drawer.style", Prefs.K_ROAM_DRAWER_STYLE)
    }

    @Test
    fun unsetKeyBehavesAsOff() {
        // SP 未初始化 / 键未写入时，菜单与钩面都按 "off" 读取 ⇒ 该维度零动作（BLOCKER-3）
        val mode = Prefs.string(Prefs.K_ROAM_DRAWER_STYLE, JsonHookFeature.DRAWER_STYLE_OFF)
        assertEquals(JsonHookFeature.DRAWER_STYLE_OFF, mode)
        assertNull(JsonHookFeature.drawerStyleValue(mode))
    }

    // ---- 真反射路径：我的页面样式改写 ---------------------------------------------------

    @Test
    fun applyDrawerStyleWritesEverySection() {
        val s1 = FakeSection()
        val s2 = FakeSection()
        val mine = FakeMine(listOf(s1, s2))
        assertEquals(2, JsonHookFeature.applyDrawerStyle(mine, "list"))
        assertEquals(2, s1.style)
        assertEquals(2, s2.style)
    }

    /**
     * 按钮档把**每个**分区都写成宫格值 1（含宿主原生为列表的「更多服务」——
     * 用户 2026-10-21 定案：这一档就是要让「更多服务」也变成图标宫格）。
     *
     * 中途曾加过一版「只对原生宫格分区生效」的保守闸门（理由：怕列表分区整块不渲染），
     * 结果用户实测反馈「图标样式不生效，更多服务下面还是列表」⇒ 该闸门已撤回，回到本契约。
     */
    @Test
    fun applyDrawerStyleButtonModeWritesEverySection() {
        val grid = FakeSection(style = 1)
        val listNative = FakeSection(style = JsonHookFeature.STYLE_VALUE_LIST)
        val plain = FakeSection(style = 0)
        val mine = FakeMine(listOf(grid, listNative, plain))
        assertEquals(3, JsonHookFeature.applyDrawerStyle(mine, "button"))
        assertEquals(1, grid.style)
        assertEquals(1, listNative.style)
        assertEquals(1, plain.style)
    }

    @Test
    fun applyDrawerStyleListModeConvertsGridSections() {
        val grid = FakeSection(style = JsonHookFeature.STYLE_VALUE_BUTTON)
        val mine = FakeMine(listOf(grid))
        assertEquals(1, JsonHookFeature.applyDrawerStyle(mine, "list"))
        assertEquals(JsonHookFeature.STYLE_VALUE_LIST, grid.style)
    }

    /**
     * ★ 2026-10-21 真机取证：只改 `style` **不足以**让分区变成图标宫格 ——
     * `style` 只给 GridLayoutManager 的列数，条目用哪个 holder 由 `MenuGroup.Item.type` 决定
     * （`holder/b#onCreateViewHolder`：type==1 → `holder.f` 宫格；其它 → `holder.c` 行式），
     * 而分区的 `moduleType` 决定宿主给条目派发什么 type。
     * 实测：`group[我的服务] moduleType=4`（真宫格）、`group[更多服务] moduleType=0`（行式）。
     * ⇒ 按钮档把「更多服务」的 `moduleType` 照抄「我的服务」那个值。
     */
    @Test
    fun applyDrawerStyleButtonModeCopiesGridModuleType() {
        val template = FakeSection(style = 1, moduleType = 4, title = JsonHookFeature.MINE_GRID_TEMPLATE_TITLE)
        val target = FakeSection(style = 0, moduleType = 0, title = JsonHookFeature.MINE_GRID_SECTION_TITLE)
        val mine = FakeMine(listOf(template, target))
        JsonHookFeature.applyDrawerStyle(mine, "button")
        assertEquals(4, target.moduleType)
        assertEquals(4, JsonHookFeature.gridModuleType)
    }

    @Test
    fun applyDrawerStyleOtherModesLeaveModuleTypeAlone() {
        val template = FakeSection(style = 1, moduleType = 4, title = JsonHookFeature.MINE_GRID_TEMPLATE_TITLE)
        val target = FakeSection(style = 0, moduleType = 0, title = JsonHookFeature.MINE_GRID_SECTION_TITLE)
        // 列表档只改 style，不动 moduleType（列表本来就该是行式）
        JsonHookFeature.applyDrawerStyle(FakeMine(listOf(template, target)), "list")
        assertEquals(0, target.moduleType)
        JsonHookFeature.applyDrawerStyle(FakeMine(listOf(template, target)), "off")
        assertEquals(0, target.moduleType)
    }

    @Test
    fun applyDrawerStyleOffOrUnknownIsNoOp() {
        val section = FakeSection(style = 7)
        val mine = FakeMine(listOf(section))
        assertEquals(0, JsonHookFeature.applyDrawerStyle(mine, "off"))
        assertEquals(0, JsonHookFeature.applyDrawerStyle(mine, null))
        assertEquals(0, JsonHookFeature.applyDrawerStyle(mine, "bogus"))
        assertEquals(7, section.style)
    }

    @Test
    fun applyDrawerStyleToleratesMissingOrEmptySections() {
        assertEquals(0, JsonHookFeature.applyDrawerStyle(Any(), "list"))
        assertEquals(0, JsonHookFeature.applyDrawerStyle(FakeMine(emptyList()), "list"))
        // sectionListV2 里含 null 元素：跳过而非抛出
        assertEquals(1, JsonHookFeature.applyDrawerStyle(FakeMine(listOf(null, FakeSection())), "list"))
    }

    // ---- 真反射路径：我的页面红点清零 ---------------------------------------------------

    @Test
    fun clearMineRedDotZeroesItemCarriers() {
        val item = FakeItem(redDot = 3, localRedDot = 1, globalRedDot = 2)
        val mine = FakeMine(listOf(FakeSection(items = listOf(item))))
        assertEquals(3, JsonHookFeature.clearMineRedDot(mine))
        assertEquals(0, item.redDot)
        assertEquals(0, item.localRedDot)
        assertEquals(0, item.globalRedDot)
    }

    @Test
    fun clearMineRedDotWalksAllSectionsAndItems() {
        val i1 = FakeItem()
        val i2 = FakeItem()
        val i3 = FakeItem()
        val mine = FakeMine(
            listOf(
                FakeSection(items = listOf(i1, i2)),
                FakeSection(items = listOf(i3)),
            ),
        )
        assertEquals(9, JsonHookFeature.clearMineRedDot(mine))
        assertEquals(listOf(0, 0, 0), listOf(i1.redDot, i2.redDot, i3.redDot))
    }

    @Test
    fun clearMineRedDotSkipsItemsWithoutSuchFields() {
        // 只带 redDot 的旧形态项：只清 1 个字段，其余缺失不报错
        val mine = FakeMine(listOf(FakeSection(items = listOf(FakeLegacyItem()))))
        assertEquals(1, JsonHookFeature.clearMineRedDot(mine))
    }

    @Test
    fun clearMineRedDotToleratesMissingStructure() {
        assertEquals(0, JsonHookFeature.clearMineRedDot(Any()))
        assertEquals(0, JsonHookFeature.clearMineRedDot(FakeMine(emptyList())))
        // section 没有 itemList（例如 moduleType 区块）
        assertEquals(0, JsonHookFeature.clearMineRedDot(FakeMine(listOf(Any()))))
    }

    // ---- 夹具（与 7.4.0 同形：公字段 + 原始 int） ---------------------------------------

    class FakeItem(
        @JvmField var redDot: Int = 5,
        @JvmField var localRedDot: Int = 5,
        @JvmField var globalRedDot: Int = 5,
    )

    class FakeLegacyItem {
        @JvmField var redDot: Int = 5
    }

    class FakeSection(
        @JvmField var items: List<Any?> = emptyList(),
        @JvmField var style: Int = 0,
        @JvmField var moduleType: Int = 0,
        @JvmField var title: String? = null,
    ) {
        @JvmField var itemList: List<Any?> = items
    }

    class FakeMine(@JvmField var sectionListV2: List<Any?>) {
        @JvmField var title: String = "我的"
    }
}
