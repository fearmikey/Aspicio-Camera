package com.fearmikey.camera.domain.stabilizer

import com.fearmikey.camera.domain.stabilizer.FocalChoice.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 10x -> 0.5x -> 10x with lens changes, 57 ms gaps and wrong lens data (owner's test, 2026-12-22). */
class ZoomTripTest {
    private fun jitterAfter(fault: ZoomTrip.Fault, pan: Double = 0.0) = List(3) { ZoomTrip(fault, it, pan).run() }

    @Test fun `10x is as steady after a trip to 0_5x as before`() {
        for (pan in listOf(0.0, 21.0)) for (r in jitterAfter(ZoomTrip.none, pan)) {
            assertTrue("${r.before.jitter} -> ${r.after.jitter}", r.after.jitter < r.before.jitter + 0.2)
            assertEquals(0.0, r.after.jumpsPerSecond, 0.0)
            assertTrue("while zooming: ${r.biggestZoomedJump}", r.biggestZoomedJump < 6)
            assertEquals(0, r.direct)
        }
    }

    @Test fun `a stall while changing the lens costs no stabilization`() {
        for (r in jitterAfter(ZoomTrip.stall(ZoomTrip.BACK + 0.9, ZoomTrip.BACK + 1.5))) {
            assertTrue(r.phases.isEmpty())
            assertTrue("${r.after.jitter}", r.after.jitter < 1)
        }
    }

    @Test fun `wrong lens data is not believed`() {
        for (factor in listOf(0.2, 0.4, 1.9, 2.6, 5.0)) for (r in jitterAfter(ZoomTrip.focal(factor))) {
            assertTrue("x$factor: ${r.after.jitter}", r.after.jitter < 1)
            assertEquals(0.0, r.after.jumpsPerSecond, 0.0)
        }
    }

    @Test fun `results that match no frame are replaced by their neighbors`() {
        for (r in jitterAfter(ZoomTrip.unmatched)) assertTrue("${r.after.jitter}", r.after.jitter < 1)
    }

    @Test fun `after a slow stretch stabilizing comes back without a jump`() {
        for (r in jitterAfter(ZoomTrip.slow(0.0, 6.0))) {
            assertEquals(listOf(LoadGovernor.Phase.EASING, LoadGovernor.Phase.DIRECT, LoadGovernor.Phase.STEADY), r.phases.map { it.second })
            assertTrue(r.direct > 30)
            assertTrue("${r.after.jitter}", r.after.jitter < 1)
            assertTrue("times go up", r.times.zipWithNext { a, b -> b > a }.all { it })
            // From the moment it is back: no frame left out, none shown twice.
            val back = r.phases.last().first
            assertTrue(r.times.filter { it > back - 0.5 }.zipWithNext { a, b -> b - a }.max() < 0.06)
        }
    }

    @Test fun `the crop takes a strong tremor at 10x, also after the trip and upright`() {
        // Measured in the owner's clip: up to 4.5 degrees per second, mostly at 7-9 Hz.
        for (trip in listOf(false, true)) for ((w, h) in listOf(1920 to 1080, 1080 to 1920)) {
            val r = ZoomTrip(ZoomTrip.none, 2, 0.0, ZoomTrip.Tremor(2, 4.5, 4.0), w, h, trip).run()
            assertTrue("raw ${r.raw.jitter}", r.raw.jitter > 20)
            assertTrue("${r.after.jitter} ${r.afterY.jitter}", r.after.jitter < 4 && r.afterY.jitter < 4)
            assertTrue("held back ${r.heldBack}", r.heldBack < 0.01)
        }
    }

    @Test fun `a gyro stamped late costs what the owner's clip showed`() {
        fun left(late: Double) = ZoomTrip(ZoomTrip.none, 1, trip = false, gyroLateMs = late).run().after.jitter
        assertTrue(left(2.6) > 1.5 * left(0.0))
        assertEquals(2_600_000L, GyroClock.lateNanos("Pixel 10 Pro XL"))
        assertEquals("never measured", 0L, GyroClock.lateNanos("Pixel 9"))
    }

    @Test fun `rows of the lens in use when its crop isn't reported`() {
        // Main lens x 10 on a sensor whose telephoto is 4.85x: a third of the rows, not a fourteenth.
        val main = LensView.Result(13530.0, 0.4626, 0.0747)
        val tele = LensView.withRowsOf(main, 4.85f, 1f, 4080 / 3, 3072, 1080)
        assertEquals(13530.0, tele.focalPx, 0.0)
        assertEquals(1080 * 4.85 * 1360 / 13530 / 3072, tele.rowSpan, 1e-6)
        assertEquals(0.5, tele.firstRow + tele.rowSpan / 2, 1e-9)
        // A lens too long for the picture can't be the one in use.
        assertEquals(main, LensView.withRowsOf(main, 100f, 1f, 4080, 3072, 1080))
    }

    private fun px(v: Double) = LensView.Result(v, 0.0, 1.0)

    @Test fun `the lens's own focal length counts while the main lens and zoom agree`() {
        val c = FocalChoice()
        c.pick(px(13000.0), px(13000.0), px(13333.0))!!.let { assertEquals(Source.ACTIVE, it.source); assertEquals(13000.0, it.view.focalPx, 0.0) }
        // The result still names the main lens's focal length: the lens's description is right.
        assertEquals(Source.NOMINAL, c.pick(px(4900.0), px(13000.0), px(13333.0))!!.source)
        // Lens id or crop wrong: neither.
        assertEquals(Source.MAIN, c.pick(px(2600.0), px(2600.0), px(13333.0))!!.source)
        assertEquals(Source.ACTIVE, c.pick(px(13000.0), px(13000.0), px(13333.0))!!.source)
        assertEquals("before Android 15", Source.MAIN, c.pick(null, null, px(13333.0))!!.source)
        assertEquals("no zoom ratio", Source.ACTIVE, c.pick(px(13000.0), null, null)!!.source)
        assertNull(c.pick(null, null, null))
    }

    @Test fun `no flipping at the limit of what is plausible`() {
        val c = FocalChoice()
        val picked = (0 until 40).map { c.pick(px(if (it % 2 == 0) 1190.0 else 1210.0), null, px(1000.0))!!.source }
        assertEquals(Source.ACTIVE, picked[0])
        assertTrue(picked.drop(1).all { it == Source.MAIN })
        assertEquals(Source.ACTIVE, c.pick(px(1050.0), null, px(1000.0))!!.source)
    }
}
