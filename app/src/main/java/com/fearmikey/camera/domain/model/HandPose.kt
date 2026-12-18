package com.fearmikey.camera.domain.model

import kotlin.math.sqrt

/**
 * 21 hand landmarks from MediaPipe's hand landmark network (HandLandmarks.cpp, via
 * NativeVisionBridge.nativeHandLandmarks) for one palm the palm detector found, in pixels of the
 * upright analysis frame. Order (MediaPipe's): 0 wrist; thumb 1-4 (CMC, MCP, IP, tip); then
 * index 5-8, middle 9-12, ring 13-16, pinky 17-20, each MCP (finger base), PIP, DIP, tip.
 */
class HandLandmarks(
    /** The network's "this is a hand" score, 0..1. */
    val presence: Float,
    /** MediaPipe's handedness score, 0..1. Which hand it names depends on mirroring; [HandPose] only compares it with the landmarks' winding. */
    val handedness: Float,
    /** x, y, z per landmark (63 values), pixels; z is relative depth on the scale of x. */
    val points: FloatArray,
) {
    init {
        require(points.size == COUNT * 3) { "need ${COUNT * 3} values, got ${points.size}" }
    }

    fun x(i: Int) = points[3 * i]
    fun y(i: Int) = points[3 * i + 1]
    fun z(i: Int) = points[3 * i + 2]

    companion object {
        const val COUNT = 21
        const val WRIST = 0
        const val THUMB_IP = 3
        const val THUMB_TIP = 4
        const val INDEX_MCP = 5
        const val MIDDLE_MCP = 9
        const val PINKY_MCP = 17
        /** MCP index of the four fingers (index, middle, ring, pinky); PIP, DIP, tip follow. */
        val FINGER_MCPS = intArrayOf(5, 9, 13, 17)

        /** Values per hand in nativeHandLandmarks' result, after the leading {networkMs, count}. */
        const val FIELDS = 3 + COUNT * 3

        /**
         * Reads NativeVisionBridge.nativeHandLandmarks' packed result: {networkMs, count, then per
         * palm asked for: ok (0/1), presence, handedness, 21 x y z}. One entry per palm, in the
         * order they were passed; null where the network could not run. Malformed input gives an
         * empty list.
         */
        fun parse(packed: FloatArray?): List<HandLandmarks?> {
            if (packed == null || packed.size < 2) return emptyList()
            val count = packed[1].toInt()
            if (count <= 0 || packed.size < 2 + count * FIELDS) return emptyList()
            return List(count) { i ->
                val o = 2 + i * FIELDS
                if (packed[o] < 0.5f) null
                else HandLandmarks(packed[o + 1], packed[o + 2], packed.copyOfRange(o + 3, o + FIELDS))
            }
        }
    }
}

/**
 * Is it an open hand, palm toward the camera? Decided from the hand landmarks, so a peace sign,
 * crossed fingers, a pointing finger or a thumbs-up no longer pass (the palm detector finds all
 * of those, and its own color/edge check in PalmDetector.cpp let some through):
 *  - all four fingers extended: nearly straight at the middle joint (PIP) and the end joint
 *    (DIP), and the tip clearly farther from the wrist than the PIP (a curled finger folds back);
 *  - the thumb out: its tip away from the index finger's base and farther from the wrist than its
 *    own last joint (not tucked across the palm);
 *  - the palm faces the camera: MediaPipe's handedness and the winding of wrist -> index base ->
 *    pinky base agree on "palm side". Mirroring the image flips both, so this holds for front
 *    and back cameras alike. On tools/palm-harness's photos this told 118 of 118 open palms and 9
 *    of 11 backs of hands apart.
 * Joint angles use x, y and z (the network's depth), so a finger pointing at the camera does not
 * look straight just because its 2-D projection is short.
 *
 * Thresholds are mirrored in tools/palm-harness/palm.py (MIRRORED_HAND_*): keep them in step.
 */
object HandPose {

