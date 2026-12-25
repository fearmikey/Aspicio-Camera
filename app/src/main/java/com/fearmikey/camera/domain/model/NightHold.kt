package com.fearmikey.camera.domain.model

import java.util.Locale
import kotlin.math.exp

// How long the phone has to be held still for a Night capture, known at the touch: the camera has to
// be opened and has to meter first, and that takes about as long as the burst. All pure Kotlin
// (NightHoldTest); Camera2Provider.captureStack reports the steps, NightCountdownClock shows the result.

/** How bright the viewfinder's auto-exposure says it is, as far as a Night capture's length depends on it. */
enum class SceneLight {
    LIT, DIM, DARK,

    /** So dark that the plan at the touch already is the long burst (NightExposure.DARK_BURST_BUDGET_NS). */
    BLACK,

    /** No exposure from the viewfinder yet (or the camera doesn't report it). */
    UNKNOWN;

    companion object {
        fun of(viewfinder: NightExposure.Metered?, quick: NightQuickBurst): SceneLight {
            if (viewfinder == null) return UNKNOWN
            val isoSeconds = NightExposure.meteredAmount(viewfinder) / 1e9
            return when {
                quick.shortOfLight -> BLACK
                isoSeconds >= NightExposure.VERY_DARK_ISO_SECONDS -> DARK
                isoSeconds >= 50 -> DIM
                else -> LIT
            }
        }
    }
}

/**
 * The burst as planned at the touch, from the viewfinder's exposure. Its first frame is usually the
 * test frame, so it isn't counted in [burstMs].
 * @param longestMs the burst if the test frames ask for as much light as they can: a dark viewfinder
 * doesn't say how dark, so the plan may still grow, but never past this
 */
data class NightQuickBurst(
    val burstMs: Long,
    val frames: Int,
    val longestMs: Long = burstMs,
    val shortOfLight: Boolean = false,
) {
    companion object {
        fun of(viewfinder: NightExposure.Metered, limits: NightExposure.Limits): NightQuickBurst {
            fun burstMs(plan: NightExposure.Plan) = plan.burstNs / plan.frames * (plan.frames - 1) / 1_000_000
            val plan = NightExposure.plan(viewfinder, limits)
            val longest = NightExposure.plan(viewfinder, limits, NightExposure.MAX_BRIGHTEN * NightExposure.MAX_BRIGHTEN)
            return NightQuickBurst(burstMs(plan), plan.frames, maxOf(burstMs(plan), burstMs(longest)), plan.shortOfLight)
        }

        /** Without an exposure from the viewfinder: a burst of medium length. */
        val UNKNOWN = NightQuickBurst(1750L, 8, 5000L)
    }
}

/**
 * The parts of one Night capture, measured or expected.
 * @param openMs touch until the camera is open and its session runs
 * @param meterMs until auto-exposure and focus have settled
 * @param testMs until the last test frame is judged and the burst starts
 * @param planScale the burst that was planned then, relative to the one planned at the touch
 * @param paceScale how long all of that burst takes, relative to its plan (alignment, slow phones); one
 * that ends early (NightExposure.isEnough) counts as if it had gone on
 */
data class NightHoldTiming(
    val openMs: Long,
    val meterMs: Long,
    val testMs: Long,
    val planScale: Double,
    val paceScale: Double,
) {
    val plausible: Boolean
        get() = openMs in 0..10_000 && meterMs in 0..10_000 && testMs in 0..10_000 &&
            planScale in 0.1..10.0 && paceScale in 0.1..20.0

    companion object {
        /** Before anything was measured: about what a Pixel 10 Pro XL took (two captures in the owner's recording). */
        fun firstUse(light: SceneLight): NightHoldTiming = when (light) {
            SceneLight.LIT -> NightHoldTiming(400, 1200, 250, 1.0, 1.9)
            SceneLight.DIM, SceneLight.UNKNOWN -> NightHoldTiming(400, 1300, 350, 1.0, 1.6)
            // The plan often grows once a test frame has shown how dark it is, up to twice as long.
            SceneLight.DARK -> NightHoldTiming(400, 1400, 500, 1.25, 1.3)
            // Two test frames of 1/3 s; the long burst was not measured on a phone yet.
            SceneLight.BLACK -> NightHoldTiming(400, 1400, 800, 1.0, 1.3)
        }
    }
}

