package com.bilipnp.app.ui.nativeui

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Slot-space spring: resizing never resets motion; retargeting preserves position and velocity. */
internal class LiquidDockMotion(initial: Double = 0.5) {
    var position = initial
        private set
    var velocity = 0.0
        private set
    var target = initial
        private set
    var stretch = 0.0
        private set
    val energy: Double get() = min(1.0, abs(velocity) / 8.0 + stretch)
    val moving: Boolean get() = abs(position - target) > 0.001 || abs(velocity) > 0.008 || stretch > 0.004

    fun retarget(value: Double) { if (value.isFinite()) target = value }
    fun snap(value: Double = target) {
        if (!value.isFinite()) return
        position = value; target = value; velocity = 0.0; stretch = 0.0
    }

    /** Exact damped oscillator, stable at 30/60/120 Hz. No Euler integration or allocation. */
    fun advance(seconds: Double) {
        if (!seconds.isFinite() || seconds <= 0.0) return
        val dt = seconds.coerceAtMost(0.1)
        val omega = 19.0
        val damping = 0.78 * omega
        val frequency = omega * sqrt(1.0 - 0.78 * 0.78)
        val offset = position - target
        val decay = exp(-damping * dt)
        val c = cos(frequency * dt)
        val s = sin(frequency * dt)
        position = target + decay * (offset * c + (velocity + damping * offset) / frequency * s)
        velocity = decay * (velocity * c - (damping * velocity + omega * omega * offset) / frequency * s)
        val desiredStretch = (abs(velocity) * 0.055 + abs(position - target) * 0.09).coerceAtMost(0.65)
        stretch += (desiredStretch - stretch) * (1.0 - exp(-22.0 * dt))
        if (!moving) snap()
    }
}