    data class Config(
        val minPresence: Float = 0.5f,
        /** Cosine of the bend at the PIP (MCP->PIP vs PIP->DIP): 0.8 = within ~37 degrees of straight. */
        val minPipCos: Float = 0.8f,
        /** Cosine of the bend at the DIP (PIP->DIP vs DIP->tip): 0.6 = within ~53 degrees. */
        val minDipCos: Float = 0.6f,
        /** Wrist-to-tip distance over wrist-to-PIP distance. */
        val minReach: Float = 1.15f,
        /** Thumb tip to index base, in palm lengths (wrist to middle finger base). */
        val minThumbOut: Float = 0.3f,
        /** Wrist-to-thumb-tip over wrist-to-thumb-IP. */
        val minThumbReach: Float = 1.05f,
        val requirePalmFacing: Boolean = true,
    )

    data class Verdict(
        /** How many of the four fingers are extended. */
        val fingers: Int,
        val thumbOut: Boolean,
        val palmFacing: Boolean,
        val open: Boolean,
    )

    private val NOT_A_HAND = Verdict(fingers = 0, thumbOut = false, palmFacing = false, open = false)

    fun judge(h: HandLandmarks, config: Config = Config()): Verdict {
        if (h.presence < config.minPresence) return NOT_A_HAND
        val palm = dist(h, HandLandmarks.WRIST, HandLandmarks.MIDDLE_MCP)
        if (palm <= 0f) return NOT_A_HAND

        val fingers = HandLandmarks.FINGER_MCPS.count { mcp ->
            val pip = mcp + 1
            val dip = mcp + 2
            val tip = mcp + 3
            bendCos(h, mcp, pip, dip) >= config.minPipCos &&
                bendCos(h, pip, dip, tip) >= config.minDipCos &&
                dist(h, HandLandmarks.WRIST, tip) >= config.minReach * dist(h, HandLandmarks.WRIST, pip)
        }
        val thumbOut = dist(h, HandLandmarks.INDEX_MCP, HandLandmarks.THUMB_TIP) >= config.minThumbOut * palm &&
            dist(h, HandLandmarks.WRIST, HandLandmarks.THUMB_TIP) >=
            config.minThumbReach * dist(h, HandLandmarks.WRIST, HandLandmarks.THUMB_IP)
        val palmFacing = palmFacing(h)
        val open = fingers == 4 && thumbOut && (palmFacing || !config.requirePalmFacing)
        return Verdict(fingers, thumbOut, palmFacing, open)
    }

    /**
     * Palm side toward the camera: the 2-D winding wrist -> index base -> pinky base (image y
     * down) against MediaPipe's handedness score. Mirroring flips both.
     */
    fun palmFacing(h: HandLandmarks): Boolean {
        val ax = h.x(HandLandmarks.INDEX_MCP) - h.x(HandLandmarks.WRIST)
        val ay = h.y(HandLandmarks.INDEX_MCP) - h.y(HandLandmarks.WRIST)
        val bx = h.x(HandLandmarks.PINKY_MCP) - h.x(HandLandmarks.WRIST)
        val by = h.y(HandLandmarks.PINKY_MCP) - h.y(HandLandmarks.WRIST)
        val cross = ax * by - ay * bx
        return (h.handedness > 0.5f) != (cross > 0f)
    }

    private fun dist(h: HandLandmarks, a: Int, b: Int): Float {
        val dx = h.x(b) - h.x(a)
        val dy = h.y(b) - h.y(a)
        val dz = h.z(b) - h.z(a)
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Cosine between a->b and b->c: 1 = straight on, -1 = folded back. */
    private fun bendCos(h: HandLandmarks, a: Int, b: Int, c: Int): Float {
        val ux = h.x(b) - h.x(a)
        val uy = h.y(b) - h.y(a)
        val uz = h.z(b) - h.z(a)
        val vx = h.x(c) - h.x(b)
        val vy = h.y(c) - h.y(b)
        val vz = h.z(c) - h.z(b)
        val n = sqrt(ux * ux + uy * uy + uz * uz) * sqrt(vx * vx + vy * vy + vz * vz)
        return if (n > 0f) (ux * vx + uy * vy + uz * vz) / n else 0f
    }
}
