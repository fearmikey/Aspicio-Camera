package com.fearmikey.camera.domain.model

import kotlin.math.ln

/**
 * How long a Night photo may make you hold the phone still: from the touch to the end of the last
 * frame, with everything before the burst included. The burst gets what the lead-in leaves
 * ([burstLeftNs]); a slow phone takes fewer frames, not longer ([NightBurstGate]).
 *
 * The limit is what Pixel Camera takes for a scene as dark, measured frame by frame in the owner's screen
 * recordings from a Pixel 10 Pro XL (one handheld capture each), from the first reaction of the button
 * until "Hold still" is gone:
 *  - dim room at 5x (1/25 s, ISO 2249, f/2.8): 1.59 s at most
 *  - lit room at 1x (0.064 s, ISO 951, f/1.68): 2.24 s
 *  - dark room at 5x (0.49 s, ISO 3360, f/1.68): 3.47 s
 * The limits stay below that by the tap itself, which counts there but is over when the capture starts here.
 * Scenes darker than the last were not recorded and get no more time than it. In brighter ones Pixel
 * Camera takes an ordinary photo.
 */
object NightHoldLimit {
    /**
     * Light (ISO-seconds at f/[F_NUMBER], as this app meters it) and limit in ms. This app metered 1.23 times what
     * Pixel Camera did for the same two views, which is included.
     */
    private val PIXEL = listOf(40.0 to 1_450L, 75.0 to 2_100L, 2_030.0 to 3_300L)
    private const val F_NUMBER = 1.68

    val SHORTEST_MS = PIXEL.first().second
    val LONGEST_MS = PIXEL.last().second

    /**
     * Fewer frames than this are not merged: the merge picks its reference among the first three. When
     * the lead-in leaves too little time even for these, they get shorter, down to the handheld
     * exposure; what is still missing then is the only way past the limit.
     */
    const val MIN_FRAMES = 3

    /** From handing the burst to the camera until its first frame starts to expose. */
    const val BURST_START_MS = 120L

    /**
     * The limit for what the viewfinder meters at the touch; between the measured scenes it grows with
     * the stops between them. [fNumber] of the lens in use: a telephoto collects less light from the same
     * scene. Without a reading the shortest limit, so it is never too long.
     */
    fun ms(viewfinder: NightExposure.Metered?, fNumber: Float?): Long {
        if (viewfinder == null) return SHORTEST_MS
        val light = light(viewfinder, fNumber)
        if (light <= PIXEL.first().first) return SHORTEST_MS
        val (a, b) = PIXEL.zipWithNext().firstOrNull { (_, b) -> light <= b.first } ?: return LONGEST_MS
        return a.second + ((b.second - a.second) * ln(light / a.first) / ln(b.first / a.first)).toLong()
    }

    /** How dark it is: ISO-seconds as a lens of f/[F_NUMBER] would need them. */
    fun light(viewfinder: NightExposure.Metered, fNumber: Float?): Double {
        val aperture = fNumber?.takeIf { it > 0f }?.let { F_NUMBER / it } ?: 1.0
        return NightExposure.meteredAmount(viewfinder) / 1e9 * aperture * aperture
    }

    /** Frames that may wait for the merge, 19 MB each at 12 MP, allocated as they are needed ([totalRamBytes]: of the phone). */
    fun waitingFrames(totalRamBytes: Long): Int = when {
        totalRamBytes <= 0L || totalRamBytes >= 5_500L shl 20 -> 10
        totalRamBytes >= 3_500L shl 20 -> 6
        else -> 3
    }

    /** Exposure time left for a burst that is handed to the camera [elapsedMs] after the touch. */
    fun burstLeftNs(limitMs: Long, elapsedMs: Long): Long = (limitMs - elapsedMs - BURST_START_MS).coerceAtLeast(0L) * 1_000_000
}

/**
 * Ends a Night burst in time. Told when a frame has been exposed; frames that would end after
 * [deadlineNs] are left out, but never below [NightHoldLimit.MIN_FRAMES]. [frames] were planned at
 * [frameNs] each. Times are System.nanoTime. Not thread-safe.
 */
class NightBurstGate(private val frames: Int, private val frameNs: Long, private val deadlineNs: Long) {
    /** Frames whose exposure is over (or that failed). */
    var exposed = 0
        private set
    private var firstNs = 0L

    val done: Boolean get() = left == 0

    /** Frames that will still be waited for. */
    var left = frames
        private set

    /** A frame has been exposed; returns how many are still to come. */
    fun frameExposed(nowNs: Long): Int {
        if (done) return 0
        exposed++
        if (exposed == 1) firstNs = nowNs
        // A camera whose buffers are full waits for the merge: slower than planned.
        val paceNs = maxOf(frameNs, if (exposed > 1) (nowNs - firstNs) / (exposed - 1) else 0L).coerceAtLeast(1L)
        val fitting = ((deadlineNs + TOLERANCE_NS - nowNs).coerceAtLeast(0L) / paceNs).toInt()
        left = minOf(frames - exposed, maxOf(fitting, NightHoldLimit.MIN_FRAMES - exposed, 0))
        return left
    }

    /** Asked at the deadline, in case no frame ends for a long time: true when the burst is over. */
    fun timeUp(nowNs: Long): Boolean {
        if (nowNs >= deadlineNs && exposed >= NightHoldLimit.MIN_FRAMES) left = 0
        return done
    }

    companion object {
        /** A frame that ends this little late is still taken. The limit keeps as much below Pixel's time. */
        const val TOLERANCE_NS = 40_000_000L
    }
}
