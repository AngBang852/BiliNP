package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「过滤购物推广动态」纯逻辑单测（[DynPromoPolicy]）。
 */
class DynPromoPolicyTest {

    @Test
    fun `menu title matches user wording`() {
        assertEquals("过滤购物推广动态", DynPromoPolicy.TITLE)
    }

    @Test
    fun `switch key is whitelisted and defaults off`() {
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_DYN_HIDE_PROMO))
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val defaults = field.get(null) as Map<String, Any>
        assertEquals(false, defaults[Prefs.K_ROAM_DYN_HIDE_PROMO])
    }

    // ---- 购物链接 ---------------------------------------------------------------------

    @Test
    fun `shop links are filtered`() {
        assertTrue(DynPromoPolicy.shouldFilter("好物分享 https://m.tb.cn/h.abc123"))
        assertTrue(DynPromoPolicy.shouldFilter("https://item.taobao.com/item.htm?id=1"))
        assertTrue(DynPromoPolicy.shouldFilter("https://s.click.taobao.com/xxx"))
        assertTrue(DynPromoPolicy.shouldFilter("https://u.jd.com/abcdef"))
        assertTrue(DynPromoPolicy.shouldFilter("https://item.m.jd.com/product/1.html"))
        assertTrue(DynPromoPolicy.shouldFilter("https://mobile.yangkeduo.com/goods.html?goods_id=1"))
        assertTrue(DynPromoPolicy.shouldFilter("https://waimai.meituan.com/"))
        assertTrue(DynPromoPolicy.shouldFilter("https://h5.ele.me/"))
        assertTrue(DynPromoPolicy.shouldFilter("m.tb.cn/h.xxx"))
    }

    @Test
    fun `non shopping links are not filtered`() {
        assertFalse(DynPromoPolicy.shouldFilter("https://www.bilibili.com/video/BV1xx411c7mD"))
        assertFalse(DynPromoPolicy.shouldFilter("https://space.bilibili.com/12345"))
        assertFalse(DynPromoPolicy.shouldFilter("https://example.com/article"))
    }

    // ---- 口令 -------------------------------------------------------------------------

    @Test
    fun `taobao command codes are filtered`() {
        assertTrue(DynPromoPolicy.shouldFilter("￥AbCd1234Ef￥"))
        assertTrue(DynPromoPolicy.shouldFilter("(￥AbCd1234Ef￥)"))
        assertTrue(DynPromoPolicy.shouldFilter("€AbCd1234€"))
        assertTrue(DynPromoPolicy.shouldFilter("淘口令：AbCd1234"))
        assertTrue(DynPromoPolicy.shouldFilter("复制口令打开拼多多"))
        assertTrue(DynPromoPolicy.shouldFilter("复制这条信息，打开手机淘宝"))
        assertTrue(DynPromoPolicy.shouldFilter("京东口令：xxxx"))
    }

    @Test
    fun `plain mention of kouling is not filtered`() {
        assertFalse(DynPromoPolicy.shouldFilter("游戏里输入口令领取皮肤"))
    }

    // ---- 外卖券 / 优惠券 ---------------------------------------------------------------

    @Test
    fun `takeout coupons and promo keywords are filtered`() {
        assertTrue(DynPromoPolicy.shouldFilter("美团外卖红包天天领"))
        assertTrue(DynPromoPolicy.shouldFilter("饿了么外卖券，满20减15"))
        assertTrue(DynPromoPolicy.shouldFilter("外卖劵天天领"))
        assertTrue(DynPromoPolicy.shouldFilter("领券下单更划算"))
        assertTrue(DynPromoPolicy.shouldFilter("点击链接领取优惠券"))
        assertTrue(DynPromoPolicy.shouldFilter("百亿补贴限时秒杀"))
        assertTrue(DynPromoPolicy.shouldFilter("分享一个美团神券"))
        assertTrue(DynPromoPolicy.shouldFilter("0元购一分购"))
    }

    // ---- 普通动态不误杀 ---------------------------------------------------------------

    @Test
    fun `normal content is not filtered`() {
        assertFalse(DynPromoPolicy.shouldFilter(null))
        assertFalse(DynPromoPolicy.shouldFilter(""))
        assertFalse(DynPromoPolicy.shouldFilter("   "))
        assertFalse(DynPromoPolicy.shouldFilter("今天天气不错，出去走走"))
        assertFalse(DynPromoPolicy.shouldFilter("这个视频讲的是外卖行业的发展"))
        assertFalse(DynPromoPolicy.shouldFilter("今天去吃了顿火锅，味道不错"))
        assertFalse(DynPromoPolicy.shouldFilter("分享一家好吃的面馆"))
        assertFalse(DynPromoPolicy.shouldFilter("关注我，下期见"))
        assertFalse(DynPromoPolicy.shouldFilter("【淘宝】这期视频带大家看看我的键盘"))
    }

    @Test
    fun `url plus promo word is filtered even on unknown host`() {
        assertTrue(DynPromoPolicy.shouldFilter("领取优惠 https://t.example.com/abc"))
        assertTrue(DynPromoPolicy.shouldFilter("点击链接下单 www.shop-example.com/1"))
    }

    // ---- 2026-12-17 真机关注页补充：清仓/特价/先拍先发类带货文案 -------------------------

    @Test
    fun `outlet clearance style promo is filtered`() {
        val text = "奥特莱斯清仓！！降价了！！\n" +
            "109抢李宁棉服，特价200单！！\n" +
            "目前款式还多，先拍先发货！！\n" +
            "款式多多，天冷穿很舒服，而且保暖不错…"
        assertTrue(DynPromoPolicy.shouldFilter(text))
        assertEquals("phrase:清仓甩卖", DynPromoPolicy.matchReason("清仓甩卖，全场9.9包邮"))
        assertTrue(DynPromoPolicy.shouldFilter("清仓特价，109元抢棉服"))
        assertTrue(DynPromoPolicy.shouldFilter("限时特价 199 元，先拍先发"))
        assertTrue(DynPromoPolicy.shouldFilter("断码清仓，款式尺码齐全，拍下发货"))
        assertTrue(DynPromoPolicy.shouldFilter("奥特莱斯降价了，款式多多"))
        assertTrue(DynPromoPolicy.shouldFilter("9.9包邮，手慢无"))
    }

    @Test
    fun `sale words alone do not filter normal content`() {
        assertFalse(DynPromoPolicy.shouldFilter("iPhone 降价 500 元"))
        assertFalse(DynPromoPolicy.shouldFilter("特价机票攻略：500 元飞日本"))
        assertFalse(DynPromoPolicy.shouldFilter("这个视频讲的是降价促销的商业模式"))
        assertFalse(DynPromoPolicy.shouldFilter("周末去奥特莱斯逛了逛，人好多"))
    }

    @Test
    fun `meituan egg command code is filtered`() {
        val text = "长按copy本段话下蛋2(p6nH6lYBbTk):// CA1371"
        assertTrue(DynPromoPolicy.shouldFilter(text))
        assertEquals("egg_code", DynPromoPolicy.matchReason(text))
        assertTrue(DynPromoPolicy.shouldFilter("复制本段话打开美团"))
        assertFalse(DynPromoPolicy.shouldFilter("下蛋是鸡的本能"))
    }

    @Test
    fun `lingning clearance article is filtered`() {
        val text = "开始断码了！李宁棉服神车现货！才109的价格！免费退换！\n" +
            "验货实拍！现货速发！！超多回购！\n" +
            "奥特莱斯清仓！！降价了！！\n" +
            "109抢李宁棉服，特价200单！！\n" +
            "纯捡漏的价格！有货的话就先拍！"
        assertTrue(DynPromoPolicy.shouldFilter(text))
        assertEquals("phrase:断码了", DynPromoPolicy.matchReason(text))
        assertTrue(DynPromoPolicy.shouldFilter("开始断码了，速来"))
    }
}
