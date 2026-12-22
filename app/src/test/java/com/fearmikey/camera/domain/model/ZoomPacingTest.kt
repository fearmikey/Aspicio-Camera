package com.fearmikey.camera.domain.model

import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * Which clock should send the zoom of a recording? Simulates a 29.8 fps camera that gives each
 * frame the newest request it has at a fixed (unknown to the app) phase, give or take [JITTER_MS],
 * and compares ways to time the requests over all phases. The numbers for the busy main thread
 * match a Pixel 10 Pro XL clip: 16-25% frozen frames, and steps of 0, 3, 0, 3, 0, 3 display frames.
 */
class ZoomPacingTest {

    private val random = Random(1)
    private val frameMs = 33.6

    /** Times to step the motion at -> when that request reaches the camera, both in ms. */
    private fun interface Pacer { fun requests(): List<Pair<Double, Double>> }

    /** The display clock (60 Hz) on a main thread that misses [late] display frames now and then. */
    private fun displayClock(late: (Double) -> Int) = Pacer {
        generateSequence(0.0) { it + 16.7 * late(it) }.takeWhile { it < LENGTH_MS }.map { it to it + 1 + 5 * random.nextDouble() }.toList()
    }

    /** Four display frames per update while the tapped button animates, then one to three. */
    private val busyMain = displayClock { t -> if (t < 450) 4 else 1 + random.nextInt(3) }

    private fun ownThread(periodMs: Double) = Pacer {
        generateSequence(0.0) { it + periodMs + 1.5 * random.nextDouble() }.takeWhile { it < LENGTH_MS }.map { it to it + 1 }.toList()
    }

    private val oncePerCameraFrame = Pacer {
        (0 until (LENGTH_MS / frameMs).toInt()).map { it * frameMs to it * frameMs + 3 + 1.5 * random.nextGaussian() }
    }

    private fun glide(pacer: Pacer, phaseMs: Double): ZoomTrace.Stats {
        val motion = ZoomMotion(10f, 0.5f, 30f).apply { glideTo(0.5f) }
        var last = 0.0
        val sent = pacer.requests().map { (at, arrives) ->
            val ratio = motion.step((at - last) / 1000)
            last = at
            arrives to ratio
        }
        val trace = ZoomTrace(0)
        sent.forEach { (at, ratio) -> trace.requested((at * 1e6).toLong(), ratio) }
        var n = 0
        while (n * frameMs < LENGTH_MS) {
            val pickup = n * frameMs + phaseMs + JITTER_MS * random.nextGaussian()
            val ratio = sent.lastOrNull { it.first <= pickup }?.second ?: 10f
            trace.frame(ZoomTrace.Frame((n * frameMs * 1e6).toLong(), ratio, ratio))
            n++
        }
        return trace.stats()
    }

    private class Result(val frozenPercent: Double, val worstPhase: Double, val largestStep: Double)

    private fun measure(name: String, pacer: Pacer): Result {
        val phases = (0 until 24).map { phase ->
            val runs = (0 until 20).map { glide(pacer, phase * 1.4) }
            runs.sumOf { it.frozen } * 100.0 / runs.sumOf { it.frames } to runs.map { it.largestStep }.average()
        }
        val r = Result(phases.map { it.first }.average(), phases.maxOf { it.first }, phases.map { it.second }.average())
        println("%-24s frozen %4.1f%% (worst phase %4.1f%%), largest step %.3f doublings".format(name, r.frozenPercent, r.worstPhase, r.largestStep))
        return r
    }

    @Test
    fun ownThreadNeverMissesACameraFrame() {
        val busy = measure("busy main thread", busyMain)
        val display = measure("idle main thread, 60 Hz", displayClock { 1 })
        val perFrame = measure("once per camera frame", oncePerCameraFrame)
        val own = measure("own thread, 10 ms", ownThread(10.0))
        // The clip: 16-25% in every full glide.
        assertTrue("${busy.frozenPercent}", busy.frozenPercent in 15.0..30.0)
        // One per camera frame is fine at most phases and as bad as the clip at the wrong one.
        assertTrue("${perFrame.worstPhase}", perFrame.worstPhase > 15)
        assertTrue("${own.worstPhase}", own.worstPhase < 1.0)
        assertTrue(own.largestStep < busy.largestStep * 0.8 && own.largestStep <= display.largestStep * 1.02)
    }

    private companion object {
        const val LENGTH_MS = 2600.0
        const val JITTER_MS = 4.0
    }
}
