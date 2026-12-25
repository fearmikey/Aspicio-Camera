package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PathPlannerTest {
    private val focal = PanSimulation.FOCAL_10X
    private val limit = PanStabilizer.CROP / 2 * 1920 / focal
    private val errors = PanSimulation.Errors(latencyMs = 2.0, focalScale = 0.97)

    private fun record(pan: PanSimulation.Pan, shake: PanSimulation.Shake = PanSimulation.Shake(), limit: Double = this.limit, runs: Int = 5): List<DoubleArray> =
        List(runs) {
            val a = PanSimulation.axis(8.0, pan, shake, errors, focal, Random(it))
            val p = PanSimulation.plan(a.gyro, limit, PanStabilizer.LOOK_AHEAD)
            assertTrue(PanSimulation.used(a.gyro, p, limit) <= 1.0 + 1e-9)
            PanSimulation.motion(PanSimulation.shown(a, p, errors.focalScale), focal / (1 - PanStabilizer.CROP))
        }

    @Test fun `steady pans at 10x have no jumps and less jitter than Strong`() {
        // Strong's medians on the owner's phone, by pan speed: 1.02, 2.69 and 8.92 px.
        for ((speed, strong) in listOf(12.0 to 1.02, 21.0 to 2.69, 40.0 to 8.92)) {
            val s = PanSimulation.score(record(PanSimulation.steady(speed)))
            assertEquals("jumps at $speed", 0.0, s.jumpsPerSecond, 0.0)
            assertTrue("jitter at $speed: ${s.jitter}", s.jitter < strong)
        }
    }

    @Test fun `the narrow side of an upright phone is enough`() {
        val s = PanSimulation.score(record(PanSimulation.steady(21.0), limit = limit * 1080 / 1920))
        assertEquals(0.0, s.jumpsPerSecond, 0.0)
        assertTrue(s.jitter < 1.5)
    }

    @Test fun `starting and ending a pan does not jump`() {
        val s = PanSimulation.score(record(PanSimulation.holdPanHold(30.0)))
        assertEquals(0.0, s.jumpsPerSecond, 0.0)
        assertTrue("biggest ${s.biggestJump}", s.biggestJump < 8)
    }

    @Test fun `a steady pan is followed exactly`() {
        val camera = DoubleArray(120) { it * 0.01 }
        val p = PanSimulation.plan(camera, 0.05, 15)
        for (i in 60 until 105) assertEquals(0.01, p[i] - p[i - 1], 2.5e-4)
    }

    @Test fun `small sway while holding is taken out`() {
        val camera = DoubleArray(300) { 0.3 * sin(it * 0.25) } // 1.2 s period, 30% of the limit
        val p = PanSimulation.plan(camera, 1.0, 15)
        assertTrue((60 until 240).maxOf { abs(p[it] - p[it - 1]) } < 0.075 * 0.25)
    }

    @Test fun `a sudden move is started before it happens and never jumps`() {
        val camera = DoubleArray(120) { if (it < 60) 0.0 else 3.0 } // three limits in one frame
        val p = PanSimulation.plan(camera, 1.0, 15)
        assertTrue(p[59] > 0.8)
        assertTrue((1 until 120).maxOf { abs(p[it] - p[it - 1]) } < 1.3)
        assertEquals(3.0, p[119], 0.05)
    }

    @Test fun `a skipped frame doesn't change the speed`() {
        val planner = PathPlanner()
        var last = 0.0
        val times = (0 until 140).filter { it != 90 }
        for (k in 0 until times.size - 15) {
            val w = DoubleArray(16) { times[k + it] * 0.01 }
            val s = DoubleArray(16) { if (k + it == 0) 1.0 else (times[k + it] - times[k + it - 1]).toDouble() }
            val a = planner.next(w, DoubleArray(16) { 0.05 }, s)
            if (k > 60) assertEquals(0.01, (a - last) / s[0], 2.5e-4)
            last = a
        }
    }
}