/**
 * The last [KEPT] captures per camera and light. What to expect is their median, so one odd capture
 * (a busy phone, a slow focus) doesn't change the next countdown. Not thread-safe.
 */
class NightHoldHistory(stored: Map<String, String> = emptyMap()) {
    private val captures = HashMap<String, List<NightHoldTiming>>()

    init {
        stored.forEach { (key, value) -> decode(value).takeIf { it.isNotEmpty() }?.let { captures[key] = it } }
    }

    fun expected(camera: String, light: SceneLight): NightHoldTiming {
        captures[key(camera, light)]?.let { return median(it) }
        val first = NightHoldTiming.firstUse(light)
        // Never shot in this light: this camera is still as fast to open and to merge as in the others.
        val others = SceneLight.entries.mapNotNull { l -> captures[key(camera, l)]?.let { l to median(it) } }
        if (others.isEmpty()) return first
        val speed = middle(others.map { (l, t) -> t.paceScale / NightHoldTiming.firstUse(l).paceScale })
        return first.copy(
            openMs = middle(others.map { it.second.openMs.toDouble() }).toLong(),
            paceScale = first.paceScale * speed,
        )
    }

    /** Adds a finished capture; returns the key and value to store, null when it makes no sense. */
    fun add(camera: String, light: SceneLight, timing: NightHoldTiming): Pair<String, String>? {
        if (!timing.plausible) return null
        val key = key(camera, light)
        val kept = (captures[key].orEmpty() + timing).takeLast(KEPT)
        captures[key] = kept
        return key to kept.joinToString(";") {
            String.format(Locale.ROOT, "%d,%d,%d,%.3f,%.3f", it.openMs, it.meterMs, it.testMs, it.planScale, it.paceScale)
        }
    }

    private fun median(t: List<NightHoldTiming>) = NightHoldTiming(
        middle(t.map { it.openMs.toDouble() }).toLong(),
        middle(t.map { it.meterMs.toDouble() }).toLong(),
        middle(t.map { it.testMs.toDouble() }).toLong(),
        middle(t.map { it.planScale }),
        middle(t.map { it.paceScale }),
    )

    private fun middle(values: List<Double>): Double {
        val s = values.sorted()
        return (s[(s.size - 1) / 2] + s[s.size / 2]) / 2
    }

    private fun key(camera: String, light: SceneLight) = "$camera/$light"

    private fun decode(value: String): List<NightHoldTiming> = value.split(';').mapNotNull { one ->
        val p = one.split(',')
        if (p.size != 5) return@mapNotNull null
        NightHoldTiming(
            p[0].toLongOrNull() ?: return@mapNotNull null,
            p[1].toLongOrNull() ?: return@mapNotNull null,
            p[2].toLongOrNull() ?: return@mapNotNull null,
            p[3].toDoubleOrNull() ?: return@mapNotNull null,
            p[4].toDoubleOrNull() ?: return@mapNotNull null,
        ).takeIf { it.plausible }
    }.takeLast(KEPT)

    companion object {
        const val KEPT = 5
    }
}

/**
 * The time left of one Night capture, from the touch ([startNs]) to the last frame, revised as its
 * steps finish. [quick]: the burst planned from the viewfinder's exposure at the touch.
 * Times are System.nanoTime. Not thread-safe.
 */
