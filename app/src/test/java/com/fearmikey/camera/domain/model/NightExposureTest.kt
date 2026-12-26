package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NightExposureTest {

    /** A phone main camera: OIS, 1/8 s handheld, ISO 50-10000, post-RAW boost up to 32x. */
    private val limits = NightExposure.Limits(
        exposureRangeNs = 10_000L..10_000_000_000L,
        isoRange = 50..10_000,
        boostRange = 100..3199,
        handheldMaxNs = 125_000_000L,
        hasOis = true,
        minFrameNs = 33_333_333L,
    )

    /** Time for the burst after the longest hold's usual lead-in. */
    private val time = 2_600_000_000L

    private fun plan(metered: NightExposure.Metered, limits: NightExposure.Limits, brighten: Double = 1.0, availableNs: Long = time) =
        NightExposure.plan(metered, limits, brighten, availableNs)

    /** ISO-equivalent a plan delivers before the merge. */
    private fun NightExposure.Plan.sensitivity() = iso * (boost ?: 100) / 100.0

    private fun NightExposure.Plan.amount() = exposureNs * sensitivity() * digitalGain

    /** Histogram of a frame that is [code] everywhere, except [share] of it at [bright]. */
    private fun frame(code: Int, bright: Int = code, share: Double = 0.0): IntArray {
        val total = 100_000
        val lit = (total * share).toInt()
        return IntArray(256).also {
            it[code] += total - lit
            it[bright] += lit
        }
    }

    @Test
    fun litScene_keepsShortFramesAndTheMeteredBrightness() {
        // 1/60 s at ISO 800: a lit room at night.
        val metered = NightExposure.Metered(16_666_666L, 800, 100)
        val plan = plan(metered, limits)
        assertEquals(33_333_333.0, plan.exposureNs.toDouble(), 1e3) // twice the metered time, at ISO 400
        assertEquals(NightExposure.FRAMES_MIN, plan.frames)
        // Exactly as metered: brighter frames washed out the walls of a lit room.
        assertEquals(NightExposure.meteredAmount(metered), plan.amount(), plan.amount() * 0.02)
    }

    @Test
    fun litRoom_isNotExposedLongerThanItNeeds() {
        // The owner's room at 1x: 1/8 s at ISO 155 (19.4 ISO-seconds), where Pixel Camera took 1/24 s at ISO 376.
        val plan = plan(NightExposure.Metered(41_666_666L, 465, 100), limits)
        assertEquals(0.0484, plan.exposureNs / 1e9, 0.001)
        assertEquals(400, plan.iso)
        assertTrue(plan.burstNs < 300_000_000L)
        // Already clean: never shorter than the viewfinder's own frames.
        assertEquals(33_000_000L, plan(NightExposure.Metered(33_000_000L, 100, 100), limits).exposureNs)
    }

    @Test
    fun brightScene_staysAtBaseIso() {
        val plan = plan(NightExposure.Metered(1_000_000L, 50, 100), limits)
        assertEquals(50, plan.iso)
        assertTrue(plan.exposureNs < 4_000_000L)
    }

    @Test
    fun darkScene_getsLongerFramesInsteadOfMoreGain() {
        // AE pinned at 1/7 s, ISO 5000: 710 ISO-seconds.
        val plan = plan(NightExposure.Metered(142_000_000L, 5000, 100), limits)
        assertTrue("longer than the handheld limit", plan.exposureNs > limits.handheldMaxNs)
        assertTrue(plan.exposureNs <= NightExposure.longestFrameNs(limits))
        // A little more gain than that: eight frames fill the time.
        assertTrue(plan.sensitivity() in 3150.0..3600.0)
    }

    @Test
    fun burst_fillsTheTimeThereIs() {
        val metered = NightExposure.Metered(142_000_000L, 5000, 100)
        for (ms in listOf(400L, 700L, 1000L, 1500L, 2000L, 2300L, 2600L, 2900L)) {
            for (brighten in listOf(1.0, 1.3, 16.0)) {
                val plan = plan(metered, limits, brighten, ms * 1_000_000)
                assertTrue("$ms ms: ${plan.burstNs}", plan.burstNs <= ms * 1_000_000)
                assertTrue("$ms ms: ${plan.burstNs}", plan.burstNs >= ms * 1_000_000 * 0.85)
                assertTrue(plan.frames >= NightHoldLimit.MIN_FRAMES)
                assertTrue(plan.exposureNs in limits.handheldMaxNs..NightExposure.longestFrameNs(limits) * 3 / 2)
            }
        }
        // One frame more by shortening them a little.
        val dark = plan(metered, limits, brighten = 4.0)
        assertEquals(8, dark.frames)
        assertEquals(325_000_000L, dark.exposureNs)
        // Past the gain ceiling only longer frames get brighter.
        val black = plan(metered, limits, brighten = 16.0)
        assertEquals(5, black.frames)
        assertEquals(500_000_000.0, black.exposureNs.toDouble(), 10.0)
        // Time to spare: as many as the scene needs, no more.
        val dim = plan(NightExposure.Metered(66_000_000L, 3000, 100), limits)
        assertEquals(10, dim.frames)
        assertTrue(dim.burstNs < time)
    }

    @Test
    fun noTimeLeft_theFewestFramesAtTheHandheldExposure() {
        val dark = plan(NightExposure.Metered(142_000_000L, 5000, 100), limits, brighten = 16.0, availableNs = 0L)
        assertEquals(NightHoldLimit.MIN_FRAMES, dark.frames)
        assertEquals(limits.handheldMaxNs, dark.exposureNs)
        assertEquals(375_000_000L, dark.burstNs)
        val lit = plan(NightExposure.Metered(16_666_666L, 800, 100), limits, availableNs = 0L)
        assertEquals(100_000_000.0, lit.burstNs.toDouble(), 1e4)
    }

    @Test
    fun checkFrame_isShortAndAsBrightAsTheBurst() {
        val plan = plan(NightExposure.Metered(142_000_000L, 5000, 100), limits)
        val check = NightExposure.checkFrame(plan, limits)
        assertEquals(NightExposure.CHECK_FRAME_NS, check.exposureNs)
        val amount = check.exposureNs * check.iso * check.boost!! / 100.0
        assertEquals(plan.exposureNs * plan.sensitivity(), amount, amount * 0.02)
        // Without the gain it takes, longer instead of darker.
        val noBoost = limits.copy(isoRange = 100..3200, boostRange = null)
        val dark = plan(NightExposure.Metered(142_000_000L, 3200, null), noBoost, brighten = 16.0)
        assertEquals(dark.exposureNs, NightExposure.checkFrame(dark, noBoost).exposureNs)
        // Short frames are measured as they are.
        val lit = plan(NightExposure.Metered(16_666_666L, 800, 100), limits)
        assertEquals(lit.exposureNs, NightExposure.checkFrame(lit, limits).exposureNs)
    }

    @Test
    fun brighten_stopsAtTheSensitivityCeiling() {
        val metered = NightExposure.Metered(142_000_000L, 5000, 100)
        val plan = plan(metered, limits, brighten = 64.0)
        assertEquals(NightExposure.MAX_SENSITIVITY, plan.sensitivity(), 300.0)
        assertEquals(1f, plan.digitalGain, 0.05f)
        // The averaged frames may be brightened two more stops.
        assertEquals(4f, plan.maxMergeGain, 0.1f)
        // Asking for even more changes nothing (the test-frame loop ends there).
        assertEquals(plan, plan(metered, limits, brighten = 256.0))
    }

    @Test
    fun meteredExposure_isHonoredAboveTheCeiling() {
        // AE itself asked for ISO 6400 x boost 8 at 1/7 s: not made darker than the viewfinder.
        val metered = NightExposure.Metered(142_000_000L, 6400, 800)
        val plan = plan(metered, limits)
        assertEquals(NightExposure.meteredAmount(metered) * NightExposure.CAPTURE_GAIN, plan.amount(), plan.amount() * 0.02)
    }

    @Test
    fun withoutBoost_theMergeMakesUpTheRest() {
        val noBoost = limits.copy(isoRange = 100..3200, boostRange = null)
        val plan = plan(NightExposure.Metered(142_000_000L, 3200, null), noBoost, brighten = 16.0)
        assertEquals(3200, plan.iso)
        assertEquals(null, plan.boost)
        assertEquals(NightExposure.MAX_MERGE_GAIN.toFloat(), plan.digitalGain, 0.01f)
        // 102400 / 3200: the merge may go that far, and at least as far as it has to.
        assertEquals(32f, plan.maxMergeGain, 0.01f)
    }

    @Test
    fun zoomedInTheDark_framesKeepMoreOfTheirLength() {
        val at5x = limits.copy(handheldMaxNs = 33_000_000L, zoom = 5f, handheldMax1xNs = 125_000_000L)
        val dark = plan(NightExposure.Metered(66_000_000L, 6400, 100), at5x, brighten = 16.0)
        assertEquals(149_000_000.0, NightExposure.longestFrameNs(at5x).toDouble(), 1e6) // 1/3 s / sqrt(5)
        assertEquals(2_600_000_000.0 / 12, dark.exposureNs.toDouble(), 1e6) // up to half as much again at the gain ceiling
        assertEquals(12, dark.frames)
        assertEquals(12 * dark.exposureNs, dark.burstNs)
        // Enough light: still the short handheld frames.
        val lit = plan(NightExposure.Metered(16_666_666L, 1600, 100), at5x)
        assertEquals(33_000_000L, lit.exposureNs)
    }

    @Test
    fun cameraNoiseReduction_onlyWhereTheAverageIsNotCleanByItself() {
        assertTrue(NightExposure.averagesClean(3200.0, 10))
        assertTrue(!NightExposure.averagesClean(3200.0, 3))
        assertTrue(!NightExposure.averagesClean(25_600.0, 12))
    }

    @Test
    fun withoutOis_longFramesStayShorter() {
        val noOis = limits.copy(hasOis = false, handheldMaxNs = 66_000_000L)
        val plan = plan(NightExposure.Metered(66_000_000L, 6400, 100), noOis, brighten = 16.0)
        assertEquals(132_000_000L, plan.exposureNs)
    }

    @Test
    fun testFrame_fineAsMetered_isLeftAlone() {
        // What auto-exposure aims for: mid-grey.
        assertEquals(1.0, NightExposure.brightenFor(frame(118)), 1e-9)
        // Dark surroundings with lit areas: the highlights are where they belong.
        assertEquals(1.0, NightExposure.brightenFor(frame(10, bright = 160, share = 0.05)), 1e-9)
        assertTrue(NightExposure.brightenFor(frame(64)) < NightExposure.PROBE_TOLERANCE)
    }

    @Test
    fun testFrame_dark_asksForMore() {
        // A dim room: sRGB 30 is 1.3% linear, the mean should be 6%.
        assertEquals(4.6, NightExposure.brightenFor(frame(30)), 0.2)
        // Black frame: no measurement, the largest step.
        assertEquals(NightExposure.MAX_BRIGHTEN, NightExposure.brightenFor(frame(0)), 1e-9)
        assertEquals(NightExposure.MAX_BRIGHTEN, NightExposure.brightenFor(frame(1)), 1e-9)
    }

    @Test
    fun testFrame_smallLitArea_setsTheExposure() {
        // A black hallway with a lit doorway (4% of the frame at sRGB 60): the doorway may rise
        // to mid-grey (x3.9), though the mean alone would ask for far more.
        val hallway = frame(1, bright = 60, share = 0.04)
        assertEquals(3.9, NightExposure.brightenFor(hallway), 0.2)
        // Lamps (under 1% of the frame) don't hold the exposure down: only their share of the
        // mean counts, not their clipping.
        assertTrue(NightExposure.brightenFor(frame(1, bright = 255, share = 0.005)) > 10.0)
    }

    @Test
    fun testFrame_followsExposureCompensation() {
        val dim = frame(30)
        val neutral = NightExposure.brightenFor(dim)
        assertEquals(neutral / 2, NightExposure.brightenFor(dim, evBias = -1.0), 1e-6)
        assertEquals(neutral * 2, NightExposure.brightenFor(dim, evBias = 1.0), 1e-6)
        // Deliberately dark: never darker than metered.
        assertEquals(1.0, NightExposure.brightenFor(frame(60), evBias = -2.0), 1e-9)
    }

    @Test
    fun mergeCeiling_matchesTheNativeNoiseEstimate() {
        // NightDenoise.cpp (kCleanMaxGain) reads the frames' ISO back from maxMergeGain: 128 is ISO 800.
        assertEquals(128.0, NightExposure.MAX_MERGED_SENSITIVITY / 800, 1e-9)
    }

    @Test
    fun meterAgrees_withinASixthOfAStop() {
        val viewfinder = NightExposure.Metered(33_000_000L, 1600, 100)
        // Same light, split differently between time, ISO and boost.
        assertTrue(NightExposure.meterAgrees(NightExposure.Metered(66_000_000L, 800, null), viewfinder))
        assertTrue(NightExposure.meterAgrees(NightExposure.Metered(33_000_000L, 800, 200), viewfinder))
        // Still creeping up, or nothing to compare with.
        assertTrue(!NightExposure.meterAgrees(NightExposure.Metered(33_000_000L, 1300, 100), viewfinder))
        assertTrue(!NightExposure.meterAgrees(null, viewfinder))
        assertTrue(!NightExposure.meterAgrees(viewfinder, null))
    }

    @Test
    fun zoomedInOnTheMainCamera_framesAreAsLongAsAt1x() {
        // Pixels shoot 5x with the main camera in the dark; Pixel Camera then exposes for half a second.
        val crop = limits.copy(handheldMaxNs = 33_000_000L, zoom = 5f, handheldMax1xNs = 125_000_000L, lensZoom = 1f)
        val metered = NightExposure.Metered(66_000_000L, 6400, 100)
        val plan = plan(metered, crop, brighten = 16.0)
        assertEquals(325_000_000.0, plan.exposureNs.toDouble(), 1e6)
        assertEquals(8, plan.frames)
        // The telephoto itself, and an unknown lens: as before.
        for (lens in listOf(5f, null)) {
            assertEquals(149_000_000.0, NightExposure.longestFrameNs(crop.copy(lensZoom = lens)).toDouble(), 1e6)
        }
        // A lens reported longer than the zoom never shortens the frames below the zoom's own limit.
        assertEquals(NightExposure.longestFrameNs(crop.copy(lensZoom = 5f)), NightExposure.longestFrameNs(crop.copy(lensZoom = 10f)))
    }

    @Test
    fun cameraThatFallsShortOfThePlan_isNoticed() {
        assertEquals(1.0, NightExposure.shortfall(1000.0, 980.0), 1e-9)
        assertEquals(1.0, NightExposure.shortfall(1000.0, 1300.0), 1e-9)
        assertEquals(1.0, NightExposure.shortfall(1000.0, null), 1e-9)
        assertEquals(0.4, NightExposure.shortfall(1000.0, 400.0), 1e-9)
        assertEquals(0.25, NightExposure.shortfall(1000.0, 10.0), 1e-9)
    }

    @Test
    fun autoExposure_thatHasNotStarted_isNotPinned() {
        // The first results after opening the camera all carry its default exposure.
        assertEquals(false, NightExposure.isPinned(unchanged = 6, moved = false, results = 7))
        assertEquals(true, NightExposure.isPinned(unchanged = 11, moved = false, results = 12))
        assertEquals(true, NightExposure.isPinned(unchanged = 6, moved = true, results = 9))
        assertEquals(false, NightExposure.isPinned(unchanged = 5, moved = true, results = 30))
    }
}
