package com.fearmikey.camera.domain.model

import java.util.Locale
import kotlin.math.exp
import kotlin.math.floor

// How long the phone has to be held still for a Night capture, known at the touch: opening the camera and
// measuring the light count as much as the burst, and all of it together stays within NightHoldLimit. All pure
// Kotlin (NightHoldTest); Camera2Provider.captureStack reports the steps, NightCountdownClock shows the result.

/** How bright the viewfinder's auto-exposure says it is, as far as a Night capture's length depends on it. */
enum class SceneLight {
    LIT, DIM, DARK,

    /** No exposure from the viewfinder yet (or the camera doesn't report it). */
    UNKNOWN;

    companion object {
        fun of(viewfinder: NightExposure.Metered?): SceneLight {
            if (viewfinder == null) return UNKNOWN
            val isoSeconds = NightExposure.meteredAmount(viewfinder) / 1e9
            return when {
                isoSeconds >= NightExposure.VERY_DARK_ISO_SECONDS -> DARK
                isoSeconds >= 50 -> DIM
                else -> LIT
            }
        }
    }
}

/** What a Night capture does before its burst, depending on what the viewfinder has to offer. */
enum class NightStart {
    /** Exposure, focus and colors are the viewfinder's, and it was bright enough for auto-exposure to be sure of itself. */
    AT_ONCE,

    /** The same, but in the dark: a short test frame first says how much light is missing. */
    TEST_FRAME,

    /** The viewfinder lacks something: metering in the new session, then a test frame. */
    METERING;

    companion object {
        /** [ready]: the viewfinder's values can be used. [converged]: auto-exposure says it reached its target. */
        fun of(ready: Boolean, converged: Boolean, light: SceneLight): NightStart = when {
            !ready -> METERING
            converged && (light == SceneLight.LIT || light == SceneLight.DIM) -> AT_ONCE
            else -> TEST_FRAME
        }
    }
}

/**
 * The burst as planned at the touch, from the viewfinder's exposure and the time the lead-in is expected to leave.
 * @param leastMs what it takes even when the lead-in leaves nothing (NightHoldLimit.MIN_FRAMES)
 */
data class NightQuickBurst(val burstMs: Long, val frames: Int, val leastMs: Long) {
    companion object {
        fun of(viewfinder: NightExposure.Metered, limits: NightExposure.Limits, availableNs: Long): NightQuickBurst {
            val plan = NightExposure.plan(viewfinder, limits, availableNs = availableNs)
            val least = NightExposure.plan(viewfinder, limits, availableNs = 0L)
            return NightQuickBurst((plan.burstNs / 1_000_000).coerceAtLeast(1), plan.frames, least.burstNs / 1_000_000)
        }

        /** Without an exposure from the viewfinder: a burst of medium length. */
        val UNKNOWN = NightQuickBurst(1000L, 8, 375L)
    }
}

/**
 * The parts of one Night capture, measured or expected.
 * @param openMs touch until the camera is open and its session runs
 * @param lightMs until the light is measured and the burst is handed to the camera
 * @param planScale the burst that was planned then, relative to the one planned at the touch
 * @param paceScale how long its frames take, relative to their plan
 */
data class NightHoldTiming(
    val openMs: Long,
    val lightMs: Long,
    val planScale: Double,
    val paceScale: Double,
) {
    val leadInMs: Long get() = openMs + lightMs

    val plausible: Boolean
        get() = openMs in 0..10_000 && lightMs in 0..10_000 && planScale in 0.01..10.0 && paceScale in 0.1..20.0

    companion object {
        /**
         * Before anything was measured. Opening: about what a Pixel 10 Pro XL took (two captures in the
         * owner's recording). The rest are estimates from its frame times: a test frame takes its
         * exposure and about 0.15 s to arrive.
         */
        fun firstUse(start: NightStart): NightHoldTiming = when (start) {
            NightStart.AT_ONCE -> NightHoldTiming(400, 10, 1.0, 1.0)
            NightStart.TEST_FRAME -> NightHoldTiming(400, 250, 1.0, 1.0)
            NightStart.METERING -> NightHoldTiming(400, 800, 1.0, 1.0)
        }
    }
}

/**
 * The last [KEPT] captures per camera, start and light. What to expect is their median (of two the
 * faster), so one odd capture (a busy phone, a slow focus) doesn't change the next countdown. Not thread-safe.
 */
