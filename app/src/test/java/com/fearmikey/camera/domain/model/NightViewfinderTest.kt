package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NightViewfinderTest {
    @Test
    fun picksTheRangeWithTheLongestFrames() {
        assertEquals(7 to 30, NightViewfinder.fpsRange(listOf(30 to 30, 15 to 30, 7 to 30, 7 to 24, 60 to 60, 7 to 60)))
    }

    @Test
    fun neverSlowerThanUsableOrFasterThanBoostAllows() {
        assertEquals(15 to 30, NightViewfinder.fpsRange(listOf(1 to 30, 5 to 15, 5 to 60, 15 to 30)))
        assertNull(NightViewfinder.fpsRange(listOf(60 to 60, 30 to 60)))
        assertNull(NightViewfinder.fpsRange(emptyList()))
    }
}
