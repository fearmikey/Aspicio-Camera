package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraFacingsTest {
    private val both = CameraFacings(rear = true, front = true)
    private val rearOnly = CameraFacings(rear = true, front = false)
    private val frontOnly = CameraFacings(rear = false, front = true)
    private val none = CameraFacings(rear = false, front = false)

    @Test
    fun flipsOnlyBetweenTwoCameras() {
        assertTrue(both.canFlip)
        assertFalse(rearOnly.canFlip)
        assertFalse(frontOnly.canFlip)
        assertFalse(none.canFlip)
    }

    @Test
    fun opensTheCameraThatExists() {
        for (front in listOf(true, false)) {
            assertEquals(front, both.usableFront(front))
            assertFalse(rearOnly.usableFront(front))
            assertTrue(frontOnly.usableFront(front))
            // Nothing to choose from: the wanted side stays, for when the cameras come back.
            assertEquals(front, none.usableFront(front))
        }
    }
}