class NightHoldHistory(stored: Map<String, String> = emptyMap()) {
    private val captures = HashMap<String, List<NightHoldTiming>>()

    init {
        stored.forEach { (key, value) -> decode(value).takeIf { it.isNotEmpty() }?.let { captures[key] = it } }
    }

    fun expected(camera: String, start: NightStart, light: SceneLight): NightHoldTiming {
        captures[key(camera, start, light)]?.let { return median(it) }
        val first = NightHoldTiming.firstUse(start)
        // Never shot like this: this camera is still as fast to open and to take frames as in the others.
        val others = captures.filterKeys { it.startsWith("$camera/") }.values.map(::median)
        if (others.isEmpty()) return first
        return first.copy(openMs = middle(others.map { it.openMs.toDouble() }).toLong(), paceScale = middle(others.map { it.paceScale }).coerceAtMost(MOST_FOREIGN_PACE))
    }

    /** Adds a finished capture; returns the key and value to store, null when it makes no sense. */
    fun add(camera: String, start: NightStart, light: SceneLight, timing: NightHoldTiming): Pair<String, String>? {
        if (!timing.plausible) return null
        val key = key(camera, start, light)
        val kept = (captures[key].orEmpty() + timing).takeLast(KEPT)
        captures[key] = kept
        return key to kept.joinToString(";") {
            String.format(Locale.ROOT, "%d,%d,%.3f,%.3f", it.openMs, it.lightMs, it.planScale, it.paceScale)
        }
    }

    private fun median(t: List<NightHoldTiming>) = NightHoldTiming(
        middle(t.map { it.openMs.toDouble() }).toLong(),
        middle(t.map { it.lightMs.toDouble() }).toLong(),
        middle(t.map { it.planScale }),
        middle(t.map { it.paceScale }),
    )

    private fun middle(values: List<Double>): Double {
        val s = values.sorted()
        return s[(s.size - 1) / 2]
    }

    private fun key(camera: String, start: NightStart, light: SceneLight) = "$camera/$start/$light"

    private fun decode(value: String): List<NightHoldTiming> = value.split(';').mapNotNull { one ->
        val p = one.split(',')
        if (p.size != 4) return@mapNotNull null
        NightHoldTiming(
            p[0].toLongOrNull() ?: return@mapNotNull null,
            p[1].toLongOrNull() ?: return@mapNotNull null,
            p[2].toDoubleOrNull() ?: return@mapNotNull null,
            p[3].toDoubleOrNull() ?: return@mapNotNull null,
        ).takeIf { it.plausible }
    }.takeLast(KEPT)

    companion object {
        const val KEPT = 5

        /** With short frames a delay counts for many times the frame; with others it would not. */
        private const val MOST_FOREIGN_PACE = 1.5
    }
}

/**
 * The time left of one Night capture, from the touch ([startNs]) to the end of the last frame's exposure,
 * revised as its steps finish. [quick]: the burst planned from the viewfinder's exposure at the touch.
 * [limitMs]: NightHoldLimit.ms. Times are System.nanoTime. The camera's and the burst's threads both report here.
 */
