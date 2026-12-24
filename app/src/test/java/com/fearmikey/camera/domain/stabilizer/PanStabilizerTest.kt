package com.fearmikey.camera.domain.stabilizer

import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanStabilizerTest {
    private val ms = 1_000_000L

    // The output's GL coordinates to the camera buffer's, for a video turned clockwise by [turn].
    private fun matrix(turn: Int): FloatArray {
        val m = FloatArray(16).also { it[10] = 1f; it[15] = 1f }
        when (turn) {
            0 -> { m[0] = 1f; m[5] = -1f; m[13] = 1f }
            90 -> { m[1] = -1f; m[4] = -1f; m[12] = 1f; m[13] = 1f }
            180 -> { m[0] = -1f; m[12] = 1f; m[5] = 1f }
            270 -> { m[1] = 1f; m[4] = 1f }
        }
        return m
    }

    private fun picture(axes: PictureAxes, x: Double, y: Double, z: Double) = DoubleArray(3).also { axes.toPicture(doubleArrayOf(x, y, z), it) }

    @Test fun `gyro speed adds up to an angle, also between samples`() {
        val g = GyroTrack()
        for (i in 0..200) g.add(i * 5 * ms, 0f, (i * 0.005).toFloat(), 1f)
        val r = DoubleArray(3)
        assertTrue(g.rotationAt(502 * ms, r))
        assertEquals(0.502 * 0.502 / 2, r[1], 1e-6)
        assertEquals(0.502, r[2], 1e-6)
    }

    @Test fun `gyro gaps and the time outside the samples are reported`() {
        val g = GyroTrack(capacity = 64)
        val r = DoubleArray(3)
        assertFalse(g.rotationAt(5, r))
        for (i in 0..10) g.add((100 + i * 5) * ms, 1f, 0f, 0f)
        for (i in 0..10) g.add((400 + i * 5) * ms, 1f, 0f, 0f)
        assertFalse(g.rotationAt(50 * ms, r))
        assertFalse(g.rotationAt(300 * ms, r))
        assertEquals(0.05, r[0], 1e-9)
        assertTrue(g.rotationAt(420 * ms, r))
        assertTrue(g.rotationAt(460 * ms, r))
        assertFalse(g.rotationAt(900 * ms, r))
        for (i in 0..200) g.add((1000 + i * 5) * ms, 0f, 0f, 0f)
        assertFalse("overwritten", g.rotationAt(420 * ms, r))
    }

    @Test fun `picture axes for every way of holding the phone`() {
        // Sensor mounted at 90 degrees. Upright: picture right = device right, down = device down.
        val upright = PictureAxes.of(matrix(90), 90)
        assertArrayEquals(doubleArrayOf(1.0, -2.0, -3.0), picture(upright, 1.0, 2.0, 3.0), 0.0)
        // Rows are read from the picture's right to its left.
        assertEquals(-1, upright.readoutRight); assertEquals(0, upright.readoutDown)
        // Turned counterclockwise (no rotation needed): picture right = device down, down = device left.
        val left = PictureAxes.of(matrix(0), 90)
        assertArrayEquals(doubleArrayOf(-2.0, -1.0, -3.0), picture(left, 1.0, 2.0, 3.0), 0.0)
        assertEquals(0, left.readoutRight); assertEquals(1, left.readoutDown)
        // Turned clockwise.
        val right = PictureAxes.of(matrix(180), 90)
        assertArrayEquals(doubleArrayOf(2.0, 1.0, -3.0), picture(right, 1.0, 2.0, 3.0), 0.0)
        assertEquals(-1, right.readoutDown)
        // Upside down.
        assertArrayEquals(doubleArrayOf(-1.0, 2.0, -3.0), picture(PictureAxes.of(matrix(270), 90), 1.0, 2.0, 3.0), 0.0)
    }

    @Test fun `pixels per radian follow lens and zoom`() {
        // A 6.9 mm lens on a 9.8 mm wide sensor, 4080 x 3072: 24 mm equivalent-ish at 1x.
        fun at(zoom: Double) = LensView.of(6.9f, 9.8f, 4080, 3072, 4080 / zoom, 3072 / zoom, (3072 - 3072 / zoom) / 2, 1920, 1080)!!
        assertEquals(6.9 / 9.8 * 1920, at(1.0).focalPx, 0.5)
        assertEquals(10 * at(1.0).focalPx, at(10.0).focalPx, 1.0)
        // 16:9 from a 4:3 sensor: three quarters of the rows, in the middle; a tenth of that at 10x.
        assertEquals(0.747, at(1.0).rowSpan, 0.001)
        assertEquals(0.5, at(10.0).firstRow + at(10.0).rowSpan / 2, 1e-6)
        assertEquals(0.0747, at(10.0).rowSpan, 0.0001)
        assertNull(LensView.of(0f, 9.8f, 4080, 3072, 1.0, 1.0, 0.0, 1920, 1080))
    }

    @Test fun `without correction the grid is the center crop`() {
        val g = WarpGrid(1920, 1080, 0.12)
        assertEquals(1.0, g.fill(1300.0, 0, 1) { _, c -> c.fill(0.0) }, 0.0)
        assertEquals(0.06f, g.source[0], 1e-5f)
        assertEquals(0.06f, g.source[1], 1e-5f)
        assertEquals(0.94f, g.source[g.source.size - 1], 1e-5f)
    }

    @Test fun `turning the view right looks at pixels further right, up at pixels further up`() {
        val g = WarpGrid(1920, 1080, 0.12)
        val mid = (WarpGrid.POINTS * WarpGrid.POINTS / 2) * 2
        g.fill(13000.0, 0, 1) { _, c -> c[0] = 0.0; c[1] = 0.005; c[2] = 0.0 }
        assertEquals(0.5f + 65f / 1920, g.source[mid], 1e-4f)
        // Picture x points right: turning around it raises the view.
        g.fill(13000.0, 0, 1) { _, c -> c[0] = 0.003; c[1] = 0.0; c[2] = 0.0 }
        assertEquals(0.5f + 39f / 1080, g.source[mid + 1], 1e-4f)
    }

    @Test fun `no border, whatever the correction`() {
        val g = WarpGrid(1080, 1920, 0.12)
        val applied = g.fill(13000.0, -1, 0) { share, c -> c[0] = 0.02; c[1] = -0.03 * share; c[2] = 0.05 }
        assertTrue(applied < 1)
        assertTrue(g.source.all { it in -1e-6f..1.000001f })
    }

    /** Frames of a phone panning with shake; returns what was drawn and where a far point showed up. */
    private fun record(frames: Int, lensStill: (Int) -> Boolean = { true }, gyroOn: (Double) -> Boolean = { true }, axes: PictureAxes = PictureAxes.of(matrix(0), 90)): Pair<List<PanStabilizer.Drawn>, List<Double>> {
        val focal = 13000.0
        fun yaw(t: Double) = 0.05 * t + 0.002 * sin(9 * t) + 0.0004 * sin(50 * t)
        fun yawRate(t: Double) = 0.05 + 0.018 * kotlin.math.cos(9 * t) + 0.02 * kotlin.math.cos(50 * t)
        val gyro = GyroTrack()
        val s = PanStabilizer(gyro)
        s.configure(1920, 1080, axes)
        val drawn = ArrayList<PanStabilizer.Drawn>()
        val seen = ArrayList<Double>()
        var sample = 0
        fun draw() {
            val d = s.draw()
            drawn += d
            assertTrue("border", s.warp.source.all { it in -1e-6f..1.000001f })
            // Row in the middle of the picture: the point the camera sees at angle a sits at
            // (a - yaw) in its frame. Which angle does the picture's center show?
            val mid = (WarpGrid.POINTS * WarpGrid.POINTS / 2) * 2
            val t = (d.nanos / ms + 5 + 5) / 1000.0
            seen += (yaw(t) + (s.warp.source[mid] - 0.5) * 1920 / focal) * focal
        }
        for (i in 0 until frames) {
            val at = 1000 + i * 1000L / 30
            while (sample * 5 <= at + 30) {
                val t = sample * 5 / 1000.0
                // Picture down = device -x with the phone turned counterclockwise.
                if (gyroOn(t)) gyro.add(sample * 5 * ms, (-yawRate(t)).toFloat(), 0f, 0f)
                sample++
            }
            s.addView(FrameView(at * ms, 10 * ms, 10 * ms, focal, lensStill = lensStill(i)))
            s.addFrame(i % 17, at * ms)
            if (s.due(false)) draw()
        }
        assertEquals(minOf(frames, 15), s.stored)
        while (s.due(true)) draw()
        return drawn to seen
    }

    @Test fun `every frame comes out once, in order, half a second late`() {
        val (drawn, _) = record(60)
        assertEquals(60, drawn.size)
        assertEquals(List(60) { it % 17 }, drawn.map { it.slot })
        assertTrue(drawn.all { it.known && it.applied == 1.0 })
        assertNotNull(drawn[0].view)
    }

    @Test fun `a frame that can't be planned still comes out, uncorrected`() {
        val s = PanStabilizer(GyroTrack())
        s.configure(1920, 1080, PictureAxes.of(matrix(0), 90))
        s.addFrame(3, 5)
        val d = s.drawPlain()
        assertEquals(3, d.slot); assertEquals(5L, d.nanos); assertEquals(0, s.stored)
        assertEquals(0.06f, s.warp.source[0], 1e-5f)
    }

    @Test fun `slow frames don't wait longer than half a second`() {
        val s = PanStabilizer(GyroTrack())
        s.configure(1920, 1080, PictureAxes.of(matrix(0), 90))
        // 5 fps: fifteen frames of look-ahead would be three seconds.
        val waited = (0 until 20).map { i ->
            s.addFrame(i, 1000 * ms + i * 200 * ms)
            while (s.due(false)) s.draw()
            s.stored
        }
        assertEquals(3, waited.max())
    }

    @Test fun `during a zoom glide every frame is warped for its own zoom`() {
        val gyro = GyroTrack()
        val s = PanStabilizer(gyro)
        s.configure(1920, 1080, PictureAxes.of(matrix(0), 90))
        // 1x to 10x in 20 frames while the phone sways; results arrive one frame late and out of step.
        fun focal(i: Int) = 1333.0 * Math.pow(10.0, ((i - 20) / 20.0).coerceIn(0.0, 1.0))
        for (k in 0..600) gyro.add(k * 5 * ms, (0.02 * sin(k * 0.05)).toFloat(), 0f, 0f)
        val mid = (WarpGrid.POINTS * WarpGrid.POINTS / 2) * 2
        var drawn = 0
        fun drawDue(flush: Boolean) {
            while (s.due(flush)) {
                val d = s.draw()
                assertEquals(focal(drawn), d.view!!.focalPx, 1e-9)
                assertEquals(1.0, d.applied, 0.0)
                assertTrue("border", s.warp.source.all { it in -1e-6f..1.000001f })
                // The picture moves by the angle times this frame's pixels per radian.
                val shift = kotlin.math.tan(d.shown[1] - d.camera[1]) * focal(drawn)
                assertEquals(shift, (s.warp.source[mid] - 0.5) * 1920, 0.5)
                drawn++
            }
        }
        for (i in 0 until 60) {
            s.addFrame(i % 17, (100 + i * 33L) * ms)
            if (i > 0) s.addView(FrameView((100 + (i - 1) * 33L) * ms, 5 * ms, 0, focal(i - 1)))
            drawDue(false)
        }
        s.addView(FrameView((100 + 59 * 33L) * ms, 5 * ms, 0, focal(59)))
        drawDue(true)
        assertEquals(60, drawn)
    }

    /** Frames get through while the waiting ones are handed over: [between] steps per camera frame. */
    private fun stop(between: Int): List<Long> {
        val out = ArrayList<Long>()
        val s = PanStabilizer(GyroTrack())
        s.configure(1920, 1080, PictureAxes.of(matrix(0), 90))
        val p = PanPipeline(s, 17, object : PanPipeline.Output {
            override fun store(slot: Int) = Unit
            override fun draw(frame: PanStabilizer.Drawn, source: FloatArray) { out += frame.nanos }
            override fun drawDirect(nanos: Long) { out += nanos }
            override fun phase(phase: LoadGovernor.Phase, nanos: Long) = Unit
            override fun failed(error: Exception) = throw error
            override fun now() = 0L
        })
        p.start(mayGiveUp = false)
        for (i in 1..60) p.frame(i * 33 * ms)
        assertEquals("half a second waits", 45, out.size)
        p.startFlush()
        var more = true
        for (i in 61..70) {
            repeat(between) { if (more) more = p.flushStep() }
            p.frame(i * 33 * ms)
        }
        while (more) more = p.flushStep()
        assertEquals(0, s.stored)
        assertEquals(0, p.dropped)
        return out
    }

    @Test fun `stopping loses no frame, waiting or just shot`() {
        for (between in 0..3) assertEquals("$between steps", (1L..70L).map { it * 33 * ms }, stop(between))
    }

    @Test fun `never two draws for one frame while stopping`() {
        var draws = 0
        val s = PanStabilizer(GyroTrack())
        s.configure(1920, 1080, PictureAxes.of(matrix(0), 90))
        val p = PanPipeline(s, 17, object : PanPipeline.Output {
            override fun store(slot: Int) = Unit
            override fun draw(frame: PanStabilizer.Drawn, source: FloatArray) { draws++ }
            override fun drawDirect(nanos: Long) { draws++ }
            override fun phase(phase: LoadGovernor.Phase, nanos: Long) = Unit
            override fun failed(error: Exception) = throw error
            override fun now() = 0L
        })
        p.start(mayGiveUp = false)
        for (i in 1..60) p.frame(i * 33 * ms)
        p.startFlush()
        for (i in 61..90) {
            draws = 0
            p.frame(i * 33 * ms)
            assertEquals(1, draws)
            draws = 0
            p.flushStep()
            assertTrue(draws <= 1)
        }
        assertEquals(0, p.dropped)
    }

    @Test fun `a short clip comes out whole`() = assertEquals(5, record(5).first.size)

    @Test fun `the shaky pan moves evenly in the finished video`() {
        val (_, seen) = record(150)
        val v = seen.zipWithNext { a, b -> b - a }.subList(10, 135)
        val mean = v.average()
        assertEquals(0.05 * 13000 / 30, mean, 1.0)
        // The camera's own speed is off by up to 16 px per frame.
        assertTrue("uneven by ${v.maxOf { abs(it - mean) }}", v.all { abs(it - mean) < 5.0 })
        assertTrue("jump", v.zipWithNext { a, b -> abs(b - a) }.max() < 1.5)
    }

    @Test fun `a lens that starts moving by itself turns the correction off without a jump`() {
        val (drawn, _) = record(150, lensStill = { it < 80 })
        val off = drawn.map { it.shown[1] - it.camera[1] }
        assertTrue(off.subList(125, 150).all { abs(it) < 1e-4 })
        assertTrue(off.zipWithNext { a, b -> abs(b - a) }.max() * 13000 < 20)
    }

    @Test fun `giving up mid-clip eases to the plain crop, drops nothing twice and never jumps`() {
        val focal = 13000.0
        fun yaw(t: Double) = 0.05 * t + 0.002 * sin(9 * t)
        val gyro = GyroTrack()
        for (k in 0..1900) gyro.add(k * 5 * ms, (-(0.05 + 0.018 * kotlin.math.cos(9 * k * 0.005))).toFloat(), 0f, 0f)
        val s = PanStabilizer(gyro)
        s.configure(1920, 1080, PictureAxes.of(matrix(0), 90))
        val g = LoadGovernor()
        val mid = (WarpGrid.POINTS * WarpGrid.POINTS / 2) * 2
        val out = ArrayList<Pair<Long, Double>>() // time, where the picture's middle points (px)
        var direct = 0
        for (i in 0 until 260) {
            val at = (100 + i * 1000L / 30) * ms
            g.camera(at)
            // From frame 60 on every other frame is lost to a busy thread.
            if (i >= 60 && i % 2 == 1) continue
            val before = g.phase
            g.arrive(at)
            g.spent(if (i >= 60) 66 * ms else 8 * ms)
            if (g.phase != before) s.letGo()
            if (g.phase == LoadGovernor.Phase.DIRECT) {
                out += at to yaw((at / ms + 10) / 1000.0) * focal
                direct++
                continue
            }
            s.addView(FrameView(at, 10 * ms, 10 * ms, focal))
            s.addFrame(i, at)
            if (s.eased) g.eased()
            val draining = g.phase == LoadGovernor.Phase.DRAINING
            if (draining && s.stored > 1) s.drop()
            if (s.due(draining)) {
                val d = s.draw()
                assertTrue("border", s.warp.source.all { it in -1e-6f..1.000001f })
                out += d.nanos to yaw((d.nanos / ms + 10) / 1000.0) * focal + (s.warp.source[mid] - 0.5) * 1920
            }
            if (draining && s.stored == 0) g.drained()
        }
        assertEquals(LoadGovernor.Phase.DIRECT, g.phase)
        assertTrue("direct $direct", direct > 5)
        val speeds = out.zipWithNext { a, b ->
            assertTrue("times go up", b.first > a.first)
            assertTrue("no long gap: ${(b.first - a.first) / ms} ms", b.first - a.first < 170 * ms)
            (b.second - a.second) / ((b.first - a.first) / 33.3e6)
        }
        // The camera itself changes speed by up to 2.4 px per frame each frame here.
        assertTrue("jump ${speeds.zipWithNext { a, b -> abs(b - a) }.max()}", speeds.zipWithNext { a, b -> abs(b - a) }.max() < 12)
    }

    @Test fun `losing the gyro does not jump the picture`() {
        val (drawn, _) = record(150, gyroOn = { it < 3.0 })
        assertTrue(drawn.last().let { !it.known && abs(it.shown[1] - it.camera[1]) < 1e-3 })
        val off = drawn.map { it.shown[1] - it.camera[1] }
        assertTrue(off.zipWithNext { a, b -> abs(b - a) }.max() * 13000 < 20)
    }
}
