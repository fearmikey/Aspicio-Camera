package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The Night countdown against simulated captures: what is shown at every display frame, from the touch on. */
class NightHoldTest {

    private val lit = NightExposure.Metered(16_666_666L, 800, 100) // 1/60 s, ISO 800
    private val dim = NightExposure.Metered(66_000_000L, 1600, 100)
    private val dark = NightExposure.Metered(66_000_000L, 6400, 200)
    private val black = NightExposure.Metered(100_000_000L, 10_000, 400)
    private val limits = NightExposure.Limits(10_000L..10_000_000_000L, 50..10_000, 100..3199, 125_000_000L, hasOis = true, minFrameNs = 33_333_333L)

    /**
     * What a phone really does. [lightMs]: every test frame with its delay. [frameMs]: how long a frame really
     * takes when the plan says [Phone.factor] = 1; [stallMs]: more per frame, as when the merge keeps the buffers.
     */
    private data class Phone(
        val openMs: Int = 400, val lightMs: List<Int> = listOf(180), val brighten: Double = 1.0,
        val factor: Double = 1.0, val stallMs: Int = 0, val startMs: Int = 80,
        val stopAtMs: Int? = null, val jitter: Double = 0.1,
    )

    /** One shown value: real time since the touch, what the clock shows, its rate. */
    private data class Shown(val t: Float, val left: Float, val rate: Float)

    private class Run(val shown: List<Shown>, val endMs: Float, val tookMs: Float) {
        /** While the phone has to be held still. */
        val held get() = shown.filter { it.t < endMs }

        /** Shown per real time over every quarter of a second that ends with more than [above] ms shown. */
        fun rates(above: Float = NightCountdownClock.LAST_STRETCH_MS): List<Float> = held.mapNotNull { a ->
            val b = held.firstOrNull { it.t >= a.t + 250f } ?: return@mapNotNull null
            if (b.left < above) null else (a.left - b.left) / (b.t - a.t)
        }
    }

    private fun capture(
        phone: Phone, metered: NightExposure.Metered?, history: NightHoldHistory, name: String,
        frameMs: Double = 1000.0 / 60, seed: Int = 1, reportDelayMs: Int = 0, print: Boolean = true, limits: NightExposure.Limits = this.limits,
    ): Run {
        val random = Random(seed)
        fun vary(ms: Int) = (ms * (1 + phone.jitter * (random.nextDouble() * 2 - 1)))
        val light = SceneLight.of(metered)
        val start = NightStart.of(metered != null, light == SceneLight.LIT || light == SceneLight.DIM, light)
        val expected = history.expected("0", start, light)
        val limitMs = NightHoldLimit.ms(metered, null)
        val quick = metered?.let { NightQuickBurst.of(it, limits, NightHoldLimit.burstLeftNs(limitMs, expected.leadInMs)) } ?: NightQuickBurst.UNKNOWN
        val base = 5_000_000_000L
        val estimate = NightHoldEstimate(expected, quick, base, limitMs)
        fun ns(ms: Double) = base + (ms * 1e6).toLong()

        // The engine's side: every report with the time it was made.
        val reports = mutableListOf(0.0 to estimate.started())
        var t = vary(phone.openMs)
        reports += t to estimate.opened(ns(t))
        val lightMs = when (start) {
            NightStart.AT_ONCE -> listOf(10)
            NightStart.TEST_FRAME -> phone.lightMs
            NightStart.METERING -> phone.lightMs + 600
        }
        lightMs.forEachIndexed { i, ms ->
            t += vary(ms)
            if (i < lightMs.size - 1) reports += t to estimate.lightRepeated(ns(t), 170)
        }
        val burst = NightExposure.plan(metered ?: dim, limits, phone.brighten, NightHoldLimit.burstLeftNs(limitMs, t.toLong()))
        val frameNs = burst.burstNs / burst.frames
        reports += t to estimate.burst(ns(t), burst.frames, frameNs / 1_000_000)
        val gate = NightBurstGate(burst.frames, frameNs, ns(limitMs.toDouble()))
        t += vary(phone.startMs)
        while (!gate.done) {
            val next = t + frameNs / 1e6 * phone.factor + vary(phone.stallMs)
            val up = limitMs + NightBurstGate.TOLERANCE_NS / 1e6
            if (next > up && t <= up && gate.timeUp(ns(up))) {
                t = up
                break
            }
            t = next
            val left = gate.frameExposed(ns(t))
            val stage = estimate.frame(ns(t), left)
            if (left > 0) reports += t to stage
        }
        val end = phone.stopAtMs?.toDouble() ?: t
        if (phone.stopAtMs == null) {
            history.add("0", start, light, estimate.finished(ns(t))!!)
            // The point of it all: the whole hold stays within the limit, unless not even the fewest frames fit.
            val least = NightExposure.plan(metered ?: dim, limits, phone.brighten, 0L).burstNs / 1e6 * phone.factor
            if (gate.exposed > NightHoldLimit.MIN_FRAMES) assertTrue("$name: $end of $limitMs", end <= limitMs + NightBurstGate.TOLERANCE_NS / 1e6)
            else assertTrue("$name: $end of $limitMs", end <= limitMs + 40 + least * 2.7 + 4.4 * phone.stallMs + maxOf(0.0, end - limitMs).coerceAtMost(phone.openMs * 1.4 + phone.lightMs.sum() * 1.4))
        }

        // The display's side.
        val clock = NightCountdownClock(reports[0].second.remainingMs.toFloat(), base)
        val shown = mutableListOf(Shown(0f, clock.remainingMs, 1f))
        var now = 0.0
        while (!clock.finished && now < 60_000) {
            now += frameMs
            val stage = reports.last { it.first + (if (it.first == 0.0) 0 else reportDelayMs) <= now }.second
            clock.advance(ns(now), if (now >= end) null else stage.leftMs(ns(now)))
            shown += Shown(now.toFloat(), clock.remainingMs, clock.rate)
        }
        val run = Run(shown, end.toFloat(), now.toFloat())
        if (print) println(
            "%-34s expected %4d real %4.0f | rate %.2f..%.2f | left at end %3.0f ms | %s".format(
                "$name (${gate.exposed}/${burst.frames})", estimate.expectedMs, end, run.rates().minOrNull() ?: 0f, run.rates().maxOrNull() ?: 0f,
                run.held.last().left,
                (0..(end / 500).toInt()).joinToString(" ") { k -> "%.1f:%.2f".format(k * .5, shown.last { it.t <= k * 500 + 1 }.left / 1000) },
            )
        )
        check(run)
        return run
    }

