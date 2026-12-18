package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class JpegIccTest {

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val len = payload.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + payload
    }

    private fun icc(tag: String) = segment(0xE2, "ICC_PROFILE\u0000".toByteArray() + byteArrayOf(1, 1) + tag.toByteArray())
    private val jfif = segment(0xE0, "JFIF\u0000\u0001\u0002".toByteArray())
    private val exif = segment(0xE1, "Exif\u0000\u0000MM".toByteArray())
    private val dqt = segment(0xDB, ByteArray(10) { it.toByte() })
    private val sos = segment(0xDA, byteArrayOf(1, 2, 3)) + byteArrayOf(0x11, 0x22, 0xFF.toByte(), 0x00, 0x33)
    private val eoi = byteArrayOf(0xFF.toByte(), 0xD9.toByte())
    private val soi = byteArrayOf(0xFF.toByte(), 0xD8.toByte())

    private fun jpeg(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(soi)
        parts.forEach { out.write(it) }
        out.write(sos)
        out.write(eoi)
        return out.toByteArray()
    }

    @Test
    fun findsTheIccProfile() {
        assertFalse(JpegIcc.hasIccProfile(jpeg(exif, dqt)))
        assertTrue(JpegIcc.hasIccProfile(jpeg(jfif, icc("p3"), dqt)))
        // An APP2 that isn't ICC (e.g. MPF of a JPEG_R) doesn't count.
        assertFalse(JpegIcc.hasIccProfile(jpeg(exif, segment(0xE2, "MPF\u0000xx".toByteArray()), dqt)))
        assertFalse(JpegIcc.hasIccProfile(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun insertsTheProfileAfterExifAndKeepsTheRest() {
        val src = jpeg(exif, dqt)
        val profile = JpegIcc.iccSegments(jpeg(icc("p3")))
        assertEquals(1, profile.size)
        val out = JpegIcc.withIccSegments(src, profile)
        assertArrayEquals(jpeg(exif, icc("p3"), dqt), out)
        assertTrue(JpegIcc.hasIccProfile(out))
    }

    @Test
    fun replacesAnExistingProfile() {
        val src = jpeg(jfif, exif, icc("srgb"), dqt)
        val out = JpegIcc.withIccSegments(src, JpegIcc.iccSegments(jpeg(icc("p3"))))
        assertArrayEquals(jpeg(jfif, exif, icc("p3"), dqt), out)
    }

    @Test
    fun keepsMultiSegmentProfilesInOrder() {
        val parts = JpegIcc.iccSegments(jpeg(icc("part1"), icc("part2")))
        assertEquals(2, parts.size)
        val out = JpegIcc.withIccSegments(jpeg(dqt), parts)
        assertArrayEquals(jpeg(icc("part1"), icc("part2"), dqt), out)
    }

    @Test
    fun leavesNonJpegAndEmptyProfileAlone() {
        val notJpeg = byteArrayOf(1, 2, 3, 4, 5)
        assertArrayEquals(notJpeg, JpegIcc.withIccSegments(notJpeg, listOf(icc("p3"))))
        val src = jpeg(exif, dqt)
        assertArrayEquals(src, JpegIcc.withIccSegments(src, emptyList()))
    }

    @Test
    fun stopsAtTheImageData() {
        // Bytes inside the scan that look like markers are never parsed as segments.
        val segs = JpegIcc.segments(jpeg(exif, dqt))
        assertEquals(listOf(0xE1, 0xDB), segs.map { it.marker })
    }
}
