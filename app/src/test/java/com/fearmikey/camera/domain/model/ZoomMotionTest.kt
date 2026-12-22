package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.min
import kotlin.math.pow

class ZoomMotionTest {

    private class Path(val ratios: List<Float>, val speeds: List<Double>, val dt: Double) {
        val seconds get() = (ratios.size - 1) * dt
        val largestStep get() = ratios.zipWithNext { a, b -> ZoomMotion.doublings(a, b) }.max()
        val topSpeed get() = largestStep / dt
    }

    private fun run(motion: ZoomMotion, hz: Int, maxSeconds: Double = 5.0, onFrame: (Int) -> Unit = {}): Path {
        val ratios = mutableListOf(motion.ratio)
        val speeds = mutableListOf(motion.velocity)
        var frame = 0
        while (!motion.settled && frame < maxSeconds * hz) {
            onFrame(frame++)
            ratios += motion.step(1.0 / hz)
            speeds += motion.velocity
        }
        assertTrue("never settled", motion.settled)
        return Path(ratios, speeds, 1.0 / hz)
    }

    private fun motion(from: Float) = ZoomMotion(from, 0.5f, 30f)

    private fun glide(from: Float, to: Float, hz: Int, profile: ZoomMotion.Glide = ZoomMotion.Glide.CINEMATIC) =
        run(motion(from).apply { glideTo(to, profile) }, hz)

    /** The glide used for presets up to 1.4.0 (and still outside recording), sampled at [hz]. */
    private fun oldGlide(from: Float, to: Float, hz: Int): Path {
        fun bezier(t: Double, a: Double, b: Double) = 3 * (1 - t).pow(2) * t * a + 3 * (1 - t) * t * t * b + t.pow(3)
        fun easing(x: Double): Double {
            var lo = 0.0
            var hi = 1.0
            repeat(50) { val m = (lo + hi) / 2; if (bezier(m, 0.4, 0.2) < x) lo = m else hi = m }
            return bezier((lo + hi) / 2, 0.0, 1.0)
        }
        val seconds = min(200 + 90 * abs(ln(to / from)) / ln(2f), 420f) / 1000.0
        val ratios = generateSequence(0) { it + 1 }.map { min(it / (hz * seconds), 1.0) }
            .takeWhileInclusive { it < 1.0 }
            .map { (from * (to.toDouble() / from).pow(easing(it))).toFloat() }.toList()
        return Path(ratios, emptyList(), 1.0 / hz)
    }

    private fun <T> Sequence<T>.takeWhileInclusive(more: (T) -> Boolean) = sequence {
        for (x in this@takeWhileInclusive) { yield(x); if (!more(x)) break }
    }

    @Test
    fun tenToHalfIsMuchGentlerThanTheOldGlide() {
        for (hz in listOf(30, 60, 120)) {
            val old = oldGlide(10f, 0.5f, hz)
            val new = glide(10f, 0.5f, hz)
            val quick = glide(10f, 0.5f, hz, ZoomMotion.Glide.QUICK)
            for ((name, p) in listOf("old" to old, "new" to new, "quick" to quick)) {
                println("10x -> 0.5x at $hz Hz, $name: %.2f s, peak %.1f doublings/s, largest step %.3f doublings (%.0f%%)"
                    .format(p.seconds, p.topSpeed, p.largestStep, (2.0.pow(p.largestStep) - 1) * 100))
            }
            assertTrue(old.topSpeed > 8 * new.topSpeed)
            assertTrue(new.topSpeed <= 3.01)
            assertTrue(quick.topSpeed <= 10.01 && quick.topSpeed < old.topSpeed / 2)
        }
    }

