package com.fearmikey.camera.domain.stabilizer

import com.fearmikey.camera.domain.stabilizer.LoadGovernor.Phase
import com.fearmikey.camera.domain.stabilizer.AppStabilizerBudget.Speed
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoadTest {
    private val mb = 1_000_000L

    private fun lookAhead(availableMb: Long, thresholdMb: Long = 300, lowRam: Boolean = false) =
        AppStabilizerBudget.lookAhead(lowRam, availableMb * mb, thresholdMb * mb, 1920, 1080)

    @Test fun `memory decides how far ahead it looks`() {
        assertEquals(15, lookAhead(8000))
        assertEquals(15, lookAhead(750))
        assertEquals(10, lookAhead(720))
        assertEquals(8, lookAhead(690))
        assertNull(lookAhead(650))
        assertNull(lookAhead(200))
        assertNull("low-RAM phone", lookAhead(8000, lowRam = true))
        assertEquals(141, AppStabilizerBudget.bytes(15, 1920, 1080) / mb)
    }

    @Test fun `every look-ahead on offer meets the target`() {
        val focal = PanSimulation.FOCAL_10X
        val limit = PanStabilizer.CROP / 2 * 1920 / focal
        for (n in AppStabilizerBudget.LOOK_AHEADS) for ((speed, strong) in listOf(12.0 to 1.02, 21.0 to 2.69, 40.0 to 8.92)) {
            val score = PanSimulation.score(List(5) {
                val a = PanSimulation.axis(8.0, PanSimulation.steady(speed), PanSimulation.Shake(), PanSimulation.Errors(), focal, kotlin.random.Random(it))
                val p = PanSimulation.plan(a.gyro, limit, n)
                PanSimulation.motion(PanSimulation.shown(a, p, 1.0), focal / (1 - PanStabilizer.CROP))
            })
            assertEquals("$n at $speed", 0.0, score.jumpsPerSecond, 0.0)
            assertTrue("$n at $speed: ${score.jitter}", score.jitter < strong)
        }
    }

    @Test fun `the speed check ignores the warm-up and single slow frames`() {
        assertEquals(3.0, AppStabilizerBudget.frameMs(listOf(90.0, 40.0, 20.0, 3.0, 2.0, 25.0, 3.0, 2.0, 3.0, 2.0, 30.0, 3.0, 3.0, 2.0, 3.0))!!, 0.0)
        assertNull(AppStabilizerBudget.frameMs(listOf(90.0, 40.0, 20.0, 3.0)))
        assertTrue(AppStabilizerBudget.fastEnough(4.0))
        // The emulator, quick now and then but far too slow: measured 2026-12-22.
        assertFalse(AppStabilizerBudget.fastEnough(AppStabilizerBudget.frameMs(listOf(483.2, 283.1, 25.3, 17.3, 172.4, 18.7))!!))
        assertFalse(AppStabilizerBudget.fastEnough(AppStabilizerBudget.frameMs(listOf(400.0, 90.0, 20.0, 8.0, 9.0, 60.0, 8.0, 170.0, 9.0, 80.0, 8.0, 9.0, 8.0, 40.0, 9.0))!!))
        assertFalse(AppStabilizerBudget.fastEnough(4.1))
    }

    @Test fun `the log says why the phone's stabilization records`() {
        assertNull(AppStabilizerBudget.refusal(Speed.Enough(3.0)))
        for (s in listOf(Speed.Unknown, Speed.TooSlow(40.0), Speed.Unusable, Speed.FellBehind)) {
            assertNotNull(AppStabilizerBudget.refusal(s))
            }
    }

    private val frame = 33_333_333L

    /** The camera shoots every frame of [frames]; the ones [arrives] says get through, each costing [spentMs]. */
    private fun LoadGovernor.run(frames: IntRange, step: Long = frame, spentMs: (Int) -> Double = { 6.0 }, arrives: (Int) -> Boolean = { true }) {
        for (i in frames) {
            camera(i * step + 1)
            if (arrives(i)) {
                arrive(i * step + 1)
                spent((spentMs(i) * 1e6).toLong())
            }
        }
    }

    @Test fun `a phone that keeps up is left alone, hiccups included`() {
        val g = LoadGovernor()
        // Every three seconds a hiccup: 120 ms for one frame, and the three after it are lost.
        g.run(0..900, spentMs = { if (it % 100 == 49) 120.0 else 12.0 }) { it % 100 !in 50..52 }
        assertEquals(Phase.STEADY, g.phase)
        assertEquals(27, g.missed)
    }

    @Test fun `a dark scene where the camera slows down is not falling behind`() {
        val g = LoadGovernor()
        g.run(0..100)
        val h = LoadGovernor()
        h.run(0..100, step = 66_666_666L, spentMs = { 12.0 })
        assertEquals(Phase.STEADY, g.phase)
        assertEquals(Phase.STEADY, h.phase)
        assertEquals(0, h.missed)
    }

    @Test fun `losing every third frame for good pauses stabilizing`() {
        val g = LoadGovernor()
        g.run(0..300)
        assertEquals(Phase.STEADY, g.phase)
        g.run(301..450, spentMs = { 48.0 }) { it % 3 != 0 }
        assertEquals(Phase.EASING, g.phase)
        g.eased(); assertEquals(Phase.DRAINING, g.phase)
        g.drained(); assertEquals(Phase.DIRECT, g.phase)
        // Still busy (a slow encoder): it stays that way.
        g.run(451..1200, spentMs = { 60.0 }) { it % 2 == 0 }
        assertEquals(Phase.DIRECT, g.phase)
        assertEquals(1, g.giveUps)
        assertTrue(g.fellBehind)
    }

    @Test fun `a clip that was nearly too much counts, a normal one does not`() {
        val g = LoadGovernor()
        g.run(0..400, spentMs = { 21.0 })
        assertFalse("a flagship in a dim room: ${g.load}", g.fellBehind)
        val h = LoadGovernor()
        h.run(0..400, spentMs = { 28.0 })
        assertEquals("it kept up", 0, h.giveUps)
        assertTrue(h.fellBehind)
        val short = LoadGovernor()
        short.run(0..60, spentMs = { 28.0 })
        assertFalse("too short to tell", short.fellBehind)
    }

    @Test fun `a stall of a second and a half pauses nothing`() {
        val g = LoadGovernor()
        g.run(0..600, spentMs = { if (it == 200) 1500.0 else 8.0 }) { it !in 201..245 }
        assertEquals(0, g.giveUps)
        assertEquals(Phase.STEADY, g.phase)
        assertFalse(g.fellBehind)
    }

    @Test fun `frames the camera leaves out are not the phone's fault`() {
        val g = LoadGovernor()
        g.run(0..600) { it % 3 != 0 }
        assertEquals(Phase.STEADY, g.phase)
    }

    /** Eases and drains at once, as the pipeline does over about two seconds. */
    private fun LoadGovernor.settle() { eased(); drained() }

    @Test fun `stabilizing comes back once the phone has time to spare`() {
        val g = LoadGovernor()
        g.run(0..150)
        g.run(151..300, spentMs = { 64.0 }) { it % 2 == 0 }
        assertEquals(Phase.EASING, g.phase)
        g.settle()
        g.run(301..360)
        assertEquals("not at once", Phase.DIRECT, g.phase)
        g.run(361..400)
        assertEquals(Phase.STEADY, g.phase)
        g.run(401..1200)
        assertEquals(1, g.giveUps)
        assertFalse("one busy stretch in a long clip", g.fellBehind)
    }

    @Test fun `no flapping on a phone that is always too slow to stabilize`() {
        val g = LoadGovernor()
        // Quick enough only while frames go straight through.
        val changes = ArrayList<Int>()
        for (i in 0..3600) {
            g.camera(i * frame + 1)
            val slow = g.phase != Phase.DIRECT
            if (slow && i % 2 == 1) continue
            val before = g.phase
            g.arrive(i * frame + 1)
            g.spent(if (slow) 64_000_000L else 9_000_000L)
            if (g.phase != before) changes += i
            if (g.phase == Phase.EASING) g.settle()
        }
        assertEquals(LoadGovernor.MAX_GIVE_UPS, g.giveUps)
        assertEquals(Phase.DIRECT, g.phase)
        assertTrue(g.fellBehind)
        assertTrue("last change after ${changes.last() / 30} s", changes.last() < 30 * 30)
    }

    @Test fun `a thread that never rests pauses before frames get lost`() {
        val g = LoadGovernor()
        g.run(0..120, spentMs = { 32.0 })
        assertEquals(Phase.EASING, g.phase)
        assertEquals(0, g.missed)
    }

    @Test fun `a phone that manages one frame per second notices too`() {
        val g = LoadGovernor()
        g.run(0..150, spentMs = { 990.0 }) { it % 30 == 0 }
        assertEquals(Phase.EASING, g.phase)
        assertTrue(g.missed > 100)
    }

    @Test fun `results that come late are not missed frames`() {
        val g = LoadGovernor()
        for (i in 0..200) {
            g.arrive(i * frame + 1)
            g.spent(5_000_000L)
            if (i >= 9) g.camera((i - 9) * frame + 1)
        }
        assertEquals(Phase.STEADY, g.phase)
        assertEquals(0, g.missed)
    }

    @Test fun `a pause ends the easing`() {
        val g = LoadGovernor()
        g.run(0..120, spentMs = { 33.0 })
        assertEquals(Phase.EASING, g.phase)
        g.drained()
        assertEquals(Phase.DIRECT, g.phase)
    }

    @Test fun `forced to go on it keeps stabilizing what arrives`() {
        val g = LoadGovernor(mayGiveUp = false)
        g.run(0..200, spentMs = { 60.0 }) { it % 2 == 0 }
        assertEquals(Phase.STEADY, g.phase)
        assertTrue(g.missed > 90)
    }
}
