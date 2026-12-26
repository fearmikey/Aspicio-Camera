package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NightLensTest {
    private fun light(exposureNs: Long, iso: Int, boost: Int) =
        NightHoldLimit.light(NightExposure.Metered(exposureNs, iso, boost), 2.8f)

    @Test
    fun theDarkBedroomAt5x_isTakenWithTheMainCamera() {
        // 0.0864 s at ISO 3197, a quarter brighter than metered.
        val zoom = NightLens.mainCameraZoom(5f, 4.7f, light(86_400_000L, 3197 * 4 / 5, 100))!!
        assertTrue(zoom < 4.7f && zoom > 4.4f)
    }

    @Test
    fun theDimRoomAt5x_keepsTheTelephoto() {
        assertNull(NightLens.mainCameraZoom(5f, 4.7f, light(66_778_019L, 1056, 191)))
    }

    @Test
    fun otherLensesAndUnknownLight_areLeftAlone() {
        assertNull(NightLens.mainCameraZoom(1f, 1f, 1000.0))
        assertNull(NightLens.mainCameraZoom(4f, 1f, 1000.0)) // the main camera already
        assertNull(NightLens.mainCameraZoom(0.5f, 0.5f, 1000.0))
        assertNull(NightLens.mainCameraZoom(5f, null, 1000.0))
        assertNull(NightLens.mainCameraZoom(5f, 4.7f, null))
        assertNull(NightLens.mainCameraZoom(10f, 4.7f, 1000.0))
    }

    @Test
    fun aLensThatClaimsMoreThanTheZoom_stillGetsARatioBelowIt() {
        assertEquals(4.85f, NightLens.mainCameraZoom(5f, 5.2f, 1000.0)!!, 0.001f)
    }
}
