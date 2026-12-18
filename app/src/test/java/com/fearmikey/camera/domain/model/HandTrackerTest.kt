package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class HandTrackerTest {

    /**
     * An open hand, fingers up: wrist at ([wx], [wy]) px, palm length [palm] px; MediaPipe's
     * landmark order (wrist, thumb 1-4, index/middle/ring/pinky MCP, PIP, DIP, tip).
     */
    private fun hand(wx: Float, wy: Float, palm: Float = 100f, presence: Float = 0.98f): HandLandmarks {
        val p = FloatArray(63)
        fun set(i: Int, x: Float, y: Float) { p[3 * i] = x; p[3 * i + 1] = y }
        set(0, wx, wy)
        // Thumb out to the left.
        set(1, wx - 0.3f * palm, wy - 0.2f * palm); set(2, wx - 0.55f * palm, wy - 0.4f * palm)
        set(3, wx - 0.75f * palm, wy - 0.55f * palm); set(4, wx - 0.95f * palm, wy - 0.7f * palm)
        val offsets = floatArrayOf(-0.3f, -0.1f, 0.1f, 0.3f)
        for (f in 0 until 4) {
            val x = wx + offsets[f] * palm
            for (j in 0 until 4) set(5 + 4 * f + j, x, wy - palm * (1f + 0.35f * j))
        }
        // Handedness that, with this winding, means the palm faces the camera (HandPose.palmFacing).
        return HandLandmarks(presence, 0.1f, p)
    }

    private fun detected(score: Float = 0.8f) = PalmCandidate(
        score = score, palm = NormRect(0.4f, 0.4f, 0.5f, 0.5f), hand = NormRect(0.38f, 0.2f, 0.52f, 0.52f),
        centerX = 0.45f, centerY = 0.45f, palmPx = 100f, upright = 1f, open = true,
    )

    @Test
    fun detectsThenTracksThenRedetects() {
        val t = HandTracker(redetectEvery = 10)
        assertTrue("nothing tracked: detect", t.needsDetection())
        t.onDetection(listOf(detected() to hand(400f, 600f)))
        assertEquals(1, t.tracks.size)
        for (i in 1..9) {
            assertFalse("frame $i tracks only", t.needsDetection())
            t.onTracked(listOf(hand(400f + i, 600f)))
        }
        t.onTracked(listOf(hand(410f, 600f)))
        assertTrue("every 10th analyzed frame looks for new hands", t.needsDetection())
        assertEquals(1, t.tracks.size)
    }

    @Test
    fun lowPresenceEndsTheTrack() {
        val t = HandTracker()
        t.onDetection(listOf(detected() to hand(400f, 600f)))
        t.onTracked(listOf(hand(400f, 600f, presence = 0.3f)))
        assertTrue(t.tracks.isEmpty())
        assertTrue(t.needsDetection())
        // A detection with a low-presence landmark result doesn't start a track either.
        t.onDetection(listOf(detected() to hand(400f, 600f, presence = 0.2f), detected() to null))
        assertTrue(t.tracks.isEmpty())
    }

    @Test
    fun cropIsPredictedFromTheLastMovement() {
        val t = HandTracker()
        t.onDetection(listOf(detected() to hand(400f, 600f)))
        t.onTracked(listOf(hand(420f, 590f))) // moved +20, -10 px in one frame
        val r = t.requests(960, 1280)
        // Wrist predicted at 440, 580.
        assertEquals(440f / 960, r[4], 1e-5f)
        assertEquals(580f / 1280, r[5], 1e-5f)
    }

    @Test
    fun requestLooksLikeAPalmDetectorBox() {
        val lm = hand(400f, 600f, palm = 100f)
        val r = HandTracker.requestFor(lm, 0f, 0f, 1000, 1000)
        // Square, 0.92 palm lengths (hypot(10, 100) px), centered between the wrist (400, 600) and the middle base (390, 500).
        val side = 0.92f * 100.4988f / 1000f
        assertEquals(side, r[2] - r[0], 1e-5f)
        assertEquals(side, r[3] - r[1], 1e-5f)
        assertEquals(0.395f, (r[0] + r[2]) / 2, 1e-5f)
        assertEquals(0.55f, (r[1] + r[3]) / 2, 1e-5f)
        assertEquals(0.39f, r[6], 1e-5f)
        assertEquals(0.5f, r[7], 1e-5f)
    }

    @Test
    fun trackedCandidateUsesThePalmDetectorsDefinitions() {
        val lm = hand(400f, 600f, palm = 100f)
        val c = HandTracker.candidateFrom(lm, 0.77f, true, 1000, 1000)
        assertEquals("score kept from the detection", 0.77f, c.score, 0f)
        // Palm length = wrist -> middle finger base (390, 500): hypot(10, 100).
        assertEquals(100.4988f, c.palmPx, 1e-3f)
        // Upright = cosine with straight up.
        assertEquals(100f / 100.4988f, c.upright, 1e-4f)
        // Center = mean of the wrist and the four finger bases.
        assertEquals((400f + 370f + 390f + 410f + 430f) / 5 / 1000f, c.centerX, 1e-5f)
        assertEquals((600f + 4 * 500f) / 5 / 1000f, c.centerY, 1e-5f)
        // Hand box covers every landmark (thumb tip to finger tips) with a margin.
        assertTrue(c.hand.left < 0.305f && c.hand.top < 0.395f && c.hand.bottom > 0.6f)
        assertTrue(HandPose.judge(lm).open)
    }

    @Test
    fun detectorMissKeepsTheTrackAsAnOrphan() {
        val t = HandTracker()
        t.onDetection(listOf(detected() to hand(400f, 600f)))
        repeat(10) { t.onTracked(listOf(hand(400f, 600f))) }
        assertTrue(t.needsDetection())
        t.onDetection(emptyList()) // the detector missed it this frame (blur)
        assertEquals(1, t.orphans().size)
        t.onOrphansTracked(listOf(hand(402f, 600f)))
        assertEquals(1, t.tracks.size)
        assertFalse(t.needsDetection())
    }

    @Test
    fun policyFiresAtTheSameFrameFromTrackedOrDetectedHands() {
        val w = 960
        val h = 1280
        val face = NormRect(0.45f, 0.2f, 0.6f, 0.35f)
        val tracked = PalmTriggerPolicy()
        val detectedPolicy = PalmTriggerPolicy()
        var firedTracked = -1
        var firedDetected = -1
        for (i in 0 until 30) {
            val lm = hand(300f + i, 700f, palm = 120f)
            val c = HandTracker.candidateFrom(lm, 0.8f, HandPose.judge(lm).open, w, h)
            // The same hand as the palm detector reports it (same fields, its own boxes).
            val d = c.copy(palm = NormRect(c.centerX - 0.05f, c.centerY - 0.04f, c.centerX + 0.05f, c.centerY + 0.04f))
            if (tracked.update(i * 33L, listOf(c), listOf(face), w, h).triggered && firedTracked < 0) firedTracked = i
            if (detectedPolicy.update(i * 33L, listOf(d), listOf(face), w, h).triggered && firedDetected < 0) firedDetected = i
        }
        assertTrue("fired", firedTracked >= 0)
        assertEquals(firedDetected, firedTracked)
        assertTrue(abs(firedTracked * 33L - 500L) <= 33L)
    }
}
