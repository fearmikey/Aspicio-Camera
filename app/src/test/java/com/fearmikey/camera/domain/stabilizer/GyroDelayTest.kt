package com.fearmikey.camera.domain.stabilizer

import com.fearmikey.camera.domain.stabilizer.GyroDelay.Outcome
import com.fearmikey.camera.domain.stabilizer.GyroDelay.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/** The gyro's lateness from the picture's movement: found where it can be, refused where it can't. */
class GyroDelayTest {
    /** A held phone and what a camera would see: [late] is the truth. */
    private class Scene(
        seed: Int, private val late: Double, degS: Double = 1.3, bump: Double = 0.5,
        /** What the picture shows of (up/down, sideways, roll). */
        private val shown: (DoubleArray) -> DoubleArray = { it },
        /** The tracker's own noise on rendered frames is 0.01 (tools/pan-harness). */
        private val noisePx: Double = 0.01, private val seconds: Double = 5.0, private val pxPerRad: Double = 225.0,
    ) {
        private val random = Random(seed)
        private val hand = ZoomTrip.Tremor(seed, degS, bump)

        /** The hand's angles every ms: working them out anew for every delay takes too long. */
        private val table = List(((seconds + 1) * 1000).toInt()) { hand.angle(4.5 + it / 1e3) }

        val rotation = GyroDelay.Rotation { nanos, out ->
            // The gyro's stamp [nanos] belongs to what happened [late] ms before.
            val at = ((nanos - T0) / 1e9 - late / 1e3 + 0.5) * 1000
            val i = at.toInt().coerceIn(0, table.size - 2)
            for (k in 0..2) out[k] = table[i][k] + (table[i + 1][k] - table[i][k]) * (at - i)
            true
        }

        fun steps(fps: Double = 30.0): List<GyroDelay.Step> {
            fun noise() = noisePx * (random.nextDouble() + random.nextDouble() + random.nextDouble() - 1.5) * 2
            val times = List((seconds * fps).toInt()) { T0 + (it * 1e9 / fps).toLong() }
            return times.zipWithNext { a, b ->
                val p = shown(hand.angle(5 + (a - T0) / 1e9))
                val q = shown(hand.angle(5 + (b - T0) / 1e9))
                GyroDelay.Step(a, b, -(q[1] - p[1]) * pxPerRad + noise(), (q[0] - p[0]) * pxPerRad + noise(), -(q[2] - p[2]) + noise() / 400, pxPerRad)
            }
        }

        fun outcome() = GyroDelay.estimate(steps(), rotation)
    }

    private fun reason(o: Outcome) = (o as? Outcome.Refused)?.reason

    @Test fun `finds delays from -30 to 60 ms within a millisecond`() {
        for ((i, late) in listOf(-30.0, -10.0, 0.0, 2.6, 8.0, 20.0, 40.0, 60.0).withIndex()) for (bump in listOf(1.5, 4.0)) {
            val o = Scene(i, late, degS = 2.0, bump = bump).outcome()
            assertTrue("$late, $bump: $o", o is Outcome.Found)
            o as Outcome.Found
            assertTrue("$late, $bump: $o", abs(o.lateMs - late) < 1 && o.plusMinus <= GyroDelay.MAX_PLUS_MINUS)
            assertEquals(1.0, o.gain, 0.05)
        }
    }

    @Test fun `half the frames are enough`() {
        val all = List(12) { seed -> Scene(seed, 5.0, seconds = 10.0).let { GyroDelay.estimate(it.steps(15.0), it.rotation) } }
        val found = all.filterIsInstance<Outcome.Found>()
        assertTrue("$all", found.size >= 8 && found.all { abs(it.lateMs - 5) < 1 })
    }

