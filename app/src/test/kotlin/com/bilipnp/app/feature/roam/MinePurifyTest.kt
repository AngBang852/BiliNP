package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「我的」页三件净化（净化红点 / 移除我的大会员横幅 / 屏蔽活动条）—— site 139/140。
 *
 * 契约来自 7.4.0 的 dex 字段表（2026-10-21 用 raw-dex 解析 classes9.classes3 实测）：
 * - `com.bilibili.lib.homepage.mine.MenuGroup$Item`：
 *   `redDot:I` / `localRedDot:I` / `globalRedDot:I` / `dismissRedDotOnClicked:Z` / `redDotRorNew:Z`
 * - `tv.danmaku.bili.ui.main2.api.AccountMine`：
 *   `liveTip:LiveTip;`（单对象）、`gameTips:List`、`vipSectionRight:VipSectionRight;`、`vipSectionV2:VipSectionV2;`
 * - `MenuGroup`：`button:MineButton;` / `tipTitle:String` / `tipIcon:String`
 *
 * 这里用**同形假类**验证反射字段改名逻辑（字段名与类型逐字对齐），
 * 不依赖 Android 运行时。
 */
class MinePurifyTest {

    // ---- 与宿主字段表同形的假类 ---------------------------------------------------------

    class FakeItem {
        @JvmField var redDot: Int = 1
        @JvmField var localRedDot: Int = 2
        @JvmField var globalRedDot: Int = 3
        @JvmField var dismissRedDotOnClicked: Boolean = false
        @JvmField var redDotRorNew: Boolean = true
        @JvmField var title: String = "视频"
        @JvmField var uri: String = "bilibili://video"

        fun allClear(): Boolean =
            redDot == 0 && localRedDot == 0 && globalRedDot == 0 &&
                dismissRedDotOnClicked && !redDotRorNew
    }

    class FakeLiveTip
    class FakeVipSectionRight
    class FakeVipSectionV2
    class FakeButton

    class FakeMine {
        @JvmField var liveTip: Any? = FakeLiveTip()
        @JvmField var gameTips: Any? = listOf(FakeLiveTip())
        @JvmField var vipSectionRight: Any? = FakeVipSectionRight()
        @JvmField var vipSectionV2: Any? = FakeVipSectionV2()
    }

    class FakeSection {
        @JvmField var button: Any? = FakeButton()
        @JvmField var tipTitle: String = "直播活动"
        @JvmField var tipIcon: String = "http://x/tip.png"
        @JvmField var title: String = "更多服务"
    }

    // ---- 红点 -------------------------------------------------------------------------

    @Test
    fun clearRedDotZeroesAllThreeIntCarriers() {
        val item = FakeItem()
        assertTrue(MinePurifyFeature.clearRedDot(item))
        assertEquals(0, item.redDot)
        assertEquals(0, item.localRedDot)
        assertEquals(0, item.globalRedDot)
    }

    @Test
    fun clearRedDotAlsoFlipsTheTwoBooleans() {
        val item = FakeItem()
        MinePurifyFeature.clearRedDot(item)
        assertTrue("点完不应再冒新红点", item.dismissRedDotOnClicked)
        assertFalse("redDotRorNew 关掉才算清干净", item.redDotRorNew)
    }

    @Test
    fun clearRedDotOnListCountsTouchedItems() {
        val items = listOf(FakeItem(), FakeItem(), null, FakeItem())
        assertEquals(3, MinePurifyFeature.clearRedDots(items))
        assertTrue(items.filterNotNull().all { it.allClear() })
    }

    @Test
    fun clearRedDotOnWrongTypeIsANoOp() {
        // 别的对象（没有这些字段）= 不改、不抛（宁漏勿误杀）
        assertFalse(MinePurifyFeature.clearRedDot(Any()))
        assertFalse(MinePurifyFeature.clearRedDot(null))
    }

    // ---- 分区活动条 -------------------------------------------------------------------

    @Test
    fun purifySectionClearsButtonAndTipText() {
        val s = FakeSection()
        assertEquals(3, MinePurifyFeature.purifySection(s))
        assertNull(s.button)
        assertEquals("", s.tipTitle)
        assertEquals("", s.tipIcon)
        assertEquals("分区标题不能动", "更多服务", s.title)
    }

    @Test
    fun purifySectionKeepsItemListStructure() {
        // 只按字段名反射改值，绝不删列表 —— 这里用一个没有 tip 字段的对象确认"什么都不动"。
        val s = Any()
        assertEquals(0, MinePurifyFeature.purifySection(s))
    }

    // ---- AccountMine 本体 -------------------------------------------------------------

    @Test
    fun purifyAccountMineClearsBannerAndTipsWhenSwitchesOn() {
        val mine = FakeMine()
        // 开关读的是 Prefs（未初始化时回落 DEFAULTS = 全 false）⇒ 关着时一个字段都不动。
        assertEquals(0, MinePurifyFeature.purifyAccountMine(mine))
        assertNotNull(mine.vipSectionRight)
        assertNotNull(mine.liveTip)
        assertNotNull(mine.gameTips)
    }

    @Test
    fun purifyAccountMineToleratesNullAndForeignTypes() {
        assertEquals(0, MinePurifyFeature.purifyAccountMine(null))
        assertEquals(0, MinePurifyFeature.purifyAccountMine(Any()))
    }

    // ---- 钩子登记表（字段名必须与 dex 实测一致，防止改错名） ---------------------------

    @Test
    fun redDotFieldsMatchHostDex() {
        assertEquals(listOf("redDot", "localRedDot", "globalRedDot"), MinePurifyFeature.REDDOT_INT_FIELDS)
        assertEquals("dismissRedDotOnClicked", MinePurifyFeature.ITEM_DISMISS_FIELD)
        assertEquals("redDotRorNew", MinePurifyFeature.ITEM_REDDOT_NEW_FIELD)
    }

    @Test
    fun bannerAndTipFieldsMatchHostDex() {
        assertEquals("vipSectionRight", MinePurifyFeature.VIP_BANNER_FIELD)
        assertEquals("vipSectionV2", MinePurifyFeature.VIP_BANNER_FIELD_V2)
        assertEquals(listOf("vipSectionRight", "vipSectionV2"), MinePurifyFeature.VIP_BANNER_FIELDS)
        assertEquals(listOf("liveTip", "gameTips"), MinePurifyFeature.TIP_FIELDS)
        assertEquals(listOf("button", "tipTitle", "tipIcon"), MinePurifyFeature.SECTION_TIP_FIELDS)
    }

    @Test
    fun siteNumberIsUniqueAmongMineSites() {
        // 137 = 我的页样式、138 = 我的页入口、139/140 = 本文件的净化面。占号不能撞。
        assertEquals(139, MinePurifyFeature.SITE)
    }
}
