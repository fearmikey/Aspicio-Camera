package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandPoseTest {

    /**
     * A synthetic right hand, palm toward the camera, fingers up (image y down): wrist at
     * (500, 800), finger bases one palm length (200 px) above it, the thumb out to the right.
     * Its handedness score is the one MediaPipe gives such a hand in an unmirrored frame (high).
     */
    private fun openHand(curled: Set<Int> = emptySet(), thumbTucked: Boolean = false): FloatArray {
        val p = FloatArray(63)
        fun set(i: Int, x: Float, y: Float, z: Float = 0f) {
            p[3 * i] = x
            p[3 * i + 1] = y
            p[3 * i + 2] = z
        }
        set(0, 500f, 800f)
        // Thumb: CMC, MCP, IP, tip, pointing out to the right and up.
        set(1, 560f, 760f)
        set(2, 620f, 720f)
        if (thumbTucked) {
            set(3, 580f, 660f)
            set(4, 530f, 640f) // folded across the palm, next to the index base
        } else {
            set(3, 670f, 680f)
            set(4, 710f, 640f)
        }
        // Index (x 560) .. pinky (x 410): base, PIP, DIP, tip.
        val xs = floatArrayOf(560f, 500f, 450f, 410f)
        for (f in 0 until 4) {
            val mcp = 5 + 4 * f
            val x = xs[f]
            set(mcp, x, 600f)
            if (f in curled) {
                // Folded down toward the palm: PIP up a little, DIP and tip back toward the wrist.
                set(mcp + 1, x, 540f, -30f)
                set(mcp + 2, x, 590f, -60f)
                set(mcp + 3, x, 640f, -50f)
            } else {
                set(mcp + 1, x, 520f)
                set(mcp + 2, x, 465f)
                set(mcp + 3, x, 420f)
            }
        }
        return p
    }

    private fun hand(points: FloatArray, handedness: Float = 0.95f, presence: Float = 0.99f) =
        HandLandmarks(presence, handedness, points)

    /** The same hand mirrored left-right around x = 500: MediaPipe then names the other hand. */
    private fun mirrored(points: FloatArray) = points.copyOf().also { p ->
        for (i in 0 until 21) p[3 * i] = 1000f - p[3 * i]
    }

    @Test
    fun openPalmTowardTheCamera_isOpen() {
        val v = HandPose.judge(hand(openHand()))
        assertEquals(4, v.fingers)
        assertTrue(v.thumbOut)
        assertTrue(v.palmFacing)
        assertTrue(v.open)
    }

    @Test
    fun mirroredFrame_stillOpen() {
        // Front camera / mirrored preview: x flips and so does the handedness score.
        val v = HandPose.judge(hand(mirrored(openHand()), handedness = 0.05f))
        assertTrue(v.palmFacing)
        assertTrue(v.open)
    }

    @Test
    fun backOfTheHand_isNotOpen() {
        // Same outline, but the network says it is the other hand: the back faces the camera.
        val v = HandPose.judge(hand(openHand(), handedness = 0.05f))
        assertEquals(4, v.fingers)
        assertFalse(v.palmFacing)
        assertFalse(v.open)
        // ... unless the facing test is switched off.
        assertTrue(HandPose.judge(hand(openHand(), handedness = 0.05f), HandPose.Config(requirePalmFacing = false)).open)
    }

    @Test
    fun peaceSignPointingAndThumbsUp_areNotOpen() {
        assertFalse("peace sign", HandPose.judge(hand(openHand(curled = setOf(2, 3)))).open)
        assertEquals(2, HandPose.judge(hand(openHand(curled = setOf(2, 3)))).fingers)
        assertFalse("pointing", HandPose.judge(hand(openHand(curled = setOf(1, 2, 3)))).open)
        assertFalse("thumbs up", HandPose.judge(hand(openHand(curled = setOf(0, 1, 2, 3)))).open)
        assertFalse("one finger down", HandPose.judge(hand(openHand(curled = setOf(3)))).open)
    }

    @Test
    fun thumbTuckedAcrossThePalm_isNotOpen() {
        val v = HandPose.judge(hand(openHand(thumbTucked = true)))
        assertEquals(4, v.fingers)
        assertFalse(v.thumbOut)
        assertFalse(v.open)
    }

    @Test
    fun fingerPointingAtTheCamera_isNotStraight() {
        // In 2-D the index looks straight up but short; in depth it bends toward the lens at the PIP.
        val p = openHand()
        p[3 * 6 + 1] = 560f; p[3 * 6 + 2] = -10f   // PIP
        p[3 * 7 + 1] = 555f; p[3 * 7 + 2] = -70f   // DIP
        p[3 * 8 + 1] = 550f; p[3 * 8 + 2] = -120f  // tip
        assertEquals(3, HandPose.judge(hand(p)).fingers)
    }

    @Test
    fun lowPresence_isNotAHand() {
        val v = HandPose.judge(hand(openHand(), presence = 0.2f))
        assertFalse(v.open)
        assertEquals(0, v.fingers)
    }

    @Test
    fun rotatedHand_isStillOpen() {
        // Turned 90 degrees (fingers pointing right): the pose rules don't depend on rotation
        // (PalmTriggerPolicy decides about the direction).
        val p = openHand()
        val r = p.copyOf()
        for (i in 0 until 21) {
            val x = p[3 * i] - 500f
            val y = p[3 * i + 1] - 800f
            r[3 * i] = 500f - y
            r[3 * i + 1] = 800f + x
        }
        assertTrue(HandPose.judge(hand(r)).open)
    }

    @Test
    fun realLandmarksFromTheHarness() {
        // Real network output on tools/palm-harness photos (open palms, peace signs, pointing
        // fingers, thumbs-up, backs of hands); palm.py's mirror of the rules checks the same file.
        val lines = javaClass.getResourceAsStream("/palm/hand_landmarks.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        assertTrue(lines.size >= 10)
        for (line in lines) {
            val t = line.trim().split(Regex("\\s+"))
            val h = HandLandmarks(t[2].toFloat(), t[3].toFloat(), FloatArray(63) { t[4 + it].toFloat() })
            assertEquals(t[0], t[1] == "1", HandPose.judge(h).open)
        }
    }

    @Test
    fun parse_readsPackedHandsAndSkipsFailedOnes() {
        val ok = floatArrayOf(1f, 0.9f, 0.8f) + openHand()
        val failed = FloatArray(HandLandmarks.FIELDS)
        val packed = floatArrayOf(4.5f, 2f) + ok + failed
        val hands = HandLandmarks.parse(packed)
        assertEquals(2, hands.size)
        assertEquals(0.9f, hands[0]!!.presence, 1e-6f)
        assertEquals(0.8f, hands[0]!!.handedness, 1e-6f)
        assertEquals(500f, hands[0]!!.x(0), 1e-6f)
        assertEquals(800f, hands[0]!!.y(0), 1e-6f)
        assertNull(hands[1])
    }

    @Test
    fun parse_rejectsMalformedInput() {
        assertTrue(HandLandmarks.parse(null).isEmpty())
        assertTrue(HandLandmarks.parse(floatArrayOf(1f)).isEmpty())
        assertTrue(HandLandmarks.parse(floatArrayOf(1f, 1f, 1f)).isEmpty()) // count 1, no fields
        assertTrue(HandLandmarks.parse(floatArrayOf(1f, 0f)).isEmpty())
    }
}
