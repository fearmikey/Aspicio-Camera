package com.fearmikey.camera.domain.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One Euro filter (Casiez, Roussel, Vogel, CHI 2012) over [channels] values that move together
 * (a box's four edges, a code's eight corner coordinates), plus a short velocity prediction.
 *
 * The cutoff frequency rises with speed: while the subject is still the values are smoothed hard
 * (no jitter), while it moves the cutoff is high and the filter adds almost no lag. One speed
 * (the fastest channel) sets the cutoff for all channels, so a box keeps its shape.
 *
 * Observations arrive at the analysis rate (10-30 a second); [sample] is asked at the display
 * rate and extrapolates from the last observation with the filtered velocity, at most
 * [maxPredictNs] ahead, so a moving box keeps moving between results instead of stepping.
 * [leadNs] extrapolates a little further to make up for the display easing in [TrackedBox].
 *
 * Units: values in fractions of the view (0..1), time in nanoseconds.
 */
class TrackFilter(
    val channels: Int,
    private val minCutoffHz: Double = DEFAULT_MIN_CUTOFF_HZ,
    private val beta: Double = DEFAULT_BETA,
    private val derivativeCutoffHz: Double = DEFAULT_DERIVATIVE_CUTOFF_HZ,
    private val leadNs: Long = 0L,
    private val maxPredictNs: Long = DEFAULT_MAX_PREDICT_NS,
    /**
     * An observation this far (view fractions) from where the track was expected is a jump (a
     * re-detection elsewhere, another person): start over there instead of filtering toward it
     * with a velocity that would overshoot.
     */
    private val snapDistance: Float = DEFAULT_SNAP_DISTANCE,
) {
    private val x = FloatArray(channels)
    private val dx = FloatArray(channels)
    private val lastRaw = FloatArray(channels)
    private val expected = FloatArray(channels)
    private var lastNs = 0L
    private var speed = 0.0
    var hasValue = false
        private set

    fun reset() {
        hasValue = false
        x.fill(0f)
        dx.fill(0f)
    }

    /** Adds an observation taken at [timeNs] (monotonic). */
    fun update(values: FloatArray, timeNs: Long) {
        require(values.size >= channels)
        if (!hasValue) {
            start(values, timeNs)
            return
        }
        val dtNs = timeNs - lastNs
        if (dtNs <= 0L) {
            // Same timestamp (or clock hiccup): take the newer values, keep the velocity.
            values.copyInto(x, 0, 0, channels)
            values.copyInto(lastRaw, 0, 0, channels)
            return
        }
        sample(timeNs, expected)
        var jump = 0f
        for (i in 0 until channels) jump = max(jump, abs(values[i] - expected[i]))
        if (jump > snapDistance) {
            start(values, timeNs)
            return
        }
        val dt = dtNs / 1e9
        val aD = alpha(derivativeCutoffHz, dt)
        speed = 0.0
        for (i in 0 until channels) {
            // Velocity from the raw observations (not from the lagging filtered value, which
            // would overstate it and make the prediction overshoot).
            val raw = (values[i] - lastRaw[i]) / dt
            dx[i] = (dx[i] + aD * (raw - dx[i])).toFloat()
            speed = max(speed, abs(dx[i].toDouble()))
        }
        val a = alpha(minCutoffHz + beta * speed, dt)
        for (i in 0 until channels) {
            x[i] = (x[i] + a * (values[i] - x[i])).toFloat()
        }
        values.copyInto(lastRaw, 0, 0, channels)
        lastNs = timeNs
    }

    private fun start(values: FloatArray, timeNs: Long) {
        values.copyInto(x, 0, 0, channels)
        values.copyInto(lastRaw, 0, 0, channels)
        dx.fill(0f)
        speed = 0.0
        lastNs = timeNs
        hasValue = true
    }

    /** The filtered values extrapolated to [timeNs] into [out]; false before the first update. */
    fun sample(timeNs: Long, out: FloatArray): Boolean {
        if (!hasValue) return false
        // No prediction for the slow drift detector noise looks like; full prediction from
        // PREDICT_FULL_SPEED up (a still box must not wobble with the noise's velocity).
        val gain = ((speed - PREDICT_MIN_SPEED) / (PREDICT_FULL_SPEED - PREDICT_MIN_SPEED)).coerceIn(0.0, 1.0)
        val ahead = gain * (timeNs - lastNs + leadNs).coerceIn(0L, maxPredictNs) / 1e9
        for (i in 0 until channels) out[i] = (x[i] + dx[i] * ahead).toFloat()
        return true
    }

    /** Filtered velocity of channel [i] (fractions of the view per second). */
    fun velocity(i: Int): Float = dx[i]

    companion object {
        /** Cutoff while still: about 1 Hz removes detector jitter without visible drag. */
        const val DEFAULT_MIN_CUTOFF_HZ = 1.0
        /** Cutoff gain per (view fraction per second) of speed: 0.5 view/s -> ~11 Hz. */
        const val DEFAULT_BETA = 20.0
        const val DEFAULT_DERIVATIVE_CUTOFF_HZ = 2.0
        const val DEFAULT_SNAP_DISTANCE = 0.15f
        /** View fractions per second below which nothing is extrapolated (detector noise). */
        const val PREDICT_MIN_SPEED = 0.06
        const val PREDICT_FULL_SPEED = 0.2
        /** Never extrapolate more than this past the last observation (a dropout holds still). */
        const val DEFAULT_MAX_PREDICT_NS = 150_000_000L

        private fun alpha(cutoffHz: Double, dt: Double): Double {
            val tau = 1.0 / (2 * PI * cutoffHz)
            return 1.0 / (1.0 + tau / dt)
        }
    }
}

