package com.fearmikey.camera.domain.stabilizer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.random.Random

/**
 * A handheld clip that starts at 10x, zooms out to 0.5x and back to 10x, run through the app's own
 * [PanPipeline]: the owner's report of 2026-12-22 ("fine if I start at 10x, but if I zoom out to
 * 0.5x and back into 10x the stabilization is super shaky"). [Fault]s bend what the camera reports
 * or how fast the phone is; the score says how much shake is left at 10x before and after.
 */
class ZoomTrip(
    private val fault: Fault = Fault(), private val seed: Int = 1, private val panPx: Double = 0.0,
    private val hand: Hand = Tremor(seed), private val width: Int = 1920, private val height: Int = 1080,
    /** False: at 10x all the time. */
    private val trip: Boolean = true,
    /** The gyro's samples are stamped this much too late. */
    private val gyroLateMs: Double = 0.0,
    /** Pixels per radian assumed / true, on every lens. */
    private val focalError: Double = 1.0,
    /** The zoom all the time when there is no [trip]; results are in pixels at that zoom. */
    private val still: Double = 10.0,
) {
    /** The hand's shake around the picture's right, down and forward axes: radians and radians per second. */
    interface Hand {
        fun angle(t: Double): DoubleArray
        fun rate(t: Double): DoubleArray
    }

    /** [degS] rms sideways and up/down, half of it as roll. A higher [bump] puts more of it at 8 Hz. */
    class Tremor(seed: Int, degS: Double = 1.2, bump: Double = 0.5) : Hand {
        private val noise = Random(seed).let { r -> List(3) { PanSimulation.Noise(r, 0.15, 14.0, bump) } }
        private val size = doubleArrayOf(degS, degS, degS / 2).map { it * PI / 180 }
        override fun angle(t: Double) = DoubleArray(3) { size[it] * noise[it].angle(t) }
        override fun rate(t: Double) = DoubleArray(3) { size[it] * noise[it].speed(t) }
    }

    /** A phone's gyro recording as the truth, [times] stronger; played back and forth when it is too short. */
    class Recorded(private val seconds: DoubleArray, private val rates: Array<DoubleArray>, private val times: Double = 1.0) : Hand {
        private val sums = Array(3) { a -> DoubleArray(seconds.size).also { s ->
            for (i in 1 until s.size) s[i] = s[i - 1] + (rates[a][i] + rates[a][i - 1]) / 2 * (seconds[i] - seconds[i - 1])
        } }
        private val length = seconds.last() - seconds.first()
        private fun back(t: Double) = (t / length).toInt() % 2 == 1
        private fun at(v: DoubleArray, t: Double): Double {
            val x = seconds.first() + (t % length).let { if (back(t)) length - it else it }
            val i = seconds.binarySearch(x).let { if (it >= 0) it else -it - 2 }.coerceIn(0, seconds.size - 2)
            return v[i] + (v[i + 1] - v[i]) * (x - seconds[i]) / (seconds[i + 1] - seconds[i])
        }
        override fun angle(t: Double) = DoubleArray(3) { times * at(sums[it], t) }
        override fun rate(t: Double) = DoubleArray(3) { times * at(rates[it], t) * if (back(t)) -1 else 1 }
    }

    open class Fault {
        /** What the active lens's own data says the focal length is, over the truth. */
        open fun lensData(t: Double): Double = 1.0

        /** The zoom ratio reported for the frame at [t] is the one of this moment. */
        open fun zoomOf(t: Double): Double = t

        /** What the camera reports about frame [i], shot at [t] s with [zoom]; null = its result never matches. */
        open fun view(i: Int, t: Double, zoom: Double, v: FrameView): FrameView? = v

        /** The frame reaches the drawing thread. */
        open fun arrives(i: Int, t: Double): Boolean = true

        /** Milliseconds the drawing thread needs for it. */
        open fun spentMs(i: Int, t: Double): Double = 8.0

        /** Share of the shake the lens itself takes out. */
        open fun optical(t: Double): Double = 0.0
    }

    class Result(
        /** At rest at 10x, before zooming out and after coming back: jitter, jumps. */
        val before: PanSimulation.Score, val after: PanSimulation.Score,
        /** Up/down and turning (degrees per frame) after coming back, and sideways without stabilization. */
        val afterY: PanSimulation.Score, val afterRoll: PanSimulation.Score, val raw: PanSimulation.Score,
        /** Largest share of the crop's room used at 10x at the end, and share of frames held back at its limit. */
        val used: Double, val heldBack: Double,
        val phases: List<Pair<Double, LoadGovernor.Phase>>, val frames: Int, val direct: Int,
        val biggestZoomedJump: Double, val times: List<Double>, val governor: LoadGovernor,
    )

    private val ms = 1_000_000L

    /** 10x until 4 s, 1.8 s glide out, a second at 0.5x, 1.8 s back, then 10x until the end. */
    fun zoom(t: Double): Double {
        fun ease(x: Double) = x.coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
        if (!trip) return still
        val out = ease((t - OUT) / GLIDE) - ease((t - BACK) / GLIDE)
        return 10.0 * 0.05.pow(out)
    }

    fun focal(t: Double) = PanSimulation.FOCAL_10X * zoom(t) / 10

    fun run(): Result {
        val random = Random(seed)
        val rad = PI / 180
        val pan = panPx * PanSimulation.FPS / PanSimulation.FOCAL_10X

        val gyro = GyroTrack()
        val stabilizer = PanStabilizer(gyro)
        // The phone turned counterclockwise: the picture's down is the device's -x.
        val matrix = FloatArray(16).also { it[0] = 1f; it[5] = -1f; it[13] = 1f; it[10] = 1f; it[15] = 1f }
        stabilizer.configure(width, height, PictureAxes.of(matrix, 90))

        val phases = ArrayList<Pair<Double, LoadGovernor.Phase>>()
        val shown = ArrayList<Pair<Double, DoubleArray>>() // time, where the picture's middle points and its turn (radians)
        var used = 0.0
        var held = 0
        var late10 = 0
        var direct = 0
        val mid = (WarpGrid.POINTS * WarpGrid.POINTS / 2) * 2
        fun camera(nanos: Long): DoubleArray {
            val t = nanos / 1e9 + 0.010
            val still = 1 - fault.optical(t)
            return hand.angle(t).also { for (k in 0..2) it[k] *= still; it[1] += pan * t }
        }
        val settled = if (trip) BACK + GLIDE + 1.0 else 1.0
        val pipeline = PanPipeline(stabilizer, 17, object : PanPipeline.Output {
            override fun store(slot: Int) = Unit
            override fun draw(frame: PanStabilizer.Drawn, source: FloatArray) {
                val f = focal(frame.nanos / 1e9)
                val c = camera(frame.nanos)
                val turn = kotlin.math.atan2(-(source[mid + 2 * 3 + 1] - source[mid - 2 * 3 + 1]) * height.toDouble(), (source[mid + 2 * 3] - source[mid - 2 * 3]) * width.toDouble())
                shown += frame.nanos / 1e9 to doubleArrayOf(c[0] + (source[mid + 1] - 0.5) * height / f, c[1] + (source[mid] - 0.5) * width / f, c[2] + turn)
                if (frame.nanos / 1e9 > settled) {
                    late10++
                    if (frame.applied < 1) held++
                    used = maxOf(used, abs(source[mid] - 0.5) / (PanStabilizer.CROP / 2), abs(source[mid + 1] - 0.5) / (PanStabilizer.CROP / 2))
                }
            }
            override fun drawDirect(nanos: Long) {
                direct++
                shown += nanos / 1e9 to camera(nanos)
            }
            override fun phase(phase: LoadGovernor.Phase, nanos: Long) { phases += nanos / 1e9 to phase }
            override fun failed(error: Exception) = throw error
            override fun now() = 0L
        })
        pipeline.start(mayGiveUp = true)
        var sample = 0L
        var at = 100 * ms
        var i = 0
        var late: FrameView? = null
        val choice = FocalChoice()
        while (at / 1e9 < END) {
            val t = at / 1e9
            while (sample * 5 * ms <= at + 60 * ms) {
                val s = sample * 0.005
                val v = hand.rate(s)
                fun noisy(x: Double) = -(x + rad * 0.007 * 10 * gauss(random)).toFloat()
                gyro.add(sample * 5 * ms + (gyroLateMs * 1e6).toLong(), noisy(v[1] + pan), noisy(v[0]), noisy(v[2]))
                sample++
            }
            // Results come a frame after their picture.
            late?.let(stabilizer::addView)
            fun data(px: Double) = LensView.Result(px, 0.0, 1.0)
            val own = data(focal(t) * fault.lensData(t))
            val picked = choice.pick(own, own, data(focal(fault.zoomOf(t))))!!
            val v = FrameView(at, 10 * ms, 10 * ms, picked.view.focalPx * focalError, zoom = zoom(t).toFloat(), lens = lens(zoom(t)))
            pipeline.governor.camera(at)
            late = fault.view(i, t, zoom(t), v)
            if (fault.arrives(i, t)) {
                pipeline.frame(at)
                pipeline.governor.spent((fault.spentMs(i, t) * 1e6).toLong())
            }
            // Changing the lens costs a gap of up to 57 ms (measured on the owner's phone).
            val switching = lens(zoom(t)) != lens(zoom(t + 1 / PanSimulation.FPS))
            at += (if (switching) 57.0e6 else 1e9 / PanSimulation.FPS).toLong()
            i++
        }
        late?.let(stabilizer::addView)
        pipeline.startFlush()
        while (pipeline.flushStep()) Unit

        // Per 1/30 s, so a missing frame doesn't look like a jump.
        fun steps(of: List<Pair<Double, DoubleArray>>, axis: Int, scale: Double) = of.zipWithNext { a, b ->
            (b.second[axis] - a.second[axis]) * scale / ((b.first - a.first) * PanSimulation.FPS)
        }.toDoubleArray()
        val at10 = PanSimulation.FOCAL_10X * (if (trip) 1.0 else still / 10) / (1 - PanStabilizer.CROP)
        fun between(from: Double, to: Double) = shown.filter { it.first in from..to }
        fun score(v: DoubleArray) = PanSimulation.score(listOf(v))
        val end = between(settled, END)
        val gliding = shown.filter { it.first in OUT..BACK + GLIDE + 1.0 }.zipWithNext { a, b ->
            (b.second[1] - a.second[1]) * focal(b.first) / (1 - PanStabilizer.CROP) / ((b.first - a.first) * PanSimulation.FPS)
        }
        return Result(
            score(steps(between(0.5, OUT - 0.1), 1, at10)), score(steps(end, 1, at10)), score(steps(end, 0, at10)), score(steps(end, 2, 180 / PI)),
            score(steps(end.map { it.first to camera((it.first * 1e9).toLong()) }, 1, PanSimulation.FOCAL_10X)),
            used, held.toDouble() / maxOf(1, late10),
            phases, shown.size, direct, gliding.zipWithNext { a, b -> abs(b - a) }.max(), shown.map { it.first }, pipeline.governor,
        )
    }

    private fun gauss(r: Random): Double = kotlin.math.sqrt(-2 * ln(1 - r.nextDouble())) * kotlin.math.cos(2 * PI * r.nextDouble())

    companion object {
        const val OUT = 4.0
        const val GLIDE = 1.8
        const val BACK = OUT + GLIDE + 1.0
        const val HOME = BACK + GLIDE
        const val END = 20.0

        fun lens(zoom: Double) = if (zoom < 0.99) "ultrawide" else if (zoom < 4.9) "main" else "tele"

        /** Everything as it should be. */
        val none = Fault()

        /** The same work, but [share] of the frames shot from [from] to [to] never reach the drawing thread. */
        fun lost(from: Double, to: Double, every: Int, busyMs: Double = 8.0) = object : Fault() {
            override fun arrives(i: Int, t: Double) = t !in from..to || i % every != 0
            override fun spentMs(i: Int, t: Double) = if (t in from..to) busyMs else 8.0
        }

        /** The drawing thread stalls completely from [from] to [to]. */
        fun stall(from: Double, to: Double) = object : Fault() {
            override fun arrives(i: Int, t: Double) = t !in from..to
            override fun spentMs(i: Int, t: Double) = if (t in from - 0.034..from) (to - from) * 1000 else 8.0
        }

        /** Back at 10x the camera reports pixels per radian off by [factor]. */
        fun focal(factor: Double) = object : Fault() {
            override fun lensData(t: Double) = if (t < BACK) 1.0 else factor
        }

        /** The zoom ratio lags [seconds] behind the picture. */
        fun lateZoom(seconds: Double) = object : Fault() {
            override fun zoomOf(t: Double) = t - seconds
        }

        /** The phone is too slow from [from] to [to]: half the frames, the thread always busy. */
        fun slow(from: Double, to: Double, directMs: Double = 8.0) = object : Fault() {
            override fun arrives(i: Int, t: Double) = t !in from..to || i % 2 == 0
            override fun spentMs(i: Int, t: Double) = if (t in from..to) 64.0 else directMs
        }

        /** After the zoom out, results carry times that match no frame. */
        val unmatched = object : Fault() {
            override fun view(i: Int, t: Double, zoom: Double, v: FrameView) = if (t < OUT + 0.9) v else v.copy(startNanos = v.startNanos + 7_000_000)
        }

        /** Back on the telephoto the camera says optical stabilization is on. [really]: it takes out this much. */
        fun opticalOn(really: Double) = object : Fault() {
            override fun view(i: Int, t: Double, zoom: Double, v: FrameView) = if (t < BACK || zoom < 4.9) v else v.copy(lensStill = false)
            override fun optical(t: Double) = if (t < HOME) 0.0 else really
        }

        /** Optical stabilization is on after coming back, but the camera says it's off. */
        fun opticalUnseen(really: Double) = object : Fault() {
            override fun optical(t: Double) = if (t < HOME) 0.0 else really
        }

        /** The sensor's times are off by [millis] on the telephoto after coming back. */
        fun clock(millis: Long) = object : Fault() {
            override fun view(i: Int, t: Double, zoom: Double, v: FrameView) =
                if (t < BACK || zoom < 4.9) v else v.copy(exposureNanos = v.exposureNanos + 2 * millis * 1_000_000)
        }
    }
}
