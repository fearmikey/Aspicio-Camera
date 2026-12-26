package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class NightTestSeriesTest {

    /** The owner's telephoto: 17.9 mm, f/2.8, 1.4 um picture pixels. */
    private val teleStep = NightTestSeries.focusStep(17.906f, 2.8f, 0.0014f)

    @Test
    fun step_isAsVisibleOnEveryLens() {
        assertEquals(0.061f, teleStep, 0.002f)
        // A wide lens has much more depth of field: larger steps.
        assertEquals(0.43f, NightTestSeries.focusStep(6.9f, 1.68f, 0.00244f), 0.02f)
        assertEquals(0.06f, NightTestSeries.focusStep(null, 2.8f, 0.0014f), 0f)
        assertEquals(1f, NightTestSeries.focusStep(2f, 2.2f, 0.002f), 0f)
    }

    @Test
    fun positions_coverFarToNearAroundThePhotos() {
        val at = NightTestSeries.positions(0.125f, teleStep, 2f)
        assertEquals(7, at.size)
        assertTrue(at.first() < 0.01f && at.last() in 0.55f..0.65f)
        assertTrue(at.any { abs(it - 0.125f) < 1e-6f })
        assertEquals(at.sorted(), at)
        // At infinity the far ones are the same position.
        assertEquals(listOf(0f, 1f, 2f, 4f, 8f), NightTestSeries.positions(0f, 1f, 10f))
        assertEquals(emptyList<Float>(), NightTestSeries.positions(0f, 1f, 0f))
    }

    @Test
    fun series_changesOneThingAtATime() {
        val steps = NightTestSeries.steps(0.125f, teleStep, 2f, autofocus = true, photoNoiseReduction = 1, noiseReductions = listOf(0, 1, 2), edges = listOf(0, 1, 2))
        assertEquals(
            List(7) { "focus" } + listOf("autofocus", "noise_reduction_off", "noise_reduction_fast", "noise_reduction_high_quality", "edge_fast", "short_exposure"),
            steps.map { it.label },
        )
        for (s in steps.filter { it.kind == NightTestSeries.Kind.PROCESSING || it.kind == NightTestSeries.Kind.SHORT }) assertEquals(0.125f, s.focus)
        assertNull(steps.single { it.kind == NightTestSeries.Kind.AUTOFOCUS }.focus)
        assertEquals(listOf("edge_fast"), steps.filter { it.edge != 0 }.map { it.label })
        // A fixed lens still answers what the noise reduction does.
        val fixed = NightTestSeries.steps(0f, 1f, 0f, autofocus = true, photoNoiseReduction = 1, noiseReductions = listOf(1), edges = emptyList())
        assertEquals(listOf("noise_reduction_fast", "short_exposure"), fixed.map { it.label })
        assertTrue(fixed.all { it.focus == null })
    }

    @Test
    fun lens_countsAsThere_onlyWhenItSaysSo() {
        assertTrue(NightTestSeries.arrived(0.125f, 0.12458f, false, teleStep))
        assertFalse(NightTestSeries.arrived(0.125f, 0.12458f, true, teleStep))
        assertFalse(NightTestSeries.arrived(0.25f, 0.125f, false, teleStep))
        assertTrue(NightTestSeries.arrived(0.25f, null, null, teleStep))
    }

    @Test
    fun framesPerStep_letsOlderFramesFade() {
        assertEquals(5, NightTestSeries.framesPerStep(42_090_185L))
        assertEquals(3, NightTestSeries.framesPerStep(100_000_000L))
        assertEquals(6, NightTestSeries.framesPerStep(5_000_000L))
    }

    @Test
    fun detailCrop_findsTheThingInABareRoom() {
        val w = 1600
        val h = 1200
        val random = java.util.Random(1)
        val luma = ByteArray(w * h) { (60 + random.nextInt(9)).toByte() }
        // Something striped at the top right.
        for (y in 80 until 360) for (x in 1150 until 1450) if (x / 20 % 2 == 0) luma[y * w + x] = 120
        val crop = NightTestSeries.detailCrop(luma, w, h)
        assertTrue("$crop", crop.x <= 1150 && crop.x + crop.width >= 1440 && crop.y <= 120 && crop.y + crop.height >= 340)
        val center = NightTestSeries.centerCrop(w, h)
        assertEquals(crop.width to crop.height, center.width to center.height)
        assertEquals(center, NightTestSeries.Crop((w - center.width) / 2, (h - center.height) / 2, 500, 372))
        for (c in listOf(crop, center, NightTestSeries.detailCrop(ByteArray(1856 * 1392), 1856, 1392))) {
            assertTrue("$c", c.x % 2 == 0 && c.y % 2 == 0 && c.width % 4 == 0 && c.height % 4 == 0)
        }
    }

    @Test
    fun color_isForgottenWithTheLens() {
        val color = LensValue<String>()
        // The first frames can still carry what belongs to the lens before, "settled" included.
        fun changeTo(lens: String) = repeat(LensValue.STALE) { assertNull(color.update(lens, true) { "old" }) }
        changeTo("2")
        assertEquals("a", color.update("2", true) { "a" })
        assertEquals("a", color.update("2", false) { "b" })
        // Zoomed in: the main lens's color doesn't fit the telephoto.
        changeTo("4")
        assertNull(color.update("4", false) { "c" })
        assertEquals("d", color.update("4", true) { "d" })
        repeat(LensValue.PATIENCE) { assertEquals("d", color.update("4", false) { "x" }) }
    }

    @Test
    fun color_thatNeverSettlesIsTheNewest() {
        val color = LensValue<String>()
        repeat(LensValue.PATIENCE - 1) { assertNull(color.update("4", false) { "f" }) }
        assertEquals("g", color.update("4", false) { "g" })
        assertEquals("h", color.update("4", false) { "h" })
        assertEquals("i", color.update("4", true) { "i" })
        assertEquals("i", color.update("4", false) { "j" })
    }
}
