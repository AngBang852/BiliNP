package com.bilipnp.app.ui.nativeui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 透镜数学的验收基准。
 *
 * 期望值来自 `Kyant0/AndroidLiquidGlass` 的着色器公式（经 WeKit `ui/content/liquid/Lens.kt`
 * vendored，Apache-2.0）。**方向约定按参考实现**：
 *
 * ```
 * d      = circleMap(1 - (-sd)/H) * amount      // amount 由调用方取负
 * sample = coord + d * grad                     // grad 指向外，d 为负 ⇒ 取样点向心移动
 * ```
 *
 * 也就是说：边缘把**靠近内侧的一条带**压进边缘，这才是原式的方向。上一版的错误是曲线（用了
 * `band²`）与内部没有直通，而不是符号。
 */
class XmarkDockOpticsTest {
    @Test fun circleMapMatchesTheReferenceFormula() {
        assertEquals(0f, XmarkDockOptics.circleMap(0f), 1e-6f)
        assertEquals(1f, XmarkDockOptics.circleMap(1f), 1e-6f)
        // 1 - sqrt(1 - 0.25) = 0.1339746
        assertEquals(0.1339746f, XmarkDockOptics.circleMap(0.5f), 1e-5f)
        // 一条 key 性质：靠近边缘时斜率发散（这是"压缩带"的来源）
        val nearEdge = XmarkDockOptics.circleMap(0.99f) - XmarkDockOptics.circleMap(0.98f)
        val nearCentre = XmarkDockOptics.circleMap(0.02f) - XmarkDockOptics.circleMap(0.01f)
        assertTrue("edge slope must diverge", nearEdge > nearCentre * 5f)
    }

    @Test fun smoothstepIsNotTheCurve() {
        // 上一版用 band² · A：H=34、d=17（中点）时得 0.25A = 6.5。circleMap 下同一点不同。
        val viaCircle = XmarkDockOptics.displacement(17f, 34f, 26f)
        assertEquals("circleMap(0.5)*26 = 3.483", 3.483f, viaCircle, 0.01f)
        assertNotEquals(6.5f, viaCircle, 0.5f)
    }

    @Test fun interiorOfTheLensIsUndisplaced() {
        // 表面 300x80、半径 40：中心点 -sd = 40 远大于 H=24 ⇒ 零位移，文字必须清晰。
        val out = FloatArray(2)
        XmarkDockOptics.offset(150f, 40f, 300f, 80f, 40f, 24f, 24f, false, out)
        assertEquals(0f, out[0], 1e-4f)
        assertEquals(0f, out[1], 1e-4f)
    }

    @Test fun displacementOnlyHappensInsideTheHeightBand() {
        val out = FloatArray(2)
        // 左边缘 1px 处：-sd = 1 < H ⇒ 必须折射
        XmarkDockOptics.offset(1f, 40f, 300f, 80f, 40f, 24f, 24f, false, out)
        assertTrue("edge must refract, got ${out[0]}", abs(out[0]) > 1f)
        // 距边缘 30px（> H=24）：-sd = 30 ⇒ 零位移
        XmarkDockOptics.offset(30f, 40f, 300f, 80f, 40f, 24f, 24f, false, out)
        assertEquals(0f, out[0], 1e-4f)
    }

    @Test fun rimsCompressTowardTheCentreOnAllFourEdges() {
        // 取样点朝内：左边缘样本向右、右边缘向左、上边缘向下、下边缘向上。
        val out = FloatArray(2)
        XmarkDockOptics.offset(2f, 40f, 300f, 80f, 40f, 24f, 24f, false, out)
        assertTrue("left rim samples inward, got ${out[0]}", out[0] > 0f)
        assertEquals(0f, out[1], 1e-3f)
        XmarkDockOptics.offset(298f, 40f, 300f, 80f, 40f, 24f, 24f, false, out)
        assertTrue("right rim samples inward, got ${out[0]}", out[0] < 0f)
        XmarkDockOptics.offset(150f, 2f, 300f, 80f, 40f, 24f, 24f, false, out)
        assertTrue("top rim samples inward, got ${out[1]}", out[1] > 0f)
        XmarkDockOptics.offset(150f, 78f, 300f, 80f, 40f, 24f, 24f, false, out)
        assertTrue("bottom rim samples inward, got ${out[1]}", out[1] < 0f)
    }

