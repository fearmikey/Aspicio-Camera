package com.fearmikey.camera.domain.model

import kotlin.math.abs
import kotlin.math.log2

/**
 * What the camera made of one zoom move while recording, for a single RecordingZoom log line:
 * [requested] is fed by CameraXProvider.setZoom, [frame] by every capture result. It tells apart
 * the reasons a zoom can hitch: requests that came too late (longest gap between requests, frames
 * that still carried the previous request), a camera that held the zoom although it had a newer
 * request, and lens switches (gaps between frames, exposure jumps).
 *
 * All times are nanoseconds on the sensor timestamp's clock. Thread-safe.
 */
class ZoomTrace(private val startNanos: Long) {

    /** One capture result: the ratio its request asked for, the ratio the camera reports, the lens used. */
    data class Frame(
        val sensorNanos: Long,
        val requested: Float,
        val applied: Float,
        val lens: String? = null,
        val exposureNanos: Long? = null,
        /** The camera applied a newer request's zoom to this frame (CONTROL_SETTINGS_OVERRIDE_ZOOM). */
        val overridden: Boolean = false,
    )

    private val requests = ArrayList<Pair<Long, Float>>()
    private val frames = ArrayList<Frame>()
    private var endNanos: Long? = null

    @Synchronized
    fun requested(atNanos: Long, ratio: Float) {
        requests += atNanos to ratio
    }

    /** The move is over: the last request was sent. */
    @Synchronized
    fun end(atNanos: Long) {
        endNanos = atNanos
    }

    /** Adds a frame; true once the last request has come out of the camera (or never will). */
    @Synchronized
    fun frame(frame: Frame): Boolean {
        if (frame.sensorNanos >= startNanos) frames += frame
        val end = endNanos ?: return false
        val last = requests.lastOrNull()?.second ?: return true
        return moved(frame.applied, last) < STILL || frame.sensorNanos - end > GIVE_UP_NANOS
    }

    data class Stats(
        val frames: Int,
        /** Frames that show the same zoom as the one before, in the middle of the move. */
        val frozen: Int,
        /** Of [frozen]: the frame's own request was also the previous one's, so no newer one got there in time. */
        val frozenSameRequest: Int,
        /** Doublings between two frames. */
        val largestStep: Double,
        val requests: Int,
        val longestRequestGapMs: Long,
        /** Request sent -> exposure start of a frame showing it; negative = applied while exposing. */
        val latencyMs: List<Long>,
        /** Times (s since the start) and lengths (ms) of gaps between frames. */
        val gaps: List<Pair<Double, Long>>,
    )

    @Synchronized
    fun stats(): Stats {
        val steps = frames.zipWithNext { a, b -> moved(a.applied, b.applied) }
        val first = steps.indexOfFirst { it >= STILL }
        val last = steps.indexOfLast { it >= STILL }
        val moving = if (first < 0) IntRange.EMPTY else first..last
        val frozen = moving.filter { steps[it] < STILL }
        val intervals = frames.zipWithNext { a, b -> b.sensorNanos - a.sensorNanos }
        val usual = intervals.sorted().getOrElse(intervals.size / 2) { 0L }
        return Stats(
            frames = moving.count(),
            frozen = frozen.size,
            frozenSameRequest = frozen.count { frames[it].requested == frames[it + 1].requested },
            largestStep = steps.maxOrNull() ?: 0.0,
            requests = requests.size,
            longestRequestGapMs = requests.zipWithNext { a, b -> b.first - a.first }.maxOrNull().orZero() / 1_000_000,
            latencyMs = moving.filter { steps[it] >= STILL }.mapNotNull { latency(frames[it + 1]) }.sorted(),
            gaps = intervals.withIndex().filter { it.value * 10 > usual * 14 }
                .map { (i, ns) -> (frames[i].sensorNanos - startNanos) / 1e9 to ns / 1_000_000 },
        )
    }

    private fun Long?.orZero() = this ?: 0L

    /** Ms from sending the ratio [frame] shows to its exposure; null when it matches no recent request. */
    private fun latency(frame: Frame): Long? = requests
        .filter { abs(frame.sensorNanos - it.first) < GIVE_UP_NANOS && moved(it.second, frame.applied) < MATCH }
        .minByOrNull { moved(it.second, frame.applied) }
        ?.let { (frame.sensorNanos - it.first) / 1_000_000 }

    /** The log line's text. */
    @Synchronized
    fun summary(): String {
        val s = stats()
        if (s.frames == 0) return "no zoom change in ${frames.size} frames, ${s.requests} requests"
        val latency = s.latencyMs.let {
            if (it.isEmpty()) "unknown" else "${it[it.size / 2]} ms (${it.first()}..${it.last()})"
        }
        val switches = frames.zipWithNext().filter { (a, b) -> a.lens != b.lens }
        val lenses = if (switches.isEmpty()) "no lens switch (lens ${frames.first().lens ?: "not reported"})"
        else switches.take(MAX_LISTED).joinToString(prefix = "lens switches: ") { (a, b) ->
            "%.2f s %s->%s at %.2fx, exposure %s->%s ms".format(
                java.util.Locale.US, (b.sensorNanos - startNanos) / 1e9, a.lens, b.lens, b.applied, ms(a.exposureNanos), ms(b.exposureNanos),
            )
        }
        val gaps = if (s.gaps.isEmpty()) "none" else s.gaps.take(MAX_LISTED).joinToString { (at, ms) ->
            "%d ms at %.2f s".format(java.util.Locale.US, ms, at)
        }
        return "%.2fx -> %.2fx, %d frames: %d frozen (%d%%; %d still had the previous request), largest step %.3f doublings, "
            .format(
                java.util.Locale.US, frames.first().applied, frames.last().applied, s.frames,
                s.frozen, 100 * s.frozen / s.frames, s.frozenSameRequest, s.largestStep,
            ) +
            "${s.requests} requests (longest gap ${s.longestRequestGapMs} ms), latency $latency, " +
            "zoom override on ${frames.count { it.overridden }}/${frames.size} frames, frame gaps: $gaps, $lenses"
    }

    private fun ms(nanos: Long?): String = nanos?.let { "%.1f".format(java.util.Locale.US, it / 1e6) } ?: "?"

    private companion object {
        /** Below this many doublings two frames show the same zoom. */
        const val STILL = 0.0005
        /** How closely a frame's ratio must match a request to count as its result. */
        const val MATCH = 0.01
        const val GIVE_UP_NANOS = 1_500_000_000L
        const val MAX_LISTED = 6

        fun moved(a: Float, b: Float): Double = abs(log2(b.toDouble() / a))
    }
}
