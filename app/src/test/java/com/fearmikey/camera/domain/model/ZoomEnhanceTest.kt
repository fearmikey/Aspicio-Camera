package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ZoomEnhanceTest {

    private val rearStops = listOf(0.5f, 1f, 2f, 5f)
    private val pixelRearStops = LensStops(rearStops)
    private val flagship = DeviceSpecs(totalRamBytes = 15_500_000_000L, cpuCores = 8, mediaPerformanceClass = 34, isLowRamDevice = false)
    private val midRange = DeviceSpecs(totalRamBytes = 7_400_000_000L, cpuCores = 8, mediaPerformanceClass = 0, isLowRamDevice = false)
    private val budget = DeviceSpecs(totalRamBytes = 3_700_000_000L, cpuCores = 8, mediaPerformanceClass = 0, isLowRamDevice = false)

    @Test
    fun digitalZoomIsMeasuredFromTheNearestLensStopBelow() {
        assertEquals(1f, ZoomEnhance.digitalZoom(1f, rearStops), 0.001f)
        assertEquals(1f, ZoomEnhance.digitalZoom(2f, rearStops), 0.001f)
        assertEquals(2f, ZoomEnhance.digitalZoom(4f, rearStops), 0.001f)
        assertEquals(1f, ZoomEnhance.digitalZoom(5f, rearStops), 0.001f)
        assertEquals(2f, ZoomEnhance.digitalZoom(10f, rearStops), 0.001f)
        assertEquals(6f, ZoomEnhance.digitalZoom(30f, rearStops), 0.001f)
        // The ultrawide is not a base for zoom above it.
        assertEquals(0.8f, ZoomEnhance.digitalZoom(0.8f, rearStops), 0.001f)
    }

    @Test
    fun onlyZoomTwiceAsFarAsALensIsEnhanced() {
        fun plan(zoom: Float) = ZoomEnhance.plan(4000, 3000, zoom, pixelRearStops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.MEDIUM, 100, flagship)
        assertNull(plan(1f))
        assertNull(plan(3.9f))
        assertNotNull(plan(4f))
        assertNull(plan(5f))
        assertNull(plan(9f))
        assertNotNull(plan(10f))
    }

    @Test
    fun aSharpSensorCropIsNotEnhanced() {
        fun plan(zoom: Float, stops: LensStops) =
            ZoomEnhance.plan(4080, 3072, zoom, stops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.AUTO, 50, flagship)
        // A 5x telephoto whose sensor fills 12 MP at 10x: plain photos up to 20x.
        val crop = LensStops(listOf(1f, 2f, 5f, 10f))
        assertNull(plan(10f, crop))
        assertNull(plan(19f, crop))
        assertEquals(2f, plan(20f, crop)!!.digitalZoom)
        // The camera doesn't say: 10x may be that sharp, so it stays a plain photo; 15x is not.
        val unsure = LensStops(rearStops, unsure = setOf(5f))
        assertNull(plan(10f, unsure))
        assertNull(plan(14.9f, unsure))
        assertEquals(3f, plan(15f, unsure)!!.digitalZoom)
        // Only past that lens: the main camera still starts at twice its 2x crop.
        assertNotNull(plan(4f, unsure))
    }

    @Test
    fun thePhotoKeepsWhatItHolds() {
        val plan = ZoomEnhance.plan(4000, 3000, 30f, pixelRearStops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.AUTO, 50, flagship)!!
        assertEquals(6f, plan.keepSigma, 0.001f)
    }

    @Test
    fun inputIsThePhotosRealDetailWithinTheBudget() {
        // 30x on a 5x telephoto: 6x digital, 667 x 500 real pixels (under the 1 MP budget).
        val far = ZoomEnhance.plan(4000, 3000, 30f, pixelRearStops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.MEDIUM, 100, flagship)!!
        assertEquals(667, far.inputWidth)
        assertEquals(500, far.inputHeight)
        // 10x: 2x digital = 2000 x 1500 real pixels, capped to the 1 MP budget (1155 x 866).
        val near = ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.MAX, ZoomEnhanceDenoise.MEDIUM, 100, flagship)!!
        assertEquals(1155, near.inputWidth)
        assertEquals(866, near.inputHeight)
        val fast = ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.FAST, ZoomEnhanceDenoise.MEDIUM, 100, flagship)!!
        assertEquals(577, fast.inputWidth)
        assertEquals(433, fast.inputHeight)
    }

    @Test
    fun autoDetailFollowsThePhonesSpecs() {
        assertEquals(ZoomEnhanceDetail.MAX, ZoomEnhance.autoDetail(flagship))
        assertEquals(ZoomEnhanceDetail.BALANCED, ZoomEnhance.autoDetail(midRange))
        assertEquals(ZoomEnhanceDetail.FAST, ZoomEnhance.autoDetail(budget))
        assertEquals(ZoomEnhanceDetail.FAST, ZoomEnhance.autoDetail(flagship.copy(isLowRamDevice = true)))
        assertEquals(ZoomEnhanceDetail.FAST, ZoomEnhance.autoDetail(midRange.copy(cpuCores = 4)))
        // A declared media performance class counts even with less memory.
        assertEquals(ZoomEnhanceDetail.MAX, ZoomEnhance.autoDetail(midRange.copy(mediaPerformanceClass = 33)))
        assertEquals(ZoomEnhanceDetail.BALANCED, ZoomEnhance.autoDetail(midRange.copy(totalRamBytes = 4_500_000_000L, mediaPerformanceClass = 31)))
        // 12 GB without a performance class.
        assertEquals(ZoomEnhanceDetail.MAX, ZoomEnhance.autoDetail(midRange.copy(totalRamBytes = 11_200_000_000L)))
        val auto = ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.AUTO, ZoomEnhanceDenoise.MEDIUM, 100, midRange)!!
        assertEquals(ZoomEnhanceDetail.BALANCED, auto.detail)
    }

    @Test
    fun denoiseIsManualOrFollowsIso() {
        fun denoise(setting: ZoomEnhanceDenoise, iso: Int?) =
            ZoomEnhance.plan(4000, 3000, 10f, pixelRearStops, ZoomEnhanceDetail.FAST, setting, iso, flagship)!!.denoise
        assertEquals(0f, denoise(ZoomEnhanceDenoise.LOW, 3200), 0.001f)
        assertEquals(0.25f, denoise(ZoomEnhanceDenoise.MEDIUM, 3200), 0.001f)
        assertEquals(0.5f, denoise(ZoomEnhanceDenoise.HIGH, 50), 0.001f)
        assertEquals(0.05f, denoise(ZoomEnhanceDenoise.AUTO, 100), 0.001f)
        assertEquals(0.25f, denoise(ZoomEnhanceDenoise.AUTO, 640), 0.001f)
        assertEquals(0.5f, denoise(ZoomEnhanceDenoise.AUTO, 1600), 0.001f)
        assertEquals(0.25f, denoise(ZoomEnhanceDenoise.AUTO, null), 0.001f)
    }
}