    @Test
    fun durationGrowsWithTheDistance() {
        val expected = listOf(
            Triple(10f, 0.5f, 1.82), Triple(5f, 1f, 1.15), Triple(1f, 0.5f, 0.71), Triple(1f, 2f, 0.71), Triple(1f, 1.25f, 0.40),
        )
        for ((from, to, seconds) in expected) {
            assertEquals(seconds, ZoomMotion.duration(from, to), 0.01)
            for (hz in listOf(60, 120)) assertEquals("$from -> $to at $hz Hz", seconds, glide(from, to, hz).seconds, 0.05)
        }
        assertEquals(0.68, glide(10f, 0.5f, 120, ZoomMotion.Glide.QUICK).seconds, 0.03)
    }

    @Test
    fun glidesAreMonotonicAndEndExactlyOnTheTarget() {
        val stops = listOf(0.5f, 1f, 2f, 5f, 10f, 30f)
        for (from in stops) for (to in stops) for (hz in listOf(60, 120)) for (profile in ZoomMotion.Glide.entries) {
            if (from == to) continue
            val path = glide(from, to, hz, profile)
            assertTrue("$from -> $to", path.ratios.zipWithNext().all { (a, b) -> if (to > from) b >= a else b <= a })
            assertEquals(to, path.ratios.last(), 0f)
        }
    }

    @Test
    fun cruisesAtConstantSpeedWithGentleEnds() {
        val path = glide(10f, 0.5f, 60)
        val cruising = path.speeds.count { abs(abs(it) - 3.0) < 0.001 }
        assertTrue("cruises $cruising of ${path.speeds.size} frames", cruising > path.speeds.size / 2)
        assertSmooth(path, ZoomMotion.Glide.CINEMATIC.acceleration)
    }

    private fun assertSmooth(path: Path, acceleration: Double) {
        val jump = path.speeds.zipWithNext { a, b -> abs(b - a) }.max()
        // The last step may drop the small rest speed.
        assertTrue("speed jumps by $jump", jump <= acceleration * path.dt + 0.35)
    }

    @Test
    fun retargetKeepsPositionAndSpeed() {
        for (hz in listOf(60, 120)) {
            // Same direction, reversal, and a stop closer than the braking distance.
            for (second in listOf(1f, 10f, 3f)) {
                val m = motion(10f).apply { glideTo(0.5f) }
                val path = run(m, hz) { frame ->
                    if (frame == hz / 2) {
                        val ratio = m.ratio
                        val speed = m.velocity
                        assertEquals(-3.0, speed, 0.01)
                        m.glideTo(second)
                        assertEquals(ratio, m.ratio, 0f)
                        assertEquals(speed, m.velocity, 0.0)
                    }
                }
                assertSmooth(path, ZoomMotion.Glide.CINEMATIC.acceleration)
                assertTrue(path.topSpeed <= 3.01)
                assertEquals(second, path.ratios.last(), 0f)
            }
        }
    }

    @Test
    fun secondTapSpeedsUpWithoutAJump() {
        val m = motion(10f).apply { glideTo(0.5f) }
        val path = run(m, 60) { if (it == 18) m.glideTo(0.5f, ZoomMotion.Glide.QUICK) }
        assertSmooth(path, ZoomMotion.Glide.QUICK.acceleration)
        assertTrue("took ${path.seconds} s", path.seconds in 0.7..1.0)
        // Back to a normal glide from quick speed: sheds the speed, stays in the zoom range.
        val back = motion(10f).apply { glideTo(0.5f, ZoomMotion.Glide.QUICK) }
        val turned = run(back, 60) { if (it == 24) back.glideTo(5f) }
        assertSmooth(turned, ZoomMotion.Glide.QUICK.acceleration)
        assertTrue(turned.ratios.all { it in 0.5f..10f })
    }

    @Test
    fun aLateFrameDoesNotJump() {
        val m = motion(10f).apply { glideTo(0.5f) }
        repeat(60) { m.step(1.0 / 60) }
        val before = m.ratio
        assertTrue(ZoomMotion.doublings(before, m.step(0.4)) <= 3.0 * ZoomMotion.MAX_STEP_SECONDS + 0.001)
    }