/**
 * Display state of one tracked subject (a face, a hand, a code): position from a [TrackFilter],
 * eased per display frame with a very short time constant (so a correction from a new
 * observation glides over two or three frames instead of jumping), and presence: fades in with a
 * slight scale-in on acquisition, stays put for [holdNs] when observations stop (a missed
 * detection or two), then fades out where it was.
 */
class TrackedBox(
    val channels: Int = 4,
    /** Time constant of the per-frame easing toward the predicted position. */
    private val easeNs: Long = DEFAULT_EASE_NS,
    private val holdNs: Long = DEFAULT_HOLD_NS,
    private val fadeInNs: Long = DEFAULT_FADE_IN_NS,
    private val fadeOutNs: Long = DEFAULT_FADE_OUT_NS,
    minCutoffHz: Double = TrackFilter.DEFAULT_MIN_CUTOFF_HZ,
    beta: Double = TrackFilter.DEFAULT_BETA,
    maxPredictNs: Long = TrackFilter.DEFAULT_MAX_PREDICT_NS,
) {
    private val filter = TrackFilter(
        channels, minCutoffHz = minCutoffHz, beta = beta, leadNs = easeNs, maxPredictNs = maxPredictNs,
    )
    private val target = FloatArray(channels)
    /** Where the box is drawn (valid while [alpha] > 0). */
    val values = FloatArray(channels)
    private var lastFrameNs = 0L
    private var lastSeenNs = 0L
    private var acquiredNs = 0L
    private var scaleStartNs = 0L
    private var lostNs = -1L
    private var fadeFrom = 0f

    /** 0..1 opacity at the last [frame]. */
    var alpha = 0f
        private set

    /** Scale around the box center at the last [frame] (slightly > 1 right after acquisition). */
    var scale = 1f
        private set

    /** True from the first observation until it has faded out. */
    val isAlive: Boolean get() = filter.hasValue

    /** True while observations keep coming (not in the hold or fade). */
    val isSeen: Boolean get() = filter.hasValue && lostNs < 0

    fun observe(observed: FloatArray, timeNs: Long) {
        if (!filter.hasValue) {
            filter.update(observed, timeNs)
            observed.copyInto(values, 0, 0, channels)
            acquiredNs = timeNs
            scaleStartNs = timeNs
            lastFrameNs = timeNs
            fadeFrom = 0f
        } else {
            if (lostNs >= 0 || timeNs - lastSeenNs > holdNs) {
                // Back within the hold/fade: fade back in from where it is, no scale-in.
                fadeFrom = alpha
                acquiredNs = timeNs
            }
            filter.update(observed, timeNs)
        }
        lostNs = -1L
        lastSeenNs = timeNs
    }

    /** No observation for this subject in a result taken at [timeNs]. */
    fun miss(timeNs: Long) {
        if (filter.hasValue && lostNs < 0) lostNs = timeNs
    }

    /**
     * Advances the display to [timeNs]; returns false once the box has faded out (then it can
     * be dropped). [values], [alpha] and [scale] describe what to draw.
     */
    fun frame(timeNs: Long): Boolean {
        if (!filter.hasValue) return false
        // An observation older than holdNs counts as lost even without an explicit miss (the
        // analyzer stopped sending).
        val missingSince = if (lostNs >= 0) lostNs else if (timeNs - lastSeenNs > holdNs) lastSeenNs else -1L
        if (missingSince >= 0) {
            val fadeT = timeNs - missingSince - holdNs
            if (fadeT >= fadeOutNs) {
                filter.reset()
                alpha = 0f
                return false
            }
            alpha = if (fadeT <= 0) currentFadeIn(timeNs) else currentFadeIn(missingSince + holdNs) * (1f - fadeT.toFloat() / fadeOutNs)
            // Hold still where it is: no more prediction while the subject is missing.
            lastFrameNs = timeNs
            scale = 1f
            return true
        }
        filter.sample(timeNs, target)
        val dt = (timeNs - lastFrameNs).coerceAtLeast(0L)
        val k = if (easeNs <= 0L) 1f else (1.0 - exp(-dt.toDouble() / easeNs)).toFloat()
        for (i in 0 until channels) values[i] += (target[i] - values[i]) * k
        lastFrameNs = timeNs
        alpha = currentFadeIn(timeNs)
        val inT = ((timeNs - scaleStartNs).toFloat() / SCALE_IN_NS).coerceIn(0f, 1f)
        // Ease-out cubic from ACQUIRE_SCALE down to 1.
        val e = 1f - (1f - inT) * (1f - inT) * (1f - inT)
        scale = ACQUIRE_SCALE + (1f - ACQUIRE_SCALE) * e
        return true
    }

    private fun currentFadeIn(timeNs: Long): Float {
        if (fadeInNs <= 0L) return 1f
        val t = ((timeNs - acquiredNs).toFloat() / fadeInNs).coerceIn(0f, 1f)
        return fadeFrom + (1f - fadeFrom) * t
    }

    companion object {
        /** About one display frame: corrections glide, a 30 Hz ramp gains ~16 ms (made up by the lead). */
        const val DEFAULT_EASE_NS = 16_000_000L
        const val DEFAULT_HOLD_NS = 300_000_000L
        const val DEFAULT_FADE_IN_NS = 120_000_000L
        const val DEFAULT_FADE_OUT_NS = 220_000_000L
        const val SCALE_IN_NS = 220_000_000L
        const val ACQUIRE_SCALE = 1.12f
    }
}