class NightHoldEstimate(
    private val expected: NightHoldTiming,
    private val quick: NightQuickBurst,
    val startNs: Long,
    limitMs: Long,
) {
    /** NightHoldLimit.ms, for the darkest light measured so far. */
    @Volatile
    var limitMs: Long = limitMs
        private set

    private var openNs = 0L
    private var burstNs = 0L
    private var firstNs = 0L
    private var exposed = 0
    private var plannedMs = 0L
    private var frameMs = 0L

    /** The burst as expected, if there were no limit. */
    private val wantedMs = quick.burstMs * expected.planScale * expected.paceScale

    val expectedMs: Long = (expected.leadInMs + burstAfterMs(expected.leadInMs.toDouble())).toLong()

    /** The burst including its start, when it is handed to the camera [elapsedMs] after the touch. */
    private fun burstAfterMs(elapsedMs: Double): Double {
        var most = limitMs - elapsedMs - NightHoldLimit.BURST_START_MS
        val frame = quick.burstMs * expected.paceScale / quick.frames
        // A camera slower than its plan drops the frame that no longer fits (NightBurstGate).
        if (expected.paceScale > 1.1) most = maxOf(floor(most / frame), NightHoldLimit.MIN_FRAMES.toDouble()) * frame
        return NightHoldLimit.BURST_START_MS + minOf(wantedMs, most).coerceAtLeast(quick.leastMs.toDouble())
    }

    @Synchronized
    fun started(): CaptureStage = stage(CapturePhase.METERING, startNs, expected.openMs.toDouble(), burstAfterMs(expected.leadInMs.toDouble()) + expected.lightMs)

    /** The camera's session runs; the light is measured. */
    @Synchronized
    fun opened(nowNs: Long): CaptureStage {
        openNs = nowNs
        val light = expected.lightMs.toDouble()
        return stage(CapturePhase.METERING, nowNs, light, burstAfterMs(ms(startNs, nowNs) + light))
    }

    /** A test frame found the scene darker than the viewfinder said: the limit is that of the darker scene. */
    @Synchronized
    fun darker(limitMs: Long) {
        this.limitMs = maxOf(this.limitMs, limitMs)
    }

    /** Another frame is needed to measure the light: about [frameMs] more. */
    @Synchronized
    fun lightRepeated(nowNs: Long, frameMs: Long): CaptureStage {
        val step = maxOf(frameMs.toDouble(), expected.lightMs - ms(openNs, nowNs))
        return stage(CapturePhase.METERING, nowNs, step, burstAfterMs(ms(startNs, nowNs) + step))
    }

    /** The burst is handed to the camera: [frames] of [frameMs] each. */
    @Synchronized
    fun burst(nowNs: Long, frames: Int, frameMs: Long): CaptureStage {
        burstNs = nowNs
        this.frameMs = frameMs.coerceAtLeast(1L)
        plannedMs = frames * this.frameMs
        return exposing(nowNs, NightHoldLimit.BURST_START_MS + this.frameMs * expected.paceScale, frames - 1)
    }

    /** A frame has been exposed; [left] are still to come (NightBurstGate). */
    @Synchronized
    fun frame(nowNs: Long, left: Int): CaptureStage {
        exposed++
        if (exposed == 1) firstNs = nowNs
        return exposing(nowNs, paceMs(nowNs), left - 1)
    }

    /** What a frame takes: the measured pace counts more with every frame. */
    private fun paceMs(nowNs: Long): Double {
        val planned = frameMs * expected.paceScale
        if (exposed < 2) return planned
        val measured = ms(firstNs, nowNs) / (exposed - 1)
        val trust = (exposed - 1) / (exposed + 1.0)
        return planned * (1 - trust) + measured * trust
    }

    /** What this capture took, once its last frame is exposed ([nowNs]); null when a step is missing. */
    @Synchronized
    fun finished(nowNs: Long): NightHoldTiming? {
        if (openNs == 0L || burstNs == 0L || plannedMs <= 0L || exposed == 0 || quick.burstMs <= 0L) return null
        val pace = if (exposed > 1) ms(firstNs, nowNs) / (exposed - 1) else ms(burstNs, nowNs) - NightHoldLimit.BURST_START_MS
        // A burst that filled the time it had says nothing about the light, only about this lead-in.
        val scale = plannedMs.toDouble() / quick.burstMs
        val full = quick !== NightQuickBurst.UNKNOWN && plannedMs >= 0.8 * (limitMs - ms(startNs, burstNs) - NightHoldLimit.BURST_START_MS)
        return NightHoldTiming(
            ms(startNs, openNs).toLong(), ms(openNs, burstNs).toLong(), if (full) maxOf(scale, 1.0) else scale, pace / frameMs,
        )
    }

    private fun exposing(nowNs: Long, step: Double, framesAfter: Int): CaptureStage =
        stage(CapturePhase.EXPOSING, nowNs, step, framesAfter.coerceAtLeast(0) * paceMs(nowNs))

    /** [step]: what the current step still takes; [rest]: what comes after it. */
    private fun stage(phase: CapturePhase, nowNs: Long, step: Double, rest: Double) =
        CaptureStage(phase, (step + rest).toLong().coerceAtLeast(1L), nowNs, rest.toLong())

    private fun ms(fromNs: Long, toNs: Long): Double = (toNs - fromNs) / 1e6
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