    @Test fun `right or refused, whatever the hand does`() {
        var found = 0
        for (seed in 0 until 60) {
            val late = -40.0 + seed * 2
            val o = Scene(seed, late, degS = 0.4 + seed % 7 * 0.6, bump = 0.5 + seed % 3 * 1.5, noisePx = 0.01 + seed % 5 * 0.01).outcome()
            if (o !is Outcome.Found) continue
            found++
            assertTrue("$seed: $late, $o", abs(o.lateMs - late) < 1.5)
        }
        assertTrue("$found of 60", found >= 25)
    }

    @Test fun `refuses a still hand, few steps and a noisy picture`() {
        assertEquals(Reason.STILL, reason(Scene(1, 5.0, degS = 0.03, noisePx = 0.001).outcome()))
        assertEquals(Reason.FEW_STEPS, reason(Scene(1, 5.0, seconds = 2.0).outcome()))
        assertNotNull(reason(Scene(1, 5.0, noisePx = 0.6).outcome()))
        // Nothing to do with the gyro at all: only noise.
        for (seed in 0..20) assertNotNull(reason(Scene(seed, 5.0, shown = { DoubleArray(3) }, noisePx = 0.3).outcome()))
    }

    @Test fun `refuses a movement so even that several delays fit`() {
        val o = GyroDelay.estimate(
            List(150) { i ->
                val a = T0 + i * 33_333_333L
                fun at(t: Long) = 0.002 * kotlin.math.sin(2 * Math.PI * 12 * (t - T0) / 1e9)
                GyroDelay.Step(a, a + 33_333_333L, -(at(a + 33_333_333L) - at(a)) * 225, (at(a + 33_333_333L + 20_000_000L) - at(a + 20_000_000L)) * 225, 0.0, 225.0)
            },
        ) { t, out ->
            out[0] = 0.002 * kotlin.math.sin(2 * Math.PI * 12 * (t + 20_000_000L - T0) / 1e9)
            out[1] = 0.002 * kotlin.math.sin(2 * Math.PI * 12 * (t - T0) / 1e9)
            true
        }
        assertEquals("$o", Reason.AMBIGUOUS, reason(o))
    }

    @Test fun `axes that aren't where the phone says are recognized as such`() {
        val wrong = listOf<(DoubleArray) -> DoubleArray>(
            { doubleArrayOf(it[1], -it[0], it[2]) }, // a quarter turn
            { doubleArrayOf(-it[0], -it[1], it[2]) }, // upside down
            { doubleArrayOf(it[0], -it[1], it[2]) }, // mirrored
            { doubleArrayOf(-it[0], -it[1], -it[2]) }, // the other way round
            { doubleArrayOf(it[0], it[1], -it[2]) }, // only the roll
        )
        for ((i, w) in wrong.withIndex()) {
            val o = Scene(i, 5.0, degS = 2.5, shown = w, noisePx = 0.01).outcome()
            assertEquals("$i: $o", Reason.AXES, reason(o))
            assertTrue((o as Outcome.Refused).speaksAgainstUs)
        }
    }

    @Test fun `a picture that moves too much or too little isn't believed`() {
        val near = Scene(1, 5.0, shown = { v -> DoubleArray(3) { v[it] * if (it < 2) 1.3 else 1.0 } }).outcome()
        assertEquals("$near", Reason.AMOUNT, reason(near))
        assertFalse("a close subject says nothing about the phone", (near as Outcome.Refused).speaksAgainstUs)
        val steadied = Scene(1, 5.0, shown = { v -> DoubleArray(3) { v[it] * if (it < 2) 0.4 else 1.0 } }, noisePx = 0.01).outcome()
        assertEquals("$steadied", Reason.AMOUNT, reason(steadied))
        assertTrue("something else steadies it", (steadied as Outcome.Refused).speaksAgainstUs)
    }

    @Test fun `steps across a gyro gap are refused`() {
        val s = Scene(1, 5.0)
        assertEquals(Reason.FEW_STEPS, reason(GyroDelay.estimate(s.steps()) { _, _ -> false }))
    }

