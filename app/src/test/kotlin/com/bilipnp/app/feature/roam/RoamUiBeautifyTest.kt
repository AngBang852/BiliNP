package com.bilipnp.app.feature.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 批次5 界面美化纯逻辑 + 7.4.0 锚点常量守护（RoamUiBeautify，2026-10-14）。 */
class RoamUiBeautifyTest {

    // ---- BV→av（漫游 Tj.e 逐字移植；BV1xx411c7mD = av2 为公开常识向量） --------

    @Test
    fun bvToAv_knownVector() {
        assertEquals(2L, RoamUiBeautify.bvToAv("BV1xx411c7mD"))
    }

    @Test
    fun bvToAv_rejectsBadShapes() {
        assertNull(RoamUiBeautify.bvToAv(null))
        assertNull(RoamUiBeautify.bvToAv("BV1xx411c7m"))      // 11 位
        assertNull(RoamUiBeautify.bvToAv("BV1xx411c7mDx"))    // 13 位
        assertNull(RoamUiBeautify.bvToAv("AV1xx411c7mD"))     // 前缀错
        assertNull(RoamUiBeautify.bvToAv("BV1xx411c7mØ"))     // 表外字符
    }

    @Test
    fun bvConstants_matchUpstream() {
        assertEquals(
            "FcwAPNKTMug3GV5Lj7EJnHpWsx4tb8haYeviqBz6rkCy12mUSDQX9RdoZf",
            RoamUiBeautify.BV_TABLE,
        )
        assertTrue(RoamUiBeautify.BV_POSITIONS.contentEquals(intArrayOf(11, 10, 3, 8, 4, 6, 5, 7, 9)))
        assertEquals(2251799813685247L, RoamUiBeautify.BV_MASK)
        assertEquals(23442827791579L, RoamUiBeautify.BV_XOR)
        assertEquals(1L, RoamUiBeautify.POW58[0])
        assertEquals(58L * 58 * 58 * 58 * 58 * 58 * 58 * 58, RoamUiBeautify.POW58[8])
    }

    // ---- 短链判定与解析 --------------------------------------------------------

    @Test
    fun isShortLink_prefixTable() {
        assertTrue(RoamUiBeautify.isShortLink("https://b23.tv/abc"))
        assertTrue(RoamUiBeautify.isShortLink("http://b23.tv/abc"))
        assertTrue(RoamUiBeautify.isShortLink("https://bili2233.cn/abc"))
        assertTrue(RoamUiBeautify.isShortLink("http://bili2233.cn/abc"))
        assertFalse(RoamUiBeautify.isShortLink("https://www.bilibili.com/video/av2"))
        assertFalse(RoamUiBeautify.isShortLink(null))
    }

    @Test
    fun clearQuery_stripsFromQuestionMark() {
        assertEquals("https://b23.tv/abc", RoamUiBeautify.clearQuery("https://b23.tv/abc?x=1"))
        assertEquals("https://b23.tv/abc", RoamUiBeautify.clearQuery("https://b23.tv/abc"))
    }

    @Test
    fun extractShortLink_tailPattern() {
        assertEquals("https://b23.tv/abc123", RoamUiBeautify.extractShortLink("看这个 https://b23.tv/abc123"))
        assertNull(RoamUiBeautify.extractShortLink("无链接内容"))
        assertNull(RoamUiBeautify.extractShortLink(null))
        assertEquals(
            "http://bili2233.cn/x1",
            RoamUiBeautify.extractShortLink("前缀http://bili2233.cn/x1"),
        )
    }

    // ---- 分享链接重写（漫游 Wg.d 同义） ----------------------------------------

    @Test
    fun replaceBvInPath_swapsBvSegment() {
        assertEquals("/av2", RoamUiBeautify.replaceBvInPath("/BV1xx411c7mD"))
        assertEquals("/video/av2", RoamUiBeautify.replaceBvInPath("/video/BV1xx411c7mD"))
        assertEquals("/video/av2/part2", RoamUiBeautify.replaceBvInPath("/video/BV1xx411c7mD/part2"))
    }

    @Test
    fun replaceBvInPath_keepsNonBvPath() {
        // 非 BV 路径原样返回（段长/前缀不符）
        assertEquals("/av123", RoamUiBeautify.replaceBvInPath("/av123"))
        assertEquals("/", RoamUiBeautify.replaceBvInPath("/"))
        assertEquals("/video/BVbad/part2", RoamUiBeautify.replaceBvInPath("/video/BVbad/part2"))
        // 表外字符段不替换
        assertEquals("/BV1xx411c7mØ", RoamUiBeautify.replaceBvInPath("/BV1xx411c7mØ"))
    }

