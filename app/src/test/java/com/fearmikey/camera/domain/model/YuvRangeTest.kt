package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YuvRangeTest {
    // Values of android.hardware.DataSpace (its fields are not available in a JVM test).
    private val jfif = 146931712
    private val bt601Limited = 281149440
    private val displayP3 = 143261696
    private val bt2020HlgFull = 168165376

    @Test
    fun `camera frames are full range`() {
        assertTrue(YuvRange.isFull(jfif))
        assertTrue(YuvRange.isFull(displayP3))
        assertTrue(YuvRange.isFull(bt2020HlgFull))
    }

    @Test
    fun `frames without a data space are full range`() {
        assertTrue(YuvRange.isFull(null))
        assertTrue(YuvRange.isFull(0))
    }

    @Test
    fun `frames marked as video are limited range`() {
        assertFalse(YuvRange.isFull(bt601Limited))
    }

    @Test
    fun `limited luma is stretched to black and white`() {
        val frame = IntArray(256).also { it[10] = 1; it[16] = 2; it[126] = 3; it[235] = 4; it[250] = 5 }
        val out = YuvRange.expandLuma(frame)
        assertEquals(3, out[0])
        assertEquals(3, out[128])
        assertEquals(9, out[255])
        assertEquals(15, out.sum())
    }
}