    @Test fun displacementGrowsTowardTheRim() {
        // 越靠边位移越大（circleMap 单调递增）
        val near = FloatArray(2)
        val far = FloatArray(2)
        XmarkDockOptics.offset(1f, 40f, 300f, 80f, 40f, 24f, 24f, false, near)
        XmarkDockOptics.offset(12f, 40f, 300f, 80f, 40f, 24f, 24f, false, far)
        assertTrue(abs(near[0]) > abs(far[0]))
    }

    @Test fun cornerNormalIsDiagonal() {
        // 100x100、半径 40，取左下圆角内的点 (8,8)：法线是 45° 对角线，两分量等值。
        val out = FloatArray(2)
        XmarkDockOptics.offset(8f, 8f, 100f, 100f, 40f, 60f, 24f, false, out)
        assertTrue("corner x must point inward, got ${out[0]}", out[0] > 0f)
        assertTrue("corner y must point inward, got ${out[1]}", out[1] > 0f)
        assertEquals(out[0], out[1], 0.05f)
    }

    @Test fun depthEffectRotatesTheNormalTowardTheCentre() {
        // 胶囊 300x80、半径 40，取底部靠左 (120,76)：外法线是正下方 (0,1)，向心方向是 (-0.64,0.77)，
        // 两者不同向 —— 叠加后方向必然改变。这是药丸按压时"鼓起来"的来源。
        val flat = FloatArray(2)
        val deep = FloatArray(2)
        XmarkDockOptics.offset(120f, 76f, 300f, 80f, 40f, 24f, 24f, false, flat)
        XmarkDockOptics.offset(120f, 76f, 300f, 80f, 40f, 24f, 24f, true, deep)
        val flatAngle = kotlin.math.atan2(flat[1], flat[0])
        val deepAngle = kotlin.math.atan2(deep[1], deep[0])
        assertTrue("depth effect must rotate the sample direction ($flatAngle vs $deepAngle)",
            abs(flatAngle - deepAngle) > 0.05f)
    }

    @Test fun dispersionIsDiagonalOnly() {
        // 四边中点与中心：x 或 y 为 0 ⇒ 权重 0（彩虹只出现在角上）
        assertEquals(0f, XmarkDockOptics.dispersionWeight(150f, 2f, 300f, 80f), 1e-4f)
        assertEquals(0f, XmarkDockOptics.dispersionWeight(2f, 40f, 300f, 80f), 1e-4f)
        assertEquals(0f, XmarkDockOptics.dispersionWeight(150f, 40f, 300f, 80f), 1e-4f)
        // 四角：|权重| → 1，且对角符号相反
        assertTrue(XmarkDockOptics.dispersionWeight(2f, 2f, 300f, 80f) > 0.8f)
        assertTrue(XmarkDockOptics.dispersionWeight(298f, 78f, 300f, 80f) > 0.8f)
        assertTrue(XmarkDockOptics.dispersionWeight(2f, 78f, 300f, 80f) < -0.8f)
        assertTrue(XmarkDockOptics.dispersionWeight(298f, 2f, 300f, 80f) < -0.8f)
    }

    @Test fun roundedSdfMatchesTheStandardFormula() {
        // 100x100 盒、半径 20：中心到最近边界 = -50
        assertEquals(-50f, XmarkDockOptics.roundedSdf(0f, 0f, 50f, 50f, 20f), 1e-4f)
        // 60x60 盒、半径 10：中心到最近边界 = -30
        assertEquals(-30f, XmarkDockOptics.roundedSdf(0f, 0f, 50f, 30f, 10f), 1e-4f)
        // 左侧外 10px（直边段）
        assertEquals(10f, XmarkDockOptics.roundedSdf(-60f, 0f, 50f, 30f, 10f), 1e-4f)
        // 圆角外一点：到圆角圆心的距离再减半径 —— (-55,35) 到角心 (-40,20) 是 21.213，减 10 = 11.213
        assertEquals(11.213f, XmarkDockOptics.roundedSdf(-55f, 35f, 50f, 30f, 10f), 0.01f)
    }

