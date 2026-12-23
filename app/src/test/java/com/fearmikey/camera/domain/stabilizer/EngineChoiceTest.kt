package com.fearmikey.camera.domain.stabilizer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    private val ms = 1_000_000L

    private fun tooMuch(exposureMs: Double, zoom: Float) = HandBlur().run { update((exposureMs * ms).toLong(), zoom); tooMuch!! }

    @Test fun `dim light rules it out only beyond 10x`() {
        for (zoom in listOf(0.5f, 1f, 5f, 10f)) assertFalse("dark at ${zoom}x", tooMuch(33.3, zoom))
        assertFalse("Photo exposes longer than a video can", tooMuch(120.0, 10f))
        assertFalse("daylight at 30x", tooMuch(3.4, 30f))
        assertTrue("dark at 15x", tooMuch(33.3, 15f))
        assertTrue("1/50 s at 20x", tooMuch(20.0, 20f))
    }

    @Test fun `unknown until the first exposure, then steady`() {
        val b = HandBlur()
        assertNull(b.tooMuch)
        assertTrue(b.update(3 * ms, 20f))
        assertEquals(false, b.tooMuch)
        // A short dark moment changes nothing.
        repeat(HandBlur.ENTER_RUNS - 1) { assertFalse(b.update(33 * ms, 20f)) }
        assertFalse(b.update(3 * ms, 20f))
        repeat(HandBlur.ENTER_RUNS - 1) { assertFalse(b.update(33 * ms, 20f)) }
        assertTrue(b.update(33 * ms, 20f))
        assertEquals(true, b.tooMuch)
        // Just under the limit isn't light enough to go back.
        repeat(20) { assertFalse(b.update(16 * ms, 20f)) }
        assertEquals(1, (1..20).count { b.update(5 * ms, 20f) })
        assertEquals(false, b.tooMuch)
    }
}
