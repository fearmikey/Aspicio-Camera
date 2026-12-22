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
    fun standardIsOpticalOnlyWhenTheLensHasIt() {
        for (modes in listOf(withPreview, legacyOnly, offOnly, null)) {
            assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, VideoStabilizationPolicy.OPTICAL_ON), choose(VideoStabilization.STANDARD, modes))
        }
    }

    @Test
    fun standardWithoutOpticalIsSteady() {
        for (ois in listOf(withoutOis, null)) for (modes in listOf(withPreview, legacyOnly, offOnly, null)) for (sdk in listOf(32, 33, 37)) {
            assertEquals(choose(VideoStabilization.STEADY, modes, ois, sdk), choose(VideoStabilization.STANDARD, modes, ois, sdk))
        }
    }

    @Test
    fun steadyIsPreviewStabilizationWhenListedOnAndroid13Plus() {
        for (sdk in listOf(33, 37)) {
            assertEquals(choice(VideoStabilizationPolicy.MODE_PREVIEW_STABILIZATION, null), choose(VideoStabilization.STEADY, withPreview, sdk = sdk))
        }
        // Camera without preview stabilization, or Android 12: legacy stabilization.
        assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STEADY, legacyOnly))
        assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STEADY, withPreview, sdk = 32))
        assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STEADY, null))
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), choose(VideoStabilization.STEADY, offOnly))
    }

    @Test
    fun strongIsLegacyOnEvenWithPreviewStabilization() {
        for (modes in listOf(withPreview, legacyOnly, null)) {
            assertEquals(choice(VideoStabilizationPolicy.MODE_ON, null), choose(VideoStabilization.STRONG, modes))
        }
        assertEquals(choice(VideoStabilizationPolicy.MODE_OFF, null), choose(VideoStabilization.STRONG, offOnly))
    }

    @Test
    fun everySettingDiffersOnACameraWithEverything() {
        assertEquals(4, VideoStabilization.entries.map { choose(it, withPreview) }.toSet().size)
    }

    @Test
    fun logLineNamesTheChoice() {
        assertEquals(
            "Video stabilization: STANDARD -> electronic OFF, optical ON (camera lists electronic [OFF, ON], optical [OFF, ON])",
            VideoStabilizationPolicy.describe(VideoStabilization.STANDARD, legacyOnly, withOis, choose(VideoStabilization.STANDARD, legacyOnly)),
        )
        assertEquals(
            "Video stabilization: STRONG -> electronic ON, optical camera's choice (camera lists electronic nothing, optical nothing)",
            VideoStabilizationPolicy.describe(VideoStabilization.STRONG, null, null, choose(VideoStabilization.STRONG, null)),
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
        assertEquals(VideoStabilization.STEADY, VideoStabilization.fromStored("STEADY", false))
        assertEquals(VideoStabilization.OFF, VideoStabilization.fromStored("OFF", true))
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("STANDARD", false))
    }

    @Test
    fun unknownStoredModeFallsBackToTheLegacyMapping() {
        assertEquals(VideoStabilization.OFF, VideoStabilization.fromStored("BOGUS", false))
        assertEquals(VideoStabilization.STANDARD, VideoStabilization.fromStored("BOGUS", null))
    }
}
