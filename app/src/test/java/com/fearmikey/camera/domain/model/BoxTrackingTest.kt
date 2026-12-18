package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Latency and jitter of the viewfinder's tracking boxes, old vs new, on simulated detections.
 *
 * Simulation: a subject (a box edge, in view fractions) moves; the analyzer samples it every
 * [period] and reports [delay] later with Gaussian jitter; the display runs at 60 Hz. Lag is how
 * far behind the drawn box is, divided by the speed (ms); step latency is the time until the drawn
 * box covers 90% of a jump. The old pipelines are reproduced here as they were:
 *  - palm timer HUD: CameraViewModel's EMA (0.5 per result), drawn as is (no animation);
 *  - Portrait faces: a 160 ms LinearOutSlowIn glide restarted at every result;
 *  - QR outline: the same with 140 ms.
 */
class BoxTrackingTest {

    private val ms = 1_000_000L
    private val frameNs = 16_666_667L

    // ---- Old pipelines --------------------------------------------------------------------

    private interface Pipeline {
        /** [frameT]: when the analyzed frame was taken; [t]: when its result arrives (now). */
        fun observe(v: Float, frameT: Long, t: Long)
        fun draw(t: Long): Float?
    }

    private class OldEma(val a: Float = 0.5f) : Pipeline {
        var s: Float? = null
        override fun observe(v: Float, frameT: Long, t: Long) { s = s?.let { it + a * (v - it) } ?: v }
        override fun draw(t: Long) = s
    }

    /** Compose `Animatable.snapTo(0); animateTo(1, tween(d, LinearOutSlowInEasing))` restarted per result. */
    private class OldTween(val durationNs: Long) : Pipeline {
        var from = 0f; var to = 0f; var start = 0L; var has = false
        private fun value(t: Long): Float {
            val p = ((t - start).toFloat() / durationNs).coerceIn(0f, 1f)
            return from + (to - from) * linearOutSlowIn(p)
        }
        override fun observe(v: Float, frameT: Long, t: Long) {
            if (!has) { from = v; to = v; start = t; has = true; return }
            from = value(t); to = v; start = t
        }
        override fun draw(t: Long) = if (has) value(t) else null
        /** CubicBezierEasing(0, 0, 0.2, 1). */
        private fun linearOutSlowIn(x: Float): Float {
            var lo = 0f; var hi = 1f
            repeat(30) {
                val m = (lo + hi) / 2
                if (bez(m, 0f, 0.2f) < x) lo = m else hi = m
            }
            return bez((lo + hi) / 2, 0f, 1f)
        }
        private fun bez(t: Float, p1: Float, p2: Float): Float {
            val u = 1 - t
            return 3 * u * u * t * p1 + 3 * u * t * t * p2 + t * t * t
        }
    }

    /** The new tracker, told each result's frame time ([stampFrames]) or only its arrival. */
    private class New(holdMs: Long = 300, val stampFrames: Boolean = true) : Pipeline {
        val box = TrackedBox(channels = 1, holdNs = holdMs * 1_000_000L)
        override fun observe(v: Float, frameT: Long, t: Long) = box.observe(floatArrayOf(v), if (stampFrames) frameT else t)
        override fun draw(t: Long): Float? = if (box.frame(t)) box.values[0] else null
    }

    // ---- Simulation -----------------------------------------------------------------------

    private class Result(val rampLagMs: Double, val stepMs: Double, val jitter: Double, val overshoot: Double)

