package com.fearmikey.camera.domain.stabilizer

/**
 * Whether this phone can record with Smooth pan, decided before a recording from what it measures
 * and has free, never from its model.
 */
object SmoothPanBudget {
    /**
     * Longest time the GPU may take for one 1080p frame in the check: a third of the 33 ms a frame
     * lasts at 30 fps. The rest is for the viewfinder, the recorder's encoder, a phone that gets
     * warm and slows down, and reading the camera's own picture format, which the check doesn't do.
     */
    const val MAX_FRAME_MS = 11.0

    /** Look-ahead to choose from. All of them meet the jitter target in tools/pan-harness, longer is better. */
    val LOOK_AHEADS = intArrayOf(PanStabilizer.LOOK_AHEAD, 10, 8)

    /** Memory that must stay free next to the stored frames, above the point where Android starts closing apps. */
    private const val RESERVE_BYTES = 300_000_000L

    /** Frames the check draws first without counting them: shaders and textures are set up during those. */
    const val WARM_UP = 3

    /**
     * The time that counts, from the check's frame times: three of four frames after the warm-up
     * take no longer. Not the median: a recording needs nearly every frame in time, and a slow
     * phone can be quick now and then. Null without enough frames.
     */
    fun frameMs(samplesMs: List<Double>): Double? {
        val counted = samplesMs.drop(WARM_UP).sorted()
        return if (counted.size < 3) null else counted[counted.size * 3 / 4]
    }

    /** After this many clips that fell behind, that is remembered like a failed check. */
    const val MAX_FELL_BEHIND = 2

    fun fastEnough(frameMs: Double): Boolean = frameMs <= MAX_FRAME_MS

    /** Stored frames for a look-ahead: the ones waiting, the one being drawn and one spare. */
    fun slots(lookAhead: Int) = lookAhead + 2

    fun bytes(lookAhead: Int, width: Int, height: Int): Long = slots(lookAhead) * 4L * width * height

    /**
     * The longest look-ahead that fits, or null when not even the shortest does. [availableBytes] and
     * [thresholdBytes] are ActivityManager.MemoryInfo's availMem and threshold.
     */
    fun lookAhead(lowRamDevice: Boolean, availableBytes: Long, thresholdBytes: Long, width: Int, height: Int): Int? {
        if (lowRamDevice) return null
        val free = availableBytes - thresholdBytes - RESERVE_BYTES
        return LOOK_AHEADS.firstOrNull { bytes(it, width, height) <= free }
    }

    /** What is known about the phone's speed. */
    sealed interface Speed {
        /** Not measured yet. */
        data object Unknown : Speed
        data class Enough(val frameMs: Double) : Speed
        data class TooSlow(val frameMs: Double) : Speed
        /** The GPU can't do it at all. */
        data object Unusable : Speed
        /**
         * It passed, but a recording fell behind. Until the app restarts, or after
         * [MAX_FELL_BEHIND] such clips until Smooth pan is chosen again.
         */
        data object FellBehind : Speed
    }

    /** Why the speed keeps Smooth pan from running, for the log; null = it can run. */
    fun refusal(speed: Speed): String? = when (speed) {
        Speed.Unknown -> "this phone's speed isn't checked yet"
        is Speed.Enough -> null
        is Speed.TooSlow -> "this phone needs %.1f ms per frame, more than %.1f".format(java.util.Locale.ROOT, speed.frameMs, MAX_FRAME_MS)
        Speed.Unusable -> "the graphics setup failed"
        Speed.FellBehind -> "the last recording couldn't keep up"
    }

    /** The line under the setting when Smooth pan is chosen but Standard records; null = nothing to say. */
    fun explanation(speed: Speed, memoryShort: Boolean): String? = when {
        speed is Speed.TooSlow || speed == Speed.Unusable -> "This phone is too slow for Smooth pan: videos use Standard"
        speed == Speed.FellBehind -> "This phone couldn't keep up: videos use Standard for now. Choose Smooth pan again to retry"
        memoryShort -> "Not enough free memory for Smooth pan: videos use Standard for now"
        speed == Speed.Unknown -> "Checking whether this phone is fast enough; until then videos use Standard"
        else -> null
    }
}
