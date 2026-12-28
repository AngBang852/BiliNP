package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 日志页下拉刷新纯逻辑：转角线性跟随下拉量、透明度渐显、只认顶部下拉。 */
class PullRefreshTest {
    private val density = 3.5f

    @Test fun rotationIsSlowLinearWithPullDistance() {
        assertEquals(0f, PullRefresh.rotationForPull(0f, density), 0f)
        // 慢速：每下拉 1dp 转 1°（60dp 只转 60°，不是一圈）
        assertEquals(60f, PullRefresh.rotationForPull(60f * density, density), 0.01f)
        assertEquals(90f, PullRefresh.rotationForPull(90f * density, density), 0.01f)
        // 往回推（负值 / 底部越界）不倒转出负角度
        assertEquals(0f, PullRefresh.rotationForPull(-50f, density), 0f)
    }

    @Test fun rotationCapsAtOneTurnInsteadOfSpinningSeveralTimes() {
        // 拉得再远也最多一圈，不会出现「一拉就转好几圈」
        assertEquals(PullRefresh.MAX_ROTATION_DEG, PullRefresh.rotationForPull(400f * density, density), 0f)
        assertEquals(PullRefresh.MAX_ROTATION_DEG, PullRefresh.rotationForPull(2000f, density), 0f)
        assertEquals(360f, PullRefresh.MAX_ROTATION_DEG, 0f)
        // 一圈以内是纯线性：相邻 7px 的转角增量恒定（无缓动）
        val a = PullRefresh.rotationForPull(100f, density)
        val b = PullRefresh.rotationForPull(107f, density)
        val c = PullRefresh.rotationForPull(200f, density)
        val d = PullRefresh.rotationForPull(207f, density)
        assertEquals(b - a, d - c, 0.001f)
    }

    @Test fun alphaFadesInAsGapOpens() {
        assertEquals(0f, PullRefresh.alphaForOffset(0f, density), 0f)
        assertEquals(0f, PullRefresh.alphaForOffset(12f * density, density), 0f)
        assertEquals(0f, PullRefresh.alphaForOffset(PullRefresh.FADE_START_DP * density, density), 0f)
        assertEquals(0.5f, PullRefresh.alphaForOffset(48f * density, density), 0.01f)
        assertEquals(1f, PullRefresh.alphaForOffset(PullRefresh.FADE_FULL_DP * density, density), 0f)
        assertEquals(1f, PullRefresh.alphaForOffset(200f * density, density), 0f)
        // 负位移（底部越界）不显示
        assertEquals(0f, PullRefresh.alphaForOffset(-80f, density), 0f)
        // 越往下拉越不透明（单调渐显）
        var previous = 0f
        for (dp in 0..90) {
            val a = PullRefresh.alphaForOffset(dp * density, density)
            assertTrue("monotonic at $dp", a >= previous)
            previous = a
        }
    }

    @Test fun menuRefreshRevealShowsFullyVisibleIndicator() {
        // 菜单刷新的出场位移要超过渐显完成点，图标滑出后是完全不透明的
        assertTrue(PullRefresh.MENU_REVEAL_DP > PullRefresh.FADE_FULL_DP)
        assertEquals(1f, PullRefresh.alphaForOffset(PullRefresh.MENU_REVEAL_DP * density, density), 0f)
        // 出场位移换算成阻尼后的越界量再映射回来，正好等于目标视觉位移
        val raw = RubberBand.rawFor(PullRefresh.MENU_REVEAL_DP * density, 320f * density)
        assertEquals(PullRefresh.MENU_REVEAL_DP * density, RubberBand.displacement(raw, 320f * density), 0.05f)
        // 出场比收起略快；收起时长与图标回位动画共用同一常量
        assertTrue(PullRefresh.REVEAL_DURATION_MS in 180L..300L)
        assertTrue(PullRefresh.COLLAPSE_DURATION_MS in 180L..320L)
    }

    @Test fun onlyPullPastThresholdTriggersRefreshOnRelease() {
        // 随便拉一下不刷新：阈值 96dp
        assertEquals(96f, PullRefresh.REFRESH_THRESHOLD_DP, 0f)
        assertFalse(PullRefresh.shouldRefresh(0f, density))
        assertFalse(PullRefresh.shouldRefresh(30f * density, density))
        assertFalse(PullRefresh.shouldRefresh(95f * density, density))
        assertTrue(PullRefresh.shouldRefresh(96f * density, density))
        assertTrue(PullRefresh.shouldRefresh(200f * density, density))
        // 底部越界（负值）永远不触发
        assertFalse(PullRefresh.shouldRefresh(-240f * density, density))
        // 阈值之后视觉透明度已经到 1（提示文字从「下拉刷新」变「松开刷新」时图标完全可见）
        val offsetAtThreshold = RubberBand.displacement(96f * density, 320f * density)
        assertEquals(1f, PullRefresh.alphaForOffset(offsetAtThreshold, density), 0f)
    }
}
