package com.fearmikey.camera.domain.model

import android.hardware.camera2.CameraMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoStabilizationTest {

    private val legacyOnly = intArrayOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
    private val withPreview = legacyOnly + CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
    private val offOnly = intArrayOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)

    private val withOis = intArrayOf(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
    private val withoutOis = intArrayOf(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)

    private fun choose(setting: VideoStabilization, modes: IntArray?, ois: IntArray? = withOis, sdk: Int = 35) =
        VideoStabilizationPolicy.choose(setting, modes, ois, sdk)

    private fun choice(video: Int, optical: Int?) = VideoStabilizationPolicy.Choice(video, optical)

    @Test
    fun constantsMatchCamera2() {
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, VideoStabilizationPolicy.MODE_OFF)
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, VideoStabilizationPolicy.MODE_ON)
        assertEquals(
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION,
            VideoStabilizationPolicy.MODE_PREVIEW_STABILIZATION,
        )
        assertEquals(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF, VideoStabilizationPolicy.OPTICAL_OFF)
        assertEquals(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON, VideoStabilizationPolicy.OPTICAL_ON)
    }

    @Test
    fun offTurnsBothStabilizersOff() {
        for (modes in listOf(withPreview, legacyOnly, offOnly, null)) {
            assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, VideoStabilizationPolicy.OPTICAL_OFF), choose(VideoStabilization.OFF, modes))
        }
        // Nothing to switch without optical stabilization (or when it can't be turned off).
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), choose(VideoStabilization.OFF, withPreview, ois = null))
        assertEquals(
            choice(VideoStabilizationPolicy.MODE_OFF, null),
            choose(VideoStabilization.OFF, withPreview, ois = intArrayOf(VideoStabilizationPolicy.OPTICAL_ON)),
        )
    }

    @Test
    fun photosUseOnlyTheOpticalOne() {
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, VideoStabilizationPolicy.OPTICAL_ON), VideoStabilizationPolicy.forPhoto(withOis))
        // A lens without it: nothing to switch on, and still no electronic stabilization.
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), VideoStabilizationPolicy.forPhoto(withoutOis))
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), VideoStabilizationPolicy.forPhoto(null))
    }

    @Test
    fun onlyHandheldPhotoModesUseThePhotoChoice() {
        assertEquals(
            setOf(CameraMode.PHOTO, CameraMode.PORTRAIT, CameraMode.NIGHT_SIGHT, CameraMode.LONG_EXPOSURE),
            CameraMode.entries.filter(VideoStabilizationPolicy::appliesToPhotosIn).toSet(),
        )
    }

    @Test
    fun standardIsPreviewStabilizationWhenListedOnAndroid13Plus() {
        // Whether the lens has optical stabilization makes no difference.
        for (ois in listOf(withOis, withoutOis, null)) {
            for (sdk in listOf(33, 37)) {
                assertEquals(choice(VideoStabilizationPolicy.MODE_PREVIEW_STABILIZATION, null), choose(VideoStabilization.STANDARD, withPreview, ois, sdk))
            }
            // Camera without preview stabilization, or Android 12: legacy stabilization.
            assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STANDARD, legacyOnly, ois))
            assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STANDARD, withPreview, ois, sdk = 32))
            assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STANDARD, null, ois))
            assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), choose(VideoStabilization.STANDARD, offOnly, ois))
        }
    }

    private fun forZoom(
        setting: VideoStabilization, zoom: Float, strongNow: Boolean = false, modes: IntArray? = withPreview, guaranteed: Boolean = true,
    ) = VideoStabilizationPolicy.forZoom(setting, zoom, strongNow, modes, guaranteed)

    @Test
    fun standardBecomesStrongForFarZoom() {
        for (zoom in listOf(0.5f, 1f, 2f, 5f, 6.9f)) assertEquals("$zoom", VideoStabilization.STANDARD, forZoom(VideoStabilization.STANDARD, zoom))
        for (zoom in listOf(7f, 10f, 30f)) assertEquals("$zoom", VideoStabilization.STRONG, forZoom(VideoStabilization.STANDARD, zoom))
        // Near the limit it stays what it is; both 5x and 10x are clear of that range.
        assertEquals(VideoStabilization.STRONG, forZoom(VideoStabilization.STANDARD, 6.5f, strongNow = true))
        assertEquals(VideoStabilization.STANDARD, forZoom(VideoStabilization.STANDARD, 6.5f, strongNow = false))
        assertEquals(VideoStabilization.STANDARD, forZoom(VideoStabilization.STANDARD, 5f, strongNow = true))
    }

    @Test
    fun offAndStrongStayAsChosenAtEveryZoom() {
        for (zoom in listOf(0.5f, 5f, 10f, 30f)) for (now in listOf(true, false)) {
            assertEquals(VideoStabilization.OFF, forZoom(VideoStabilization.OFF, zoom, now))
            assertEquals(VideoStabilization.STRONG, forZoom(VideoStabilization.STRONG, zoom, now))
        }
    }

    @Test
    fun farZoomKeepsStandardWhereStrongIsNotSureToWork() {
        // The camera doesn't list ON, its modes are unknown, or the clip is 4K or 60 fps.
        val previewOnly = intArrayOf(VideoStabilizationPolicy.MODE_OFF, VideoStabilizationPolicy.MODE_PREVIEW_STABILIZATION)
        for (modes in listOf(previewOnly, offOnly, null)) {
            assertEquals(VideoStabilization.STANDARD, forZoom(VideoStabilization.STANDARD, 10f, modes = modes))
        }
        assertEquals(VideoStabilization.STANDARD, forZoom(VideoStabilization.STANDARD, 10f, guaranteed = false))
    }

    @Test
    fun strongIsLegacyOnEvenWithPreviewStabilization() {
        for (modes in listOf(withPreview, legacyOnly, null)) {
            assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STRONG, modes))
        }
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), choose(VideoStabilization.STRONG, offOnly))
    }

    @Test
    fun theAppsOwnStabilizerTurnsTheCamerasOff() {
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, VideoStabilizationPolicy.OPTICAL_OFF), VideoStabilizationPolicy.forOwn(intArrayOf(0, 1)))
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), VideoStabilizationPolicy.forOwn(null))
    }

    @Test
    fun aStoredSmoothPanIsStandardNow() {
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("SMOOTH_PAN", null))
        assertEquals("the old switch doesn't count", VideoStabilization.STANDARD, VideoStabilization.fromStored("SMOOTH_PAN", false))
    }

    @Test
    fun everySettingDiffersOnACameraWithEverything() {
        assertEquals(3, VideoStabilization.entries.map { choose(it, withPreview) }.toSet().size)
    }

    @Test
    fun logLineNamesTheChoice() {
        assertEquals(
            "Video stabilization: STANDARD -> electronic ON, optical camera's choice (camera lists electronic [OFF, ON], optical [OFF, ON])",
            VideoStabilizationPolicy.describe("STANDARD", legacyOnly, withOis, choose(VideoStabilization.STANDARD, legacyOnly)),
        )
        assertEquals("electronic PREVIEW_STABILIZATION, optical ON", VideoStabilizationPolicy.describeReported(2, 1))
        assertEquals("electronic OFF, optical not reported", VideoStabilizationPolicy.describeReported(0, null))
        assertEquals(
            "Video stabilization: STRONG -> electronic ON, optical camera's choice (camera lists electronic nothing, optical nothing)",
            VideoStabilizationPolicy.describe("STRONG", null, null, choose(VideoStabilization.STRONG, null)),
        )
    }

    @Test
    fun legacyBooleanMigrates() {
        // Never set (new install or never touched): Standard.
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored(null, null))
        // The old toggle on -> Standard, off -> Off.
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored(null, true))
        assertEquals(VideoStabilization.OFF, VideoStabilization.fromStored(null, false))
    }

    @Test
    fun storedModeWinsOverLegacyBoolean() {
        assertEquals(VideoStabilization.STRONG, VideoStabilization.fromStored("STRONG", false))
        // Test builds after 1.4.0 stored today's Standard as STEADY.
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("STEADY", false))
        assertEquals(VideoStabilization.OFF, VideoStabilization.fromStored("OFF", true))
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("STANDARD", false))
    }

    @Test
    fun unknownStoredModeFallsBackToTheLegacyMapping() {
        assertEquals(VideoStabilization.OFF, VideoStabilization.fromStored("BOGUS", false))
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("BOGUS", null))
    }
}