    private fun simulate(make: () -> Pipeline, periodMs: Long, delayMs: Long, noise: Float = 0f, seed: Long = 1): Result {
        // Ramp: still for 1 s, then 0.5 view widths per second for 1 s.
        val speed = 0.5f
        fun ramp(t: Long) = if (t < 1000 * ms) 0.2f else 0.2f + speed * (t - 1000 * ms) / 1e9f
        val rampLag = run {
            val p = make()
            val rnd = Random(seed)
            var nextObs = 0L
            val lags = ArrayList<Double>()
            var t = 0L
            while (t < 2000 * ms) {
                while (nextObs + delayMs * ms <= t) {
                    p.observe(ramp(nextObs) + noise * rnd.nextGaussian().toFloat(), nextObs, nextObs + delayMs * ms)
                    nextObs += periodMs * ms
                }
                val d = p.draw(t)
                // Steady state: the last half second of the movement.
                if (d != null && t > 1500 * ms) lags.add((ramp(t) - d) / speed * 1000.0)
                t += frameNs
            }
            lags.average()
        }
        // Step: still at 0.2, jump to 0.5 at 1 s; time from the jump until 90% is drawn.
        var overshoot = 0.0
        val step = run {
            val p = make()
            var nextObs = 0L
            var t = 0L
            var reached = -1L
            while (t < 2500 * ms) {
                while (nextObs + delayMs * ms <= t) {
                    p.observe(if (nextObs < 1000 * ms) 0.2f else 0.5f, nextObs, nextObs + delayMs * ms)
                    nextObs += periodMs * ms
                }
                val d = p.draw(t)
                if (d != null && t >= 1000 * ms) {
                    if (reached < 0 && d >= 0.2f + 0.9f * 0.3f) reached = t
                    overshoot = maxOf(overshoot, (d - 0.5f).toDouble())
                }
                t += frameNs
            }
            (reached - 1000 * ms) / 1e6
        }
        // Jitter: a still subject with detector noise; standard deviation of the drawn box.
        val jitter = run {
            val p = make()
            val rnd = Random(seed + 7)
            var nextObs = 0L
            var t = 0L
            val xs = ArrayList<Double>()
            while (t < 3000 * ms) {
                while (nextObs + delayMs * ms <= t) {
                    p.observe(0.5f + 0.004f * rnd.nextGaussian().toFloat(), nextObs, nextObs + delayMs * ms)
                    nextObs += periodMs * ms
                }
                p.draw(t)?.let { if (t > 1000 * ms) xs.add(it.toDouble()) }
                t += frameNs
            }
            val mean = xs.average()
            sqrt(xs.sumOf { (it - mean) * (it - mean) } / xs.size)
        }
        return Result(rampLag, step, jitter, overshoot)
    }

    private fun report(name: String, r: Result) =
        println("%-44s ramp lag %6.1f ms  step(90%%) %6.1f ms  jitter %.4f  overshoot %.3f".format(name, r.rampLagMs, r.stepMs, r.jitter, r.overshoot))

    /**
     * The analyzer delay ([delayMs]) is the time from the frame to the result; it is included in
     * every number (the display can't know about a frame before its result), so the figures are
     * end-to-end from the camera frame to the drawn box, minus the camera/display pipeline.
     */
    @Test
    fun palmTimerHudOldVsNew() {
        // GestureAnalyzer: every 2nd frame of 30 fps; ~40 ms per analyzed frame on the emulator.
        val old = simulate({ OldEma() }, periodMs = 67, delayMs = 40)
        val new = simulate({ New(holdMs = 450) }, periodMs = 67, delayMs = 40)
        val arrival = simulate({ New(holdMs = 450, stampFrames = false) }, periodMs = 67, delayMs = 40)
        report("palm HUD old (EMA 0.5, 15 Hz)", old)
        report("palm HUD new, arrival stamps", arrival)
        report("palm HUD new (One Euro + prediction)", new)
        assertTrue(new.rampLagMs < arrival.rampLagMs)
        assertTrue("old HUD lags > 120 ms, was ${old.rampLagMs}", old.rampLagMs > 120)
        assertTrue("new HUD lag < 45 ms, was ${new.rampLagMs}", abs(new.rampLagMs) < 45)
        assertTrue(new.stepMs < old.stepMs)
        assertTrue("jitter not worse than the EMA: ${new.jitter} vs ${old.jitter}", new.jitter <= old.jitter * 1.05)
        assertTrue("overshoot on a jump ${new.overshoot}", new.overshoot < 0.02)
    }

    /**
     * Mean distance (view widths) between the drawn box and a hand waving side to side (1.5 Hz,
     * +-0.1 view widths, ~0.9 view widths/s at the middle): where prediction can't help, at the
     * turns, the time between results shows.
     */
    private fun waveError(make: () -> Pipeline, periodMs: Long, delayMs: Long): Double {
        fun x(t: Long) = 0.5f + 0.1f * kotlin.math.sin(2 * Math.PI * 1.5 * t / 1e9).toFloat()
        val p = make()
        var nextObs = 0L
        var t = 0L
        val errs = ArrayList<Double>()
        while (t < 3000 * ms) {
            while (nextObs + delayMs * ms <= t) {
                p.observe(x(nextObs), nextObs, nextObs + delayMs * ms)
                nextObs += periodMs * ms
            }
            p.draw(t)?.let { if (t > 1000 * ms) errs.add(abs(it - x(t)).toDouble()) }
            t += frameNs
        }
        return errs.average()
    }

