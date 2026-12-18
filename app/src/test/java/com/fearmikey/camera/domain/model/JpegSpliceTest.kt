package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class JpegSpliceTest {

    private class Jpeg {
        val out = ByteArrayOutputStream().apply { write(0xFF); write(0xD8) }
        fun seg(marker: Int, payload: ByteArray) = apply {
            out.write(0xFF); out.write(marker)
            val len = payload.size + 2
            out.write(len shr 8); out.write(len and 0xFF)
            out.write(payload)
        }
        fun seg(marker: Int, text: String) = seg(marker, text.toByteArray(Charsets.ISO_8859_1))
        /** A scan header plus entropy data with a stuffed 0xFF00 and a restart marker. */
        fun scan(vararg data: Int) = apply {
            seg(0xDA, byteArrayOf(1, 1, 0, 0, 63, 0))
            data.forEach { out.write(it) }
        }
        fun eoi() = apply { out.write(0xFF); out.write(0xD9) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun plain(tag: Int = 1): ByteArray = Jpeg()
        .seg(0xE1, "Exif\u0000\u0000MM-exif-$tag")
        .seg(0xE2, "ICC_PROFILE\u0000\u0001\u0001icc-$tag")
        .seg(0xDB, ByteArray(65) { tag.toByte() })
        .seg(0xC0, byteArrayOf(8, 0, 16, 0, 16, 1, 1, 0x11, 0))
        .scan(tag, 0xFF, 0x00, tag, 0xFF, 0xD0, tag)
        .eoi()
        .bytes()

    @Test
    fun findsTheEndOfTheImageThroughStuffedBytesAndRestarts() {
        val j = plain()
        assertEquals(j.size, JpegSplice.imageEnd(j))
        val withTrailer = j + byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2)
        assertEquals(j.size, JpegSplice.imageEnd(withTrailer))
    }

    @Test
    fun followsProgressiveScans() {
        val j = Jpeg().seg(0xDB, ByteArray(65)).seg(0xC2, ByteArray(9))
            .scan(1, 2).seg(0xC4, ByteArray(20)).scan(3, 0xFF, 0x00, 4).eoi().bytes()
        assertEquals(j.size, JpegSplice.imageEnd(j))
    }

    @Test
    fun plainPhotoHasNoExtraImages() {
        assertFalse(JpegSplice.hasExtraImages(plain()))
    }

    @Test
    fun gainMapDepthItemsMpfAndExtendedXmpCountAsExtra() {
        assertTrue(JpegSplice.hasExtraImages(plain() + plain(2))) // appended image (gain map, depth item)
        val mpf = Jpeg().seg(0xE2, "MPF\u0000II*\u0000").seg(0xDB, ByteArray(65)).scan(1).eoi().bytes()
        assertTrue(JpegSplice.hasExtraImages(mpf))
        val ext = Jpeg().seg(0xE1, "http://ns.adobe.com/xmp/extension/\u0000ABC").seg(0xDB, ByteArray(65)).scan(1).eoi().bytes()
        assertTrue(JpegSplice.hasExtraImages(ext))
        assertTrue(JpegSplice.hasExtraImages(byteArrayOf(1, 2, 3)))
        assertTrue(JpegSplice.hasExtraImages(plain().copyOf(30))) // cut off
    }

    @Test
    fun replaceImageKeepsTheOriginalsMetadataAndTheNewPixels() {
        val original = plain(1)
        val reencoded = Jpeg()
            .seg(0xE0, "JFIF\u0000new")
            .seg(0xE2, "ICC_PROFILE\u0000\u0001\u0001icc-new")
            .seg(0xDB, ByteArray(65) { 2 })
            .seg(0xC0, byteArrayOf(8, 0, 16, 0, 16, 1, 1, 0x11, 0))
            .scan(2, 2, 2)
            .eoi().bytes()
        val out = JpegSplice.replaceImage(original, reencoded)
        assertNotNull(out)
        out!!
        val segs = JpegSplice.headerSegments(out)!!
        assertEquals(listOf(0xE1, 0xE2, 0xDB, 0xC0), segs.map { it.marker })
        val text = String(out, Charsets.ISO_8859_1)
        assertTrue(text.contains("MM-exif-1"))
        assertTrue(text.contains("icc-1"))
        assertFalse(text.contains("icc-new"))
        assertFalse(text.contains("JFIF"))
        // Everything from the new tables on is the re-encoded image, unchanged.
        val tablesAt = reencoded.indices.first { reencoded[it] == 0xFF.toByte() && reencoded[it + 1] == 0xDB.toByte() }
        val tail = reencoded.copyOfRange(tablesAt, reencoded.size)
        assertArrayEquals(tail, out.copyOfRange(out.size - tail.size, out.size))
        assertEquals(out.size, JpegSplice.imageEnd(out))
    }

    @Test
    fun replaceImageRefusesNonJpegs() {
        assertNull(JpegSplice.replaceImage(byteArrayOf(1, 2), plain()))
        assertNull(JpegSplice.replaceImage(plain(), byteArrayOf(1, 2)))
    }
}
