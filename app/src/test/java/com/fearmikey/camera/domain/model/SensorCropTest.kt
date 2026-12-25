package com.fearmikey.camera.domain.model

import com.fearmikey.camera.domain.model.SensorCrop.Evidence
import org.junit.Assert.assertEquals
import org.junit.Test

class SensorCropTest {

    private val twelve = 4080L * 3072
    private val fortyEight = 8160L * 6144
    private val main = ListedLens("2", 6.9f, 12.3f, twelve)

    @Test
    fun theFullPixelCountIsEnough() {
        val tele = ListedLens("4", 17.9f, 7.0f, fortyEight)
        assertEquals(Evidence.PIXELS, SensorCrop.evidence(tele, listOf(main, tele)))
    }

    @Test
    fun aBinnedSizeCountsByItsMaximumResolution() {
        // The default mode reads 12 MP; the maximum-resolution key has the sensor's own size.
        val tele = ListedLens("4", 17.9f, 7.0f, twelve, maxPixels = fortyEight)
        assertEquals(Evidence.PIXELS, SensorCrop.evidence(tele, listOf(main, tele)))
    }

    @Test
    fun aHalfSizeTwinWithAsManyPixelsIsTheCameraOwnCropMode() {
        // Pixel 10 Pro XL: every lens is listed twice, the second time at half the sensor size.
        val tele = ListedLens("4", 17.9f, 7.0f, twelve)
        val crop = ListedLens("3", 17.9f, 3.5f, twelve)
        assertEquals(Evidence.CROP_VARIANT, SensorCrop.evidence(tele, listOf(main, tele, crop)))
    }

    @Test
    fun aTwinThatOnlyCropsLosesPixels() {
        val tele = ListedLens("4", 17.9f, 7.0f, twelve)
        val crop = ListedLens("3", 17.9f, 3.5f, twelve / 4)
        assertEquals(Evidence.NONE, SensorCrop.evidence(tele, listOf(main, tele, crop)))
    }

    @Test
    fun anOrdinaryTelephotoHasNoSharpCrop() {
        val tele = ListedLens("4", 17.9f, 7.0f, twelve)
        // Another lens of half the sensor size, the same lens listed twice, unknown pixel counts.
        val ultrawide = ListedLens("5", 2.0f, 3.5f, twelve)
        val same = tele.copy(id = "9")
        val unknown = ListedLens("3", 17.9f, 3.5f, 0L)
        assertEquals(Evidence.NONE, SensorCrop.evidence(tele, listOf(main, tele, ultrawide, same, unknown)))
        assertEquals(Evidence.NONE, SensorCrop.evidence(tele, listOf(tele)))
    }
}
