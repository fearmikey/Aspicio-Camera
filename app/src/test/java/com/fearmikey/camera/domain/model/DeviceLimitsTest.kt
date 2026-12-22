package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceLimitsTest {

    /** [gib] as the phone reports it: a little under what it is sold with. */
    private fun specs(gib: Double, cores: Int = 8, lowRam: Boolean = false, memoryClass: Int = 256) =
        DeviceSpecs((gib * (1L shl 30)).toLong(), cores, 0, lowRam, memoryClass)

    private fun limits(gib: Double, cores: Int = 8) = DeviceLimits.of(specs(gib, cores))

    private val frame50 = 8192L * 6144

    @Test
    fun sixGigabytesAndMoreKeepEverything() {
        for (gib in listOf(5.3, 5.6, 7.3, 11.2, 15.3)) {
            val l = limits(gib)
            assertEquals("$gib", FeatureLevel.FULL, l.hdr)
            assertEquals("$gib", FeatureLevel.FULL, l.portraitDepth)
            assertEquals("$gib", 1, PixelBinning.sampleSize(8192, 6144, l.maxDecodePixels))
        }
    }

    @Test
    fun fourGigabytesGetTheLighterVersions() {
        for (gib in listOf(3.55, 3.7, 3.83)) {
            val l = limits(gib)
            assertEquals("$gib", FeatureLevel.LIGHT, l.hdr)
            assertEquals("$gib", FeatureLevel.LIGHT, l.portraitDepth)
            assertTrue(l.maxDecodePixels < frame50)
            // 50 MP frames still give a 12.5 MP photo, 12 and 16 MP ones are decoded whole.
            assertEquals(2, PixelBinning.sampleSize(8192, 6144, l.maxDecodePixels))
            assertEquals(1, PixelBinning.sampleSize(4000, 3000, l.maxDecodePixels))
            assertEquals(1, PixelBinning.sampleSize(4656, 3496, l.maxDecodePixels))
        }
    }

    @Test
    fun threeGigabytesAndLessGoWithout() {
        for (gib in listOf(1.8, 2.7, 2.85)) {
            assertEquals("$gib", FeatureLevel.OFF, limits(gib).hdr)
            assertEquals("$gib", FeatureLevel.OFF, limits(gib).portraitDepth)
            assertEquals(1, PixelBinning.sampleSize(4000, 3000, limits(gib).maxDecodePixels))
        }
    }

    @Test
    fun portraitsNetworksStayLongerWithPlentyOfMemory() {
        // 12 GB and more, as phones report it (16 GB: about 15.3).
        for (gib in listOf(10.8, 11.2, 15.3)) assertEquals("$gib", DeviceLimits.KEEP_LONG_MS, limits(gib).portraitKeepMs)
        // 6 and 8 GB: no phone sold with 8 GB reports all of it.
        for (gib in listOf(5.3, 5.6, 7.3, 7.8)) assertEquals("$gib", DeviceLimits.KEEP_SHORT_MS, limits(gib).portraitKeepMs)
        // Where the depth network is only loaded for each photo, nothing is kept.
        for (gib in listOf(1.8, 2.8, 3.7)) assertEquals("$gib", 0L, limits(gib).portraitKeepMs)
        assertEquals(0L, DeviceLimits.of(specs(11.2, lowRam = true)).portraitKeepMs)
        assertEquals(0L, limits(11.2, cores = 4).portraitKeepMs)
    }

    @Test
    fun fewCoresOnlyTakeTheLiveDepth() {
        val l = limits(7.3, cores = 4)
        assertEquals(FeatureLevel.LIGHT, l.portraitDepth)
        assertEquals(FeatureLevel.FULL, l.hdr)
    }

    @Test
    fun phonesAndroidCallsLowRamNeverGetTheFullVersions() {
        for (s in listOf(specs(7.3, lowRam = true), specs(7.3, memoryClass = 96))) {
            assertEquals(FeatureLevel.LIGHT, DeviceLimits.of(s).hdr)
            assertEquals(FeatureLevel.LIGHT, DeviceLimits.of(s).portraitDepth)
        }
    }

    @Test
    fun unknownMemoryChangesNothing() {
        assertEquals(DeviceLimits(), DeviceLimits.of(DeviceSpecs(0, 8, 0, false)))
        assertEquals(DeviceLimits(), UserPreferences().limits)
    }

    @Test
    fun moreMemoryNeverMeansLess() {
        val all = (10..160).map { limits(it / 10.0) }
        assertTrue(all.zipWithNext().all { (a, b) -> b.hdr <= a.hdr && b.portraitDepth <= a.portraitDepth && b.maxDecodePixels >= a.maxDecodePixels })
    }

    @Test
    fun aFeatureThatIsOffKeepsItsSetting() {
        val off = DeviceLimits(hdr = FeatureLevel.OFF, portraitDepth = FeatureLevel.OFF)
        val prefs = UserPreferences(hdrPhoto = true, portraitSaveDepth = true, limits = off)
        assertTrue(prefs.hdrPhoto && prefs.portraitSaveDepth)
        assertFalse(prefs.hdrPhotoActive || prefs.portraitSaveDepthActive)
        // The shot is a normal photo, not a failing HDR one.
        assertEquals(CapturePipeline.PHOTO, ModeCapabilities.pipelineFor(CameraMode.PHOTO, false, prefs))
        val light = prefs.copy(limits = DeviceLimits(hdr = FeatureLevel.LIGHT))
        assertEquals(CapturePipeline.HDR, ModeCapabilities.pipelineFor(CameraMode.PHOTO, false, light))
    }

    /** Reading the facts from the cache must give the same facts. */
    @Test
    fun specsSurviveTheCache() {
        for (s in listOf(specs(3.7), specs(1.8, 4, true, 96))) assertEquals(s, DeviceSpecs.decode(s.encode()))
        for (bad in listOf(null, "", "1;2", "a;b;c;d;e", "1;2;3;true;5;6")) assertEquals(null, DeviceSpecs.decode(bad))
    }
}
