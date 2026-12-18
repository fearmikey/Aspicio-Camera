package com.fearmikey.camera.domain.model

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A rectangle normalized to a frame (0..1), with no Android types so JVM tests can use it. */
data class NormRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
}

/**
 * One palm the palm detection network found in an upright analysis frame (NativeVisionBridge
 * .nativeDetectPalms), normalized to that frame.
 */
data class PalmCandidate(
    /** The network's confidence, 0..1. */
    val score: Float,
    /** Palm only (no fingers). */
    val palm: NormRect,
    /** The whole hand, fingers included (what the HUD draws). */
    val hand: NormRect,
    /** Middle of the wrist and the four finger bases. */
    val centerX: Float,
    val centerY: Float,
    /** Palm length (wrist to middle finger base) in frame pixels. */
    val palmPx: Float,
    /** Cosine between wrist -> fingers and straight up: 1 = fingers up. */
    val upright: Float,
    /**
     * An open hand: from the hand landmarks ([HandPose]) when that network is loaded, else the
     * palm detector's own color/edge check (extended fingers, seen from the front).
     */
    val open: Boolean,
    /** Wrist and middle finger base keypoints (normalized): where the hand landmark crop is cut. */
    val wristX: Float = 0f,
    val wristY: Float = 0f,
    val middleBaseX: Float = 0f,
    val middleBaseY: Float = 0f,
)

/** Reads NativeVisionBridge.nativeDetectPalms' packed result. */
object PalmCandidates {
    /** Values per palm, after the leading {networkMs, count}. */
    const val FIELDS = 1 + 4 + 4 + 14 + 8

    /**
     * Per palm: score, palm box l t r b, hand box l t r b, 7 keypoints x y (wrist, the four
     * finger bases, two on the thumb), palmPx, fingers, palmSkin, edges, fingerRuns, width,
     * upright, open (0/1). Malformed or null input gives no palms.
     */
    fun parse(packed: FloatArray?): List<PalmCandidate> {
        if (packed == null || packed.size < 2) return emptyList()
        val count = packed[1].toInt()
        if (count <= 0 || packed.size < 2 + count * FIELDS) return emptyList()
        return List(count) { i ->
            val o = 2 + i * FIELDS
            fun at(k: Int) = packed[o + k]
            // The wrist (keypoint 0) and the four finger bases (1-4): x at 9 + 2k, y at 10 + 2k.
            val cx = (0..4).sumOf { at(9 + 2 * it).toDouble() }.toFloat() / 5f
            val cy = (0..4).sumOf { at(10 + 2 * it).toDouble() }.toFloat() / 5f
            PalmCandidate(
                score = at(0),
                palm = NormRect(at(1), at(2), at(3), at(4)),
                hand = NormRect(at(5), at(6), at(7), at(8)),
                centerX = cx,
                centerY = cy,
                palmPx = at(23),
                upright = at(29),
                open = at(30) > 0.5f,
                wristX = at(9),
                wristY = at(10),
                middleBaseX = at(13),
                middleBaseY = at(14),
            )
        }
    }
}

/**
 * When the palm timer fires. Per analyzed frame the best qualifying palm ([qualifies]) extends a
 * "hold": the timer fires once a hand has been held up, open and in about the same place, for
 * [Config.holdMs] over at least [Config.minHits] analyzed frames, where up to [Config.gapMs]
 * without a hit (a missed frame or two: blur, a finger dipping) does not end the hold. Unlike
 * counting strictly consecutive hits, a single missed frame no longer starts it over, and the
 * hold time does not depend on how often frames get analyzed. After firing it waits
 * [Config.cooldownMs].
 *
 * A palm qualifies when it is open (by its hand landmarks, [HandPose]), the network is sure
 * enough, it is big enough to judge and the fingers point roughly up (a held-up hand, not one resting on a table). When a
 * face is visible the hand must be within reach of one and of a plausible size for it (someone
 * else's hand far behind, or a huge hand right at the lens, does not count); a hand fitting no
 * face (or with no face found at all: turned away, too far for the face detector, in the dark)
 * still counts when it is clear: a higher score and at least [Config.noFaceMinPalmShare] of the
 * frame's short side long.
 *
 * Thresholds are mirrored in tools/palm-harness/palm.py (MIRRORED_*): keep them in step.
 */
class PalmTriggerPolicy(private val config: Config = Config()) {

    data class Config(
        val minScore: Float = 0.6f,
        val minPalmPx: Float = 10f,
        /** Fingers within 60 degrees of straight up. */
        val minUpright: Float = 0.5f,
        val noFaceMinScore: Float = 0.75f,
        val noFaceMinPalmShare: Float = 0.05f,
        /** Sideways reach from the face center, in face widths. */
        val faceReachX: Float = 4f,
        /** How far above the face top / below the face bottom, in face heights. */
        val faceAbove: Float = 3f,
        val faceBelow: Float = 2f,
        /** Palm length relative to the face height. */
        val palmToFaceMin: Float = 0.25f,
        val palmToFaceMax: Float = 3f,
        val holdMs: Long = 500L,
        val minHits: Int = 3,
        val gapMs: Long = 400L,
        /** How far the hand may move between hits, in hand sizes, and still be the same hold. */
        val maxJump: Float = 1f,
        val cooldownMs: Long = 8000L,
        /** Palms per frame the hand landmark network checks ([toVerify]). */
        val maxVerified: Int = 2,
    )

