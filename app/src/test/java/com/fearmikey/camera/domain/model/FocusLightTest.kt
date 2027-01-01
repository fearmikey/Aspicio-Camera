package com.fearmikey.camera.domain.model

import com.fearmikey.camera.domain.model.FocusLightSequence.Phase
import com.fearmikey.camera.domain.model.FocusLightSequence.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FocusLightTest {

    private fun offered(
        setting: FocusLightMode, light: LightMode, mode: CameraMode = CameraMode.PHOTO,
        front: Boolean = false, flashUnit: Boolean = true, raw: Boolean = false,
    ) = ModeCapabilities.forMode(
        mode, front,
        UserPreferences(focusLight = setting, lightMode = light, saveMode = if (raw) ImageSaveMode.RAW_JPEG else ImageSaveMode.JPEG),
        hasFlashUnit = flashUnit,
    ).focusLight

    @Test
    fun offByDefault() {
        assertEquals(FocusLightMode.OFF, UserPreferences().focusLight)
        for (light in LightMode.entries) assertFalse(light.name, offered(FocusLightMode.OFF, light))
    }

    @Test
    fun withFlash_needsFlashOnOrAuto() {
        val with = LightMode.entries.filter { offered(FocusLightMode.WITH_FLASH, it) }
        assertEquals(listOf(LightMode.AUTO_FLASH, LightMode.FLASH), with)
        // RAW + JPEG has no flash, whatever was set before.
        assertFalse(offered(FocusLightMode.WITH_FLASH, LightMode.FLASH, raw = true))
    }

    @Test
    fun always_ignoresTheFlashButNotATorchThatIsOnAlready() {
        val with = LightMode.entries.filter { offered(FocusLightMode.ALWAYS, it) }
        assertEquals(LightMode.entries - LightMode.TORCH, with)
        assertTrue(offered(FocusLightMode.ALWAYS, LightMode.NONE, raw = true))
    }

    @Test
    fun onlyPhotoAndPortraitOnARearCameraWithALight() {
        val modes = CameraMode.entries.filter { offered(FocusLightMode.ALWAYS, LightMode.FLASH, it) }
        assertEquals(setOf(CameraMode.PHOTO, CameraMode.PORTRAIT), modes.toSet())
        for (mode in modes) {
            assertFalse(offered(FocusLightMode.ALWAYS, LightMode.FLASH, mode, front = true))
            assertFalse(offered(FocusLightMode.ALWAYS, LightMode.FLASH, mode, flashUnit = false))
        }
    }

    @Test
    fun dark_asForAutoNightOrWhenTheCameraWantsItsFlash() {
        val room = NightExposure.Metered(33_000_000, 400, 100)
        val dark = NightExposure.Metered(66_000_000, 1600, 100)
        assertFalse(FocusLight.isDark(room, flashRequired = false))
        assertTrue(FocusLight.isDark(dark, flashRequired = false))
        assertTrue(FocusLight.isDark(room.copy(iso = 800, boost = 200), flashRequired = false))
        assertTrue(FocusLight.isDark(room, flashRequired = true))
        assertFalse(FocusLight.isDark(null, flashRequired = false))
    }

    private val run = FocusLightSequence()

    /** Frames 33 ms apart until something is to be done; the last frame's time is kept in [now]. */
    private var now = 0L
    private fun settledFrames(): List<Step> {
        repeat(20) {
            now += 33
            val steps = run.frame(asAsked = true, settled = true, nowMs = now)
            if (steps.isNotEmpty()) return steps
        }
        return emptyList()
    }

    private fun focusing() {
        assertEquals(listOf(Step.LIGHT_ON), run.start(now))
        assertEquals(listOf(Step.SCAN), settledFrames())
    }

    @Test
    fun lightThenFocusThenLightOffThenExposure() {
        focusing()
        assertTrue(run.lightOn)
        now += 700
        assertEquals(listOf(Step.LIGHT_OFF), run.scanDone(now))
        assertFalse(run.lightOn)
        assertEquals(Phase.SETTLING, run.phase)
        assertEquals(listOf(Step.SETTLED), settledFrames())
        assertEquals(Phase.IDLE, run.phase)
        assertEquals(emptyList<Step>(), run.tick(now + 60_000))
    }

    @Test
    fun exposureCountsOnlyFromFramesTakenWithoutTheLight() {
        focusing()
        run.scanDone(now)
        // Still lit, or still adjusting: neither is the scene's own exposure.
        repeat(8) { assertEquals(emptyList<Step>(), run.frame(asAsked = false, settled = true, nowMs = now)) }
        repeat(FocusLightSequence.SETTLED_FRAMES - 1) { assertEquals(emptyList<Step>(), run.frame(true, true, now)) }
        assertEquals(emptyList<Step>(), run.frame(asAsked = true, settled = false, nowMs = now))
        repeat(FocusLightSequence.SETTLED_FRAMES - 1) { assertEquals(emptyList<Step>(), run.frame(true, true, now)) }
        assertEquals(listOf(Step.SETTLED), run.frame(true, true, now))
    }

    @Test
    fun aCameraThatNeverSettlesOnlyCostsTime() {
        run.start(0)
        // The first lit frame comes late: exposure still gets its time from then on.
        run.frame(asAsked = false, settled = true, nowMs = 100)
        run.frame(asAsked = true, settled = false, nowMs = 1000)
        val adjusted = 1000 + FocusLightSequence.ADJUST_TO_LIGHT_MS
        assertEquals(emptyList<Step>(), run.tick(adjusted - 1))
        assertEquals(listOf(Step.SCAN), run.tick(adjusted))
        assertEquals(listOf(Step.LIGHT_OFF), run.scanDone(2000))
        run.frame(asAsked = true, settled = false, nowMs = 2100)
        val back = 2100 + FocusLightSequence.ADJUST_BACK_MS
        assertEquals(emptyList<Step>(), run.tick(back - 1))
        assertEquals(listOf(Step.SETTLED), run.tick(back))
    }

    @Test
    fun aCameraThatNeverShowsTheLightDoesntHangEither() {
        run.start(0)
        assertEquals(emptyList<Step>(), run.tick(FocusLightSequence.CHANGE_MAX_MS - 1))
        assertEquals(listOf(Step.SCAN), run.tick(FocusLightSequence.CHANGE_MAX_MS))
        run.scanDone(2000)
        assertEquals(emptyList<Step>(), run.tick(2000 + FocusLightSequence.CHANGE_MAX_MS - 1))
        assertEquals(listOf(Step.SETTLED), run.tick(2000 + FocusLightSequence.CHANGE_MAX_MS))
        assertTrue(FocusLightSequence.CHANGE_MAX_MS <= FocusLightSequence.SHUTTER_WAIT_MAX_MS)
    }

    @Test
    fun aScanWithoutAnEndTurnsTheLightOffAndFails() {
        focusing()
        val end = now + FocusLightSequence.SCAN_MAX_MS
        assertEquals(emptyList<Step>(), run.tick(end - 1))
        assertEquals(listOf(Step.LIGHT_OFF, Step.GIVE_UP), run.tick(end))
        assertFalse(run.lightOn)
        // The scan's own late answer changes nothing.
        assertEquals(emptyList<Step>(), run.scanDone(end + 10))
        assertEquals(Phase.SETTLING, run.phase)
    }

    @Test
    fun shutterTurnsTheLightOffAndStillWaitsForTheExposure() {
        // Before the scan: it runs without the light.
        run.start(0)
        assertEquals(listOf(Step.LIGHT_OFF, Step.SCAN), run.shutter(100))
        assertEquals(Phase.SETTLING, run.phase)
        assertEquals(emptyList<Step>(), run.shutter(150))
        // During the scan.
        focusing()
        assertEquals(listOf(Step.LIGHT_OFF), run.shutter(now))
        assertEquals(listOf(Step.SETTLED), settledFrames())
        assertEquals(emptyList<Step>(), run.shutter(now))
    }

    @Test
    fun aNewTapTurnsTheLightOffBeforeItsOwn() {
        focusing()
        assertEquals(listOf(Step.LIGHT_OFF), run.release(now))
        assertEquals(emptyList<Step>(), run.release(now))
        assertEquals(listOf(Step.LIGHT_ON), run.start(now))
        assertEquals(Phase.LIGHTING, run.phase)
        // The light's time counts from the new tap.
        now += FocusLightSequence.CHANGE_MAX_MS
        assertEquals(listOf(Step.SCAN), run.tick(now))
        assertEquals(emptyList<Step>(), run.tick(now + 1))
    }

    @Test
    fun leavingEndsItAtOnce() {
        focusing()
        assertEquals(listOf(Step.LIGHT_OFF), run.abort())
        assertEquals(Phase.IDLE, run.phase)
        assertEquals(emptyList<Step>(), run.abort())
        assertEquals(emptyList<Step>(), run.scanDone(now))
    }
}
