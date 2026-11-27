package com.bilipnp.app.ui.nativeui

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Independent of Android/AGSL. Widths and velocities are logical-pixel test units. */
class DockDropMotionTest {
    @Test fun dragReversalPreservesEndsAndReturnsToExactSelection() {
        for (hz in listOf(30, 60, 120)) {
            val d=DockDropMotion().apply { reset(100f,160f,0f,800f);press(true) }
            var widest=1f;var deepest=0f;var maxV=0f
            val forward=(.30f*hz).roundToInt()
            repeat(forward) { i ->
                d.aim(100f+440f*(i+1)/forward,160f,0f,800f);d.velocity(.8f);d.step(1f/hz)
                widest=max(widest,d.ratio);deepest=max(deepest,d.neck);maxV=max(maxV,abs(d.leftSpeed-d.rightSpeed))
                assertTrue(d.left>=-.001f && d.right<=800.001f && d.ratio in .819f..1.521f)
            }
            assertTrue("widest=$widest deepest=$deepest maxV=$maxV direction=${d.direction}", widest>1.2f && deepest>.12f && maxV>100f && d.direction>0f)
            val startL=d.left;val startR=d.right;val startV=d.rightSpeed
            d.velocity(-.8f);d.aim(510f,160f,0f,800f)
            assertEquals(startL,d.left,0f);assertEquals(startR,d.right,0f);assertEquals(startV,d.rightSpeed,0f)
            val reverse=(.17f*hz).roundToInt()
            repeat(reverse){i->d.aim(540f-240f*(i+1)/reverse,160f,0f,800f);d.velocity(-.8f);d.step(1f/hz)}
            assertTrue(d.direction<0f)
            d.press(false);d.aim(300f,160f,0f,800f)
            var frames=0
            while(frames<hz && d.step(1f/hz)) frames++
            assertTrue(frames<hz);assertEquals(220f,d.left,0f);assertEquals(380f,d.right,0f)
            assertEquals(1f,d.ratio,0f);assertFalse(d.step(1f/hz))
        }
    }

    @Test fun restingCapsuleHasNoWaistDent() {
        for (x in listOf(80f, 400f, 720f)) {
            val d = DockDropMotion().apply { reset(x, 160f, 0f, 800f); press(true) }
            repeat(240) { d.step(1f / 120f) }
            assertEquals("held resting neck", 0f, d.neck, 0f)
            d.press(false)
            repeat(240) { d.step(1f / 120f) }
            assertEquals("released resting neck", 0f, d.neck, 0f)
            assertEquals("released resting ratio", 1f, d.ratio, 0f)
        }
    }

    @Test fun heldCapsuleTracksAQuickFingerMoveWithoutTheOldSpringLag() {
        val d = DockDropMotion().apply { reset(100f, 160f, 0f, 800f); press(true) }
        repeat(30) { d.step(1f / 120f) }
        d.aim(500f, 160f, 0f, 800f)
        repeat(6) { d.step(1f / 120f) } // 50 ms at 120 Hz
        assertTrue("capsule still lags by ${500f - d.center}px", abs(500f - d.center) < 60f)
    }

    @Test fun boundedTerminalPressAndReleaseDoNotKeepAFrameClockRunning() {
        for (x in listOf(80f,720f)) {
            val d=DockDropMotion().apply { reset(x,160f,0f,800f);press(true) }
            var quiet=false
            repeat(180){ if(!d.step(1f/120f))quiet=true }
            assertTrue(quiet);assertEquals(1.08f,d.ratio,.001f)
            assertTrue(d.left>=-.001f && d.right<=800.001f)
            d.press(false)
            repeat(180){d.step(1f/120f)}
            assertEquals(x,d.center,.001f);assertFalse(d.step(1f/120f))
        }
    }
}