    @Test
    fun pinchFollowsCloselyWithoutOvershoot() {
        for (hz in listOf(60, 120)) {
            // A steady pinch of one doubling in half a second, then the fingers rest.
            val m = motion(1f)
            val lags = mutableListOf<Double>()
            val path = run(m.apply { follow(1.001f) }, hz) { frame ->
                val t = min((frame + 1) / (hz * 0.5), 1.0)
                m.follow(2.0.pow(t).toFloat())
                if (t < 1.0) lags += t - log2(m.ratio)
            }
            assertTrue("trails by ${lags.max() / 2 * 1000} ms", lags.max() / 2.0 <= 0.095)
            assertTrue(path.ratios.zipWithNext().all { (a, b) -> b >= a })
            assertEquals(2f, path.ratios.max(), 0f)
            // A whole-range pinch in one go is capped, and still quick.
            val fast = run(motion(10f).apply { follow(0.5f) }, hz)
            assertTrue(fast.topSpeed <= ZoomMotion.FOLLOW_SPEED + 0.01)
            assertTrue("took ${fast.seconds} s", fast.seconds < 1.2)
            assertTrue(fast.ratios.zipWithNext().all { (a, b) -> b <= a })
        }
    }

    @Test
    fun pinchTakesOverAGlideAtItsSpeed() {
        val m = motion(10f).apply { glideTo(0.5f) }
        repeat(40) { m.step(1.0 / 60) }
        val ratio = m.ratio
        val speed = m.velocity
        m.follow(ratio)
        assertEquals(speed, m.velocity, 0.0)
        val path = run(m, 60)
        assertTrue(path.ratios.all { ZoomMotion.doublings(ratio, it) < 0.1 })
    }

    @Test
    fun volumeKeysAddUpAndAHeldKeyStopsSoon() {
        assertEquals(1.25f, ZoomMotion.keyTarget(1f, null, up = true, held = false), 1e-4f)
        assertEquals(1.5625f, ZoomMotion.keyTarget(1.1f, 1.25f, up = true, held = false), 1e-4f)
        assertEquals(0.8f, ZoomMotion.keyTarget(1f, null, up = false, held = false), 1e-4f)
        // Presses already made aren't taken back.
        assertEquals(4f, ZoomMotion.keyTarget(1f, 4f, up = true, held = true), 0f)

        // Held for 1 s from 10x with a 50 ms key repeat, then released.
        val m = motion(10f)
        m.glideTo(8f)
        val path = run(m, 60) { frame ->
            if (frame in 1..60 && frame % 3 == 0) {
                m.glideTo(ZoomMotion.keyTarget(m.ratio, m.targetRatio, up = false, held = true).coerceAtLeast(0.5f))
            }
        }
        val afterRelease = ZoomMotion.doublings(path.ratios[61], path.ratios.last())
        assertTrue("moved $afterRelease doublings after the release", afterRelease < 0.7)
        assertTrue(path.speeds[59] < -2.8)
        assertSmooth(path, ZoomMotion.Glide.CINEMATIC.acceleration)
    }

    /** Why the zoom is updated every display frame although the camera runs at 30 fps. */
    @Test
    fun stepsBetweenRecordedFramesAreMostEvenAtTheDisplayRate() {
        fun spread(updateHz: Double): Double {
            // Cruising at 3 doublings/s; every camera frame (29.97 fps) takes the newest update.
            val seen = (0 until 3000).map { Math.floor(it / 29.97 * updateHz) / updateHz * 3.0 }
            return seen.zipWithNext { a, b -> b - a }.let { it.max() - it.min() }
        }
        println("Step spread between recorded frames: 30 Hz updates %.3f, 60 Hz %.3f, 120 Hz %.3f doublings"
            .format(spread(30.0), spread(60.0), spread(120.0)))
        assertTrue(spread(120.0) < spread(60.0))
        assertTrue(spread(60.0) < spread(30.0))
    }
}
