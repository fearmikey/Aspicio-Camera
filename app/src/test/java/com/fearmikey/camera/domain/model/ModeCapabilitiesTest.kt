package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeCapabilitiesTest {

    private fun caps(
        mode: CameraMode,
        prefs: UserPreferences = UserPreferences(),
        front: Boolean = false,
        dark: Boolean = false,
        manualExposure: Boolean = false,
    ) = ModeCapabilities.forMode(mode, front, prefs, dark, manualExposure)

    @Test
    fun rearPhotoOffersEverything() {
        val c = caps(CameraMode.PHOTO)
        assertEquals(CapturePipeline.PHOTO, c.pipeline)
        assertEquals(LightMode.entries.toList(), c.lightModes)
        assertTrue(c.showsResolutionChip)
        assertTrue(c.showsMacro)
        assertTrue(c.supportsTimer)
        assertTrue(c.supportsQuickTake)
        assertTrue(c.supportsManualControls)
        assertTrue(c.offersAdjustments)
        assertFalse(c.supportsSlowMotionSpeed)
        assertFalse(c.supportsVideoSnapshot)
    }

    @Test
    fun rawJpegIsASingleCamera2StillWithoutFlashOrResolutionChip() {
        val c = caps(CameraMode.PHOTO, UserPreferences(saveMode = ImageSaveMode.RAW_JPEG, hdrPhoto = true, lightMode = LightMode.FLASH))
        assertEquals(CapturePipeline.RAW_STILL, c.pipeline)
        assertTrue(c.lightModes.isEmpty())
        assertNull(c.effectiveLightMode)
        assertFalse(c.showsResolutionChip)
        assertTrue(c.supportsManualControls)
    }

    @Test
    fun autoNightTakesDarkPhotosButNotWithManualExposure() {
        val prefs = UserPreferences(lightMode = LightMode.AUTO_NIGHT_SIGHT)
        assertEquals(CapturePipeline.PHOTO, caps(CameraMode.PHOTO, prefs).pipeline)
        val dark = caps(CameraMode.PHOTO, prefs, dark = true)
        assertEquals(CapturePipeline.NIGHT, dark.pipeline)
        assertTrue(dark.autoNightActive)
        // Controls don't depend on the live scene.
        assertTrue(dark.showsResolutionChip)
        assertTrue(dark.supportsManualControls)
        assertEquals(CapturePipeline.PHOTO, caps(CameraMode.PHOTO, prefs, dark = true, manualExposure = true).pipeline)
    }

    @Test
    fun autoNightIsTheDefault() {
        assertEquals(LightMode.AUTO_NIGHT_SIGHT, UserPreferences().lightMode)
        assertEquals(FlashMode.OFF, UserPreferences().effectiveFlashMode)
        assertEquals(CapturePipeline.PHOTO, caps(CameraMode.PHOTO).pipeline)
        assertTrue(caps(CameraMode.PHOTO, dark = true).autoNightActive)
    }

    @Test
    fun autoNightBeatsHdrInTheDark() {
        val prefs = UserPreferences(lightMode = LightMode.AUTO_NIGHT_SIGHT, hdrPhoto = true)
        assertEquals(CapturePipeline.HDR, caps(CameraMode.PHOTO, prefs).pipeline)
        assertEquals(CapturePipeline.NIGHT, caps(CameraMode.PHOTO, prefs, dark = true).pipeline)
    }

    @Test
    fun hdrHidesResolutionChipAndManualControlsButKeepsFlash() {
        val c = caps(CameraMode.PHOTO, UserPreferences(hdrPhoto = true))
        assertEquals(CapturePipeline.HDR, c.pipeline)
        assertFalse(c.showsResolutionChip)
        assertFalse(c.supportsManualControls)
        assertFalse(c.offersAdjustments)
        assertEquals(LightMode.entries.toList(), c.lightModes)
        assertFalse(c.hdrPausedByFlash)
    }

    @Test
    fun flashWinsOverHdrBecauseOnlyCameraXFiresIt() {
        for (light in listOf(LightMode.AUTO_FLASH, LightMode.FLASH, LightMode.TORCH)) {
            val c = caps(CameraMode.PHOTO, UserPreferences(hdrPhoto = true, lightMode = light))
            assertEquals(CapturePipeline.PHOTO, c.pipeline)
            assertTrue(c.hdrPausedByFlash)
            assertTrue(c.supportsManualControls)
        }
    }

    @Test
    fun frontPhotoIgnoresRearOnlyOptions() {
        val c = caps(CameraMode.PHOTO, UserPreferences(hdrPhoto = true, saveMode = ImageSaveMode.RAW_JPEG), front = true)
        assertEquals(CapturePipeline.PHOTO, c.pipeline)
        assertTrue(c.lightModes.isEmpty())
        assertFalse(c.showsResolutionChip)
        assertFalse(c.showsPhotoOutputSettings)
        assertFalse(c.showsMacro)
    }

    @Test
    fun portraitHasNoAutoNight() {
        val c = caps(CameraMode.PORTRAIT, UserPreferences(lightMode = LightMode.AUTO_NIGHT_SIGHT))
        assertEquals(listOf(LightMode.NONE, LightMode.AUTO_FLASH, LightMode.FLASH, LightMode.TORCH), c.lightModes)
        assertEquals(LightMode.NONE, c.effectiveLightMode)
        assertEquals(LightMode.AUTO_FLASH, c.nextLightMode())
        assertFalse(c.autoNightActive)
        assertTrue(c.supportsQuickTake)
        assertTrue(c.supportsManualControls)
    }

    @Test
    fun photoFlashCycleWraps() {
        val c = caps(CameraMode.PHOTO, UserPreferences(lightMode = LightMode.FLASH))
        assertEquals(LightMode.TORCH, c.nextLightMode())
        assertEquals(LightMode.NONE, caps(CameraMode.PHOTO, UserPreferences(lightMode = LightMode.TORCH)).nextLightMode())
    }

    private val torch = UserPreferences(lightMode = LightMode.TORCH)

    @Test
    fun torchIsTheLastChoiceAndLightsOnlyTheModesThatOfferIt() {
        for (mode in CameraMode.entries) {
            val c = caps(mode, torch)
            when (mode) {
                CameraMode.PHOTO, CameraMode.PORTRAIT, CameraMode.SCAN -> {
                    assertEquals(mode.name, LightMode.TORCH, c.lightModes.last())
                    assertEquals(mode.name, LightMode.TORCH, c.effectiveLightMode)
                    assertTrue(mode.name, c.torchOn)
                }
                // Carried over from a photo mode it is the video modes' On.
                CameraMode.VIDEO, CameraMode.SLOW_MO, CameraMode.TIME_LAPSE -> {
                    assertEquals(mode.name, listOf(LightMode.NONE, LightMode.FLASH), c.lightModes)
                    assertEquals(mode.name, LightMode.FLASH, c.effectiveLightMode)
                    assertEquals(mode.name, LightMode.NONE, c.nextLightMode())
                    assertTrue(mode.name, c.torchOn)
                }
                else -> {
                    assertNull(mode.name, c.effectiveLightMode)
                    assertFalse(mode.name, c.torchOn)
                }
            }
            assertFalse(mode.name, caps(mode, torch, front = true).torchOn)
        }
        assertFalse(caps(CameraMode.PHOTO, torch.copy(saveMode = ImageSaveMode.RAW_JPEG)).torchOn)
    }

    @Test
    fun torchDoesNotFireTheFlashOrRunAutoNight() {
        assertEquals(FlashMode.OFF, torch.effectiveFlashMode)
        val dark = caps(CameraMode.PHOTO, torch, dark = true)
        assertEquals(CapturePipeline.PHOTO, dark.pipeline)
        assertFalse(dark.autoNightActive)
        assertTrue(dark.zoomEnhanceApplies)
    }

    @Test
    fun otherFlashChoicesLightOnlyTheVideoModes() {
        for (light in LightMode.entries - LightMode.TORCH) {
            val prefs = UserPreferences(lightMode = light)
            assertFalse(light.name, caps(CameraMode.PHOTO, prefs).torchOn)
            assertFalse(light.name, caps(CameraMode.PORTRAIT, prefs).torchOn)
            assertEquals(light.name, light == LightMode.FLASH, caps(CameraMode.VIDEO, prefs).torchOn)
            assertEquals(light.name, light == LightMode.FLASH, prefs.videoLightOn)
            assertEquals(light, light.stored)
        }
    }

    @Test
    fun torchIsNeverStored() {
        assertEquals(LightMode.NONE, LightMode.TORCH.stored)
    }

    @Test
    fun torchNeedsAFlashUnit() {
        for (mode in listOf(CameraMode.PHOTO, CameraMode.PORTRAIT, CameraMode.SCAN)) {
            val c = ModeCapabilities.forMode(mode, false, torch, hasFlashUnit = false)
            assertEquals(caps(mode).lightModes - LightMode.TORCH, c.lightModes)
            assertEquals(LightMode.NONE, c.effectiveLightMode)
            assertFalse(c.torchOn)
        }
    }

    @Test
    fun videoFlashIsATorch() {
        val c = caps(CameraMode.VIDEO, UserPreferences(lightMode = LightMode.AUTO_FLASH))
        assertTrue(c.flashIsTorch)
        assertEquals(listOf(LightMode.NONE, LightMode.FLASH), c.lightModes)
        assertEquals(LightMode.NONE, c.effectiveLightMode)
        assertEquals(LightMode.FLASH, c.nextLightMode())
        assertTrue(c.supportsVideoSnapshot)
        assertTrue(c.supportsZoomWhileRecording)
        assertTrue(c.showsVideoQualitySettings)
        assertFalse(c.supportsTimer)
    }

    @Test
    fun camera2VideoModesFixZoomAndHaveNoSnapshotsOrManualControls() {
        for (mode in listOf(CameraMode.SLOW_MO, CameraMode.TIME_LAPSE)) {
            val c = caps(mode)
            assertTrue(c.pipeline.usesCamera2)
            assertFalse(c.supportsVideoSnapshot)
            assertFalse(c.supportsZoomWhileRecording)
            assertFalse(c.supportsManualControls)
            // Exposure compensation still applies: the adjustments row opens (without ISO etc.).
            assertTrue(c.offersAdjustments)
            assertEquals(mode == CameraMode.SLOW_MO, c.supportsSlowMotionSpeed)
            assertFalse(c.supportsQuickTake)
            assertFalse(c.showsVideoQualitySettings)
            assertTrue(c.flashIsTorch)
        }
    }

    @Test
    fun multiFrameModesHaveNoFlashOrManualControlsAndReportProgress() {
        for (mode in listOf(CameraMode.NIGHT_SIGHT, CameraMode.LONG_EXPOSURE)) {
            val c = caps(mode, UserPreferences(lightMode = LightMode.FLASH))
            assertTrue(c.lightModes.isEmpty())
            assertFalse(c.supportsManualControls)
            assertFalse(c.supportsQuickTake)
            assertTrue(c.supportsTimer)
            assertTrue(c.pipeline.reportsProgress)
            // Night shows its hold-still viewfinder UI; Long exposure the full-screen overlay.
            assertEquals(mode == CameraMode.NIGHT_SIGHT, c.pipeline.showsHoldStillUi)
            assertEquals(mode == CameraMode.LONG_EXPOSURE, c.pipeline.showsProcessingOverlay)
            assertFalse(c.showsResolutionChip)
        }
    }

    @Test
    fun panoramaHasNoTimerFlashOrManualControls() {
        val c = caps(CameraMode.PANORAMA, UserPreferences(timer = TimerMode.SEC_3, lightMode = LightMode.FLASH))
        assertFalse(c.supportsTimer)
        assertTrue(c.lightModes.isEmpty())
        assertFalse(c.supportsManualControls)
        assertFalse(c.offersAdjustments)
        assertFalse(c.supportsQuickTake)
    }

    @Test
    fun zoomEnhanceOnlyAppliesToTheRear12MpPhoto() {
        assertTrue(caps(CameraMode.PHOTO).showsZoomEnhance)
        assertTrue(caps(CameraMode.PHOTO).zoomEnhanceApplies)
        assertFalse(caps(CameraMode.PHOTO, front = true).showsZoomEnhance)
        assertFalse(caps(CameraMode.PHOTO, front = true).zoomEnhanceApplies)
        assertFalse(caps(CameraMode.PORTRAIT).showsZoomEnhance)
        val full = caps(CameraMode.PHOTO, UserPreferences(resolution = ResolutionMode.MP_50))
        assertTrue(full.showsZoomEnhance)
        assertFalse(full.zoomEnhanceApplies)
        assertFalse(caps(CameraMode.PHOTO, UserPreferences(saveMode = ImageSaveMode.RAW_JPEG)).zoomEnhanceApplies)
        assertFalse(caps(CameraMode.PHOTO, UserPreferences(hdrPhoto = true, lightMode = LightMode.NONE)).zoomEnhanceApplies)
        // Auto Night only takes over in the dark; the switch doesn't flicker with the light.
        assertTrue(caps(CameraMode.PHOTO, UserPreferences(lightMode = LightMode.AUTO_NIGHT_SIGHT), dark = true).zoomEnhanceApplies)
        // A phone that failed the setup's check doesn't get the switch at all.
        val failed = caps(CameraMode.PHOTO, UserPreferences(zoomEnhance = true, zoomEnhanceSupport = FeatureSupport.UNAVAILABLE))
        assertFalse(failed.showsZoomEnhance)
        assertFalse(failed.zoomEnhanceApplies)
        assertTrue(caps(CameraMode.PHOTO, UserPreferences(zoomEnhanceSupport = FeatureSupport.AVAILABLE)).showsZoomEnhance)
    }

    @Test
    fun videoOnALensWithoutCameraXProfilesRecordsLikeTimeLapse() {
        val cameraX = caps(CameraMode.VIDEO)
        assertTrue(cameraX.supportsVideoSnapshot)
        assertTrue(cameraX.supportsZoomWhileRecording)
        assertTrue(cameraX.supportsManualControls)
        val camera2 = ModeCapabilities.forMode(CameraMode.VIDEO, false, UserPreferences(), videoViaCamera2 = true)
        assertEquals(CapturePipeline.VIDEO, camera2.pipeline)
        assertFalse(camera2.supportsVideoSnapshot)
        assertFalse(camera2.supportsZoomWhileRecording)
        assertFalse(camera2.supportsManualControls)
        assertTrue(camera2.offersAdjustments) // exposure compensation still applies
        assertTrue(camera2.showsVideoQualitySettings)
        // Only Video is affected: photo modes on that lens keep everything.
        val photo = ModeCapabilities.forMode(CameraMode.PHOTO, false, UserPreferences(), videoViaCamera2 = true)
        assertEquals(caps(CameraMode.PHOTO), photo)
    }

    @Test
    fun micLevelIsOfferedForVideoWithSoundAndAppliesToCameraXRecordings() {
        val video = caps(CameraMode.VIDEO)
        assertTrue(video.showsMicLevel && video.micLevelApplies)
        val silent = caps(CameraMode.VIDEO, UserPreferences(recordAudio = false))
        assertFalse(silent.showsMicLevel || silent.micLevelApplies)
        // Shown, but off with a reason, on a lens that is recorded through Camera2.
        val camera2 = ModeCapabilities.forMode(CameraMode.VIDEO, false, UserPreferences(), videoViaCamera2 = true)
        assertTrue(camera2.showsMicLevel)
        assertFalse(camera2.micLevelApplies)
        for (mode in listOf(CameraMode.PHOTO, CameraMode.SLOW_MO, CameraMode.TIME_LAPSE)) assertFalse(caps(mode).showsMicLevel)
    }
}
