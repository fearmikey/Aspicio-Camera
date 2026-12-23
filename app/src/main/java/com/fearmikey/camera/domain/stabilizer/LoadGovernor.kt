package com.fearmikey.camera.domain.stabilizer

/**
 * Keeps one recording going when the phone can't keep up with stabilizing it (heat, other load).
 *
 * A frame that comes while the drawing thread is busy replaces the one waiting before it: Android
 * runs camera streams into GL that way, so the camera is never held up. The frames that do arrive
 * keep their own times, so sound and picture stay together; the video only has fewer of them.
 *
 * If that goes on for about three seconds, stabilizing pauses, step by step: the correction eases to
 * the plain center crop ([Phase.EASING]), the waiting frames are used up two for one
 * ([Phase.DRAINING]), and then frames go straight through with the same crop and half the work
 * ([Phase.DIRECT]). Once the phone has had time to spare for a while it stabilizes again. The second
 * return takes much longer, and after [MAX_GIVE_UPS] pauses there is none: no back and forth.
 *
 * A short stall (changing the lens, a hiccup) changes nothing, and neither do frames the camera
 * itself leaves out: pausing wouldn't bring those back.
 *
 * [camera] may be called from the camera's thread, the rest from the drawing thread.
 */
class LoadGovernor(private val mayGiveUp: Boolean = true) {
    enum class Phase { STEADY, EASING, DRAINING, DIRECT }

    private class Entry(val nanos: Long) { var spent = 0L }

    private val recent = ArrayDeque<Entry>()
    private val shot = ArrayDeque<Long>()
    private var firstArrival = 0L
    private var lastArrival = 0L
    private var arrived = 0
    private var shotInClip = 0

    /** Only what happened after this counts for the next decision. */
    private var since = 0L
    private var gaveUpAt = 0L
    private var pausedNanos = 0L
    private var judgedAt = 0L
    private var spentNanos = 0L

    var phase = Phase.STEADY
        private set

    /** How often stabilizing was paused in this clip. */
    var giveUps = 0
        private set

    /** Frames the camera shot during the clip that never arrived here. */
    val missed: Int get() = synchronized(shot) { (shotInClip - arrived).coerceAtLeast(0) }

    /** Time spent without full stabilization. */
    private val paused: Long get() = pausedNanos + if (giveUps == 0 || phase == Phase.STEADY) 0L else lastArrival - gaveUpAt

    /** Share of the clip the drawing thread was at work. */
    val load: Double get() = if (lastArrival > firstArrival) spentNanos.toDouble() / (lastArrival - firstArrival) else 0.0

    /** The phone is too slow for this clip, not just busy for a moment, or it was close to that all the time. */
    val fellBehind: Boolean
        get() = (lastArrival - firstArrival > LOAD_COUNTS_NS && load > MAX_LOAD) || giveUps >= MAX_GIVE_UPS || paused > maxOf(MIN_PAUSED_NS, ((lastArrival - firstArrival) * MAX_PAUSED).toLong())

    /** The camera shot a frame at [nanos] (its result). */
    fun camera(nanos: Long) = synchronized(shot) {
        shot.addLast(nanos)
        while (shot.first() < nanos - HISTORY_NS) shot.removeFirst()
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
        lastArrival = nanos
        if (since == 0L) since = nanos
        while (recent.isNotEmpty() && nanos - recent.first().nanos > HISTORY_NS) recent.removeFirst()
        recent.addLast(Entry(nanos))
        // Going through the history for every frame would itself be a load (it was: several ms on a flagship).
        if (nanos - judgedAt < JUDGE_NS) return
        judgedAt = nanos
        when {
            phase == Phase.STEADY && mayGiveUp && behind(nanos) -> {
                phase = Phase.EASING
                giveUps++
                gaveUpAt = nanos
            }
            phase == Phase.DIRECT && giveUps < MAX_GIVE_UPS && spare(nanos) -> {
                phase = Phase.STEADY
                pausedNanos += nanos - gaveUpAt
                since = nanos
            }
        }
    }

