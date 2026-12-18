package com.fearmikey.camera.domain.model

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * The palm timer's hand tracking, MediaPipe Hands' way: the palm detector (the costly network)
 * only runs to find hands; once a hand is found, the following frames run just the hand landmark
 * network on a crop predicted from the previous frame's landmarks. A track ends when the landmark
 * network's presence score drops under [minPresence] (the hand left, or the crop missed it); the
 * palm detector also runs every [redetectEvery] analyzed frames to pick up new hands. Pure
 * Kotlin, unit tested (HandTrackerTest); GestureAnalyzer runs the networks.
 *
 * Coordinates: landmarks in pixels of the upright analysis frame ([frameWidth] x [frameHeight]);
 * crops and candidates normalized to it, like the palm detector's.
 *
 * Equivalence with the detector path: a tracked hand becomes a [PalmCandidate] whose fields are
 * defined like the palm detector's ([candidateFrom]: center = mean of the wrist and the four
 * finger bases, palm length = wrist to middle finger base, upright = cosine of wrist -> middle
 * finger base against straight up), keeps the detector's score from the frame it was found in,
 * and gets its open verdict from [HandPose] as on detection frames, so PalmTriggerPolicy applies
 * the same rules.
 */
class HandTracker(
    private val redetectEvery: Int = REDETECT_EVERY,
    private val minPresence: Float = MIN_PRESENCE,
    private val maxHands: Int = 2,
) {
    class Track(
        var landmarks: HandLandmarks,
        /** The palm detector's score when this hand was (last) found. */
        var score: Float,
        /** Wrist movement per analyzed frame (pixels), for predicting the next crop. */
        var vx: Float = 0f,
        var vy: Float = 0f,
        var trackedFrames: Int = 0,
    )

    private val live = ArrayList<Track>()
    private var framesSinceDetection = Int.MAX_VALUE / 2

    val tracks: List<Track> get() = live

    /** True when this frame should run the palm detector (no hand tracked, or time to look for new ones). */
    fun needsDetection(): Boolean = live.isEmpty() || framesSinceDetection >= redetectEvery

    fun reset() {
        live.clear()
        framesSinceDetection = Int.MAX_VALUE / 2
    }

    /**
     * The landmark network's requests for the tracked hands (8 values each, as
     * NativeVisionBridge.nativeHandLandmarks takes them), predicted one frame ahead.
     */
    fun requests(frameWidth: Int, frameHeight: Int): FloatArray {
        val out = FloatArray(live.size * 8)
        live.forEachIndexed { i, t -> requestFor(t.landmarks, t.vx, t.vy, frameWidth, frameHeight).copyInto(out, i * 8) }
        return out
    }

    /**
     * Landmark results for [requests] (same order; null = the network could not run). Tracks whose
     * hand is gone are dropped. Returns the tracks still alive, in order.
     */
    fun onTracked(results: List<HandLandmarks?>) {
        val kept = ArrayList<Track>()
        live.forEachIndexed { i, t ->
            val lm = results.getOrNull(i)
            if (lm != null && lm.presence >= minPresence) {
                t.vx = lm.x(HandLandmarks.WRIST) - t.landmarks.x(HandLandmarks.WRIST)
                t.vy = lm.y(HandLandmarks.WRIST) - t.landmarks.y(HandLandmarks.WRIST)
                t.landmarks = lm
                t.trackedFrames++
                kept += t
            }
        }
        live.clear()
        live += kept
        framesSinceDetection++
    }

    /**
     * A palm detector frame: [found] are the palms the landmark network checked with their
     * landmarks. They start (or refresh) tracks; a tracked hand the detector missed this frame is
     * kept for [orphans] to be tracked in the same frame.
     */
    fun onDetection(found: List<Pair<PalmCandidate, HandLandmarks?>>) {
        val fresh = found
            .filter { (_, lm) -> lm != null && lm.presence >= minPresence }
            .take(maxHands)
            .map { (c, lm) ->
                val old = live.firstOrNull { sameHand(it.landmarks, lm!!) }
                Track(
                    lm!!, c.score,
                    vx = old?.let { lm.x(HandLandmarks.WRIST) - it.landmarks.x(HandLandmarks.WRIST) } ?: 0f,
                    vy = old?.let { lm.y(HandLandmarks.WRIST) - it.landmarks.y(HandLandmarks.WRIST) } ?: 0f,
                    trackedFrames = old?.trackedFrames ?: 0,
                )
            }
        val missed = live.filter { t -> fresh.none { sameHand(it.landmarks, t.landmarks) } }
        live.clear()
        live += fresh
        orphanList = missed.take(maxHands - fresh.size)
        framesSinceDetection = 0
    }

    private var orphanList: List<Track> = emptyList()

    /** Tracked hands the detector missed on the last detection frame (track them in that frame too). */
    fun orphans(): List<Track> = orphanList

    /** Landmark results for [orphans] (same order): survivors rejoin the tracks. */
    fun onOrphansTracked(results: List<HandLandmarks?>) {
        orphanList.forEachIndexed { i, t ->
            val lm = results.getOrNull(i)
            if (lm != null && lm.presence >= minPresence && live.size < maxHands) {
                t.vx = lm.x(HandLandmarks.WRIST) - t.landmarks.x(HandLandmarks.WRIST)
                t.vy = lm.y(HandLandmarks.WRIST) - t.landmarks.y(HandLandmarks.WRIST)
                t.landmarks = lm
                t.trackedFrames++
                live += t
            }
        }
        orphanList = emptyList()
    }

    /** Policy candidates for the tracked hands; [open] judges the landmarks (HandPose). */
    fun candidates(frameWidth: Int, frameHeight: Int, open: (HandLandmarks) -> Boolean): List<PalmCandidate> =
        live.map { candidateFrom(it.landmarks, it.score, open(it.landmarks), frameWidth, frameHeight) }

    companion object {
        /** About three times a second at 30 analyzed frames a second. */
        const val REDETECT_EVERY = 10
        const val MIN_PRESENCE = 0.5f
        private val PALM_POINTS = intArrayOf(0, 1, 5, 9, 13, 17)
        /** Palm detector box side per palm length (wrist to middle finger base), measured on its boxes. */
        const val PALM_BOX_PER_PALM = 0.92f

        fun palmLength(lm: HandLandmarks): Float =
            hypot(lm.x(HandLandmarks.MIDDLE_MCP) - lm.x(HandLandmarks.WRIST), lm.y(HandLandmarks.MIDDLE_MCP) - lm.y(HandLandmarks.WRIST))

        private fun sameHand(a: HandLandmarks, b: HandLandmarks): Boolean =
            hypot(a.x(HandLandmarks.WRIST) - b.x(HandLandmarks.WRIST), a.y(HandLandmarks.WRIST) - b.y(HandLandmarks.WRIST)) <=
                max(palmLength(a), palmLength(b))

        /**
         * A landmark request like the palm detector's for this hand, moved by ([dx], [dy]) pixels:
         * a square palm box of [PALM_BOX_PER_PALM] palm lengths centered between the wrist and the
         * middle finger base, plus those two points (HandLandmarks.cpp cuts its rotated crop from
         * them exactly as for a detected palm).
         */
        fun requestFor(lm: HandLandmarks, dx: Float, dy: Float, w: Int, h: Int): FloatArray {
            val wx = lm.x(HandLandmarks.WRIST) + dx
            val wy = lm.y(HandLandmarks.WRIST) + dy
            val mx = lm.x(HandLandmarks.MIDDLE_MCP) + dx
            val my = lm.y(HandLandmarks.MIDDLE_MCP) + dy
            val half = PALM_BOX_PER_PALM * palmLength(lm) / 2
            val cx = (wx + mx) / 2
            val cy = (wy + my) / 2
            return floatArrayOf(
                (cx - half) / w, (cy - half) / h, (cx + half) / w, (cy + half) / h,
                wx / w, wy / h, mx / w, my / h,
            )
        }

        /** The 21 landmarks' bounding box with a small margin, normalized: what the HUD draws. */
        fun handBox(lm: HandLandmarks, w: Int, h: Int): NormRect {
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (i in 0 until HandLandmarks.COUNT) {
                l = min(l, lm.x(i)); r = max(r, lm.x(i)); t = min(t, lm.y(i)); b = max(b, lm.y(i))
            }
            val m = 0.08f * max(r - l, b - t)
            return NormRect(
                ((l - m) / w).coerceIn(0f, 1f), ((t - m) / h).coerceIn(0f, 1f),
                ((r + m) / w).coerceIn(0f, 1f), ((b + m) / h).coerceIn(0f, 1f),
            )
        }

        /** A tracked hand as the policy sees a detected palm (see the class comment). */
        fun candidateFrom(lm: HandLandmarks, score: Float, open: Boolean, w: Int, h: Int): PalmCandidate {
            val bases = intArrayOf(HandLandmarks.WRIST, 5, 9, 13, 17)
            val cx = bases.map { lm.x(it) }.average().toFloat() / w
            val cy = bases.map { lm.y(it) }.average().toFloat() / h
            val palm = palmLength(lm)
            val ux = lm.x(HandLandmarks.MIDDLE_MCP) - lm.x(HandLandmarks.WRIST)
            val uy = lm.y(HandLandmarks.MIDDLE_MCP) - lm.y(HandLandmarks.WRIST)
            val upright = if (palm > 0f) -uy / palm else 0f
            var l = Float.MAX_VALUE; var t = Float.MAX_VALUE; var r = -Float.MAX_VALUE; var b = -Float.MAX_VALUE
            for (i in PALM_POINTS) { l = min(l, lm.x(i)); r = max(r, lm.x(i)); t = min(t, lm.y(i)); b = max(b, lm.y(i)) }
            return PalmCandidate(
                score = score,
                palm = NormRect(l / w, t / h, r / w, b / h),
                hand = handBox(lm, w, h),
                centerX = cx,
                centerY = cy,
                palmPx = palm,
                upright = upright,
                open = open,
                wristX = lm.x(HandLandmarks.WRIST) / w,
                wristY = lm.y(HandLandmarks.WRIST) / h,
                middleBaseX = lm.x(HandLandmarks.MIDDLE_MCP) / w,
                middleBaseY = lm.y(HandLandmarks.MIDDLE_MCP) / h,
            )
        }
    }
}
