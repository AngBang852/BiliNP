package com.bilipnp.app.feature.quality

import com.bilipnp.app.core.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「半屏清晰度 / Wi-Fi 网络视频全屏清晰度 / 移动网络视频全屏清晰度」三项的纯逻辑单测（批次18）。
 *
 * 上游落点：`patches/VideoQualityPatch.java` 的
 * `halfScreenQuality()/fullScreenQuality()/mobileFullScreenQuality()` 与
 * `getMatchedHalfScreenQuality()`（`"1"` = 跟随全屏）、`getMatchedFullScreenQuality()`（按网络二选一）。
 *
 * 宿主锚点（dxq.py，2026-10-17）：`PlayViewReq` 无任何屏幕状态字段
 * ⇒ 请求层不可分半屏/全屏，本模块口径见 [DefaultQnPolicy] 的 KDoc（如实半装）。
 */
class DefaultQnPolicyTest {

    private fun defaults(): Map<String, Any> {
        val f = Prefs::class.java.getDeclaredField("DEFAULTS").also { it.isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return f.get(Prefs) as Map<String, Any>
    }

    // ---------------- 锚点 ----------------

    @Test
    fun `full screen list matches upstream arrays xml verbatim`() {
        // ★ 2026-10-30 用户：「几个清晰度选项里的选项数量不全」。
        //   上游 arrays.xml:3-32 = 13 项（无「跟随全屏」），逐字对齐。
        assertEquals(13, DefaultQnPolicy.FULL_VALUES.size)
        assertEquals(DefaultQnPolicy.FULL_VALUES.size, DefaultQnPolicy.FULL_LABELS.size)
        assertEquals(
            listOf("0", "127", "126", "125", "120", "116", "112", "80", "74", "64", "32", "16", "6"),
            DefaultQnPolicy.FULL_VALUES.map { it.toString() },
        )
        assertEquals(
            listOf(
                "默认", "8K 超高清", "杜比视界", "HDR 真彩", "4K 超清", "1080P 60帧",
                "1080P 高码率", "1080P 高清", "720P 60帧", "720P 高清", "480P 清晰", "360P 流畅", "240P 极速",
            ),
            DefaultQnPolicy.FULL_LABELS.map { it.toString() },
        )
        // 全屏档里不该有「跟随全屏」（那是半屏专有语义）
        assertFalse(DefaultQnPolicy.FULL_VALUES.contains(DefaultQnPolicy.FOLLOW_FULL))
    }

    @Test
    fun `half screen list is full list plus follow marker`() {
        // 上游 arrays.xml:33-63 = 14 项 = 全屏 13 项 + 第 2 位「跟随全屏清晰度」
        assertEquals(14, DefaultQnPolicy.HALF_VALUES.size)
        assertEquals(DefaultQnPolicy.HALF_VALUES.size, DefaultQnPolicy.HALF_LABELS.size)
        assertEquals(DefaultQnPolicy.OFF, DefaultQnPolicy.HALF_VALUES[0])
        assertEquals(DefaultQnPolicy.FOLLOW_FULL, DefaultQnPolicy.HALF_VALUES[1])
        assertEquals("跟随全屏清晰度", DefaultQnPolicy.HALF_LABELS[1].toString())
        // 其余 12 项与全屏列表一一对应
        val rest = DefaultQnPolicy.HALF_VALUES.drop(2).map { it.toString() }
        assertEquals(DefaultQnPolicy.FULL_VALUES.drop(1).map { it.toString() }, rest)
        val restLabels = DefaultQnPolicy.HALF_LABELS.drop(2).map { it.toString() }
        assertEquals(DefaultQnPolicy.FULL_LABELS.drop(1).map { it.toString() }, restLabels)
    }

    @Test
    fun `mini window list mirrors the half screen list`() {
        // 小窗是本模块额外项，用户要求它也有「跟随全屏清晰度」⇒ 复用半屏列表。
        assertEquals(DefaultQnPolicy.HALF_VALUES.size, DefaultQnPolicy.MINI_VALUES.size)
        assertEquals(DefaultQnPolicy.HALF_LABELS.size, DefaultQnPolicy.MINI_LABELS.size)
        assertEquals("跟随全屏清晰度", DefaultQnPolicy.MINI_LABELS[1].toString())
    }

    @Test
    fun `every high quality tier from upstream is present`() {
        // 旧列表缺这四项，正是「选项数量不全」的本体。
        for (qn in listOf("127", "126", "125", "120", "116", "112", "80", "74", "64", "32", "16", "6")) {
            assertTrue("$qn 必须在档位里", DefaultQnPolicy.FULL_VALUES.contains(qn))
        }
    }

    @Test
    fun `fnval and fourk thresholds follow upstream constants`() {
        // 上游 Constants.MAX_FNVAL = 16|64|128|256|512|1024|2048
        assertEquals(16 or 64 or 128 or 256 or 512 or 1024 or 2048, DefaultQnPolicy.MAX_FNVAL)
        assertEquals(125, DefaultQnPolicy.FNVAL_MIN)
        assertEquals(120, DefaultQnPolicy.FOURK_MIN)
        assertFalse("默认档不需要 fnval 位", DefaultQnPolicy.needsFnval(0))
        assertFalse("4K 不需要 fnval（要的是 fourk）", DefaultQnPolicy.needsFnval(120))
        assertTrue("HDR 需要 fnval", DefaultQnPolicy.needsFnval(125))
        assertTrue("杜比视界需要 fnval", DefaultQnPolicy.needsFnval(126))
        assertTrue("8K 需要 fnval", DefaultQnPolicy.needsFnval(127))
        assertFalse("1080P 不需要 fourk", DefaultQnPolicy.needsFourk(112))
        assertTrue("4K 需要 fourk", DefaultQnPolicy.needsFourk(120))
        // 幂等：已有位不丢，重复调用结果一致
        assertEquals(DefaultQnPolicy.MAX_FNVAL, DefaultQnPolicy.fnvalFor(0, 125))
        assertEquals(DefaultQnPolicy.MAX_FNVAL or 4, DefaultQnPolicy.fnvalFor(4, 126))
        assertEquals(4, DefaultQnPolicy.fnvalFor(4, 112))
    }

    @Test
    fun `keys cover exactly the four quality settings`() {
        // ★ 2026-10-30 用户：「下面再加一个小窗清晰度跟跟随全屏清晰度」⇒ 第四项 K_ROAM_QN_MINI。
        assertEquals(4, DefaultQnPolicy.KEYS.size)
        assertEquals(Prefs.K_ROAM_QN_HALF, DefaultQnPolicy.KEYS[0])
        assertEquals(Prefs.K_ROAM_QN_FULL_WIFI, DefaultQnPolicy.KEYS[1])
        assertEquals(Prefs.K_ROAM_QN_FULL_MOBILE, DefaultQnPolicy.KEYS[2])
        assertEquals(Prefs.K_ROAM_QN_MINI, DefaultQnPolicy.KEYS[3])
        for (k in DefaultQnPolicy.KEYS) assertTrue(k, k.startsWith("roam.qn."))
    }

    @Test
    fun `version note names the dex-verified host facts`() {
        val note = DefaultQnPolicy.versionNote()
        assertTrue(note, note.contains("PlayViewReq"))
        assertTrue(note, note.contains("player_default_qn_metered"))
        assertTrue(note, note.contains("半装"))
    }

    // ---------------- 解析 ----------------

    @Test
    fun `qnOf parses only positive numbers`() {
        assertEquals(0, DefaultQnPolicy.qnOf(null))
        assertEquals(0, DefaultQnPolicy.qnOf(""))
        assertEquals(0, DefaultQnPolicy.qnOf("   "))
        assertEquals(0, DefaultQnPolicy.qnOf("0"))
        assertEquals(0, DefaultQnPolicy.qnOf("-5"))
        assertEquals(0, DefaultQnPolicy.qnOf("abc"))
        assertEquals(112, DefaultQnPolicy.qnOf("112"))
        assertEquals(120, DefaultQnPolicy.qnOf(" 120 "))
    }

    @Test
    fun `follow marker is exactly one`() {
        assertTrue(DefaultQnPolicy.isFollow("1"))
        assertTrue(DefaultQnPolicy.isFollow(" 1 "))
        assertFalse(DefaultQnPolicy.isFollow("0"))
        assertFalse(DefaultQnPolicy.isFollow("11"))
        assertFalse(DefaultQnPolicy.isFollow(null))
    }

    @Test
    fun `configured is true when any of the three is usable`() {
        assertFalse(DefaultQnPolicy.isConfigured("0", "0", "0"))
        assertFalse(DefaultQnPolicy.isConfigured(null, null, null))
        assertTrue(DefaultQnPolicy.isConfigured("1", "0", "0"))
        assertTrue(DefaultQnPolicy.isConfigured("0", "112", "0"))
        assertTrue(DefaultQnPolicy.isConfigured("0", "0", "64"))
    }

    // ---------------- 生效档位 ----------------

    @Test
    fun `full screen quality wins on the matching network`() {
        assertEquals(112, DefaultQnPolicy.resolve("0", "112", "64", isWifi = true))
        assertEquals(64, DefaultQnPolicy.resolve("0", "112", "64", isWifi = false))
    }

    @Test
    fun `unknown network falls back to the mobile option`() {
        assertEquals(64, DefaultQnPolicy.resolve("0", "112", "64", isWifi = null))
        // 移动档关闭、Wi-Fi 档开着但网络未知 ⇒ 不介入（不把 Wi-Fi 档用到移动网络上）
        assertNull(DefaultQnPolicy.resolve("0", "112", "0", isWifi = null))
    }

    @Test
    fun `half screen quality is only a fallback when full is off`() {
        assertEquals(80, DefaultQnPolicy.resolve("80", "0", "0", isWifi = true))
        // 全屏档开着时半屏档不参与
        assertEquals(112, DefaultQnPolicy.resolve("80", "112", "0", isWifi = true))
        // 半屏 = 跟随全屏：全屏关 ⇒ 不介入（对齐上游 half == 1 -> defaultQn()）
        assertNull(DefaultQnPolicy.resolve("1", "0", "0", isWifi = true))
        assertNull(DefaultQnPolicy.resolve(null, null, null, isWifi = true))
    }

    // ---------------- 只提升不降低 ----------------

    @Test
    fun `shouldRaise only raises, never lowers`() {
        assertTrue(DefaultQnPolicy.shouldRaise(64, 112, userPicked = false))
        assertTrue(DefaultQnPolicy.shouldRaise(0, 112, userPicked = false))
        assertFalse("equal target must not rewrite", DefaultQnPolicy.shouldRaise(112, 112, userPicked = false))
        assertFalse("higher current must not be lowered", DefaultQnPolicy.shouldRaise(120, 112, userPicked = false))
        assertFalse("no target means no-op", DefaultQnPolicy.shouldRaise(64, null, userPicked = false))
        assertFalse("user picked this session", DefaultQnPolicy.shouldRaise(64, 112, userPicked = true))
        assertFalse("negative current (unreadable) is a no-op", DefaultQnPolicy.shouldRaise(-1, 112, userPicked = false))
    }

    // ---------------- 描述 ----------------

    @Test
    fun `descriptions are human readable`() {
        assertEquals("默认", DefaultQnPolicy.describeRaw("0"))
        assertEquals("默认", DefaultQnPolicy.describeRaw(null))
        assertEquals("跟随全屏清晰度", DefaultQnPolicy.describeRaw("1"))
        // 值 → 中文档位名（不再输出 qn=112 这种机器可读串）
        assertEquals("1080P 高码率", DefaultQnPolicy.describeRaw("112"))
        assertEquals("8K 超高清", DefaultQnPolicy.describeRaw("127"))
        assertEquals("qn=999", DefaultQnPolicy.labelOf("999"))
        val d = DefaultQnPolicy.describe("1", "112", "0")
        assertTrue(d, d.contains("半屏=跟随全屏清晰度"))
        assertTrue(d, d.contains("Wi-Fi=1080P 高码率"))
        assertTrue(d, d.contains("移动=默认"))
    }

    @Test
    fun `mini follow marker does not leak into the request qn`() {
        // 小窗选「跟随全屏清晰度」且全屏档没配 ⇒ 不介入（不能把 1 当成 qn=1 去改写请求）
        assertNull(DefaultQnPolicy.resolve("0", "0", "0", isWifi = true, mini = "1"))
        // 全屏档配了 ⇒ 听全屏档的
        assertEquals(112, DefaultQnPolicy.resolve("0", "112", "0", isWifi = true, mini = "1"))
        // 小窗自己选了具体档 ⇒ 兜底生效
        assertEquals(64, DefaultQnPolicy.resolve("0", "0", "0", isWifi = true, mini = "64"))
    }

    // ---------------- 配置面结构性守卫 ----------------

    @Test
    fun `three keys are whitelisted and default to off`() {
        val wl = Prefs.KEY_WHITELIST
        val d = defaults()
        for (k in DefaultQnPolicy.KEYS) {
            assertTrue("$k missing from KEY_WHITELIST", wl.contains(k))
            assertEquals("$k default", DefaultQnPolicy.OFF, d[k])
        }
    }

    @Test
    fun `follow marker is only meaningful for half and mini`() {
        // 全屏列表没有 `1`，所以「全屏档被存成 1」这种情况只可能来自旧版本/手工导入 ——
        // resolve 必须把它当「不介入」而不是 qn=1（旧版把 1 当成档位塞进过全屏列表）。
        assertNull(DefaultQnPolicy.resolve("0", "1", "0", isWifi = true))
    }

    @Test
    fun `default quality steps aside once the user picks in the panel`() {
        // ★ 2026-10-30 用户：「选择了画质并没有生效」—— 手动降档后被默认档顶回去。
        // 用户没选过 ⇒ 默认档生效；选过 ⇒ 一律不介入（含「自动」）。
        assertEquals(112, DefaultQnPolicy.defaultShouldApply(switchEnabled = true, userPicked = false, target = 112))
        assertNull(DefaultQnPolicy.defaultShouldApply(switchEnabled = true, userPicked = true, target = 112))
        assertNull(DefaultQnPolicy.defaultShouldApply(switchEnabled = false, userPicked = false, target = 112))
        assertNull("没配默认档", DefaultQnPolicy.defaultShouldApply(switchEnabled = true, userPicked = false, target = null))
    }
}
