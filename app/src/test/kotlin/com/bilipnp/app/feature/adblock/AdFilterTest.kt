package com.bilipnp.app.feature.adblock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AdFilter] 的 JVM 单测。
 *
 * 判定面 = 行为基线：多杀一张正常卡片是回归，漏放一条广告是缺陷。
 */
class AdFilterTest {

    // ---- card_type 形态 ----

    @Test
    fun `two letter ad card type matches case insensitively`() {
        assertTrue(AdFilter.isPegasusAdCardType("ad"))
        assertTrue(AdFilter.isPegasusAdCardType("AD"))
        assertTrue(AdFilter.isPegasusAdCardType("Ad"))
    }

    @Test
    fun `ad prefix and infix match`() {
        assertTrue(AdFilter.isPegasusAdCardType("ad_banner"))
        assertTrue(AdFilter.isPegasusAdCardType("cm_ad_v2"))
        assertTrue(AdFilter.isPegasusAdCardType("xx_AD_yy"))
        assertTrue(AdFilter.isPegasusAdCardType("special_Ad_"))
    }

    @Test
    fun `normal card types are not ads`() {
        // "advert" 以 ad 开头但没有下划线边界 —— 绝不能误杀
        // （对照：ad_info_x 这类 ad_ 前缀形态在 upstream 语义里就是广告位，属真值）
        for (t in listOf("advert", "AV", "small", "banner_v2", "rg_recommend", "article", "", "a")) {
            assertFalse("cardType=$t should NOT be an ad", AdFilter.isPegasusAdCardType(t))
        }
    }

    // ---- fastjson 真值 ----

    @Test
    fun `fastjson true variants`() {
        for (v in listOf<Any>(true, 1, 1L, "1", "true", "TRUE", "True")) {
            assertTrue("value=$v should be true", AdFilter.isFastJsonTrue(v))
        }
    }

    @Test
    fun `fastjson false variants`() {
        for (v in listOf<Any?>(false, 0, 2, -1, "0", "false", "yes", "", null)) {
            assertFalse("value=$v should NOT be true", AdFilter.isFastJsonTrue(v))
        }
    }

    // ---- 原始 JSON 广告卡 ----

    @Test
    fun `json card is ad when is_ad is truthy`() {
        val m = mapOf<String, Any>("is_ad" to 1, "card_type" to "small")
        assertTrue(AdFilter.isPegasusRawJsonAd(m))
    }

    @Test
    fun `json card is ad when ad_info present`() {
        val m = mapOf<String, Any>("ad_info" to mapOf<String, Any>("id" to 1))
        assertTrue(AdFilter.isPegasusRawJsonAd(m))
    }

    @Test
    fun `json card is ad by card_type`() {
        assertTrue(AdFilter.isPegasusRawJsonAd(mapOf<String, Any>("card_type" to "cm_ad_v2")))
        // 没有 card_type 键时不能误判
        assertFalse(AdFilter.isPegasusRawJsonAd(mapOf<String, Any>("title" to "x")))
    }

    @Test
    fun `normal json card is not an ad`() {
        val m = mapOf<String, Any?>("card_type" to "small", "is_ad" to 0)
        assertFalse(AdFilter.isPegasusRawJsonAd(m))
    }

    // ---- brpc ItemCase 枚举名 ----

    @Test
    fun `brpc ad case names`() {
        for (n in listOf("AD_PLAYER", "CM_AD", "SMALL_AD_LARGE", "XX_AD_YY")) {
            assertTrue("case=$n should be ad", AdFilter.isAdCaseName(n))
        }
    }

    @Test
    fun `brpc normal case names`() {
        for (n in listOf("AV", "SMALL_COVER", "ARTICLE", "BANGUMI", "", "ADVERTISE")) {
            // "ADVERTISE" 以 AD 开头但无下划线边界
            assertFalse("case=$n should NOT be ad", AdFilter.isAdCaseName(n))
        }
    }

    // ---- CM 枚举 ----

    @Test
    fun `cm name is exact match only`() {
        assertTrue(AdFilter.isCmName("CM"))
        for (n in listOf(null, "", "cm", "Cm", "CM_", "CMCM")) {
            assertFalse("name=$n should NOT be CM", AdFilter.isCmName(n))
        }
    }

    // ---- 相关推广 goto（哔哩漫游 B 类批1，2026-10-13）----

    @Test
    fun `promo goto values match upstream semantics`() {
        // 上游「移除视频下方的相关推广」= 游戏 / 课程 / 会员购
        for (g in listOf("game", "course", "cheese", "mall")) {
            assertTrue("goto=$g should be promo", AdFilter.isPromoGoto(g))
        }
    }

    @Test
    fun `normal relate goto values are never promo`() {
        // 未知 goto 一律保留（宁可漏放不可误杀）；av 是正常视频卡
        for (g in listOf("av", "bangumi", "pgc", "live", "special", "unsupport", "", null, "GAMES", "game2")) {
            assertFalse("goto=$g should NOT be promo", AdFilter.isPromoGoto(g))
        }
    }
}
