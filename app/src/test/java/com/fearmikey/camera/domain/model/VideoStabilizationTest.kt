package com.fearmikey.camera.domain.model

import android.hardware.camera2.CameraMetadata
import org.junit.Assert.assertEquals
import org.junit.Test

class VideoStabilizationTest {

    private val legacyOnly = intArrayOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
    private val withPreview = legacyOnly + CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
    private val offOnly = intArrayOf(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)

    private fun mode(setting: VideoStabilization, modes: IntArray?, sdk: Int = 35) =
        VideoStabilizationPolicy.camera2Mode(setting, modes, sdk)

    @Test
    fun constantsMatchCamera2() {
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF, VideoStabilizationPolicy.MODE_OFF)
        assertEquals(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON, VideoStabilizationPolicy.MODE_ON)
        assertEquals(
            CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION,
            VideoStabilizationPolicy.MODE_PREVIEW_STABILIZATION,
        )
    }

    @Test
    fun offIsAlwaysOff() {
        for (modes in listOf(null, offOnly, legacyOnly, withPreview)) {
            assertEquals(VideoStabilizationPolicy.MODE_OFF, mode(VideoStabilization.OFF, modes))
        }
    }

    @Test
    fun standardUsesPreviewStabilizationWhenListedOnAndroid13Plus() {
        assertEquals(VideoStabilizationPolicy.MODE_PREVIEW_STABILIZATION, mode(VideoStabilization.STANDARD, withPreview, sdk = 33))
        assertEquals(VideoStabilizationPolicy.MODE_PREVIEW_STABILIZATION, mode(VideoStabilization.STANDARD, withPreview, sdk = 37))
    }

    @Test
    fun standardFallsBackToLegacyOn() {
        // Camera without preview stabilization, or Android 12.
        assertEquals(VideoStabilizationPolicy.MODE_ON, mode(VideoStabilization.STANDARD, legacyOnly))
        assertEquals(VideoStabilizationPolicy.MODE_ON, mode(VideoStabilization.STANDARD, withPreview, sdk = 32))
        // Unknown modes keep the old behavior.
        assertEquals(VideoStabilizationPolicy.MODE_ON, mode(VideoStabilization.STANDARD, null))
        // Nothing but OFF listed (e.g. the emulator's virtual camera).
        assertEquals(VideoStabilizationPolicy.MODE_OFF, mode(VideoStabilization.STANDARD, offOnly))
    }

    @Test
    fun strongIsLegacyOnEvenWithPreviewStabilization() {
        assertEquals(VideoStabilizationPolicy.MODE_ON, mode(VideoStabilization.STRONG, withPreview))
        assertEquals(VideoStabilizationPolicy.MODE_ON, mode(VideoStabilization.STRONG, legacyOnly))
        assertEquals(VideoStabilizationPolicy.MODE_ON, mode(VideoStabilization.STRONG, null))
        assertEquals(VideoStabilizationPolicy.MODE_OFF, mode(VideoStabilization.STRONG, offOnly))
    }

    @Test
    fun smoothPanIsStandardWhereItCannotRun() {
        for (modes in listOf(null, offOnly, legacyOnly, withPreview)) {
            assertEquals(mode(VideoStabilization.STANDARD, modes), mode(VideoStabilization.SMOOTH_PAN, modes))
        }
    }

    @Test
    fun describeNamesSettingModeAndList() {
        assertEquals(
            "Video stabilization: STANDARD -> ON (camera lists [OFF, ON])",
            VideoStabilizationPolicy.describe(VideoStabilization.STANDARD, legacyOnly, VideoStabilizationPolicy.MODE_ON),
        )
        assertEquals(
            "Video stabilization: STRONG -> ON (camera lists nothing)",
            VideoStabilizationPolicy.describe(VideoStabilization.STRONG, null, VideoStabilizationPolicy.MODE_ON),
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
        assertEquals(VideoStabilization.OFF, VideoStabilization.fromStored("OFF", true))
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("STANDARD", false))
    }

    @Test
    fun unknownStoredModeFallsBackToTheLegacyMapping() {
        assertEquals(VideoStabilization.OFF, VideoStabilization.fromStored("BOGUS", false))
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("BOGUS", null))
    }
}
