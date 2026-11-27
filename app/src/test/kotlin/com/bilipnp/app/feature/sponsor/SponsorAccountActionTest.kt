package com.bilipnp.app.feature.sponsor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 账号面纯校验单测（批次8 第五段）。
 *
 * 设备层（AlertDialog / EditText / Handler）不属于 JVM 单测范围，所以动作层
 * 刻意把「能不能保存」抽成 [SponsorAccountAction.idProblem] /
 * [SponsorAccountAction.usernameProblem] 两个纯函数 —— 对话框按钮只是它们的调用方。
 */
class SponsorAccountActionTest {

    // ---- 私有 ID -------------------------------------------------------------

    @Test
    fun `empty private id is allowed and means clear`() {
        assertNull(SponsorAccountAction.idProblem(""))
        assertNull(SponsorAccountAction.idProblem("   "))
        assertNull(SponsorAccountAction.idProblem(null))
    }

    @Test
    fun `private id of at least 32 chars is allowed`() {
        assertNull(SponsorAccountAction.idProblem("A".repeat(32)))
        assertNull(SponsorAccountAction.idProblem("A".repeat(36)))
        assertNull(SponsorAccountAction.idProblem("  " + "A".repeat(36) + "  "))
    }

    @Test
    fun `short private id is rejected`() {
        assertEquals(SponsorAccountAction.MSG_ID_TOO_SHORT, SponsorAccountAction.idProblem("A".repeat(31)))
        assertEquals(SponsorAccountAction.MSG_ID_TOO_SHORT, SponsorAccountAction.idProblem("abc"))
    }

    @Test
    fun `generated private id passes validation`() {
        val id = SponsorAccountAction.generatePrivateId()
        assertNull(SponsorAccountAction.idProblem(id))
        assertTrue(SponsorIdentity.isValid(id))
    }

    // ---- 公开用户名 -----------------------------------------------------------

    @Test
    fun `empty username is allowed and means clear`() {
        assertNull(SponsorAccountAction.usernameProblem(""))
        assertNull(SponsorAccountAction.usernameProblem("   "))
        assertNull(SponsorAccountAction.usernameProblem(null))
    }

    @Test
    fun `username length bounds are inclusive`() {
        assertNull(SponsorAccountAction.usernameProblem("a".repeat(SponsorAccountAction.USERNAME_MIN)))
        assertNull(SponsorAccountAction.usernameProblem("a".repeat(SponsorAccountAction.USERNAME_MAX)))
    }

    @Test
    fun `username outside bounds is rejected`() {
        assertEquals(
            SponsorAccountAction.MSG_USERNAME_BAD,
            SponsorAccountAction.usernameProblem("a".repeat(SponsorAccountAction.USERNAME_MIN - 1)),
        )
        assertEquals(
            SponsorAccountAction.MSG_USERNAME_BAD,
            SponsorAccountAction.usernameProblem("a".repeat(SponsorAccountAction.USERNAME_MAX + 1)),
        )
    }

    @Test
    fun `username with whitespace or control chars is rejected`() {
        assertEquals(SponsorAccountAction.MSG_USERNAME_BAD, SponsorAccountAction.usernameProblem("a b"))
        assertEquals(SponsorAccountAction.MSG_USERNAME_BAD, SponsorAccountAction.usernameProblem("a\tb"))
        assertEquals(SponsorAccountAction.MSG_USERNAME_BAD, SponsorAccountAction.usernameProblem("a\u0000b"))
        assertEquals(SponsorAccountAction.MSG_USERNAME_BAD, SponsorAccountAction.usernameProblem("a\nb"))
    }

    @Test
    fun `username allows common symbols`() {
        assertNull(SponsorAccountAction.usernameProblem("yuike_cat"))
        assertNull(SponsorAccountAction.usernameProblem("yuike-cat.1"))
        assertNull(SponsorAccountAction.usernameProblem("猫娘Yuike"))
        // 中文可行，但带空格的仍然不行。
        assertEquals(SponsorAccountAction.MSG_USERNAME_BAD, SponsorAccountAction.usernameProblem("猫娘 Yuike"))
    }

