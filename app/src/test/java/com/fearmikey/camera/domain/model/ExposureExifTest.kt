package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ExposureExifTest {
    /** What android.media.ExifInterface writes for the value (its setAttribute), in 1/10000 s. */
    private fun stored(value: String) = (value.toDouble() * 10_000L).toLong()

    @Test
    fun `night exposures keep their time`() {
        assertEquals(3333, stored(ExposureExif.seconds(333_333_333)!!))
        assertEquals(1490, stored(ExposureExif.seconds(149_000_000)!!))
        assertEquals(40, stored(ExposureExif.seconds(4_000_000)!!)) // 1/250 s
        assertEquals(10, stored(ExposureExif.seconds(1_000_000)!!)) // 1/1000 s
        assertEquals(5, stored(ExposureExif.seconds(500_000)!!)) // 1/2000 s
    }

    @Test
    fun `times between two steps are rounded, not cut off`() {
        assertEquals(167, stored(ExposureExif.seconds(16_666_667)!!)) // 1/60 s
    }

    @Test
    fun `times that would be stored wrong are left out`() {
        assertNull(ExposureExif.seconds(125_000)) // 1/8000 s
        assertNull(ExposureExif.seconds(250_000)) // 1/4000 s
        assertNull(ExposureExif.seconds(20_000)) // 1/50000 s
        assertNull(ExposureExif.seconds(0))
    }

    @Test
    fun `whatever is written is within 5 percent`() {
        for (ns in 10_000L..5_000_000L step 7_001L) {
            val value = ExposureExif.seconds(ns) ?: continue
            assertEquals(ns / 1e9, stored(value) / 1e4, 0.0501 * ns / 1e9)
        }
        assertNotNull(ExposureExif.seconds(1_700_000))
    }
}