    /** The frame that arrived last kept the drawing thread busy for [nanos]. */
    fun spent(nanos: Long) {
        recent.lastOrNull()?.spent = nanos
        spentNanos += nanos
    }

    /** The correction has eased out. */
    fun eased() {
        if (phase == Phase.EASING) phase = Phase.DRAINING
    }

    /** No frame waits any more (used up, or handed over for a pause). */
    fun drained() {
        if (phase == Phase.EASING || phase == Phase.DRAINING) {
            phase = Phase.DIRECT
            since = lastArrival
        }
    }

    /** Half a second: how busy the thread was and which share of the camera's frames is missing. */
    private class Slice(val busy: Double, val lost: Double)

    /** The last [count] half seconds before [now], or null when they reach back before [since]. */
    private fun slices(now: Long, count: Int): List<Slice>? {
        // Results may come later than frames: the newest stretch isn't judged yet.
        val end = now - RESULT_LAG_NS
        if (end - count * SLICE_NS < since) return null
        val start = end - count * SLICE_NS
        val busy = LongArray(count)
        val came = IntArray(count)
        val taken = IntArray(count)
        // Slice 0 is the newest; a time belongs to the slice it lies in, its end included.
        for (i in recent.indices.reversed()) {
            val e = recent[i]
            if (e.nanos < start - SLICE_NS * 4) break
            for (k in 0 until count) {
                val to = end - k * SLICE_NS
                val both = minOf(to, e.nanos + e.spent) - maxOf(to - SLICE_NS, e.nanos)
                if (both > 0) busy[k] += both
            }
            if (e.nanos in (start + 1)..end) came[((end - e.nanos) / SLICE_NS).toInt()]++
        }
        // In the dark the camera itself shoots fewer frames: only the ones it did shoot count.
        synchronized(shot) {
            for (i in shot.indices.reversed()) {
                val at = shot[i]
                if (at <= start) break
                if (at <= end) taken[((end - at) / SLICE_NS).toInt()]++
            }
        }
        return List(count) { k -> Slice(busy[k].toDouble() / SLICE_NS, if (taken[k] < MIN_SHOT) 0.0 else 1 - came[k].toDouble() / taken[k]) }
    }

    private fun behind(now: Long): Boolean {
        val s = slices(now, BEHIND_SLICES) ?: return false
        // Missing frames alone may be the camera's doing: the thread has to have been busy, too.
        return s.count { it.busy >= MAX_BUSY || (it.lost >= MAX_LOST && it.busy >= BUSY_WHEN_LOSING) } >= BEHIND_SLICES - 1
    }

    /** The straight way takes about half the work: is there room for all of it? */
    private fun spare(now: Long): Boolean {
        val s = slices(now, if (giveUps <= 1) SPARE_SLICES else SPARE_SLICES_AGAIN) ?: return false
        return s.all { it.busy <= SPARE_BUSY }
    }

    companion object {
        /** Pauses per clip; the last one stays. */
        const val MAX_GIVE_UPS = 3
        private const val SLICE_NS = 500_000_000L
        private const val JUDGE_NS = 250_000_000L
        /** A clip this long shows the phone's real load. */
        private const val LOAD_COUNTS_NS = 5_000_000_000L
        /** Above this share a warmer phone or a busier scene wouldn't keep up. A Pixel 10 Pro XL needed 0.4 to 0.65. */
        private const val MAX_LOAD = 0.8
        private const val BEHIND_SLICES = 6
        private const val SPARE_SLICES = 4
        private const val SPARE_SLICES_AGAIN = 20
        private const val RESULT_LAG_NS = 400_000_000L
        private const val HISTORY_NS = 12_000_000_000L
        private const val MIN_SHOT = 4
        /** Share of the time the drawing thread may be busy. */
        private const val MAX_BUSY = 0.9
        /** Share of the camera's frames that may be missing, if the thread was this busy. */
        private const val MAX_LOST = 0.2
        private const val BUSY_WHEN_LOSING = 0.5
        private const val SPARE_BUSY = 0.35
        private const val MIN_PAUSED_NS = 3_000_000_000L
        private const val MAX_PAUSED = 0.3
    }
}
