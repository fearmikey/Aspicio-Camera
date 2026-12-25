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
     * What a phone really does. [tests]: length of every test frame round. [alignMs]: time to merge a
     * frame once the reference is picked (the first three are merged together then).
     */
    private data class Phone(
        val openMs: Int, val meterMs: Int, val tests: List<Int>, val frames: Int, val frameMs: Int, val alignMs: Int,
        val lost: Set<Int> = emptySet(), val stopAtMs: Int? = null, val jitter: Double = 0.1,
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
        frameMs: Double = 1000.0 / 60, seed: Int = 1, reportDelayMs: Int = 0, print: Boolean = true,
    ): Run {
        val random = Random(seed)
        fun vary(ms: Int) = (ms * (1 + phone.jitter * (random.nextDouble() * 2 - 1)))
        val quick = metered?.let { NightQuickBurst.of(it, limits) } ?: NightQuickBurst.UNKNOWN
        val light = SceneLight.of(metered, quick)
        val base = 5_000_000_000L
        val estimate = NightHoldEstimate(history.expected("0", light), quick, base)
        fun ns(ms: Double) = base + (ms * 1e6).toLong()

        // The engine's side: every report with the time it was made.
        val reports = mutableListOf(0.0 to estimate.started())
        var t = vary(phone.openMs)
        reports += t to estimate.opened(ns(t))
        t += vary(phone.meterMs)
        reports += t to estimate.metered(ns(t))
        phone.tests.forEachIndexed { i, ms ->
            t += vary(ms)
            if (i < phone.tests.size - 1) reports += t to estimate.testRepeated(ns(t))
        }
        val burst = phone.frames - 1 // the last test frame was kept
        reports += t to estimate.burst(ns(t), burst, maxOf(phone.frameMs, 250).toLong(), 1 - NightExposure.UNALIGNED_FRAMES)
        var merged = 1
        val burstAt = t
        var notTaken = 0
        for (i in 1..burst) {
            t += vary(phone.frameMs)
            val lost = i in phone.lost
            if (!lost) {
                merged++
                if (merged == 3) t += vary(phone.alignMs) * 3
                if (merged > 3) t += (vary(phone.alignMs) - phone.frameMs).coerceAtLeast(0.0)
            }
            if (i < burst && !lost) reports += t to estimate.frame(ns(t), burst - i, merged - NightExposure.UNALIGNED_FRAMES)
            // As Camera2Provider ends a long burst on a slow phone.
            if (i < burst && !lost && NightExposure.isEnough(merged, (t - burstAt).toLong())) {
                notTaken = burst - i
                break
            }
        }
        val end = phone.stopAtMs?.toDouble() ?: t
        if (phone.stopAtMs == null && phone.lost.isEmpty()) history.add("0", light, estimate.finished(ns(t), notTaken)!!)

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
                if (notTaken > 0) "$name (-$notTaken)" else name, estimate.expectedMs, end, run.rates().minOrNull() ?: 0f, run.rates().maxOrNull() ?: 0f,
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

    private val pixelLit = Phone(400, 1300, listOf(200), frames = 6, frameMs = 67, alignMs = 400)
    private val pixelDark = Phone(400, 1500, listOf(300, 300), frames = 9, frameMs = 333, alignMs = 360)

    @Test
    fun firstUse_litAndDark() {
        val litRun = capture(pixelLit, lit, NightHoldHistory(), "lit, first use")
        assertTrue(litRun.held.last().left < 700f)
        val darkRun = capture(pixelDark, dark, NightHoldHistory(), "dark, first use")
        assertTrue(darkRun.held.last().left < 700f)
        capture(pixelDark, null, NightHoldHistory(), "no viewfinder exposure, first use")
    }

    @Test
    fun laterCapturesEndWithTheLastFrame() {
        for ((phone, light, name) in listOf(
            Triple(pixelLit, lit, "lit"),
            Triple(pixelLit.copy(frames = 8, frameMs = 125), dim, "dim"),
            Triple(pixelDark, dark, "dark"),
            Triple(Phone(1200, 1800, listOf(500), 6, 150, 1100), lit, "slow phone, lit"),
            Triple(Phone(1500, 1800, listOf(700, 700), 9, 333, 1200), dark, "slow phone, dark"),
        )) {
            val history = NightHoldHistory()
            (1..3).forEach { capture(phone, light, history, "$name, #$it", seed = it) }
            (4..8).forEach {
                val run = capture(phone, light, history, "$name, #$it", seed = it)
                // Close to 0 as the last frame arrives, and not long before.
                assertTrue(run.held.last().left < 0.1f * run.endMs)
                assertTrue(run.endMs - run.held.first { s -> s.left < 100f || s.t == run.held.last().t }.t < 400f)
                run.rates().forEach { r -> assertTrue("$name $r", r in 0.849f..1.151f) }
            }
        }
    }

    /** 16 frames of 1/3 s, three test frames: the longest a capture gets. */
    private val pixelBlack = Phone(400, 1500, listOf(350, 350, 350), frames = 16, frameMs = 333, alignMs = 360)

    @Test
    fun longDarkBurst_isKnownAtTheTouch() {
        val quick = NightQuickBurst.of(black, limits)
        assertEquals(NightQuickBurst(4999L, 16, 4999L, true), quick)
        assertEquals(SceneLight.BLACK, SceneLight.of(black, quick))
        val history = NightHoldHistory()
        val first = capture(pixelBlack, black, history, "16 x 1/3 s, first use")
        // The dial starts within a second and a half of what it takes.
        assertEquals(first.endMs, first.shown[0].left, 1500f)
        assertTrue(first.held.last().left < 700f)
        repeat(4) {
            val run = capture(pixelBlack, black, history, "16 x 1/3 s, #${it + 2}", seed = it + 2)
            assertEquals(run.endMs, run.shown[0].left, 600f)
            assertTrue(run.held.last().left < 500f)
        }
    }

    @Test
    fun slowPhone_endsTheLongBurstEarly_andTheCountdownKnows() {
        for ((phone, name) in listOf(
            pixelBlack.copy(alignMs = 450) to "just too slow",
            pixelBlack.copy(openMs = 1200, alignMs = 700) to "slow",
            pixelBlack.copy(openMs = 1500, alignMs = 1200) to "12 frames take longer than the limit",
        )) {
            val history = NightHoldHistory()
            (1..3).forEach { capture(phone, black, history, "$name, #$it", seed = it) }
            (4..8).forEach {
                val run = capture(phone, black, history, "$name, #$it", seed = it)
                assertTrue(name, run.held.last().left < 0.1f * run.endMs)
                assertEquals(name, run.endMs, run.shown[0].left, 0.15f * run.endMs)
            }
        }
    }

    @Test
    fun darkerThanTheViewfinderSays() {
        // The plan at the touch has 9 frames of 1/3 s; the test frames then ask for the long burst.
        val history = NightHoldHistory()
        capture(pixelBlack, dark, history, "grows from 9 to 16, first use")
        repeat(3) { capture(pixelBlack, dark, history, "grows from 9 to 16", seed = it + 2) }
        val run = capture(pixelBlack, dark, history, "grows from 9 to 16", seed = 9)
        assertTrue(run.held.last().left < 0.1f * run.endMs)
        // Another view, where the long burst is planned at the touch: it can't grow again.
        repeat(3) { history.add("0", SceneLight.BLACK, NightHoldTiming(400, 1500, 1050, 1.9, 1.3)) }
        assertTrue(capture(pixelBlack, black, history, "never longer than the longest").shown[0].left < 10_000f)
    }

    @Test
    fun lens_decidesTheBurstAtTheTouch() {
        // 5x: a crop of the main camera gets frames of 1/3 s, the telephoto 149 ms.
        val zoomed = limits.copy(handheldMaxNs = 33_000_000L, zoom = 5f, handheldMax1xNs = 125_000_000L)
        assertEquals(4999L, NightQuickBurst.of(black, zoomed.copy(lensZoom = 1f)).burstMs)
        assertEquals(3750L, NightQuickBurst.of(black, zoomed.copy(lensZoom = 5f)).burstMs)
    }

    @Test
    fun repeatedTestFrames() {
        for (tests in listOf(listOf(300), listOf(300, 300), listOf(300, 300, 300))) {
            val history = NightHoldHistory()
            repeat(3) { capture(pixelDark, dark, history, "used to 1 repeat", seed = it + 1) }
            capture(pixelDark.copy(tests = tests), dark, history, "then ${tests.size - 1} repeats", seed = 9)
        }
    }

    @Test
    fun slowPhone_firstUse_stretchesTheEndInsteadOfFreezing() {
        val run = capture(Phone(1500, 1800, listOf(700, 700), 9, 333, 1200), dark, NightHoldHistory(), "slow phone, first use")
        // Far longer than expected, so the last second is long, but it moves all the time.
        for (t in 5000..(run.endMs - 1500).toInt() step 1000) {
            val (a, b) = listOf(t, t + 1000).map { at -> run.held.last { it.t <= at }.left }
            assertTrue("$t: $a -> $b", a - b > 5f)
        }
        assertTrue(run.held.first { it.left < 1000f }.t > 4000f)
    }

    @Test
    fun oneLateStepIsNotTakenOutOfTheBurst() {
        val history = NightHoldHistory()
        repeat(3) { capture(pixelLit, lit, history, "used to it", seed = it + 1) }
        capture(pixelLit.copy(openMs = 1400), lit, history, "camera opens a second late")
        capture(pixelLit.copy(meterMs = 400), lit, history, "meters a second faster")
        capture(pixelLit, lit, history, "reports 200 ms late", reportDelayMs = 200)
    }

    @Test
    fun stoppedEarly_runsOutWithTheFade() {
        for (at in listOf(300, 1500, 3500)) capture(pixelDark.copy(stopAtMs = at), dark, NightHoldHistory(), "stopped after $at ms")
    }

    @Test
    fun lostFramesAndSlowDisplay() {
        val history = NightHoldHistory()
        repeat(3) { capture(pixelDark, dark, history, "used to it", seed = it + 1) }
        capture(pixelDark.copy(lost = setOf(4, 5)), dark, history, "two frames lost")
        // 5 fps, as on a loaded emulator.
        val shown = capture(pixelDark, dark, history, "five display frames a second", frameMs = 200.0)
        assertTrue(shown.held.last().left < 600f)
    }

    @Test
    fun manyRandomPhonesStayWithinBounds() {
        val random = Random(7)
        repeat(300) { n ->
            val phone = Phone(
                random.nextInt(150, 2500), random.nextInt(150, 2500), List(random.nextInt(1, 4)) { random.nextInt(60, 900) },
                random.nextInt(6, 17), random.nextInt(33, 334), random.nextInt(50, 1500), jitter = 0.4,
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
            history.add("0", SceneLight.DARK, NightHoldTiming(open, 1500, 600, 1.2, 1.4))!!.let { stored[it.first] = it.second }
        }
        val again = NightHoldHistory(stored + ("0/LIT" to "garbage") + ("other" to "1,2"))
        assertEquals(430L, again.expected("0", SceneLight.DARK).openMs)
        assertEquals(1.4, again.expected("0", SceneLight.DARK).paceScale, 1e-3)
        // Another light: this camera's opening time, its own defaults for the rest.
        val lit = again.expected("0", SceneLight.LIT)
        assertEquals(430L, lit.openMs)
        assertEquals(NightHoldTiming.firstUse(SceneLight.LIT).meterMs, lit.meterMs)
        // Another camera starts from the defaults.
        assertEquals(NightHoldTiming.firstUse(SceneLight.DARK), again.expected("1", SceneLight.DARK))
        assertNull(history.add("0", SceneLight.DARK, NightHoldTiming(400, 60_000, 600, 1.2, 1.4)))
    }

    @Test
    fun estimate_needsEveryStepToBeRemembered() {
        val e = NightHoldEstimate(NightHoldTiming.firstUse(SceneLight.LIT), NightQuickBurst(1250, 6), 1L)
        assertNull(e.finished(9_000_000_000L))
        e.opened(1_000_000_000L); e.metered(2_000_000_000L); e.burst(3_000_000_000L, 5, 250, -2)
        assertNotNull(e.finished(9_000_000_000L))
    }

    @Test
    fun light_fromTheViewfinder() {
        fun of(m: NightExposure.Metered?) = SceneLight.of(m, m?.let { NightQuickBurst.of(it, limits) } ?: NightQuickBurst.UNKNOWN)
        assertEquals(SceneLight.LIT, of(lit))
        assertEquals(SceneLight.DIM, of(dim))
        assertEquals(SceneLight.DARK, of(dark))
        assertEquals(SceneLight.UNKNOWN, of(null))
    }
}