    private fun found(ms: Double) = Outcome.Found(ms, 0.4, 1.0, 150, 0.99)
    private val axes = Outcome.Refused(Reason.AXES, speaksAgainstUs = true)
    private fun GyroDelayBook.add(vararg o: Outcome) = o.forEach { add(it, "2", 1_000L) }

    @Test fun `three estimates that agree are needed`() {
        val b = GyroDelayBook()
        b.add(found(5.0), found(5.4))
        assertNull(b.lateMs)
        b.add(found(4.8))
        assertEquals(5.0, b.lateMs!!, 1e-9)
        assertTrue(b.settled)
        // One outlier among five is outvoted, two are not.
        b.add(found(5.1), found(9.0))
        assertEquals(5.1, b.lateMs!!, 1e-9)
        b.add(found(9.5))
        assertNull(b.lateMs)
        // It comes back once the newer ones agree.
        repeat(GyroDelayBook.KEEP) { b.add(found(9.2)) }
        assertEquals(9.2, b.lateMs!!, 1e-9)
    }

    @Test fun `estimates that disagree are never averaged`() {
        val b = GyroDelayBook()
        b.add(found(0.0), found(5.0), found(10.0))
        assertNull(b.lateMs)
    }

    @Test fun `a value measured beforehand holds until the phone contradicts it twice`() {
        val b = GyroDelayBook(start = 2.6)
        assertEquals(2.6, b.lateMs!!, 0.0)
        assertFalse(b.settled)
        b.add(found(3.3))
        assertEquals(2.6, b.lateMs!!, 0.0)
        b.add(found(3.0), found(2.5))
        assertEquals("the phone's own", 3.0, b.lateMs!!, 1e-9)
        val c = GyroDelayBook(start = 2.6)
        c.add(found(12.0))
        assertEquals("once is no proof", 2.6, c.lateMs!!, 0.0)
        c.add(found(12.3))
        assertNull(c.lateMs)
        c.add(found(11.9))
        assertEquals(12.0, c.lateMs!!, 1e-9)
    }

    @Test fun `a picture that moves against the gyro twice ends it, also with a value`() {
        val b = GyroDelayBook(start = 2.6)
        b.add(axes)
        assertEquals(2.6, b.lateMs!!, 0.0)
        b.add(axes)
        assertNull(b.lateMs)
        assertFalse(b.settled)
        b.add(Outcome.Refused(Reason.PICTURE_DISAGREES), Outcome.Refused(Reason.STILL))
        assertNull("says nothing", b.lateMs)
        b.add(found(2.5))
        assertEquals(2.6, b.lateMs!!, 0.0)
    }

    @Test fun `looks again now and then`() {
        val b = GyroDelayBook()
        assertTrue(b.wants(1_000))
        b.add(found(5.0), found(5.0), found(5.0))
        assertFalse(b.wants(2_000))
        assertTrue(b.wants(1_001 + GyroDelayBook.RECHECK_MS))
        assertTrue("the clock was set back", b.wants(0))
    }

    @Test fun `survives a restart, and garbage counts as nothing`() {
        val b = GyroDelayBook()
        b.add(found(5.0), found(5.4), found(4.8), axes)
        val c = GyroDelayBook().apply { load(b.save()) }
        assertEquals(b.lateMs, c.lateMs)
        assertEquals(b.describe(), c.describe())
        for (bad in listOf(null, "", "2|0", "1|0|0|", "2|x|0||", "2|0|0||a,b,c", "2|0|0||1.0", "2|0|0|x|")) {
            assertNull(GyroDelayBook().apply { load(bad) }.lateMs)
        }
    }

    @Test fun `a guided calibration is one witness, clips can overrule it`() {
        val b = GyroDelayBook(start = 2.6)
        b.add(axes, axes)
        b.guided(7.0, 5L)
        assertEquals("starts afresh", 7.0, b.lateMs!!, 0.0)
        assertFalse("clips still have a look", b.settled)
        b.add(found(3.0))
        assertEquals(7.0, b.lateMs!!, 0.0)
        b.add(found(3.2))
        assertNull(b.lateMs)
        b.add(found(3.1))
        assertEquals(3.1, b.lateMs!!, 1e-9)
        assertEquals(7.0, GyroDelayBook().apply { load(b.save()) }.guidedMs!!, 0.0)
        b.guided(3.0, 6L)
        assertEquals("doing it again counts", 3.0, b.lateMs!!, 0.0)
    }

