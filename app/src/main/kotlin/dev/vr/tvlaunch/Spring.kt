package dev.vr.tvlaunch

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.exp

/**
 * A critically damped spring: no overshoot, and a new target picks up the current speed instead of starting from rest,
 * so holding the D-pad down reads as one movement.
 */
class Spring(private val response: Float, private val onFrame: (Float) -> Unit) : Choreographer.FrameCallback {
    private var x = 0f; private var v = 0f
    private var last = 0L; private var running = false
    var target = 0f; private set

    fun to(t: Float) {
        target = t
        if (!ValueAnimator.areAnimatorsEnabled()) { x = t; v = 0f; onFrame(x); return }
        if (!running) { running = true; last = 0L; Choreographer.getInstance().postFrameCallback(this) }
    }

    override fun doFrame(now: Long) {
        // A late frame moves on by at most two, so a hiccup never becomes a jump.
        val dt = if (last == 0L) 1 / 60f else ((now - last) / 1e9f).coerceIn(0f, 1 / 30f)
        last = now
        val w = (2 * Math.PI).toFloat() / response
        val d = x - target; val c = v + w * d; val e = exp(-w * dt)
        x = target + (d + c * dt) * e
        v = (v - w * c * dt) * e
        if (abs(x - target) < 0.3f && abs(v) < 8f) { x = target; v = 0f; running = false }
        onFrame(x)
        if (running) Choreographer.getInstance().postFrameCallback(this)
    }

    companion object {
        /** The same motion as a plain curve, for one-shot animations: it eases in as well as out. */
        val EASE = TimeInterpolator { t -> val k = 9f * t; (1 - (1 + k) * exp(-k)) / (1 - 10f * exp(-9f)) }
    }
}
