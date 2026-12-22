package com.fearmikey.camera.domain.stabilizer

/**
 * Keeps one recording going when the phone can't keep up with stabilizing it (heat, other load).
 *
 * A frame that comes while the drawing thread is busy replaces the one waiting before it: Android
 * runs camera streams into GL that way, so the camera is never held up. The frames that do arrive
 * keep their own times, so sound and picture stay together; the video only has fewer of them.
 *
 * If that goes on, stabilizing is given up for the rest of the clip, step by step: the correction
 * eases to the plain center crop ([Phase.EASING]), the waiting frames are used up two for one
 * ([Phase.DRAINING]), and from then on frames go straight through with the same crop and half the
 * work ([Phase.DIRECT]). The picture never jumps.
 *
 * [camera] may be called from the camera's thread, the rest from the drawing thread.
 */
class LoadGovernor(private val mayGiveUp: Boolean = true) {
    enum class Phase { STEADY, EASING, DRAINING, DIRECT }

    private class Entry(val nanos: Long) { var spent = 0L }

    private val recent = ArrayDeque<Entry>()
    private val shot = ArrayDeque<Long>()
    private var firstArrival = 0L
    private var arrived = 0
    private var shotInClip = 0

    var phase = Phase.STEADY
        private set

    /** Frames the camera shot during the clip that never arrived here. */
    val missed: Int get() = synchronized(shot) { (shotInClip - arrived).coerceAtLeast(0) }

    /** The camera shot a frame at [nanos] (its result). */
    fun camera(nanos: Long) = synchronized(shot) {
        shot.addLast(nanos)
        while (shot.first() < nanos - SHOT_NS) shot.removeFirst()
        if (firstArrival != 0L && nanos >= firstArrival) shotInClip++
    }

    /** The frame shot at [nanos] arrived for drawing. */
    fun arrive(nanos: Long) {
        synchronized(shot) {
            if (firstArrival == 0L) {
                firstArrival = nanos
                shotInClip = shot.count { it >= nanos }
            }
            arrived++
        }
        // At least a few frames are kept: a very slow phone draws fewer than one per second.
        while (recent.size >= MIN_FRAMES && nanos - recent.first().nanos > WINDOW_NS) recent.removeFirst()
        recent.addLast(Entry(nanos))
        if (phase == Phase.STEADY && mayGiveUp && behind()) phase = Phase.EASING
    }

    /** The frame that arrived last kept the drawing thread busy for [nanos]. */
    fun spent(nanos: Long) {
        recent.lastOrNull()?.spent = nanos
    }

    private fun behind(): Boolean {
        val from = recent.first().nanos
        val span = recent.last().nanos - from
        if (span < MIN_SPAN_NS || recent.size < MIN_FRAMES) return false
        if (recent.sumOf { it.spent } >= MAX_BUSY * span) return true
        // Results may come later than frames, so the newest stretch isn't compared yet. In the dark
        // the camera itself shoots fewer frames: only the ones it did shoot count.
        val to = recent.last().nanos - RESULT_LAG_NS
        val came = recent.count { it.nanos <= to }
        val shotThen = synchronized(shot) { shot.count { it in from..to } }
        return shotThen >= MIN_SHOT && came <= shotThen * (1 - MAX_MISSED)
    }

    /** The correction has eased out. */
    fun eased() {
        if (phase == Phase.EASING) phase = Phase.DRAINING
    }

    /** No frame waits any more (used up, or handed over for a pause). */
    fun drained() {
        if (phase == Phase.EASING || phase == Phase.DRAINING) phase = Phase.DIRECT
    }

    companion object {
        private const val WINDOW_NS = 2_000_000_000L
        private const val MIN_SPAN_NS = 1_500_000_000L
        private const val MIN_FRAMES = 4
        private const val MIN_SHOT = 10
        private const val RESULT_LAG_NS = 400_000_000L
        private const val SHOT_NS = 10_000_000_000L
        /** Share of the camera's frames that may be missing over two seconds. */
        private const val MAX_MISSED = 0.2
        /** Share of the time the drawing thread may be busy. */
        private const val MAX_BUSY = 0.9
    }
}