    @Test
    fun palmHandTrackingMode() {
        // Hand tracking (HandTracker): the landmark network on every frame (30 Hz), ~6 ms on a
        // Pixel plus the frame's way to the analyzer: ~20 ms from frame to result.
        val search = simulate({ New(holdMs = 450) }, periodMs = 67, delayMs = 40)
        val tracking = simulate({ New(holdMs = 450) }, periodMs = 33, delayMs = 20)
        report("palm hand, detector every 2nd frame", search)
        report("palm hand, tracking every frame", tracking)
        val oldWave = waveError({ OldEma() }, periodMs = 67, delayMs = 40)
        val searchWave = waveError({ New(holdMs = 450) }, periodMs = 67, delayMs = 40)
        val trackingWave = waveError({ New(holdMs = 450) }, periodMs = 33, delayMs = 20)
        println("waving hand, mean error (view widths): old EMA %.4f, detector every 2nd frame %.4f, tracking every frame %.4f"
            .format(oldWave, searchWave, trackingWave))
        assertTrue("lag ${tracking.rampLagMs}", abs(tracking.rampLagMs) < 10)
        assertTrue("waving: $trackingWave < $searchWave", trackingWave < searchWave * 0.7)
        assertTrue(searchWave < oldWave)
    }

    @Test
    fun portraitFacesOldVsNew() {
        // PortraitFaceAnalyzer: faces every 3rd frame (10 Hz), FaceLocator ~25 ms.
        val old = simulate({ OldTween(160 * ms) }, periodMs = 100, delayMs = 25)
        val new = simulate({ New() }, periodMs = 100, delayMs = 25)
        report("Portrait old (160 ms glide, 10 Hz)", old)
        report("Portrait new (One Euro + prediction)", new)
        assertTrue(new.rampLagMs < old.rampLagMs - 60)
        assertTrue(new.stepMs < old.stepMs + 40)
    }

    @Test
    fun cameraFaceDetectionEveryFrame() {
        // The camera's own face detection: every preview frame (30 Hz), ~1 frame behind.
        val new = simulate({ New() }, periodMs = 33, delayMs = 50)
        report("camera faces new (30 Hz, 50 ms behind)", new)
        assertTrue("lag ${new.rampLagMs}", abs(new.rampLagMs) < 30)
        assertTrue("step ${new.stepMs} (50 ms of it is the result delay)", new.stepMs < 130)
    }

    @Test
    fun codeOutlineOldVsNew() {
        // CodeScanAnalyzer: every 4th frame (7.5 Hz), decode ~40 ms.
        val old = simulate({ OldTween(140 * ms) }, periodMs = 133, delayMs = 40)
        val new = simulate({ New() }, periodMs = 133, delayMs = 40)
        report("QR outline old (140 ms glide, 7.5 Hz)", old)
        report("QR outline new", new)
        assertTrue(new.rampLagMs < old.rampLagMs)
    }

    // ---- Unit behavior -------------------------------------------------------------------

    @Test
    fun stillNoiseIsSmoothedHard() {
        val f = TrackFilter(1)
        val rnd = Random(3)
        val out = FloatArray(1)
        val xs = ArrayList<Double>()
        for (i in 0 until 300) {
            f.update(floatArrayOf(0.5f + 0.005f * rnd.nextGaussian().toFloat()), i * 33 * ms)
            f.sample(i * 33 * ms, out)
            if (i > 30) xs.add(out[0].toDouble())
        }
        val mean = xs.average()
        val sd = sqrt(xs.sumOf { (it - mean) * (it - mean) } / xs.size)
        assertTrue("sd $sd should be well under the input's 0.005", sd < 0.0025)
    }

    @Test
    fun predictionIsCappedAfterADropout() {
        val f = TrackFilter(1, maxPredictNs = 120 * ms)
        for (i in 0..20) f.update(floatArrayOf(i * 0.01f), i * 33 * ms) // 0.3 view/s
        val out = FloatArray(1)
        f.sample(20 * 33 * ms + 2000 * ms, out)
        // At most 120 ms ahead of the last observation (0.2 + 0.3 * 0.12 = 0.236).
        assertTrue("held at ${out[0]}", out[0] < 0.24f)
    }

    @Test
    fun boxHoldsThenFadesWhenTheSubjectIsLost() {
        val b = TrackedBox(holdNs = 300 * ms, fadeOutNs = 200 * ms)
        b.observe(floatArrayOf(0.1f, 0.1f, 0.3f, 0.3f), 0)
        assertTrue(b.frame(150 * ms))
        assertEquals(1f, b.alpha, 1e-3f)
        b.miss(200 * ms)
        assertTrue(b.frame(400 * ms))
        assertEquals("held at full opacity", 1f, b.alpha, 1e-3f)
        assertEquals(0.1f, b.values[0], 1e-3f)
        assertTrue(b.frame(600 * ms))
        assertEquals(0.5f, b.alpha, 0.01f)
        assertFalse("gone after hold + fade", b.frame(701 * ms))
        assertFalse(b.isAlive)
    }

