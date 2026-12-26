package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NightLensTest {
    private val pixel = listOf(4.6f)

    @Test
    fun aDarkViewfinderOnTheMainCamera_keepsItForThePhoto() {
        assertEquals(3.91f, NightLens.sameLensZoom(5f, 1f, pixel)!!, 0.001f)
        assertEquals(3.91f, NightLens.sameLensZoom(10f, 1f, pixel)!!, 0.001f)
        // The lens may work out as longer than the zoom button says.
        assertEquals(4.42f, NightLens.sameLensZoom(5f, 1f, listOf(5.2f))!!, 0.001f)
    }

    @Test
    fun aViewfinderOnTheTelephoto_isLeftAlone() {
        assertNull(NightLens.sameLensZoom(5f, 4.6f, pixel))
        assertNull(NightLens.sameLensZoom(10f, 4.6f, pixel))
    }

    @Test
    fun belowTheTelephoto_nothingChanges() {
        assertNull(NightLens.sameLensZoom(1f, 1f, pixel))
        assertNull(NightLens.sameLensZoom(2f, 1f, pixel))
        assertNull(NightLens.sameLensZoom(0.5f, 0.5f, pixel))
        assertNull(NightLens.sameLensZoom(5f, 1f, emptyList()))
        assertNull(NightLens.sameLensZoom(5f, null, pixel))
    }

    @Test
    fun withTwoTelephotos_theNextLongerOneCounts() {
        assertEquals(2.55f, NightLens.sameLensZoom(6f, 1f, listOf(3f, 5f))!!, 0.001f)
        assertEquals(4.25f, NightLens.sameLensZoom(6f, 3f, listOf(3f, 5f))!!, 0.001f)
    }
}