class NightHoldEstimate(
    private val expected: NightHoldTiming,
    private val quick: NightQuickBurst,
    val startNs: Long,
) {
    val expectedMs: Long get() = (expected.openMs + expected.meterMs + expected.testMs + expectedBurstMs).toLong()

    private var openNs = 0L
    private var meterNs = 0L
    private var testNs = 0L
    private var burstNs = 0L
    private var plannedMs = 0L
    private var referenceNs = 0L
    private var lastFrameNs = 0L
    private var expectedPaceMs = 0.0

    /** Frames of the burst that are expected to be taken; the others are left out ([framesToEnd]). */
    private var burstFrames = 0
    private var framesLeftOut = 0
    private var measuredPaceMs = 0.0

    private val expectedBurstMs: Double = run {
        val quickFrames = (quick.frames - 1).coerceAtLeast(1)
        val planned = (quick.burstMs * expected.planScale).coerceAtMost(maxOf(quick.longestMs, quick.burstMs).toDouble())
        val frames = Math.round(planned * quickFrames / quick.burstMs.coerceAtLeast(1)).toInt().coerceAtLeast(1)
        val pace = planned * expected.paceScale / (frames + REFERENCE_EXTRA)
        (framesToEnd(frames, 1, 0.0, pace, REFERENCE_EXTRA) + REFERENCE_EXTRA) * pace
    }

    /**
     * How many of the [left] frames will be taken: a slow phone ends a long burst early
     * ([NightExposure.isEnough]). [received]: frames in the stack; [extra]: frames' worth of work that
     * comes on top of the ones to come.
     */
    private fun framesToEnd(left: Int, received: Int, elapsedMs: Double, paceMs: Double, extra: Int = 0): Int =
        (1..left).firstOrNull { NightExposure.isEnough(received + it, (elapsedMs + (it + extra) * paceMs).toLong()) } ?: left

    fun started(): CaptureStage =
        metering(startNs, expected.openMs.toDouble(), expected.meterMs + expected.testMs + expectedBurstMs)

    /** The camera's session runs; auto-exposure starts. */
    fun opened(nowNs: Long): CaptureStage {
        openNs = nowNs
        return metering(nowNs, expected.meterMs.toDouble(), expected.testMs + expectedBurstMs)
    }

    /** Exposure and focus have settled; the test frame comes. */
    fun metered(nowNs: Long): CaptureStage {
        meterNs = nowNs
        testNs = nowNs
        return metering(nowNs, expected.testMs.toDouble(), expectedBurstMs)
    }

    /** The test frame was too dark: another one, which takes about as long as this one did. */
    fun testRepeated(nowNs: Long): CaptureStage {
        val thisOne = ms(testNs, nowNs)
        testNs = nowNs
        return metering(nowNs, maxOf(thisOne, expected.testMs - ms(meterNs, nowNs)), expectedBurstMs)
    }

    /**
     * The burst starts: [frames] still to come, planned at [frameMs] each; [sinceReference] as in [frame].
     */
    fun burst(nowNs: Long, frames: Int, frameMs: Long, sinceReference: Int): CaptureStage {
        burstNs = nowNs
        lastFrameNs = nowNs
        plannedMs = frames * frameMs
        // Merging the first frames comes on top of waiting for them: about two frames more.
        expectedPaceMs = plannedMs * expected.paceScale / (frames + REFERENCE_EXTRA)
        burstFrames = framesToEnd(frames, sinceReference + NightExposure.UNALIGNED_FRAMES, 0.0, expectedPaceMs, REFERENCE_EXTRA)
        framesLeftOut = frames - burstFrames
        return exposing(nowNs, (burstFrames + REFERENCE_EXTRA) * expectedPaceMs, burstFrames + sinceReference)
    }

    /**
     * A frame was merged (or lost); [left] are still to come. [sinceReference]: frames merged since the
     * reference was picked, negative before. The first frames only wait for that, so they come in much
     * faster than the rest and say nothing about the pace; then they are all merged at once, which is the
     * first sign of it, and the frames after it are trusted more and more.
     */
    fun frame(nowNs: Long, left: Int, sinceReference: Int): CaptureStage {
        val sinceLastMs = ms(lastFrameNs, nowNs)
        lastFrameNs = nowNs
        if (sinceReference < 0) {
            val total = (burstFrames + REFERENCE_EXTRA) * expectedPaceMs
            return exposing(nowNs, total - ms(burstNs, nowNs), left - framesLeftOut + sinceReference)
        }
        val received = sinceReference + NightExposure.UNALIGNED_FRAMES
        if (sinceReference == 0) {
            referenceNs = nowNs
            expectedPaceMs = (expectedPaceMs + sinceLastMs / NightExposure.UNALIGNED_FRAMES) / 2
            measuredPaceMs = expectedPaceMs
        } else {
            val measured = ms(referenceNs, nowNs) / sinceReference
            val trust = sinceReference / (sinceReference + 2.0)
            measuredPaceMs = expectedPaceMs * (1 - trust) + measured * trust
        }
        val toCome = framesToEnd(left, received, ms(burstNs, nowNs), measuredPaceMs)
        return exposing(nowNs, toCome * measuredPaceMs, toCome - 1)
    }

    /**
     * What this capture took, once its last frame is in ([nowNs]); null when a step is missing. [notTaken]:
     * frames left out because the burst had taken long enough.
     */
    fun finished(nowNs: Long, notTaken: Int = 0): NightHoldTiming? {
        if (openNs == 0L || meterNs == 0L || burstNs == 0L || plannedMs <= 0L || quick.burstMs <= 0L) return null
        return NightHoldTiming(
            ms(startNs, openNs).toLong(), ms(openNs, meterNs).toLong(), ms(meterNs, burstNs).toLong(),
            plannedMs.toDouble() / quick.burstMs, (ms(burstNs, nowNs) + notTaken * measuredPaceMs) / plannedMs,
        )
    }

    private fun metering(nowNs: Long, step: Double, rest: Double) =
        CaptureStage(CapturePhase.METERING, (step + rest).toLong().coerceAtLeast(1L), nowNs, rest.toLong())

    /** [framesAfter]: those that come after the current step (the next frame, or all up to the reference). */
    private fun exposing(nowNs: Long, remaining: Double, framesAfter: Int): CaptureStage {
        val pace = if (referenceNs == 0L) expectedPaceMs else remaining / (framesAfter + 1)
        val rest = framesAfter.coerceAtLeast(0) * pace
        return CaptureStage(CapturePhase.EXPOSING, maxOf(remaining, rest, 1.0).toLong(), nowNs, rest.toLong())
    }

    private fun ms(fromNs: Long, toNs: Long): Double = (toNs - fromNs) / 1e6

    companion object {
        /** Merging the first frames once the reference is picked, in frames, beyond waiting for them. */
        private const val REFERENCE_EXTRA = 2
    }
}

