package com.bilipnp.app.ui.nativeui

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Independent left/right free surfaces. All positions are dock-local pixels; no Android dependency,
 * mass allocation or drawing here. There is no frame clock while both ends are at equilibrium. */
internal class DockDropMotion {
    var left = 0f; private set
    var right = 0f; private set
    var leftSpeed = 0f; private set
    var rightSpeed = 0f; private set
    var direction = 0f; private set
    var neck = 0f; private set
    var width = 1f; private set
    var destination = 0f; private set
    var held = false; private set
    var valid = false; private set
    val center get() = (left + right) * .5f
    val ratio get() = (right - left) / width
    private var lo = 0f; private var hi = 1f
    private var inputSpeed = 0f
    private var compressed = false

    fun reset(x: Float, size: Float, minX: Float, maxX: Float) {
        width = size.coerceAtLeast(1f); lo = minX; hi = max(maxX, lo + width)
        destination = x.coerceIn(lo + width * .5f, max(lo + width * .5f, hi - width * .5f))
        left = destination - width * .5f; right = destination + width * .5f
        leftSpeed = 0f; rightSpeed = 0f; direction = 0f; neck = 0f; inputSpeed = 0f
        valid = true; compressed = false
    }
    fun aim(x: Float, size: Float, minX: Float, maxX: Float) {
        if (!valid) { reset(x,size,minX,maxX); return }
        // End tabs have tighter insets than middle tabs. A new rest width is a new target,
        // not a new capsule: keep both painted edges and their velocities when retargeting.
        width = size.coerceAtLeast(1f); lo=minX;hi=max(maxX,lo+width)
        destination = x.coerceIn(lo + width*.5f, max(lo + width*.5f, hi - width*.5f))
    }

    fun translate(delta: Float) {
        if (!valid || !delta.isFinite() || delta == 0f) return
        left += delta; right += delta; destination += delta; lo += delta; hi += delta
    }
    fun press(value: Boolean) { held=value; if (!value) inputSpeed=0f }
    fun velocity(value: Float) { inputSpeed=value.coerceIn(-1f,1f) }

    /** Exact neutral state when sufficiently quiet. Bounded substeps avoid reversal spikes at 30/60/120 Hz. */
    fun step(seconds: Float): Boolean {
        if (!valid) return false
        val elapsed=seconds.coerceIn(0f,.040f);if(elapsed<=0f)return true
        val count=ceil(elapsed/.006f).toInt().coerceAtLeast(1); val dt=elapsed/count
        repeat(count) {
            val growth=if(held) .040f else 0f
            val half=min(hi-lo,width*(1f+2f*growth))*.5f
            val targetCenter=destination.coerceIn(lo+half,max(lo+half,hi-half))
            val distance=(targetCenter-center)/width
            val goalDir=(distance*2.1f + inputSpeed*.80f).coerceIn(-1f,1f)
            direction += (goalDir-direction)*min(1f, dt*22f)
            // While the finger is down the capsule must track it, not trail a relaxed 29-rad/s spring.
            // Release keeps the softer, more visible water-drop settle.
            val stiffness=if(held) 88f else 29f
            // Leading tip is stiffer than the trailing mass. Reverse the roles smoothly, never the positions.
            val kL=stiffness-10f*direction; val kR=stiffness+10f*direction
            val drive=inputSpeed*width*(if(held) .17f else 0f)
            val leftGoal=targetCenter-half+min(drive,0f)
            val rightGoal=targetCenter+half+max(drive,0f)
            val damp=if(held) .95f else .68f
            leftSpeed += (kL*kL*(leftGoal-left)-2f*damp*kL*leftSpeed)*dt
            rightSpeed += (kR*kR*(rightGoal-right)-2f*damp*kR*rightSpeed)*dt
            left+=leftSpeed*dt;right+=rightSpeed*dt
            val mid=center; val rawSpan=right-left
            val span=rawSpan.coerceIn(width*.82f,min(width*1.52f,hi-lo))
            if(abs(span-rawSpan)>.001f){
                left=mid-span*.5f;right=mid+span*.5f
                if(!compressed){val avg=(leftSpeed+rightSpeed)*.5f;leftSpeed=avg+(leftSpeed-avg)*.15f;rightSpeed=avg+(rightSpeed-avg)*.15f};compressed=true
            }else compressed=false
            if(left<lo){ val shift=lo-left;left=lo;right+=shift;leftSpeed=max(0f,leftSpeed) }
            if(right>hi){val shift=right-hi;right=hi;left-=shift;rightSpeed=min(0f,rightSpeed)}
            val tensile=max(0f,ratio-1f)
            // Exactly zero at rest. Any constant here was visible as a dent in the middle of the
            // capsule at both top and bottom; only stretching/velocity may pinch the waist.
            val goalNeck=(1.12f*tensile + abs(rightSpeed-leftSpeed)/width*.023f).coerceIn(0f,.32f)
            neck+=(goalNeck-neck)*min(1f,dt*19f)
            inputSpeed *= max(0f,1f-8f*dt)
        }
        val restSpan=min(hi-lo,width*(if(held)1.08f else 1f))
        val half=restSpan*.5f
        val mid=destination.coerceIn(lo+half, max(lo+half,hi-half))
        val quiet=abs(mid-center)<width*.0018f && abs(right-left-restSpan)<width*.0023f &&
            max(abs(leftSpeed),abs(rightSpeed))<width*.04f && abs(inputSpeed)<.012f && abs(direction)<.016f
        if (quiet) {
            left=mid-half;right=mid+half;leftSpeed=0f;rightSpeed=0f;direction=0f
            neck=0f;inputSpeed=0f;return false
        }
        return true
    }
}
