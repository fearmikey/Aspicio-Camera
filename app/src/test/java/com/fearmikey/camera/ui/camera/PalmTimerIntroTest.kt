package com.fearmikey.camera.ui.camera

import com.fearmikey.camera.domain.model.CameraMode
import com.fearmikey.camera.domain.model.UserPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PalmTimerIntroTest {

    private val on = UserPreferences(gestureTrigger = true)
    private val selfie = CameraUiState(userPreferences = on, preferencesLoaded = true, isFrontCamera = true)

    @Test
    fun showsOnTheFrontCameraWithThePalmTimerOn() {
        assertTrue(selfie.showsPalmTimerIntro)
        assertTrue(selfie.copy(currentMode = CameraMode.PORTRAIT).showsPalmTimerIntro)
    }

    @Test
    fun notOnTheRearCameraOrWithThePalmTimerOff() {
        assertFalse(selfie.copy(isFrontCamera = false).showsPalmTimerIntro)
        assertFalse(selfie.copy(userPreferences = UserPreferences()).showsPalmTimerIntro)
    }

    @Test
    fun onlyOnce() {
        assertFalse(selfie.copy(userPreferences = on.copy(palmTimerIntroSeen = true)).showsPalmTimerIntro)
    }

    @Test
    fun notBeforeTheStoredSettingsAreRead() {
        assertFalse(selfie.copy(preferencesLoaded = false).showsPalmTimerIntro)
    }

    @Test
    fun notInModesWithoutATimer() {
        assertFalse(selfie.copy(currentMode = CameraMode.VIDEO).showsPalmTimerIntro)
        assertFalse(selfie.copy(currentMode = CameraMode.PANORAMA).showsPalmTimerIntro)
    }

    @Test
    fun waitsWhileSomethingElseGoesOn() {
        assertFalse(selfie.copy(timerCountdown = 3).showsPalmTimerIntro)
        assertFalse(selfie.copy(isProcessing = true).showsPalmTimerIntro)
        assertFalse(selfie.copy(showSettingsSheet = true).showsPalmTimerIntro)
        assertFalse(selfie.copy(codeSheet = emptyList()).showsPalmTimerIntro)
    }
}