/**
 * The countdown shown during a Night capture: from the touch to the last frame, at a rate that looks
 * like real seconds. Estimates change underneath ([CaptureStage]); the clock never jumps to them, stands
 * still or goes up. It runs up to 15% faster or slower to end together with the estimate, and eases into
 * a new speed. If the capture still runs long, the last second stretches; if it ends early, what is left
 * runs out while the dial fades.
 */
class NightCountdownClock(val totalMs: Float, startNs: Long) {
    var remainingMs = totalMs
        private set

    /** Shown time per real time. */
    var rate = 1f
        private set

    private var lastNs = startNs
    private var lastStretchNs = 0L
    private var finishRate = 0f

    val finished: Boolean get() = finishRate > 0f && remainingMs <= 0f

    /** Moves on to a display frame at [nowNs]. [leftMs]: the current estimate; null once the frames are in. */
    fun advance(nowNs: Long, leftMs: Float?) {
        val step = (nowNs - lastNs) / 1e6f
        if (step <= 0f) return
        lastNs = nowNs
        if (leftMs == null) {
            if (finishRate == 0f) finishRate = maxOf(1f, remainingMs / FINISH_MS)
            remainingMs = (remainingMs - step * finishRate).coerceAtLeast(0f)
            return
        }
        // In the last stretch it may run as slowly as it takes to end with the estimate.
        if (lastStretchNs == 0L && remainingMs < LAST_STRETCH_MS) lastStretchNs = nowNs
        val overtimeMs = if (lastStretchNs == 0L) 0f else (nowNs - lastStretchNs) / 1e6f - LAST_STRETCH_MS
        val slowest = MIN_RATE * ((remainingMs - LAST_STRETCH_MS / 2) / (LAST_STRETCH_MS / 2)).coerceIn(0f, 1f)
        // The rate since the last display frame, which can be a while ago on a busy phone.
        val wanted = (remainingMs / (leftMs.coerceAtLeast(0f) + step)).coerceIn(slowest, MAX_RATE)
        val change = MAX_RATE_CHANGE * step / 1000f
        rate += (wanted - rate).coerceIn(-change, change)
        if (remainingMs < LAST_STRETCH_MS) rate = minOf(rate, maxOf(wanted, slowest))
        val shown = maxOf(remainingMs - rate * step, remainingMs * exp(-step / maxOf(LAST_MS, overtimeMs / 2)))
        rate = (remainingMs - shown) / step
        remainingMs = shown
    }

    companion object {
        /** Bounds on [rate] until the last [LAST_STRETCH_MS]: a second looks like a second. */
        const val MIN_RATE = 0.85f
        const val MAX_RATE = 1.15f

        /** The speed itself changes by at most this per second. */
        const val MAX_RATE_CHANGE = 0.3f
        const val LAST_STRETCH_MS = 1000f

        /** What is left when the frames are in runs out in this time (the dial's fade). */
        const val FINISH_MS = 250f

        /**
         * The very end fades out at this pace (slower once the last stretch has taken more than a second),
         * so it is not at 0 before the frames are in.
         */
        private const val LAST_MS = 200f
    }
}
