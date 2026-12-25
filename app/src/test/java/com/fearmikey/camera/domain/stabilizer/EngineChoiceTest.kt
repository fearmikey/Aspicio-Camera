package com.fearmikey.camera.domain.stabilizer

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** When Standard records with the app's stabilizer and when with the phone's. */
class EngineChoiceTest {
    private val good = AppStabilizerPolicy.Request(standard = true, frontCamera = false, fullHd = true, fps = null, hdr = false)
    private val phone = AppStabilizerPolicy.Device(gyro = true, sharedClock = true, opticalModes = intArrayOf(0, 1), gyroOffsetKnown = true)

    @Test fun `Standard at 1080p and up to 30 fps on the back camera`() {
        assertNull(AppStabilizerPolicy.refusal(good))
        assertNull(AppStabilizerPolicy.refusal(good.copy(fps = 30)))
        for (r in listOf(good.copy(standard = false), good.copy(frontCamera = true), good.copy(fullHd = false), good.copy(fps = 60), good.copy(hdr = true))) {
            assertNotNull("$r", AppStabilizerPolicy.refusal(r))
        }
    }

    @Test fun `facts about the phone, not its name`() {
        assertNull(AppStabilizerPolicy.refusal(phone))
        assertNull("no optical stabilization at all", AppStabilizerPolicy.refusal(phone.copy(opticalModes = null)))
        assertNotNull(AppStabilizerPolicy.refusal(phone.copy(gyro = false)))
        assertNotNull(AppStabilizerPolicy.refusal(phone.copy(sharedClock = false)))
        assertNotNull(AppStabilizerPolicy.refusal(phone.copy(opticalModes = intArrayOf(1))))
        assertNotNull("offset never measured", AppStabilizerPolicy.refusal(phone.copy(gyroOffsetKnown = false)))
    }
}