    @Test
    fun boxFadesAndScalesInOnAcquisition() {
        val b = TrackedBox(fadeInNs = 120 * ms)
        b.observe(floatArrayOf(0.1f, 0.1f, 0.3f, 0.3f), 0)
        b.frame(0)
        assertEquals(0f, b.alpha, 1e-3f)
        assertEquals(TrackedBox.ACQUIRE_SCALE, b.scale, 1e-3f)
        b.frame(60 * ms)
        assertEquals(0.5f, b.alpha, 0.01f)
        b.frame(300 * ms)
        assertEquals(1f, b.alpha, 1e-3f)
        assertEquals(1f, b.scale, 1e-3f)
    }

    @Test
    fun boxComesBackWithoutRestartingTheFade() {
        val b = TrackedBox(holdNs = 100 * ms, fadeOutNs = 200 * ms)
        b.observe(floatArrayOf(0.1f, 0.1f, 0.3f, 0.3f), 0)
        b.frame(200 * ms)
        b.miss(200 * ms)
        b.frame(400 * ms) // halfway through the fade
        val faded = b.alpha
        b.observe(floatArrayOf(0.1f, 0.1f, 0.3f, 0.3f), 400 * ms)
        b.frame(400 * ms)
        assertEquals(faded, b.alpha, 0.02f)
        assertEquals("no scale-in pop on a short dropout", 1f, b.scale, 0.15f)
    }

    @Test
    fun setMatchesMovingFacesAndRanksTheMainOne() {
        val set = TrackedBoxSet()
        set.update(listOf(floatArrayOf(0.1f, 0.1f, 0.3f, 0.4f), floatArrayOf(0.6f, 0.1f, 0.8f, 0.4f)), 0)
        set.frame(0)
        val ids = set.tracks.map { it.id }
        // Both move a little; the right one is now the largest (listed first).
        set.update(listOf(floatArrayOf(0.62f, 0.1f, 0.85f, 0.45f), floatArrayOf(0.12f, 0.1f, 0.32f, 0.4f)), 33 * ms)
        set.frame(33 * ms)
        assertEquals(ids, set.tracks.map { it.id })
        assertEquals(1, set.tracks[0].rank)
        assertEquals(0, set.tracks[1].rank)
        // One face leaves: it holds, then fades, then is dropped; the other stays.
        var t = 66L
        while (t < 700) {
            set.update(listOf(floatArrayOf(0.62f, 0.1f, 0.85f, 0.45f)), t * ms)
            set.frame(t * ms)
            if (t < 300) assertEquals(2, set.tracks.size)
            t += 33
        }
        assertEquals(1, set.tracks.size)
        assertEquals(ids[1], set.tracks[0].id)
        // No results at all any more (the analyzer stopped): it goes too.
        set.frame(2000 * ms)
        assertTrue(set.tracks.isEmpty())
    }

    @Test
    fun setMatchesCodesByKey() {
        val set = TrackedBoxSet(channels = 8)
        val a = FloatArray(8) { 0.1f + it * 0.01f }
        val b = FloatArray(8) { 0.5f + it * 0.01f }
        set.update(listOf(a, b), 0, listOf("A", "B"))
        set.update(listOf(b, a), 50 * ms, listOf("B", "A"))
        assertEquals(listOf("A", "B"), set.tracks.map { it.key })
        assertEquals(2, set.tracks.size)
    }
}

class FaceSourcePickerTest {
    private val ms = 1_000_000L

    @Test
    fun cameraFacesWinWhileReported() {
        val p = FaceSourcePicker()
        assertTrue(p.onSensor(true, 0))
        assertFalse("analyzer ignored while the camera reports faces", p.onAnalyzer(true, 50 * ms))
        assertTrue(p.onSensor(true, 66 * ms))
    }

    @Test
    fun analyzerTakesOverWhenTheCameraReportsNothing() {
        // Camera lists face detection but never reports a face (the emulator).
        val p = FaceSourcePicker()
        assertFalse(p.onSensor(false, 0))
        assertTrue(p.onAnalyzer(true, 10 * ms))
        assertFalse("empty camera results don't erase the analyzer's face", p.onSensor(false, 40 * ms))
        assertTrue(p.onAnalyzer(true, 110 * ms))
    }

    @Test
    fun cameraLosingTheFaceIsAMissUnlessTheAnalyzerSeesOne() {
        val p = FaceSourcePicker()
        p.onSensor(true, 0)
        p.onAnalyzer(false, 20 * ms)
        assertTrue("a miss goes to the tracker", p.onSensor(false, 33 * ms))
        p.onAnalyzer(true, 600 * ms)
        assertFalse(p.onSensor(false, 633 * ms))
        assertTrue("after the camera went quiet the analyzer drives", p.onAnalyzer(true, 700 * ms))
    }
}