    /** What holds for every capture, whatever the phone does. */
    private fun check(run: Run) {
        val pairs = run.shown.zipWithNext()
        assertTrue("never up", pairs.all { (a, b) -> b.left <= a.left })
        assertTrue("never stands still", run.held.zipWithNext().all { (a, b) -> b.left < a.left })
        assertTrue("starts with the touch", run.shown[0].left - run.shown[1].left > 0f)
        // Before the last second it always looks like real time.
        run.rates().forEach { assertTrue("rate $it", it in 0.849f..1.151f) }
        run.held.zipWithNext().filter { (_, b) -> b.left >= NightCountdownClock.LAST_STRETCH_MS }.forEach { (a, b) ->
            assertTrue("speed changes gently", kotlin.math.abs(b.rate - a.rate) <= NightCountdownClock.MAX_RATE_CHANGE * (b.t - a.t) / 1000 + 1e-4f)
        }
        assertTrue("not used up before the frames are in", run.held.last().left > 0f)
        // Whatever is left is gone within the dial's fade.
        assertTrue(run.tookMs - run.endMs <= NightCountdownClock.FINISH_MS + 40f)
    }

    /** The owner's scenes: 5x telephoto in a dim room, 1x there, and a dark room. */
    private val dimTele = NightExposure.Metered(33_333_333L, 3300, 100)
    private val teleLimits = limits.copy(handheldMaxNs = 33_000_000L, zoom = 5f, handheldMax1xNs = 125_000_000L, lensZoom = 5f)

    @Test
    fun limit_isPixelsTimeForTheSameLight() {
        // f/2.8 collects 2.8 times less than f/1.68.
        assertEquals(1450L, NightHoldLimit.ms(dimTele, 2.8f))
        assertEquals(1450L, NightHoldLimit.ms(NightExposure.Metered(125_000_000L, 155, 100), 1.68f))
        assertEquals(1450L, NightHoldLimit.ms(null, 1.68f))
        assertEquals(2100.0, NightHoldLimit.ms(NightExposure.Metered(75_000_000L, 1000, 100), 1.68f).toDouble(), 2.0)
        assertEquals(3300L, NightHoldLimit.ms(NightExposure.Metered(500_000_000L, 5000, 100), 1.68f))
        // Never more than in the dark room, however dark it is, and never less with less light.
        val limits = (1..200).map { NightHoldLimit.ms(NightExposure.Metered(100_000_000L, it * it, 100), null) }
        assertEquals(limits.sorted(), limits)
        assertEquals(NightHoldLimit.LONGEST_MS, NightHoldLimit.ms(NightExposure.Metered(1_000_000_000L, 100_000, 400), null))
        // Pixel Camera's measured times.
        assertTrue(NightHoldLimit.SHORTEST_MS < 1590 && NightHoldLimit.LONGEST_MS < 3470)
    }