    @Test
    fun rebuildQuery_whitelistAndUniqueK() {
        // query 顺序无关紧要：断言逐项成员而非整串
        val out = RoamUiBeautify.rebuildQuery("p=2&shit=1&start_progress=15000&t=3")!!
        val parts = out.split('&').toSet()
        assertTrue("p=2" in parts)
        assertTrue("t=3" in parts)
        assertTrue("t=15" in parts)          // start_progress 15000ms → 15s
        assertTrue("start_progress=15000" in parts)
        assertTrue("unique_k=2333" in parts)
        assertFalse(parts.any { it.startsWith("shit=") })
        assertEquals(5, parts.size)
        // 非法/空输入
        assertEquals("unique_k=2333", RoamUiBeautify.rebuildQuery(null))
        assertEquals("unique_k=2333", RoamUiBeautify.rebuildQuery(""))
        assertEquals("unique_k=2333", RoamUiBeautify.rebuildQuery("foo=bar"))
        assertNull(RoamUiBeautify.rebuildQuery("start_progress=abc"))
    }

    @Test
    fun purifyContent_rewritesTailShortLink() {
        val out = RoamUiBeautify.purifyContent("标题 https://b23.tv/BV1xx411c7mD", null)
        assertEquals("标题 https://b23.tv/av2?unique_k=2333", out)
    }

    @Test
    fun purifyContent_nullWhenNoShortLink() {
        assertNull(RoamUiBeautify.purifyContent("无短链", null))
        assertNull(RoamUiBeautify.purifyContent("坏进度 https://b23.tv/BV1xx411c7mD?start_progress=abc", null))
    }

    @Test
    fun purifyContent_usesResolvedLinkOverShort() {
        // 短链 302 已解析出完整链时以真链 host/path 为准（短链尾部被整体替换）
        val out = RoamUiBeautify.purifyContent(
            "看 https://b23.tv/BV1xx411c7mD",
            "https://b23.tv/BV1xx411c7mD?start_progress=45000",
        )
        assertEquals("看 https://b23.tv/av2?start_progress=45000&t=45&unique_k=2333", out)
    }

    // ---- dim 联动（漫游 Sj 同义） ----------------------------------------------

    @Test
    fun dimAmount_matchesUpstream() {
        assertEquals(0.1f, RoamUiBeautify.dimAmountFor(true))
        assertEquals(0.6f, RoamUiBeautify.dimAmountFor(false))
    }

    // ---- 7.4.0 锚点常量守护 ----------------------------------------------------

    @Test
    fun anchorConstants_match74Dumps() {
        assertEquals(
            "com.bilibili.teenagersmode.ui.TeenagersModeDialogActivity",
            RoamUiBeautify.TEENAGERS_DIALOG_ACTIVITY,
        )
        // ★ 2026-11-22：真正的弹窗门控（BiliRoamingX TeenagerModePatch 同源锚点）
        assertEquals("com.bilibili.teenagersmode.l", RoamUiBeautify.TEENAGERS_GATE)
        assertEquals("Z", RoamUiBeautify.TEENAGERS_GATE_METHOD)
        assertEquals(
            "com.bilibili.lib.blconfig.ConfigManager\$Companion",
            RoamUiBeautify.CONFIG_MANAGER_COMPANION,
        )
        assertEquals("isHitFF", RoamUiBeautify.IS_HIT_FF)
        assertEquals("ff_background_use_system_media_controls", RoamUiBeautify.MEDIA_CONTROL_FF)
        assertEquals(
            "com.bilibili.lib.sharewrapper.online.api.ShareClickResult",
            RoamUiBeautify.SHARE_CLICK_RESULT,
        )
        assertEquals("getLink", RoamUiBeautify.GET_LINK)
        assertEquals("getContent", RoamUiBeautify.GET_CONTENT)
        assertEquals("getShareMode", RoamUiBeautify.GET_SHARE_MODE)
        assertEquals("哔哩哔哩", RoamUiBeautify.UPSTREAM_SHARE_TITLE)
        assertEquals("2333", RoamUiBeautify.UNIQUE_K_VALUE)
    }
}