    /** Frames of a guided session at 30 fps until it is over; [change] spoils them. */
    private fun session(s: Scene, change: (Int, GuidedDelay.Frame) -> GuidedDelay.Frame = { _, f -> f }): Pair<GuidedDelay.State, List<GuidedDelay.Hint>> {
        val g = GuidedDelay(s.rotation)
        val hints = ArrayList<GuidedDelay.Hint>()
        var state: GuidedDelay.State = GuidedDelay.State.Measuring(0f, GuidedDelay.Hint.NONE)
        var progress = 0f
        for ((i, step) in s.steps().withIndex()) {
            state = g.frame(change(i, GuidedDelay.Frame(step.to, step, 60, 8_000_000L, true)))
            if (state !is GuidedDelay.State.Measuring) break
            assertTrue("never back", state.progress in progress..0.99f)
            progress = state.progress
            hints += state.hint
        }
        return state to hints
    }

    private fun tilting(seed: Int, late: Double, seconds: Double = 47.0, shown: (DoubleArray) -> DoubleArray = { it }) =
        Scene(seed, late, degS = 12.0, bump = 0.0, seconds = seconds, shown = shown)

    @Test fun `a guided session finds the delay in 12 to 20 seconds`() {
        for (seed in 0..5) {
            val late = -25.0 + seed * 15
            val s = tilting(seed, late, 20.0)
            val (state, _) = session(s)
            assertTrue("$seed: $state", state is GuidedDelay.State.Done)
            state as GuidedDelay.State.Done
            assertTrue("$seed: $state", abs(state.lateMs - late) < 1 && state.estimates.size >= GuidedDelay.AGREE)
        }
    }

    @Test fun `it says what is in the way, and gives up when nothing helps`() {
        fun f(x: GuidedDelay.Frame, step: GyroDelay.Step? = x.step, blocks: Int = x.blocks, exposure: Long = x.exposureNanos, diopters: Float? = null) =
            GuidedDelay.Frame(x.nanos, step, blocks, exposure, true, diopters)
        val cases = listOf<Pair<GuidedDelay.Hint, (GuidedDelay.Frame) -> GuidedDelay.Frame>>(
            GuidedDelay.Hint.DARK to { x -> f(x, exposure = 33_000_000L) },
            GuidedDelay.Hint.DETAIL to { x -> f(x, step = null, blocks = 3) },
            GuidedDelay.Hint.TOO_CLOSE to { x -> f(x, diopters = 2f) },
        )
        for ((hint, spoil) in cases) {
            val (state, hints) = session(tilting(1, 5.0)) { _, x -> spoil(x) }
            assertEquals(GuidedDelay.State.Failed(hint), state)
            assertEquals(hint, hints.last())
        }
        val still = session(Scene(1, 5.0, degS = 0.2, seconds = 47.0))
        assertEquals(GuidedDelay.State.Failed(GuidedDelay.Hint.MOVE_MORE), still.first)
        val wild = session(Scene(1, 5.0, degS = 90.0, seconds = 47.0))
        assertEquals(GuidedDelay.Hint.MOVE_SLOWER, wild.second.groupingBy { it }.eachCount().maxBy { it.value }.key)
    }

