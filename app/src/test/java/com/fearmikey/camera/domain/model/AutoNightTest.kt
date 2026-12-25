package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exposures are from photos taken with a Pixel 10 Pro XL, with this app and with Pixel Camera. */
class AutoNightTest {

    private var now = 10_000L
    private var zoomedAt = 0L

    private fun AutoNight.see(exposureNs: Long, iso: Int, boost: Int = 100, times: Int = 6): Int {
        var changes = 0
        repeat(times) {
            now += 500
            if (update(exposureNs, iso, boost, now, zoomedAt)) changes++
        }
        return changes
    }

    private fun zoom() {
        zoomedAt = now
    }

    // A daylight room at 1x: Pixel Camera took an ordinary photo.
    private fun AutoNight.dayRoom() = see(125_000_000L, 155)
    // The room next to it through the 5x telephoto: Pixel Camera used Night.
    private fun AutoNight.dimRoom5x() = see(34_100_000L, 3197)

    @Test
    fun theDaylightRoomIsAnOrdinaryPhoto() {
        val night = AutoNight()
        assertEquals(0, night.dayRoom())
        night.see(41_700_000L, 376) // as Pixel Camera exposed it
        assertFalse(night.dark)
    }

    @Test
    fun whatPixelCameraTookAsNightIsDark() {
        for ((exposure, iso, boost) in listOf(
            Triple(34_100_000L, 3197, 100), // 5x telephoto
            Triple(40_600_000L, 2249, 100), // the same, by Pixel Camera
            Triple(66_778_019L, 1056, 191), // the viewfinder's values, 8 minutes later
            Triple(64_100_000L, 951, 100), // 1x, a room lit by a lamp
            Triple(491_700_000L, 3360, 100), // 5x, a dark room
        )) {
            val night = AutoNight()
            assertEquals("$exposure ns ISO $iso", 1, night.see(exposure, iso, boost))
            assertTrue(night.dark)
        }
    }

    @Test
    fun zoomingBackOutToTheDaylightRoomEndsNight() {
        // The owner's test: 1x, 5x (Night), back to 1x, where the viewfinder needed 20 to 40.
        for (iso in listOf(155, 200, 260, 310)) {
            val night = AutoNight()
            night.see(125_000_000L, iso)
            assertFalse(night.dark)
            zoom()
            night.dimRoom5x()
            assertTrue(night.dark)
            zoom()
            assertEquals("ISO $iso", 1, night.see(125_000_000L, iso))
            assertFalse(night.dark)
        }
    }

    @Test
    fun withoutZoomingTheDaylightRoomEndsNightToo() {
        val night = AutoNight()
        night.see(125_000_000L, 1000)
        assertTrue(night.dark)
        assertEquals(1, night.dayRoom())
        assertFalse(night.dark)
    }

    @Test
    fun lightAtTheThresholdDoesNotFlicker() {
        val night = AutoNight()
        var changes = 0
        // 32 to 42 ISO-seconds, back and forth.
        repeat(40) { changes += night.see(100_000_000L, if (it % 2 == 0) 420 else 320, times = 3) }
        assertEquals(1, changes)
        assertTrue(night.dark)
    }

    @Test
    fun lightAtTheThresholdDoesNotFlickerAfterZooming() {
        val night = AutoNight()
        night.dimRoom5x()
        zoom()
        var changes = 0
        repeat(40) { changes += night.see(100_000_000L, if (it % 2 == 0) 420 else 320, times = 3) }
        assertTrue("$changes changes", changes <= 1)
        assertTrue(night.dark)
    }

    @Test
    fun theTelephotoHandingOverToTheMainCameraStaysNight() {
        // Same light, zoom untouched: f/1.68 instead of f/2.8 needs 1/2.8 of the exposure.
        val night = AutoNight()
        night.dimRoom5x()
        assertEquals(0, night.see(34_100_000L, 1151))
        assertTrue(night.dark)
    }

    @Test
    fun nothingIsDecidedWhileZooming() {
        val night = AutoNight()
        night.dayRoom()
        repeat(20) {
            now += 100
            zoomedAt = now
            assertFalse(night.update(34_100_000L, 3197, 100, now, zoomedAt))
        }
        assertFalse(night.dark)
    }

    @Test
    fun oneDarkReadingIsNotEnough() {
        val night = AutoNight()
        repeat(10) {
            assertEquals(0, night.see(34_100_000L, 3197, times = 1))
            assertEquals(0, night.see(125_000_000L, 155, times = 1))
        }
        assertFalse(night.dark)
    }

    @Test
    fun resetStartsOver() {
        val night = AutoNight()
        assertFalse(night.reset())
        night.dimRoom5x()
        assertTrue(night.reset())
        assertFalse(night.dark)
        night.see(100_000_000L, 350)
        assertFalse(night.dark)
    }
}
