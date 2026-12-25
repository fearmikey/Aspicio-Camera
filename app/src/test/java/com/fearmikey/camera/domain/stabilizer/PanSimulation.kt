package com.fearmikey.camera.domain.stabilizer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Simulated handheld recordings with a known truth, for the tests and tools/pan-harness.
 * Angles in radians; results in pixels per frame of a 1920-wide video, like the clips measured
 * from the phone.
 */
object PanSimulation {
    const val FPS = 30.0

    /** Pixels per radian at 10x on a phone whose 1x is a 25 mm equivalent: 1920 / 36 mm * 250 mm. */
    const val FOCAL_10X = 13333.0

    data class Shake(
        /** Hand tremor and sway: rms rotation speed, degrees per second. */
        val tremorDegS: Double = 1.2,
        /** Steps: peak rotation speed at 1.9 steps per second, degrees per second. */
        val walkDegS: Double = 0.0,
        /** How unevenly the pan itself is turned (share of its speed, 0.3-2 Hz). */
        val unevenPan: Double = 0.15,
    )

    data class Errors(
        /** Gyro noise density, degrees per second per root Hz (a phone's is about 0.007). */
        val gyroNoise: Double = 0.007,
        /** Gyro bias left after the system's calibration, degrees per second. */
        val biasDegS: Double = 0.05,
        /** Gyro clock against the frame clock, ms. */
        val latencyMs: Double = 0.0,
        /** Pixels per radian assumed / true. */
        val focalScale: Double = 1.0,
        /** Share of the shake above 0.5 Hz that optical stabilization takes out unseen (0 = off). */
        val ois: Double = 0.0,
        /** Lens play with optical stabilization off: rms pixels at 10x. */
        val lensPlayPx: Double = 0.3,
    )

    /** What the hand means to do: rotation speed in pixels per frame at [t] seconds. */
    fun interface Pan { fun speed(t: Double): Double }

    fun steady(pxPerFrame: Double) = Pan { pxPerFrame }
    val hold = Pan { 0.0 }

    /** Hold, ease into a pan at 1.5 s over 0.4 s, pan, ease out at 5 s, hold. */
    fun holdPanHold(pxPerFrame: Double) = Pan { t -> pxPerFrame * (ease((t - 1.5) / 0.4) - ease((t - 5.0) / 0.4)) }