    data class Decision(
        /** The palm the hold follows this frame (for the HUD), or null. */
        val hand: PalmCandidate?,
        val triggered: Boolean,
    )

    private var holdStartMs = -1L
    private var lastHitMs = -1L
    private var hits = 0
    private var lastX = 0f
    private var lastY = 0f
    private var cooldownUntilMs = Long.MIN_VALUE

    fun qualifies(c: PalmCandidate, faces: List<NormRect>, frameWidth: Int, frameHeight: Int): Boolean =
        c.open && qualifiesIfOpen(c, faces, frameWidth, frameHeight)

    /**
     * Every rule of [qualifies] except the open-hand verdict: the palms worth asking the hand
     * landmark network about ([toVerify]).
     */
    fun qualifiesIfOpen(c: PalmCandidate, faces: List<NormRect>, frameWidth: Int, frameHeight: Int): Boolean {
        if (c.score < config.minScore) return false
        if (c.palmPx < config.minPalmPx || c.upright < config.minUpright) return false
        val nearFace = faces.any { f ->
            val palmToFace = c.palmPx / (f.height * frameHeight)
            abs(c.centerX - f.centerX) <= config.faceReachX * f.width &&
                c.centerY >= f.top - config.faceAbove * f.height &&
                c.centerY <= f.bottom + config.faceBelow * f.height &&
                palmToFace in config.palmToFaceMin..config.palmToFaceMax
        }
        if (nearFace) return true
        return c.score >= config.noFaceMinScore &&
            c.palmPx >= config.noFaceMinPalmShare * min(frameWidth, frameHeight)
    }

    /**
     * Indices into [candidates] of the palms the hand landmark network should check this frame:
     * those that would qualify if open, best score first, at most [Config.maxVerified] (the
     * network's cost per frame stays bounded with several people in view).
     */
    fun toVerify(candidates: List<PalmCandidate>, faces: List<NormRect>, frameWidth: Int, frameHeight: Int): List<Int> =
        candidates.indices
            .filter { qualifiesIfOpen(candidates[it], faces, frameWidth, frameHeight) }
            .sortedByDescending { candidates[it].score }
            .take(config.maxVerified)

    /** One analyzed frame at [nowMs] with its palms and faces (both normalized, upright). */
    fun update(
        nowMs: Long,
        candidates: List<PalmCandidate>,
        faces: List<NormRect>,
        frameWidth: Int,
        frameHeight: Int,
    ): Decision {
        val best = candidates.filter { qualifies(it, faces, frameWidth, frameHeight) }.maxByOrNull { it.score }
        if (best == null) {
            if (holdStartMs >= 0 && nowMs - lastHitMs > config.gapMs) resetHold()
            return Decision(null, false)
        }
        if (nowMs < cooldownUntilMs) {
            // A hand still up after firing (or raised during the countdown) needs a fresh hold
            // once the cooldown is over.
            resetHold()
            return Decision(best, false)
        }
        val size = max(best.hand.width, best.hand.height)
        val sameHold = holdStartMs >= 0 && nowMs - lastHitMs <= config.gapMs &&
            hypot(best.centerX - lastX, best.centerY - lastY) <= config.maxJump * size
        if (sameHold) {
            hits++
        } else {
            holdStartMs = nowMs
            hits = 1
        }
        lastHitMs = nowMs
        lastX = best.centerX
        lastY = best.centerY

        val triggered = hits >= config.minHits && nowMs - holdStartMs >= config.holdMs
        if (triggered) {
            cooldownUntilMs = nowMs + config.cooldownMs
            resetHold()
        }
        return Decision(best, triggered)
    }

    /** Forget the current hold (e.g. the phone was turned); the cooldown stays. */
    fun resetHold() {
        holdStartMs = -1L
        lastHitMs = -1L
        hits = 0
    }
}

/**
 * Where the palm detection network looks in an upright analysis frame: always the whole frame
 * (letterboxed into its 192 px input), plus a square around the main face when that face is so
 * small at the network's input (under [MIN_FACE_AT_INPUT] px) that a hand beside it would be
 * too: a person a few meters away. Mirrored in tools/palm-harness/main.cpp (regionsFor).
 */
object PalmRegions {
    const val NETWORK_INPUT = 192
    const val MIN_FACE_AT_INPUT = 24f
    /** Side of the face square, in face widths. */
    const val FACE_SQUARE = 6f

    fun regions(face: NormRect?, frameWidth: Int, frameHeight: Int): List<NormRect> {
        val whole = NormRect(0f, 0f, 1f, 1f)
        if (face == null || frameWidth <= 0 || frameHeight <= 0) return listOf(whole)
        val facePx = face.width * frameWidth
        val atInput = facePx * NETWORK_INPUT / max(frameWidth, frameHeight)
        if (atInput >= MIN_FACE_AT_INPUT || facePx <= 0f) return listOf(whole)
        val side = min(FACE_SQUARE * facePx, min(frameWidth, frameHeight).toFloat())
        val cx = face.centerX * frameWidth
        val cy = face.centerY * frameHeight
        val left = (cx - side / 2).coerceIn(0f, frameWidth - side)
        val top = (cy - side / 2).coerceIn(0f, frameHeight - side)
        return listOf(
            whole,
            NormRect(left / frameWidth, top / frameHeight, (left + side) / frameWidth, (top + side) / frameHeight),
        )
    }
}