    @Test
    fun aDarkerSceneThanTheViewfinderSaid_getsItsOwnLimit() {
        // The owner's 10x photo: 2.2 s were over before the burst, which got 3 x 33 ms.
        val seen = NightExposure.Metered(66_657_822L, 1056, 350)
        val limit = NightHoldLimit.ms(seen, 2.8f)
        assertEquals(2161.0, limit.toDouble(), 5.0)
        val estimate = NightHoldEstimate(NightHoldTiming(400, 800, 1.0, 1.0), NightQuickBurst.UNKNOWN, 0L, limit)
        val brighten = 16 * 2.302
        estimate.darker(NightHoldLimit.ms(seen, 2.8f, brighten))
        assertEquals(NightHoldLimit.LONGEST_MS, estimate.limitMs)
        val tele = limits.copy(handheldMaxNs = 33_000_000L, zoom = 10f, handheldMax1xNs = 125_000_000L, lensZoom = 4.6f)
        val starved = NightExposure.plan(seen, tele, brighten, NightHoldLimit.burstLeftNs(limit, 2230L))
        val plan = NightExposure.plan(seen, tele, brighten, NightHoldLimit.burstLeftNs(estimate.limitMs, 2230L))
        assertEquals(100.0, starved.burstNs / 1e6, 1.0)
        assertTrue("${plan.frames} x ${plan.exposureNs}", plan.burstNs > 8 * starved.burstNs)
        // Never back down.
        estimate.darker(NightHoldLimit.SHORTEST_MS)
        assertEquals(NightHoldLimit.LONGEST_MS, estimate.limitMs)
    }

    @Test
    fun gate_leavesOutWhatWouldEndLate() {
        val gate = NightBurstGate(8, 300_000_000L, 2_000_000_000L)
        assertEquals(5, gate.frameExposed(400_000_000L)) // 1.64 s left
        assertEquals(4, gate.frameExposed(700_000_000L))
        assertEquals(0, NightBurstGate(3, 300_000_000L, 0L).run { frameExposed(1L); frameExposed(2L); frameExposed(3L) })
        // The camera waits for the merge: slower than planned.
        assertEquals(1, gate.frameExposed(1_400_000_000L))
        assertEquals(false, gate.timeUp(1_900_000_000L))
        assertEquals(true, gate.timeUp(2_040_000_000L))
        assertEquals(3, gate.exposed)
        // Never fewer than the merge needs, and nothing after the end.
        val late = NightBurstGate(8, 300_000_000L, 0L)
        assertEquals(2, late.frameExposed(300_000_000L))
        assertEquals(false, late.timeUp(400_000_000L))
        assertEquals(1, late.frameExposed(600_000_000L))
        assertEquals(0, late.frameExposed(900_000_000L))
        assertEquals(0, late.frameExposed(1_200_000_000L))
        assertEquals(3, late.exposed)
    }

    @Test
    fun ownersScenes_firstUseAndLater() {
        val scenes = listOf(
            Triple(dimTele, teleLimits, "5x, dim room"), Triple(NightExposure.Metered(41_666_666L, 465, 100), limits, "1x, dim room"),
            Triple(dim, limits, "1x, dim"), Triple(dark, limits, "1x, dark"), Triple(black, limits, "1x, very dark"),
        )
        for ((metered, lens, name) in scenes) {
            val history = NightHoldHistory()
            (1..6).forEach {
                val run = capture(Phone(), metered, history, "$name, #$it", seed = it, limits = lens)
                assertTrue(name, run.held.last().left < 0.2f * run.endMs + 60)
            }
        }
        capture(Phone(), null, NightHoldHistory(), "no viewfinder exposure, first use")
    }

    @Test
    fun darkerThanTheViewfinderSays() {
        val history = NightHoldHistory()
        repeat(4) { capture(Phone(lightMs = listOf(180, 180), brighten = 30.0), dark, history, "darker than metered, #${it + 1}", seed = it + 1) }
        repeat(4) { capture(Phone(lightMs = listOf(180, 180), brighten = 8.0), lit, NightHoldHistory(), "far darker than metered, #${it + 1}", seed = it + 1) }
    }

    @Test
    fun slowPhone_takesFewerFramesInsteadOfLonger() {
        for ((phone, name) in listOf(
            Phone(openMs = 1000) to "opens slowly",
            Phone(openMs = 1200, lightMs = listOf(400, 400)) to "everything slow",
            Phone(stallMs = 250) to "waits for the merge",
            Phone(openMs = 2600, lightMs = listOf(700)) to "lead-in takes it all",
        )) {
            for (scene in listOf(lit, dark, black)) {
                val history = NightHoldHistory()
                repeat(6) {
                    val run = capture(phone, scene, history, "$name, #${it + 1}", seed = it + 1)
                    if (it >= 3) assertEquals(name, run.endMs, run.shown[0].left, 0.15f * run.endMs + 100)
                }
            }
        }
    }

