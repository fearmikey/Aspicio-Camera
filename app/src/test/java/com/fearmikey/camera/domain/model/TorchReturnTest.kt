package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class TorchReturnTest {

    private val order = ModeCapabilities.forMode(CameraMode.PHOTO, false, UserPreferences()).lightModes

    /** Taps the flash button from [start] until [end] shows, and returns what is stored then. */
    private fun TorchReturn.tap(start: LightMode, end: LightMode): LightMode {
        var mode = start
        var stored = start
        do {
            val next = order[(order.indexOf(mode) + 1) % order.size]
            stored = onTap(mode, next)
            mode = next
        } while (mode != end)
        return stored
    }

    @Test
    fun tappingToTorchKeepsTheSettingTheTapsBeganWith() {
        for (start in LightMode.entries - LightMode.TORCH) {
            assertEquals(start, TorchReturn().tap(start, LightMode.TORCH))
        }
    }

    @Test
    fun tappingPastTorchStoresWhatWasChosen() {
        val r = TorchReturn()
        r.tap(LightMode.AUTO_NIGHT_SIGHT, LightMode.TORCH)
        assertEquals(LightMode.NONE, r.tap(LightMode.TORCH, LightMode.NONE))
        assertEquals(LightMode.AUTO_FLASH, r.tap(LightMode.NONE, LightMode.AUTO_FLASH))
    }

    @Test
    fun aPhotoMakesTheSettingTheOneInUse() {
        val r = TorchReturn()
        r.tap(LightMode.AUTO_NIGHT_SIGHT, LightMode.FLASH)
        r.onPhoto(LightMode.FLASH)
        assertEquals(LightMode.FLASH, r.tap(LightMode.FLASH, LightMode.TORCH))
    }

    @Test
    fun aPhotoWithTorchKeepsTheSettingFromBefore() {
        val r = TorchReturn()
        r.tap(LightMode.AUTO_NIGHT_SIGHT, LightMode.TORCH)
        r.onPhoto(LightMode.TORCH)
        // Once around, back to Torch.
        assertEquals(LightMode.AUTO_NIGHT_SIGHT, r.tap(LightMode.TORCH, LightMode.TORCH))
    }

    @Test
    fun pickingTorchFromTheListKeepsTheSettingShownThere() {
        val r = TorchReturn()
        r.tap(LightMode.AUTO_NIGHT_SIGHT, LightMode.AUTO_FLASH)
        assertEquals(LightMode.AUTO_FLASH, r.onPick(LightMode.AUTO_FLASH, LightMode.TORCH))
        assertEquals(LightMode.AUTO_FLASH, r.onPick(LightMode.TORCH, LightMode.TORCH))
        assertEquals(LightMode.FLASH, r.onPick(LightMode.TORCH, LightMode.FLASH))
        // Picked from the list: that is the setting in use now.
        assertEquals(LightMode.FLASH, r.tap(LightMode.FLASH, LightMode.TORCH))
    }

    @Test
    fun leavingTheAppStartsOver() {
        val r = TorchReturn()
        r.tap(LightMode.AUTO_NIGHT_SIGHT, LightMode.FLASH)
        r.onEnd()
        assertEquals(LightMode.FLASH, r.tap(LightMode.FLASH, LightMode.TORCH))
    }
}
