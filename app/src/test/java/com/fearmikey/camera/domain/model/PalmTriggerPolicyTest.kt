package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PalmTriggerPolicyTest {

    private val w = 960
    private val h = 1280

    /** A face 0.2 wide, 0.15 tall, centered at (0.5, 0.4) of a portrait frame. */
    private val face = NormRect(0.4f, 0.325f, 0.6f, 0.475f)

    /** An open hand beside the face (palm length about half the face height). */
    private fun palm(
        x: Float = 0.75f,
        y: Float = 0.38f,
        score: Float = 0.9f,
        palmPx: Float = 100f,
        upright: Float = 0.95f,
        open: Boolean = true,
    ) = PalmCandidate(
        score = score,
        palm = NormRect(x - 0.05f, y - 0.04f, x + 0.05f, y + 0.04f),
        hand = NormRect(x - 0.07f, y - 0.12f, x + 0.07f, y + 0.05f),
        centerX = x,
        centerY = y,
        palmPx = palmPx,
        upright = upright,
        open = open,
    )

    /** Feeds [frames] analyzed frames [stepMs] apart; returns the times at which it fired. */
    private fun PalmTriggerPolicy.run(
        frames: Int,
        stepMs: Long,
        startMs: Long = 0L,
        faces: List<NormRect> = listOf(face),
        palmAt: (Int) -> PalmCandidate?,
    ): List<Long> = (0 until frames).mapNotNull { i ->
        val now = startMs + i * stepMs
        val d = update(now, listOfNotNull(palmAt(i)), faces, w, h)
        if (d.triggered) now else null
    }

    @Test
    fun qualifies_openUprightHandBesideTheFace() {
        val policy = PalmTriggerPolicy()
        assertTrue(policy.qualifies(palm(), listOf(face), w, h))
    }

    @Test
    fun qualifies_rejectsFistsLowScoresSidewaysAndTinyHands() {
        val policy = PalmTriggerPolicy()
        assertFalse("fist", policy.qualifies(palm(open = false), listOf(face), w, h))
        assertFalse("unsure network", policy.qualifies(palm(score = 0.5f), listOf(face), w, h))
        assertFalse("fingers sideways", policy.qualifies(palm(upright = 0.1f), listOf(face), w, h))
        assertFalse("fingers down", policy.qualifies(palm(upright = -0.9f), listOf(face), w, h))
        assertFalse("too small to judge", policy.qualifies(palm(palmPx = 8f), listOf(face), w, h))
    }

    @Test
    fun qualifies_withAFace_handMustBeWithinReachAndSizedForIt() {
        val policy = PalmTriggerPolicy()
        // Far below the face (a hand resting on a table in front), small and not very sure:
        // fits no face, and is not clear enough to count on its own.
        assertFalse(policy.qualifies(palm(y = 0.95f, score = 0.7f, palmPx = 50f), listOf(face), w, h))
        // Someone's tiny hand far behind (palm 0.1 x the face height).
        assertFalse(policy.qualifies(palm(palmPx = 19f, score = 0.7f), listOf(face), w, h))
        // Above the head (within 3 face heights) still counts.
        assertTrue(policy.qualifies(palm(x = 0.5f, y = 0.05f), listOf(face), w, h))
    }

    @Test
    fun qualifies_withoutAFace_aClearLargeHandStillCounts() {
        val policy = PalmTriggerPolicy()
        // 100 px >= 5% of 960: large and sure enough.
        assertTrue(policy.qualifies(palm(), emptyList(), w, h))
        // Not sure enough without a face to tie it to.
        assertFalse(policy.qualifies(palm(score = 0.7f), emptyList(), w, h))
        // Too small without a face (40 px < 48 px).
        assertFalse(policy.qualifies(palm(palmPx = 40f), emptyList(), w, h))
        // A clear hand that fits no visible face (the face detector found someone else) counts.
        assertTrue(policy.qualifies(palm(x = 0.1f, y = 0.9f), listOf(face), w, h))
    }

    @Test
    fun fires_afterHoldingHalfASecond_notBefore() {
        val policy = PalmTriggerPolicy()
        // Analyzed every 100 ms: hits at 0..400 ms are not enough, 500 ms fires.
        val fired = policy.run(frames = 8, stepMs = 100L) { palm() }
        assertEquals(listOf(500L), fired)
    }

    @Test
    fun fires_atSlowAnalysisToo_onceThreeHitsSpanTheHold() {
        val policy = PalmTriggerPolicy()
        // Analyzed every 250 ms (a busy phone): 0, 250, 500 -> fires at the third hit.
        assertEquals(listOf(500L), policy.run(frames = 4, stepMs = 250L) { palm() })
    }

    @Test
    fun aMissedFrame_doesNotRestartTheHold() {
        val policy = PalmTriggerPolicy()
        // Frame 2 (200 ms) misses the hand; the hold still started at 0.
        val fired = policy.run(frames = 8, stepMs = 100L) { i -> if (i == 2) null else palm() }
        assertEquals(listOf(500L), fired)
    }

    @Test
    fun aLongGap_restartsTheHold() {
        val policy = PalmTriggerPolicy()
        // Hand at 0-200 ms, gone 300-700 ms (> 400 ms gap), back from 800 ms: fires at 1300.
        val fired = policy.run(frames = 16, stepMs = 100L) { i -> if (i in 3..7) null else palm() }
        assertEquals(listOf(1300L), fired)
    }

    @Test
    fun twoQuickHits_neverFire() {
        val policy = PalmTriggerPolicy(PalmTriggerPolicy.Config(holdMs = 0L))
        // A hand flashing past for two frames: below minHits even with no hold time.
        assertTrue(policy.run(frames = 6, stepMs = 100L) { i -> if (i < 2) palm() else null }.isEmpty())
    }

    @Test
    fun aHandJumpingAround_isNotOneHold() {
        val policy = PalmTriggerPolicy()
        // Detections alternating between two places far apart (two people waving, or noise).
        val fired = policy.run(frames = 10, stepMs = 100L) { i -> if (i % 2 == 0) palm(x = 0.75f) else palm(x = 0.2f) }
        assertTrue(fired.isEmpty())
    }

    @Test
    fun aSlowlyMovingHand_staysOneHold() {
        val policy = PalmTriggerPolicy()
        val fired = policy.run(frames = 7, stepMs = 100L) { i -> palm(x = 0.7f + 0.01f * i) }
        assertEquals(listOf(500L), fired)
    }

    @Test
    fun cooldown_blocksASecondTriggerFor8Seconds() {
        val policy = PalmTriggerPolicy()
        // Hand held up continuously for 10 s, analyzed every 100 ms.
        val fired = policy.run(frames = 100, stepMs = 100L) { palm() }
        assertEquals(listOf(500L, 9000L), fired)
    }

    @Test
    fun fistsAndHandsWithoutAFaceMatch_neverFire() {
        val policy = PalmTriggerPolicy()
        assertTrue(policy.run(frames = 20, stepMs = 100L) { palm(open = false) }.isEmpty())
        assertTrue(policy.run(frames = 20, stepMs = 100L, faces = emptyList()) { palm(score = 0.7f) }.isEmpty())
    }

    @Test
    fun decision_reportsTheFollowedHandForTheHud() {
        val policy = PalmTriggerPolicy()
        val d = policy.update(0L, listOf(palm(score = 0.7f, x = 0.2f), palm(score = 0.95f)), listOf(face), w, h)
        assertNotNull(d.hand)
        assertEquals(0.95f, d.hand!!.score, 1e-6f)
        assertNull(policy.update(100L, listOf(palm(open = false)), listOf(face), w, h).hand)
    }

    @Test
    fun resetHold_startsOver() {
        val policy = PalmTriggerPolicy()
        policy.run(frames = 4, stepMs = 100L) { palm() } // 0..300 ms held
        policy.resetHold() // the phone was turned
        val fired = policy.run(frames = 6, stepMs = 100L, startMs = 400L) { palm() }
        assertEquals(listOf(900L), fired)
    }

    @Test
    fun parse_readsThePackedNativeResult() {
        // {networkMs, count, then FIELDS values per palm}.
        val palm = FloatArray(PalmCandidates.FIELDS)
        palm[0] = 0.9f // score
        floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f).copyInto(palm, 1) // palm box
        floatArrayOf(0.05f, 0.0f, 0.35f, 0.45f).copyInto(palm, 5) // hand box
        // Wrist + four finger bases at x 0.1..0.5, y 0.6..0.2; thumb points ignored.
        for (k in 0..4) {
            palm[9 + 2 * k] = 0.1f * (k + 1)
            palm[10 + 2 * k] = 0.6f - 0.1f * k
        }
        palm[23] = 120f // palmPx
        palm[29] = 0.8f // upright
        palm[30] = 1f // open
        val packed = floatArrayOf(14f, 1f) + palm
        val c = PalmCandidates.parse(packed).single()
        assertEquals(0.9f, c.score, 1e-6f)
        assertEquals(NormRect(0.1f, 0.2f, 0.3f, 0.4f), c.palm)
        assertEquals(NormRect(0.05f, 0.0f, 0.35f, 0.45f), c.hand)
        assertEquals(0.3f, c.centerX, 1e-5f)
        assertEquals(0.4f, c.centerY, 1e-5f)
        assertEquals(120f, c.palmPx, 1e-6f)
        assertEquals(0.8f, c.upright, 1e-6f)
        assertTrue(c.open)
        // Wrist and middle finger base, for the hand landmark crop.
        assertEquals(0.1f, c.wristX, 1e-6f)
        assertEquals(0.6f, c.wristY, 1e-6f)
        assertEquals(0.3f, c.middleBaseX, 1e-6f)
        assertEquals(0.4f, c.middleBaseY, 1e-6f)
        assertFalse(PalmCandidates.parse(floatArrayOf(14f, 1f) + palm.copyOf().also { it[30] = 0f }).single().open)
    }

    @Test
    fun qualifiesIfOpen_ignoresOnlyTheOpenVerdict() {
        val policy = PalmTriggerPolicy()
        assertTrue(policy.qualifiesIfOpen(palm(open = false), listOf(face), w, h))
        assertFalse(policy.qualifies(palm(open = false), listOf(face), w, h))
        assertFalse("unsure network", policy.qualifiesIfOpen(palm(open = false, score = 0.5f), listOf(face), w, h))
        assertFalse("sideways", policy.qualifiesIfOpen(palm(open = false, upright = 0.2f), listOf(face), w, h))
    }

    @Test
    fun toVerify_bestQualifyingPalmsFirst_atMostTwo() {
        val policy = PalmTriggerPolicy()
        val palms = listOf(
            palm(score = 0.7f, open = false),
            palm(score = 0.55f, open = false),               // too unsure: never checked
            palm(x = 0.3f, score = 0.95f, open = false),
            palm(x = 0.62f, score = 0.8f, open = false),
            palm(score = 0.99f, upright = -0.9f, open = false), // fingers down: never checked
        )
        assertEquals(listOf(2, 3), policy.toVerify(palms, listOf(face), w, h))
        assertEquals(listOf(2, 3, 0), PalmTriggerPolicy(PalmTriggerPolicy.Config(maxVerified = 3)).toVerify(palms, listOf(face), w, h))
        assertTrue(policy.toVerify(emptyList(), listOf(face), w, h).isEmpty())
    }

    @Test
    fun parse_malformedInputGivesNoPalms() {
        assertTrue(PalmCandidates.parse(null).isEmpty())
        assertTrue(PalmCandidates.parse(floatArrayOf(3f)).isEmpty())
        assertTrue(PalmCandidates.parse(floatArrayOf(3f, 0f)).isEmpty())
        // Says two palms but holds one.
        assertTrue(PalmCandidates.parse(floatArrayOf(3f, 2f) + FloatArray(PalmCandidates.FIELDS)).isEmpty())
    }

    @Test
    fun regions_wholeFrameOnly_forANearFaceOrNone() {
        val whole = NormRect(0f, 0f, 1f, 1f)
        assertEquals(listOf(whole), PalmRegions.regions(null, 960, 1280))
        // 0.2 x 960 = 192 px face -> 28.8 px at the input: big enough.
        assertEquals(listOf(whole), PalmRegions.regions(face, 960, 1280))
    }

    @Test
    fun regions_addASquareAroundAFarFace() {
        // 0.05 x 960 = 48 px face -> 7.2 px at the input: add 6 x 48 = 288 px around it.
        val far = NormRect(0.475f, 0.3f, 0.525f, 0.34f)
        val r = PalmRegions.regions(far, 960, 1280)
        assertEquals(2, r.size)
        val sq = r[1]
        assertEquals(288f / 960f, sq.width, 1e-4f)
        assertEquals(288f / 1280f, sq.height, 1e-4f)
        assertEquals(far.centerX, sq.centerX, 1e-4f)
        assertEquals(far.centerY, sq.centerY, 1e-4f)
    }

    @Test
    fun regions_faceSquareStaysInsideTheFrame() {
        val corner = NormRect(0.0f, 0.0f, 0.04f, 0.03f)
        val sq = PalmRegions.regions(corner, 960, 1280)[1]
        assertEquals(0f, sq.left, 1e-6f)
        assertEquals(0f, sq.top, 1e-6f)
        assertTrue(sq.right <= 1f && sq.bottom <= 1f)
    }
}
