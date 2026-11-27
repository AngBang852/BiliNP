package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「自动领取卡券及经验」的纯逻辑单测（批次25）。
 *
 * 这一项没有宿主锚点（上游是 `ApplicationDelegate` 启动后自建 HTTP 调用），
 * 所以单测只覆盖**参数拼装、响应判定、券类型挑选**这三段纯函数。
 */
class CouponPolicyTest {

    @Test
    fun `anchors are literal`() {
        assertEquals(115, CouponPolicy.SITE)
        assertEquals("https://api.bilibili.com/x/vip/privilege/my", CouponPolicy.INFO_URL)
        assertEquals("https://api.bilibili.com/x/vip/privilege/receive", CouponPolicy.RECEIVE_URL)
        assertEquals("https://api.bilibili.com/x/vip/experience/add", CouponPolicy.EXPERIENCE_URL)
        assertEquals("https://api.bilibili.com/x/share/finish", CouponPolicy.SHARE_URL)
        assertEquals(7, CouponPolicy.COUPON_TYPE_MAX)
        assertEquals(9, CouponPolicy.EXPERIENCE_TYPE)
        assertEquals("170001", CouponPolicy.SHARE_OID)
        assertEquals(10, CouponPolicy.SHARE_CIDS.size)
        assertEquals(2_000L, CouponPolicy.START_DELAY_MS)
        assertTrue(CouponPolicy.SIG, CouponPolicy.SIG.contains("auto_coupon"))
        assertEquals("roam.auto_coupon", Prefs.K_ROAM_AUTO_COUPON)
        assertEquals(Prefs.K_ROAM_ACCESS_KEY, CouponPolicy.ACCESS_KEY)
    }

    @Test
    fun `version note keeps the difference on record`() {
        val note = CouponPolicy.versionNote()
        assertTrue(note, note.contains("CouponAutoReceiver"))
        assertTrue(note, note.contains("access_key"))
        assertTrue(note, note.contains("LibBili#signQuery"))
    }

    @Test
    fun `access key is appended without breaking existing query`() {
        assertEquals(
            "${CouponPolicy.INFO_URL}?access_key=abc",
            CouponPolicy.withAccessKey(CouponPolicy.INFO_URL, "abc"),
        )
        assertEquals(
            "${CouponPolicy.INFO_URL}?a=1&access_key=abc",
            CouponPolicy.withAccessKey("${CouponPolicy.INFO_URL}?a=1", " abc "),
        )
        assertNull(CouponPolicy.withAccessKey(CouponPolicy.INFO_URL, ""))
        assertNull(CouponPolicy.withAccessKey(CouponPolicy.INFO_URL, "   "))
    }

    @Test
    fun `coupon types follow the upstream predicate order`() {
        val json = """
            {"code":0,"data":{"list":[
              {"type":1,"state":0,"vip_type":1},
              {"type":2,"state":1,"vip_type":1},
              {"type":3,"state":0,"vip_type":0},
              {"type":9,"state":0,"vip_type":1},
              {"type":8,"state":0,"vip_type":1},
              {"type":4,"state":2,"vip_type":2}
            ]}}
        """.trimIndent()
        assertEquals(listOf(1, 4), CouponPolicy.couponTypes(json))
        // 裸 list 形状也认
        assertEquals(listOf(1), CouponPolicy.couponTypes("""{"code":0,"list":[{"type":1,"state":0,"vipType":1}]}"""))
        // 脏输入一律空表
        assertEquals(emptyList<Int>(), CouponPolicy.couponTypes(null))
        assertEquals(emptyList<Int>(), CouponPolicy.couponTypes(""))
        assertEquals(emptyList<Int>(), CouponPolicy.couponTypes("not json"))
    }

    @Test
    fun `experience is only needed when unclaimed and vip`() {
        assertTrue(CouponPolicy.needExperience("""{"data":{"list":[{"type":9,"state":0,"vip_type":1}]}}"""))
        assertFalse(CouponPolicy.needExperience("""{"data":{"list":[{"type":9,"state":1,"vip_type":1}]}}"""))
        assertFalse(CouponPolicy.needExperience("""{"data":{"list":[{"type":9,"state":0,"vip_type":0}]}}"""))
        assertFalse(CouponPolicy.needExperience("""{"data":{"list":[{"type":1,"state":0,"vip_type":1}]}}"""))
        assertFalse(CouponPolicy.needExperience(null))
    }

    @Test
    fun `response code decides success`() {
        assertTrue(CouponPolicy.isOk("""{"code":0,"message":"0"}"""))
        assertFalse(CouponPolicy.isOk("""{"code":-101,"message":"not login"}"""))
        assertFalse(CouponPolicy.isOk("""{}"""))
        assertFalse(CouponPolicy.isOk(""))
        assertFalse(CouponPolicy.isOk("oops"))
    }

    @Test
    fun `share cid picking is deterministic`() {
        assertEquals(CouponPolicy.SHARE_CIDS[0], CouponPolicy.pickShareCid(0))
        assertEquals(CouponPolicy.SHARE_CIDS[3], CouponPolicy.pickShareCid(3))
        assertEquals(CouponPolicy.SHARE_CIDS[0], CouponPolicy.pickShareCid(10))
        assertEquals(CouponPolicy.SHARE_CIDS[0], CouponPolicy.pickShareCid(-5))
    }

    @Test
    fun `share params and success judgement`() {
        val f = CouponPolicy.shareFields("KEY", "279786")
        assertEquals("KEY", f["access_key"])
        assertEquals("170001", f["oid"])
        assertEquals("279786", f["sid"])
        assertEquals("true", f["success"])
        assertEquals("main.ugc-video-detail.0.0.pv", f["share_id"])

        assertTrue(CouponPolicy.shareSucceeded("""{"code":0,"data":{"toast":"分享成功"}}"""))
        assertFalse(CouponPolicy.shareSucceeded("""{"code":0,"data":{}}"""))
        assertFalse(CouponPolicy.shareSucceeded("""{"code":-400}"""))
        assertFalse(CouponPolicy.shareSucceeded(null))
    }

    @Test
    fun `summary lists only what was received`() {
        assertEquals("", CouponPolicy.summary(0, false, false))
        assertEquals("2张卡券", CouponPolicy.summary(2, false, false))
        assertEquals("2张卡券、大会员每日经验", CouponPolicy.summary(2, true, false))
        assertEquals("1张卡券、大会员每日经验、每日视频分享经验", CouponPolicy.summary(1, true, true))
    }

    @Test
    fun `prefs key is whitelisted and defaults to off`() {
        assertTrue(Prefs.KEY_WHITELIST.contains(Prefs.K_ROAM_AUTO_COUPON))
        assertTrue(CouponPolicy.KEYS.contains(Prefs.K_ROAM_AUTO_COUPON))
        assertTrue(Prefs.K_ROAM_AUTO_COUPON.startsWith("roam."))
        assertEquals(false, defaults()[Prefs.K_ROAM_AUTO_COUPON])
    }

    @Suppress("UNCHECKED_CAST")
    private fun defaults(): Map<String, Any> {
        val field = Prefs::class.java.getDeclaredField("DEFAULTS")
        field.isAccessible = true
        return field.get(Prefs) as Map<String, Any>
    }
}
