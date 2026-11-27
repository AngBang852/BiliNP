package com.bilipnp.app.feature.quality

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 画质决策纯逻辑单测 —— 语义对齐上游
 * `QualityDecisionScopeTest.grantRequiresLoginAndPremiumCeiling` 与
 * `PremiumQualityStateTest.loggedOutSelectionCannotActivateAfterLogin`。
 */
class QualityDecisionScopeTest {

    // ---- shouldGrant：登录 + 所选档位本身是会员档，缺一不可 ----

    @Test
    fun `grant requires login and premium ceiling`() {
        assertFalse(QualityDecisionScope.shouldGrant(loggedIn = false, ceilingIsPremium = true))
        assertFalse(QualityDecisionScope.shouldGrant(loggedIn = true, ceilingIsPremium = false))
        assertFalse(QualityDecisionScope.shouldGrant(loggedIn = false, ceilingIsPremium = false))
        assertTrue(QualityDecisionScope.shouldGrant(loggedIn = true, ceilingIsPremium = true))
    }

    @Test
    fun `free selection never triggers the module`() {
        val d = QualityDecisionScope.decide(
            loggedIn = true,
            selectedQn = 80,
            selectedIsPremium = false,
            serverOfferedQn = 80,
            serverOfferedIsPremium = false,
        )
        assertFalse(d.granted)
        assertEquals("no premium selection", d.reason)
    }

    @Test
    fun `logged out selection cannot activate after login semantics`() {
        // 未登录即选了会员档：决策点不放行；这条就是上游测试的原语义
        val d = QualityDecisionScope.decide(
            loggedIn = false,
            selectedQn = 112,
            selectedIsPremium = true,
            serverOfferedQn = 112,
            serverOfferedIsPremium = true,
        )
        assertFalse(d.granted)
        assertEquals("not logged in", d.reason)
    }

    @Test
    fun `server not returning the selection keeps actual quality`() {
        val d = QualityDecisionScope.decide(
            loggedIn = true,
            selectedQn = 112,
            selectedIsPremium = true,
            serverOfferedQn = null,
            serverOfferedIsPremium = false,
        )
        assertFalse(d.granted)
        assertEquals("server did not return selection; keep actual", d.reason)
    }

    @Test
    fun `server returning a non-premium quality keeps actual`() {
        val d = QualityDecisionScope.decide(
            loggedIn = true,
            selectedQn = 112,
            selectedIsPremium = true,
            serverOfferedQn = 80,
            serverOfferedIsPremium = false,
        )
        assertFalse(d.granted)
        assertEquals("server returned non-premium quality; keep actual", d.reason)
    }

    @Test
    fun `logged in premium selection granted inside window`() {
        val d = QualityDecisionScope.decide(
            loggedIn = true,
            selectedQn = 112,
            selectedIsPremium = true,
            serverOfferedQn = 112,
            serverOfferedIsPremium = true,
        )
        assertTrue(d.granted)
        assertEquals("grant within decision window", d.reason)
    }

    @Test
    fun `no selection at all never grants`() {
        val d = QualityDecisionScope.decide(
            loggedIn = true,
            selectedQn = 0,
            selectedIsPremium = true,
            serverOfferedQn = 112,
            serverOfferedIsPremium = true,
        )
        assertFalse(d.granted)
        assertEquals("no premium selection", d.reason)
    }

    // ---- VipWindow：帧内真、帧外假、嵌套安全、异常也退出 ----

    @Test
    fun `vip predicate is false outside the window`() {
        assertFalse(VipWindow.isActive())
        val token = VipWindow.begin()
        assertTrue(VipWindow.isActive())
        VipWindow.end(token)
        assertFalse(VipWindow.isActive())
    }

    @Test
    fun `nested frames count down correctly`() {
        val t1 = VipWindow.begin()
        val t2 = VipWindow.begin()
        VipWindow.end(t2)
        assertTrue("outer frame must survive inner end", VipWindow.isActive())
        VipWindow.end(t1)
        assertFalse(VipWindow.isActive())
    }

    @Test
    fun `stale token cannot close a newer frame`() {
        val t1 = VipWindow.begin()
        val t2 = VipWindow.begin()
        VipWindow.end(t1) // 旧令牌：不应关掉当前帧
        assertTrue(VipWindow.isActive())
        // 清理：depth 2 → 1 → 0。end(t1) 是空操作，所以必须补两次 end，
        // 否则泄漏的帧会污染同线程上后续运行的测试。
        VipWindow.end(t2)
        VipWindow.end(t1)
        assertFalse(VipWindow.isActive())
    }

    @Test
    fun `withFrame restores state even when the block throws`() {
        try {
            VipWindow.withFrame<String> { throw IllegalStateException("boom") }
        } catch (_: IllegalStateException) {
        }
        assertFalse("exception must not leak an open frame", VipWindow.isActive())
    }

    @Test
    fun `withFrame returns the block result`() {
        val v = VipWindow.withFrame { 42 }
        assertEquals(42, v)
        assertFalse(VipWindow.isActive())
    }
}
