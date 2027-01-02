package com.fearmikey.camera.domain.stabilizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class ViewfinderSteadierTest {
    private val frame = 33_333_333L
    private val start = 1_000_000_000L
    private val room = PanStabilizer.CROP / 2
    private val gyro = GyroTrack()
    private val steadier = ViewfinderSteadier(gyro)
    private val shift = ViewfinderSteadier.Shift()

    /** Turns the phone at ([x], [y]) rad/s as a function of seconds and returns the shift of each frame. */
    private fun run(frames: Int, focal: Double = 0.7, still: Boolean = true, x: (Double) -> Double = { 0.0 }, y: (Double) -> Double = { 0.0 }): List<Pair<Double, Double>> {
        for (i in 0..(frames * 7)) gyro.add(start + i * 5_000_000L, x(i * 0.005).toFloat(), y(i * 0.005).toFloat(), 0f)
        return List(frames) {
            val t = start + it * frame
            steadier.view(FrameView(t, 0, 0, focal * 1920, lensStill = still), 1920)
            steadier.show(t, room * 9 / 16, room, shift)
            shift.right to shift.down
        }
    }

    @Test
    fun `quick shake is mostly taken out`() {
        val amount = 0.01
        val shifts = run(90, y = { amount * 2 * PI * 4 * kotlin.math.cos(2 * PI * 4 * it) })
        // Turning around the phone's y axis by a: turned left for a > 0, the scene moves right by a.
        val scene = List(90) { amount * sin(2 * PI * 4 * it / 30.0) * 0.7 }
        val left = (30 until 89).maxOf { abs(scene[it + 1] - scene[it] + shifts[it + 1].first - shifts[it].first) }
        val moved = (30 until 89).maxOf { abs(scene[it + 1] - scene[it]) }
        assertTrue("$left of $moved", left < moved * 0.35)
    }

    @Test
    fun `turned up, the picture goes up`() {
        assertTrue(run(5, x = { 0.1 }).last().second < 0)
    }

    @Test
    fun `turned right, the picture goes right`() {
        assertTrue(run(5, y = { -0.1 }).last().first > 0)
    }

    @Test
    fun `never shows a border, and a pan leaves it`() {
        val shifts = run(120, focal = 7.0, x = { 1.0 }, y = { if (it < 2) -1.0 else 0.0 })
        assertTrue(shifts.all { abs(it.first) <= room * 9 / 16 && abs(it.second) <= room })
        assertEquals(0.0, shifts.last().first, 0.001)
    }

    @Test
    fun `no margin, no shift`() {
        run(10, y = { -0.5 })
        steadier.show(start + 10 * frame, 0.0, 0.0, shift)
        assertEquals(0.0, shift.right, 0.0)
        assertEquals(0.0, shift.down, 0.0)
    }

    @Test
    fun `while the lens steadies by itself the picture stays in the middle`() {
        assertTrue(run(30, still = false, y = { -0.5 }).all { it.first == 0.0 && it.second == 0.0 })
    }

    @Test
    fun `without motion data it glides back`() {
        val before = run(10, y = { -0.3 }).last().first
        var last = before
        for (i in 20..40) {
            val t = start + i * frame
            steadier.view(FrameView(t, 0, 0, 0.7 * 1920), 1920)
            if (i == 20) steadier.show(start + 15 * frame, room, room, shift).also { last = shift.right }
            steadier.show(t, room, room, shift)
            assertTrue(shift.right <= last + 1e-9)
            last = shift.right
        }
        assertEquals(0.0, last, before * 0.2)
    }

    @Test
    fun `the same frame twice stays where it is`() {
        val last = run(10, y = { -0.3 }).last()
        steadier.show(start + 9 * frame, room * 9 / 16, room, shift)
        assertEquals(last.first, shift.right, 1e-12)
    }

    @Test
    fun `the next frame is the one reported, or a usual gap later`() {
        for (i in 0..5) steadier.view(FrameView(start + i * frame, 0, 0, 1000.0), 1920)
        assertEquals(start + 3 * frame, steadier.after(start + 2 * frame))
        assertEquals(start + 6 * frame, steadier.after(start + 5 * frame))
    }
}