    // ---- 摘要文案 -------------------------------------------------------------

    /**
     * 回归钉子（对抗审查 F7）：早期这条断言的是 `SponsorIdentity.describe`，
     * 于是把 `privateIdSummary()` 改成**直接返回明文**也照样全绿 —— 测试根本没打在
     * 生产路径上。现在打的是 `privateIdSummaryOf`，改坏它必翻红。
     */
    @Test
    fun `private id summary masks the production path`() {
        val full = "A".repeat(20) + "B".repeat(16)

        val summary = SponsorAccountAction.privateIdSummaryOf(full)

        assertFalse("full id leaked into summary", summary.contains(full))
        assertFalse("middle chunk leaked", summary.contains("AAAAAAAAAAAAAAAAAAAA"))
        assertTrue(summary.startsWith("AAAA"))
        assertTrue(summary.endsWith("BBBB（36 位）"))
        assertEquals(SponsorAccountAction.SUMMARY_UNSET, SponsorAccountAction.privateIdSummaryOf(""))
        assertEquals(SponsorAccountAction.SUMMARY_UNSET, SponsorAccountAction.privateIdSummaryOf(null))
        assertEquals(SponsorAccountAction.SUMMARY_UNSET, SponsorAccountAction.privateIdSummaryOf("   "))
    }

    /**
     * F4：派生值百毫秒量级，行摘要里**不许**跑 5000 轮 SHA-256（行是主线程构建的）。
     *
     * ★ 2026-11-01 行为变更：行从「点击查看派生值」改成**内联显示**。
     *   但约束没变 —— 摘要只能读缓存：没有缓存时必须是「计算中…」，
     *   有缓存时最多 16 位（完整 64 位只在后台算完的整串接口里出）。
     */
    @Test
    fun `public id row summary never derives synchronously`() {
        val s = SponsorAccountAction.publicIdSummaryInline()
        // 没私有 ID ⇒ 空缓存 ⇒ 必须落到「计算中…」，而不是现场算出一个值
        assertTrue(
            "summary must be computing-placeholder or a <=16-char cached prefix, was=$s",
            s == SponsorAccountAction.SUMMARY_PUBLIC_ID_COMPUTING || s.length <= 16,
        )
        assertFalse(s.contains("4006b0d3d8e6fd1a"))
    }

    @Test
    fun `public id body explains the derivation and prints the value`() {
        val body = SponsorAccountAction.publicIdText("deadbeef")

        assertTrue(body.contains("deadbeef"))
        assertTrue(body.contains(SponsorIdentity.HASH_ROUNDS.toString()))
        assertTrue(body.contains("私有 ID"))
        assertTrue(SponsorAccountAction.publicIdText("").contains(SponsorAccountAction.SUMMARY_UNSET))
    }

    /** F5：文案必须成对 —— 「正在提交」不能出现在拉取路径上。 */
    @Test
    fun `fetching texts are distinct per action`() {
        assertNotEquals(SponsorAccountAction.MSG_FETCHING_CONTRIBUTION, SponsorAccountAction.MSG_FETCHING)
        assertTrue(SponsorAccountAction.MSG_FETCHING_CONTRIBUTION.contains("拉取"))
    }

    /** 门控文案与 [SponsorFeature] 同源，两处写死会漂移。 */
    @Test
    fun `gate texts come from the single source of truth`() {
        assertEquals(SponsorFeature.MSG_NET_OFF, SponsorAccountAction.MSG_NET_OFF)
        assertEquals(SponsorFeature.MSG_NO_ID, SponsorAccountAction.MSG_NO_ID)
        assertEquals(SponsorFeature.MSG_BUSY, SponsorAccountAction.MSG_BUSY)
    }
}