    @Test fun normalIsAnalyticAndUnitLength() {
        val out = FloatArray(2)
        for (x in listOf(-48f, -20f, 0f, 20f, 48f)) {
            XmarkDockOptics.normal(x, 0f, 50f, 30f, 10f, out)
            assertEquals(1f, sqrt(out[0] * out[0] + out[1] * out[1]), 1e-4f)
        }
    }

    @Test fun bilinearInterpolationAndClamp() {
        val p = intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(),
            0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        assertEquals(0xFF808080.toInt(), XmarkDockOptics.bilinear(p, 2, 2, 0.5f, 0.5f))
        assertEquals(p[0], XmarkDockOptics.bilinear(p, 2, 2, -99f, -99f))
        assertEquals(p[3], XmarkDockOptics.bilinear(p, 2, 2, 99f, 99f))
    }

    @Test fun displacementIsClampedSoTheBackdropCannotBeTorn() {
        assertTrue(abs(XmarkDockOptics.displacement(0f, 24f, 9999f)) <=
            XmarkDockOptics.MAX_DISPLACEMENT)
    }

    @Test fun cpuShadePullsBrighterContentIntoTheLeftRim() {
        // 横向渐变（右亮）：左边缘取样点向心 = 向右 = 更亮。
        val size = 64
        val tile = IntArray(size * size) { index -> grey((index % size) * 4) }
        val normal = FloatArray(2)
        val flatLeft = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 1f, 32f,
            64f, 64f, 32f, 0f, 0f, false, 0f, 0f, 0f, 0f, normal)
        val bentLeft = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 1f, 32f,
            64f, 64f, 32f, 20f, 10f, false, 0f, 0f, 0f, 0f, normal)
        assertTrue("left rim must show brighter content, ${red(bentLeft)} vs ${red(flatLeft)}",
            red(bentLeft) > red(flatLeft))
        val flatRight = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 62f, 32f,
            64f, 64f, 32f, 0f, 0f, false, 0f, 0f, 0f, 0f, normal)
        val bentRight = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 62f, 32f,
            64f, 64f, 32f, 20f, 10f, false, 0f, 0f, 0f, 0f, normal)
        assertTrue("right rim must show darker content", red(bentRight) < red(flatRight))
    }

    @Test fun cpuShadeAddsTheRimOnlyNearTheEdge() {
        val size = 64
        val tile = IntArray(size * size) { grey(120) }
        val normal = FloatArray(2)
        val border = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 0f, 32f,
            64f, 64f, 32f, 20f, 10f, false, 0f, 4f, 200f, 0f, normal)
        val centre = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 32f, 32f,
            64f, 64f, 32f, 20f, 10f, false, 0f, 4f, 200f, 0f, normal)
        assertEquals(120, red(centre))
        assertEquals(255, red(border))
    }

    @Test fun cpuDispersionSplitsColourOnlyAtCorners() {
        val size = 64
        val tile = IntArray(size * size) { index -> grey((index % size) * 4) }
        val normal = FloatArray(2)
        // 角：红蓝必须分开
        val cornerClean = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 4f, 4f,
            64f, 64f, 32f, 20f, 14f, true, 0f, 0f, 0f, 0f, normal)
        val cornerFringe = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 4f, 4f,
            64f, 64f, 32f, 20f, 14f, true, 0.5f, 0f, 0f, 0f, normal)
        assertEquals(red(cornerClean), blue(cornerClean))
        assertNotEquals(red(cornerFringe), blue(cornerFringe))
        // 边中点：权重 0 ⇒ 仍然不分离
        val edgeClean = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 32f, 2f,
            64f, 64f, 32f, 20f, 14f, true, 0f, 0f, 0f, 0f, normal)
        val edgeFringe = XmarkDockOptics.shade(tile, size, size, 0f, 0f, 32f, 2f,
            64f, 64f, 32f, 20f, 14f, true, 0.5f, 0f, 0f, 0f, normal)
        assertEquals(red(edgeClean), red(edgeFringe))
        assertEquals(blue(edgeClean), blue(edgeFringe))
    }

    private fun grey(value: Int) = (255 shl 24) or (value shl 16) or (value shl 8) or value
    private fun red(color: Int) = (color ushr 16) and 255
    private fun blue(color: Int) = color and 255
}