    @Test fun `a measurement interrupted for half a minute still has its gyro samples`() {
        val s = tilting(6, 5.0, 47.0)
        val track = GyroTrack(GuidedDelay.GYRO_SAMPLES)
        val a = DoubleArray(3)
        val b = DoubleArray(3)
        for (i in 0 until 47 * 200) {
            val t = T0 + i * 5_000_000L
            s.rotation.at(t - 1_000_000, a)
            s.rotation.at(t + 1_000_000, b)
            track.add(t, ((b[0] - a[0]) / 0.002).toFloat(), ((b[1] - a[1]) / 0.002).toFloat(), ((b[2] - a[2]) / 0.002).toFloat())
        }
        val g = GuidedDelay { t, out -> track.rotationAt(t, out) }
        var state: GuidedDelay.State? = null
        for ((i, step) in s.steps().withIndex()) {
            // Good for three seconds, dark for 26, then good again.
            state = g.frame(GuidedDelay.Frame(step.to, step.takeIf { i > 10 }, 60, if (i in 90..870) 40_000_000L else 8_000_000L, true))
            if (state !is GuidedDelay.State.Measuring) break
        }
        assertTrue("$state ${g.notes}", state is GuidedDelay.State.Done && abs(state.lateMs - 5) < 1)
        assertTrue("${g.notes}", g.notes.none { "gyro gaps" in it })
    }

    @Test fun `one to two meters is only worth a hint`() {
        val (state, hints) = session(tilting(5, 5.0, 25.0)) { _, x -> GuidedDelay.Frame(x.nanos, x.step, x.blocks, x.exposureNanos, true, 0.8f) }
        assertEquals(GuidedDelay.Hint.TOO_CLOSE, hints.last())
        assertTrue("$state", state is GuidedDelay.State.Done)
    }

    @Test fun `a bad start doesn't spoil a session`() {
        val (state, hints) = session(tilting(2, 5.0, 25.0)) { i, x -> if (i < 150) GuidedDelay.Frame(x.nanos, null, 2, 8_000_000L, true) else x }
        assertTrue(GuidedDelay.Hint.DETAIL in hints)
        assertTrue("$state", state is GuidedDelay.State.Done)
        assertEquals(GuidedDelay.Hint.NONE, hints.last())
    }

    @Test fun `directions that differ are never averaged away`() {
        // The hand carries the phone along sideways: that direction shows more movement than the turning explains.
        val (state, _) = session(tilting(3, 5.0, shown = { v -> doubleArrayOf(v[0], v[1] * 1.1, v[2]) }))
        assertEquals(GuidedDelay.State.Failed(GuidedDelay.Hint.TOO_CLOSE), state)
    }

    @Test fun `a camera that keeps steadying is given up on soon`() {
        val (state, hints) = session(tilting(4, 5.0)) { _, x -> GuidedDelay.Frame(x.nanos, x.step, x.blocks, x.exposureNanos, false) }
        assertEquals(GuidedDelay.State.Failed(GuidedDelay.Hint.NONE), state)
        assertTrue(hints.size < 200)
    }

    @Test fun `an even circle can't pass a turned sensor off as a delay`() {
        // Sensor turned by 4 degrees, true delay 5 ms: refused, or right.
        val turned = 0.07
        val o = GyroDelay.estimate(
            List(150) { i ->
                val a = T0 + i * 33_333_333L
                fun at(t: Long) = 2 * Math.PI * 1.0 * (t - T0) / 1e9
                fun up(t: Long) = 0.08 * kotlin.math.sin(at(t)) + turned * 0.08 * kotlin.math.cos(at(t))
                fun side(t: Long) = 0.08 * kotlin.math.cos(at(t)) - turned * 0.08 * kotlin.math.sin(at(t))
                val b = a + 33_333_333L
                GyroDelay.Step(a, b, -(side(b) - side(a)) * 225, (up(b) - up(a)) * 225, 0.0, 225.0)
            },
        ) { t, out ->
            val x = 2 * Math.PI * ((t - T0) / 1e9 - 0.005)
            out[0] = 0.08 * kotlin.math.sin(x)
            out[1] = 0.08 * kotlin.math.cos(x)
            true
        }
        assertTrue("$o", o is Outcome.Refused || abs((o as Outcome.Found).lateMs - 5) < 1.5)
    }

    private companion object {
        const val T0 = 1_000_000_000_000L
    }
}
