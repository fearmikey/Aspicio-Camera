package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Test

class FaceConfirmationTest {
    private val ms = 1_000_000L
    private fun box(x: Float, y: Float = 0.4f, size: Float = 0.2f) = NormRect(x - size / 2, y - size / 2, x + size / 2, y + size / 2)
    private val nobody = emptyList<NormRect>()

    @Test
    fun aDoorwayTheCameraTakesForAFace_neverShows() {
        val c = FaceConfirmation()
        for (t in 0L..3000L step 33L) {
            c.confirm(nobody, t * ms)
            assertEquals(nobody, c.filter(listOf(box(0.4f)), t * ms))
        }
    }

    @Test
    fun aConfirmedFace_staysWhileItMovesAndTurnsAside() {
        val c = FaceConfirmation()
        c.confirm(listOf(box(0.3f)), 0L)
        for (i in 0..90) {
            val face = box(0.3f + i * 0.005f)
            assertEquals(listOf(face), c.filter(listOf(face), i * 33 * ms))
        }
    }

    @Test
    fun onlyTheFaceThatWasSeenCounts() {
        val c = FaceConfirmation()
        c.confirm(listOf(box(0.3f)), 0L)
        assertEquals(listOf(box(0.32f)), c.filter(listOf(box(0.8f, size = 0.3f), box(0.32f)), 50 * ms))
        // Something much larger around it is not that face.
        assertEquals(nobody, FaceConfirmation().also { it.confirm(listOf(box(0.3f, size = 0.05f)), 0L) }.filter(listOf(box(0.3f, size = 0.5f)), 0L))
    }

    @Test
    fun aLostFace_hasToBeConfirmedAgain() {
        val c = FaceConfirmation()
        c.confirm(listOf(box(0.3f)), 0L)
        assertEquals(1, c.filter(listOf(box(0.3f)), 33 * ms).size)
        c.filter(nobody, 300 * ms)
        assertEquals(1, c.filter(listOf(box(0.3f)), 500 * ms).size)
        assertEquals(0, c.filter(listOf(box(0.3f)), 1500 * ms).size)
        c.confirm(listOf(box(0.3f)), 1600 * ms)
        assertEquals(1, c.filter(listOf(box(0.3f)), 1610 * ms).size)
        c.clear()
        assertEquals(0, c.filter(listOf(box(0.3f)), 1620 * ms).size)
    }
}