    @Test
    fun oneLateStepIsNotTakenOutOfTheBurst() {
        val history = NightHoldHistory()
        repeat(3) { capture(Phone(), dark, history, "used to it", seed = it + 1) }
        capture(Phone(openMs = 1400), dark, history, "camera opens a second late")
        capture(Phone(lightMs = listOf(20)), dark, history, "light measured faster")
        capture(Phone(), dark, history, "reports 200 ms late", reportDelayMs = 200)
        capture(Phone(), dark, history, "five display frames a second", frameMs = 200.0)
    }

    @Test
    fun stoppedEarly_runsOutWithTheFade() {
        for (at in listOf(300, 1500, 2500)) capture(Phone(stopAtMs = at), dark, NightHoldHistory(), "stopped after $at ms")
    }

    @Test
    fun manyRandomPhonesStayWithinBounds() {
        val random = Random(7)
        repeat(300) { n ->
            val phone = Phone(
                random.nextInt(150, 2500), List(random.nextInt(1, 3)) { random.nextInt(60, 900) }, brighten = random.nextDouble(1.0, 16.0),
                factor = random.nextDouble(1.0, 1.3), stallMs = random.nextInt(0, 400), jitter = 0.4,
            )
            val history = NightHoldHistory()
            repeat(2) { capture(phone, listOf(lit, dim, dark, black, null)[n % 5], history, "random $n.$it", seed = n + it, print = false) }
        }
    }

    @Test
    fun history_medianPerLightSurvivesStoring() {
        val stored = HashMap<String, String>()
        val history = NightHoldHistory()
        for (open in listOf(400L, 420L, 5000L, 410L, 430L, 440L)) {
            history.add("0", NightStart.TEST_FRAME, SceneLight.DARK, NightHoldTiming(open, 300, 1.2, 1.4))!!.let { stored[it.first] = it.second }
        }
        val again = NightHoldHistory(stored + ("0/TEST_FRAME/LIT" to "garbage") + ("0/TEST_FRAME/DIM" to "400,1200,250,1.0,1.9") + ("other" to "1,2"))
        assertEquals(430L, again.expected("0", NightStart.TEST_FRAME, SceneLight.DARK).openMs)
        assertEquals(1.4, again.expected("0", NightStart.TEST_FRAME, SceneLight.DARK).paceScale, 1e-3)
        // Another light: this camera's opening time, its own defaults for the rest.
        val lit = again.expected("0", NightStart.TEST_FRAME, SceneLight.LIT)
        assertEquals(430L, lit.openMs)
        assertEquals(10L, again.expected("0", NightStart.AT_ONCE, SceneLight.DIM).lightMs)
        assertEquals(NightHoldTiming.firstUse(NightStart.TEST_FRAME).lightMs, lit.lightMs)
        // Another camera starts from the defaults.
        assertEquals(NightHoldTiming.firstUse(NightStart.TEST_FRAME), again.expected("1", NightStart.TEST_FRAME, SceneLight.DARK))
        assertNull(history.add("0", NightStart.TEST_FRAME, SceneLight.DARK, NightHoldTiming(400, 60_000, 1.2, 1.4)))
    }

    @Test
    fun estimate_needsEveryStepToBeRemembered() {
        val e = NightHoldEstimate(NightHoldTiming.firstUse(NightStart.TEST_FRAME), NightQuickBurst(500, 6, 250), 1L, 1450L)
        assertNull(e.finished(9_000_000_000L))
        e.opened(400_000_000L); e.burst(600_000_000L, 6, 66)
        assertNull(e.finished(9_000_000_000L))
        e.frame(700_000_000L, 5)
        assertNotNull(e.finished(9_000_000_000L))
    }

    @Test
    fun light_fromTheViewfinder() {
        fun of(m: NightExposure.Metered?) = SceneLight.of(m)
        assertEquals(SceneLight.LIT, of(lit))
        assertEquals(SceneLight.DIM, of(dim))
        assertEquals(SceneLight.DARK, of(dark))
        assertEquals(SceneLight.UNKNOWN, of(null))
    }

    @Test
    fun start_dependsOnTheViewfinder() {
        assertEquals(NightStart.AT_ONCE, NightStart.of(ready = true, converged = true, SceneLight.DIM))
        assertEquals(NightStart.TEST_FRAME, NightStart.of(ready = true, converged = false, SceneLight.LIT))
        assertEquals(NightStart.TEST_FRAME, NightStart.of(ready = true, converged = true, SceneLight.DARK))
        assertEquals(NightStart.METERING, NightStart.of(ready = false, converged = true, SceneLight.LIT))
        assertEquals(listOf(10, 6, 3), listOf(16L, 4L, 3L).map { NightHoldLimit.waitingFrames((it shl 30) * 93 / 100) })
    }
}
