package com.fearmikey.camera.domain.model

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * How the zoom moves while a video records (CameraViewModel steps it once per display frame).
 * Everything is in log2 of the zoom ratio, "doublings", so equal speed looks equal at every zoom.
 *
 * The state is a position and a velocity, and a new target only changes where it is heading, so a
 * retarget in the middle of a move carries on from the current speed instead of starting over:
 *
 * - [glideTo] (preset taps, volume keys): speeds up evenly, cruises at a constant speed, slows
 *   down evenly ([Glide]). The time follows from the distance: 10x -> 0.5x takes 1.8 s, 1x -> 2x
 *   0.7 s, a volume key press 0.4 s.
 * - [follow] (pinch): a critically damped follower about 80 ms behind the fingers, which rounds
 *   off uneven finger steps and never overshoots a resting target.
 *
 * Pure Kotlin (ZoomMotionTest). Not thread-safe: main thread only.
 */
class ZoomMotion(startRatio: Float, minRatio: Float, maxRatio: Float) {

    /** Cruise speed (doublings/s) and how fast it is reached and left (doublings/s^2). */
    enum class Glide(val speed: Double, val acceleration: Double) {
        /**
         * 3 doublings/s changes the picture by 7% from one 30 fps frame to the next, about a
         * ninth of the photo-mode glide's peak, and still reaches the ultra wide from 10x in under 2 s.
         */
        CINEMATIC(3.0, 8.0),

        /** A second tap on the same preset: get there now (10x -> 0.5x in about 0.7 s). */
        QUICK(10.0, 40.0),
    }

    private val low = log2(minRatio.toDouble())
    private val high = log2(maxRatio.toDouble())
    private var position = log2(startRatio.toDouble()).coerceIn(low, high)
    private var goal = position
    private var goalRatio = startRatio

    /** Doublings per second; negative = zooming out. */
    var velocity = 0.0
        private set

    /** The running glide's profile; null while following a pinch. */
    var glide: Glide? = Glide.CINEMATIC
        private set

    /** Arrived and standing still. */
    var settled = true
        private set

    val ratio: Float get() = if (settled) goalRatio else 2.0.pow(position).toFloat()
    val targetRatio: Float get() = goalRatio

    fun glideTo(ratio: Float, profile: Glide = Glide.CINEMATIC) = head(ratio, profile)

    fun follow(ratio: Float) = head(ratio, null)

    private fun head(ratio: Float, profile: Glide?) {
        goalRatio = ratio
        goal = log2(ratio.toDouble()).coerceIn(low, high)
        glide = profile
        settled = false
    }

    /**
     * Moves on by [dtSeconds] and returns the new ratio. A late frame counts as at most
     * [MAX_STEP_SECONDS], so a stutter makes the move a little longer instead of making it jump.
     */
    fun step(dtSeconds: Double): Float {
        val dt = dtSeconds.coerceIn(0.0, MAX_STEP_SECONDS)
        if (settled || dt == 0.0) return ratio
        // Integrated in 1 ms steps, so the path is the same at 60 and 120 Hz.
        val steps = ceil(dt / INTEGRATION_SECONDS).toInt()
        repeat(steps) { if (!settled) integrate(dt / steps) }
        return ratio
    }

    private fun integrate(h: Double) {
        val distance = goal - position
        val profile = glide
        if (profile != null) {
            // The fastest speed that can still stop at the target after this step.
            val left = max(0.0, abs(distance) - abs(velocity) * h)
            val wanted = sign(distance) * min(profile.speed, sqrt(2 * profile.acceleration * left))
            val rate = when {
                // Coming from a faster move (quick glide, pinch): shed the extra speed at the quick rate.
                abs(velocity) > profile.speed * 1.01 -> Glide.QUICK.acceleration
                // Turning around: brake hard enough to stop before the end of the zoom range.
                velocity * distance < 0 -> {
                    val room = if (velocity < 0) position - low else high - position
                    (velocity * velocity / (2 * room)).coerceIn(profile.acceleration, Glide.QUICK.acceleration)
                }
                else -> profile.acceleration
            }
            velocity += (wanted - velocity).coerceIn(-rate * h, rate * h)
        } else {
            val pull = FOLLOW_RATE * FOLLOW_RATE * distance - 2 * FOLLOW_RATE * velocity
            velocity += pull.coerceIn(-FOLLOW_ACCELERATION, FOLLOW_ACCELERATION) * h
            velocity = velocity.coerceIn(-FOLLOW_SPEED, FOLLOW_SPEED)
        }
        position += velocity * h
        if (position <= low || position >= high) {
            // The camera has no zoom past its range to brake in.
            position = position.coerceIn(low, high)
            velocity = 0.0
        }
        val restSpeed = 1.2 * sqrt(2 * (profile ?: Glide.CINEMATIC).acceleration * ARRIVED)
        val there = abs(goal - position) <= ARRIVED || (goal - position) * distance < 0
        if (there && abs(velocity) <= restSpeed) {
            position = goal
            velocity = 0.0
            settled = true
        }
    }

    companion object {
        /** Longest time one display frame may move the zoom by. */
        const val MAX_STEP_SECONDS = 0.05
        private const val INTEGRATION_SECONDS = 0.001

        /** Within a thousandth of a doubling (0.07% of the picture) counts as there. */
        private const val ARRIVED = 0.001

        /** Pinch follower: trails a steady pinch by 2 / rate = 80 ms. */
        private const val FOLLOW_RATE = 25.0
        /** Pinch top speed: a fast pinch still gets from 10x to 0.5x in under a second. */
        const val FOLLOW_SPEED = 6.0
        /** Above the follower's own braking need (rate * speed / e = 55), so it can't overshoot. */
        private const val FOLLOW_ACCELERATION = 60.0

        /** One volume key press, as a ratio. */
        const val KEY_STEP = 1.25f

        fun doublings(from: Float, to: Float): Double = abs(log2(to.toDouble() / from))

        /** Seconds a glide from standstill takes. */
        fun duration(from: Float, to: Float, profile: Glide = Glide.CINEMATIC): Double {
            val d = doublings(from, to)
            val (v, a) = profile.speed to profile.acceleration
            return if (d >= v * v / a) d / v + v / a else 2 * sqrt(d / a)
        }

        /**
         * Where a volume key press should head from [level], with a glide to [target] running or
         * not. Single presses add up. While the key is held the target stays two steps ahead, enough
         * to cruise, so letting go stops the zoom soon instead of leaving a long way still to go.
         */
        fun keyTarget(level: Float, target: Float?, up: Boolean, held: Boolean): Float {
            if (!held) return (target ?: level).let { if (up) it * KEY_STEP else it / KEY_STEP }
            val lead = KEY_STEP * KEY_STEP
            return if (up) max(level * lead, target ?: 0f) else min(level / lead, target ?: Float.MAX_VALUE)
        }
    }
}