/**
 * Several tracked subjects (Portrait's faces, the camera's faces, QR codes): each result's
 * boxes are matched to the existing tracks (by [key] when given, else by overlap and distance),
 * new ones start a track, missing ones hold and fade. [rank] is the subject's position in the
 * latest result (0 = main subject: faces arrive largest first).
 */
class TrackedBoxSet(
    private val channels: Int = 4,
    private val factory: () -> TrackedBox = { TrackedBox(channels) },
) {
    class Track(val id: Int, val box: TrackedBox, var key: Any?, var rank: Int)

    private val live = ArrayList<Track>()
    private var nextId = 0

    val tracks: List<Track> get() = live

    /** One result: [boxes] (each [channels] long; for 4 channels left, top, right, bottom). */
    fun update(boxes: List<FloatArray>, timeNs: Long, keys: List<Any?>? = null) {
        val unmatched = live.filter { it.box.isAlive }.toMutableList()
        boxes.forEachIndexed { i, b ->
            val key = keys?.getOrNull(i)
            val match = if (key != null) {
                unmatched.firstOrNull { it.key == key }
            } else {
                unmatched.filter { it.key == null }.maxByOrNull { similarity(it.box.values, b) }
                    ?.takeIf { similarity(it.box.values, b) > MIN_SIMILARITY }
            }
            val track = match?.also { unmatched.remove(it) }
                ?: Track(nextId++, factory(), key, i).also { live.add(it) }
            track.rank = i
            track.box.observe(b, timeNs)
        }
        unmatched.forEach { it.box.miss(timeNs) }
    }

    /** Advances every track to [timeNs]; true while anything is still drawn. */
    fun frame(timeNs: Long): Boolean {
        live.removeAll { !it.box.frame(timeNs) }
        return live.isNotEmpty()
    }

    fun clear() = live.clear()

    /**
     * Overlap of two boxes (IoU of their bounding rectangles), plus a nearness term so a fast
     * subject that no longer overlaps its last box still matches when it is close.
     */
    private fun similarity(a: FloatArray, b: FloatArray): Float {
        val (al, at, ar, ab) = bounds(a)
        val (bl, bt, br, bb) = bounds(b)
        val iw = min(ar, br) - max(al, bl)
        val ih = min(ab, bb) - max(at, bt)
        val inter = if (iw > 0 && ih > 0) iw * ih else 0f
        val union = (ar - al) * (ab - at) + (br - bl) * (bb - bt) - inter
        val iou = if (union > 0f) inter / union else 0f
        val size = max(max(ar - al, ab - at), max(br - bl, bb - bt)).coerceAtLeast(1e-3f)
        val dx = (al + ar - bl - br) / 2
        val dy = (at + ab - bt - bb) / 2
        val near = (1f - sqrt(dx * dx + dy * dy) / (1.5f * size)).coerceAtLeast(0f)
        return max(iou, near * 0.5f)
    }

    private fun bounds(v: FloatArray): FloatArray {
        if (channels == 4) return floatArrayOf(min(v[0], v[2]), min(v[1], v[3]), max(v[0], v[2]), max(v[1], v[3]))
        var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
        for (i in 0 until channels / 2) {
            l = min(l, v[2 * i]); r = max(r, v[2 * i])
            t = min(t, v[2 * i + 1]); b = max(b, v[2 * i + 1])
        }
        return floatArrayOf(l, t, r, b)
    }

    companion object {
        private const val MIN_SIMILARITY = 0.1f
    }
}

