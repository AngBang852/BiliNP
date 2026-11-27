package com.bilipnp.app.ui.nativeui

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class LiquidDockMotionTest {
    @Test fun idleDoesNotRunFrames() {
        val m = LiquidDockMotion()
        assertFalse(m.moving); assertEquals(0.0, m.energy, 0.0)
    }
    @Test fun changesPositionAndDeformsBeforeSettling() {
        val m = LiquidDockMotion(); m.retarget(3.5)
        m.advance(1.0 / 60)
        assertTrue(m.position > 0.5 && m.position < 3.5)
        assertTrue(m.stretch > 0.0); assertTrue(m.energy > 0.0)
        repeat(120) { m.advance(1.0 / 60) }
        assertEquals(3.5, m.position, 0.0)
        assertEquals(0.0, m.stretch, 0.0); assertFalse(m.moving)
    }
    @Test fun rapidReversalKeepsPositionVelocityAndDeformation() {
        val m = LiquidDockMotion(); m.retarget(3.5)
        repeat(6) { m.advance(1.0 / 60) }
        val x = m.position; val velocity = m.velocity; val stretch = m.stretch
        m.retarget(0.5)
        assertEquals(x, m.position, 0.0); assertEquals(velocity, m.velocity, 0.0)
        assertEquals(stretch, m.stretch, 0.0)
        repeat(120) { m.advance(1.0 / 60) }
        assertEquals(0.5, m.position, 0.0); assertFalse(m.moving)
    }
    @Test fun positionIsRefreshRateIndependent() {
        fun at(fps: Int): Double {
            val m = LiquidDockMotion(); m.retarget(3.5)
            repeat(fps / 5) { m.advance(1.0 / fps) }
            return m.position
        }
        assertEquals(at(30), at(60), 0.000001)
        assertEquals(at(60), at(120), 0.000001)
    }
    @Test fun repeatedSameSelectionDoesNotResetAnimation() {
        val m = LiquidDockMotion(); m.retarget(2.5); m.advance(0.05)
        val x = m.position; val v = m.velocity
        repeat(5) { m.retarget(2.5) }
        assertEquals(x, m.position, 0.0); assertEquals(v, m.velocity, 0.0)
    }
    @Test fun disabledMotionSnapsAndClearsEnergy() {
        val m = LiquidDockMotion(); m.retarget(3.5); m.advance(0.05); m.snap()
        assertEquals(3.5, m.position, 0.0); assertEquals(0.0, m.energy, 0.0)
        assertFalse(m.moving)
    }
    @Test fun malformedTimeAndLongPauseStayFinite() {
        val m = LiquidDockMotion(); m.retarget(3.5)
        for (dt in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 0.0)) m.advance(dt)
        assertEquals(0.5, m.position, 0.0)
        m.advance(30.0)
        assertTrue(m.position.isFinite()); assertTrue(m.velocity.isFinite())
        assertTrue(m.stretch in 0.0..0.65)
    }
    @Test fun continuousCrossTabRetargetsNeverExplode() {
        val m = LiquidDockMotion()
        repeat(180) { i ->
            m.retarget((i % 4) + 0.5); m.advance(1.0 / 60)
            assertTrue(m.position.isFinite()); assertTrue(abs(m.velocity) < 100)
            assertTrue(m.stretch in 0.0..0.65)
        }
        m.retarget(1.5); repeat(120) { m.advance(1.0 / 60) }
        assertEquals(1.5, m.position, 0.0); assertFalse(m.moving)
    }
}