    private fun ease(x: Double) = x.coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }

    /** A sum of sines with random phases: rms 1 speed noise with a hand's spectrum. */
    class Noise(random: Random, low: Double, high: Double, bump: Double) {
        private val n = 60
        private val f = DoubleArray(n) { low * (high / low).pow((it + random.nextDouble()) / n) }
        private val phase = DoubleArray(n) { random.nextDouble() * 2 * PI }
        private val amp: DoubleArray

        init {
            // Speed amplitude: flat over log frequency up to a few Hz, a tremor bump at 8 Hz, then falling.
            val a = DoubleArray(n) {
                val x = f[it]
                (1.0 / (1 + (x / 5.0).pow(2))) + bump * kotlin.math.exp(-((x - 8.0) / 2.0).pow(2))
            }
            val rms = sqrt(a.sumOf { it * it } / 2)
            amp = DoubleArray(n) { a[it] / rms }
        }

        fun speed(t: Double): Double { var s = 0.0; for (i in 0 until n) s += amp[i] * cos(2 * PI * f[i] * t + phase[i]); return s }
        fun angle(t: Double): Double { var s = 0.0; for (i in 0 until n) s += amp[i] / (2 * PI * f[i]) * sin(2 * PI * f[i] * t + phase[i]); return s }
    }

    /** One axis: the camera's true angle, what the picture shows and what the gyro says, per frame. */
    class Axis(val picture: DoubleArray, val gyro: DoubleArray, val truth: DoubleArray)

    fun axis(seconds: Double, pan: Pan, shake: Shake, errors: Errors, focal: Double, random: Random): Axis {
        val dt = 0.001
        val pad = 1.0
        val n = ((seconds + 2 * pad) / dt).toInt()
        val rad = PI / 180
        val tremor = Noise(random, 0.15, 14.0, 0.5)
        val uneven = Noise(random, 0.3, 2.0, 0.0)
        val angle = DoubleArray(n)
        var a = 0.0
        val walkPhase = random.nextDouble() * 6.28
        for (i in 0 until n) {
            val t = i * dt - pad
            val pxs = pan.speed(t) * FPS / focal
            val walk = shake.walkDegS * rad * (0.7 * sin(2 * PI * 1.9 * t + walkPhase) + 0.3 * sin(2 * PI * 3.8 * t))
            a += (pxs * (1 + shake.unevenPan * uneven.speed(t)) + shake.tremorDegS * rad * tremor.speed(t) + walk) * dt
            angle[i] = a
        }
        // Optical stabilization follows the shake above 0.5 Hz (a leaky integrator of the speed), up to 1 degree.
        val lens = DoubleArray(n)
        if (errors.ois > 0) {
            var s = 0.0
            for (i in 1 until n) {
                s += (angle[i] - angle[i - 1]) - s * 2 * PI * 0.5 * dt
                s = s.coerceIn(-1.0 * rad, 1.0 * rad)
                lens[i] = errors.ois * s
            }
        }
        val gyroStep = 5
        val gyro = DoubleArray(n)
        var g = 0.0
        val sigma = errors.gyroNoise * rad * sqrt(200.0 / 2)
        var i = gyroStep
        while (i < n) {
            val rate = (angle[i] - angle[i - gyroStep]) + (errors.biasDegS * rad + gauss(random) * sigma) * gyroStep * dt
            for (k in 1..gyroStep) gyro[i - gyroStep + k] = g + rate * k / gyroStep
            g += rate
            i += gyroStep
        }
        val frames = (seconds * FPS).toInt()
        fun at(s: DoubleArray, t: Double): Double {
            val x = ((t + pad) / dt).coerceIn(0.0, n - 2 - gyroStep.toDouble()); val k = x.toInt()
            return s[k] + (s[k + 1] - s[k]) * (x - k)
        }
        return Axis(
            picture = DoubleArray(frames) {
                at(angle, it / FPS) - at(lens, it / FPS) + gauss(random) * errors.lensPlayPx / FOCAL_10X
            },
            gyro = DoubleArray(frames) { at(gyro, it / FPS + errors.latencyMs / 1000) },
            truth = DoubleArray(frames) { at(angle, it / FPS) },
        )
    }

    private fun gauss(r: Random): Double = sqrt(-2 * kotlin.math.ln(1 - r.nextDouble())) * cos(2 * PI * r.nextDouble())

    /**
     * Runs the planner over [axis] as the app does. [lookAhead] frames are known; a causal run
     * (0) fills the window with the speed of the last quarter second instead.
     */
    fun plan(gyro: DoubleArray, limit: Double, lookAhead: Int, tuning: PathPlanner.Tuning = PathPlanner.Tuning()): DoubleArray {
        val planner = PathPlanner(tuning)
        val guess = 15
        return DoubleArray(gyro.size) { k ->
            val window = if (lookAhead > 0) {
                DoubleArray(minOf(lookAhead + 1, gyro.size - k)) { gyro[k + it] }
            } else {
                val back = minOf(8, k)
                val v = if (back == 0) 0.0 else (gyro[k] - gyro[k - back]) / back
                DoubleArray(guess + 1) { gyro[k] + v * it }
            }
            planner.next(window, DoubleArray(window.size) { limit }, DoubleArray(window.size) { 1.0 })
        }
    }

    /** Where the finished video points per frame, given the angles [planned] from [axis].gyro. */
    fun shown(axis: Axis, planned: DoubleArray, focalScale: Double): DoubleArray =
        DoubleArray(planned.size) { axis.picture[it] + focalScale * (planned[it] - axis.gyro[it]) }

    /** Pixels per frame, from angles per frame. */
    fun motion(angles: DoubleArray, focal: Double) = DoubleArray(angles.size - 1) { (angles[it + 1] - angles[it]) * focal }

    data class Score(val jitter: Double, val p90: Double, val jumpsPerSecond: Double, val biggestJump: Double)

    /** pan_steady.py's numbers: jitter around a straight line in 0.5 s windows, and one-frame speed changes over 12 px. */
    fun score(motions: List<DoubleArray>): Score {
        val jitter = ArrayList<Double>()
        var jumps = 0
        var biggest = 0.0
        var seconds = 0.0
        for (v in motions) {
            seconds += v.size / FPS
            for (i in 1 until v.size) {
                val j = abs(v[i] - v[i - 1])
                if (j > 12) jumps++
                biggest = maxOf(biggest, j)
            }
            var i = 0
            while (i + 15 <= v.size) { jitter += detrended(v, i, 15); i += 5 }
        }
        jitter.sort()
        return Score(jitter[jitter.size / 2], jitter[(jitter.size * 9) / 10], jumps / seconds, biggest)
    }

    private fun detrended(v: DoubleArray, from: Int, n: Int): Double {
        val mx = (n - 1) / 2.0
        var my = 0.0; for (i in 0 until n) my += v[from + i] / n
        var sxy = 0.0; var sxx = 0.0
        for (i in 0 until n) { sxy += (i - mx) * (v[from + i] - my); sxx += (i - mx) * (i - mx) }
        var s = 0.0
        for (i in 0 until n) { val e = v[from + i] - my - sxy / sxx * (i - mx); s += e * e }
        return sqrt(s / n)
    }

    /** Biggest share of the crop margin used. */
    fun used(gyro: DoubleArray, planned: DoubleArray, limit: Double) = gyro.indices.maxOf { abs(planned[it] - gyro[it]) } / limit
}