/**
 * Picks the face boxes' source between the camera's own face detection (every preview frame)
 * and an analyzer's (a few times a second). The camera's faces win while it is reporting any;
 * when it reports none but the analyzer sees a face, the analyzer's boxes are drawn: some
 * cameras list face detection and never report a face (the emulator), and the analyzer may
 * find a face the camera misses. Times are System.nanoTime.
 */
class FaceSourcePicker(private val sensorStaleNs: Long = 500_000_000L) {
    private var lastSensorFaceNs = Long.MIN_VALUE / 2
    private var analyzerHasFaces = false

    /** A camera result; true when its faces (maybe none) should go to the tracker. */
    fun onSensor(hasFaces: Boolean, timeNs: Long): Boolean {
        if (hasFaces) {
            lastSensorFaceNs = timeNs
            return true
        }
        // The camera lost the face: a miss, unless the analyzer still sees one.
        return !analyzerHasFaces && timeNs - lastSensorFaceNs < sensorStaleNs * 4
    }

    /** An analyzer result; true when its faces should go to the tracker. */
    fun onAnalyzer(hasFaces: Boolean, timeNs: Long): Boolean {
        analyzerHasFaces = hasFaces
        return !sensorActive(timeNs)
    }

    fun sensorActive(timeNs: Long) = timeNs - lastSensorFaceNs < sensorStaleNs

    fun reset() {
        lastSensorFaceNs = Long.MIN_VALUE / 2
        analyzerHasFaces = false
    }
}
