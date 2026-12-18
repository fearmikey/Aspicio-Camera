package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import javax.xml.parsers.DocumentBuilderFactory

class DynamicDepthTest {

    private val device = "http://ns.google.com/photos/dd/1.0/device/"
    private val container = "http://ns.google.com/photos/dd/1.0/container/"
    private val item = "http://ns.google.com/photos/dd/1.0/item/"
    private val camera = "http://ns.google.com/photos/dd/1.0/camera/"
    private val image = "http://ns.google.com/photos/dd/1.0/image/"
    private val depthMap = "http://ns.google.com/photos/dd/1.0/depthmap/"
    private val profile = "http://ns.google.com/photos/dd/1.0/profile/"

    /** A minimal JPEG-shaped byte string: SOI, APP0, APP1 (Exif), DQT, SOS + data, EOI. */
    private fun fakeJpeg(withXmp: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        fun seg(marker: Int, payload: ByteArray) {
            out.write(0xFF); out.write(marker)
            val len = payload.size + 2
            out.write(len shr 8); out.write(len and 0xFF)
            out.write(payload)
        }
        seg(0xE0, "JFIF\u0000\u0001\u0001".toByteArray(Charsets.US_ASCII))
        seg(0xE1, "Exif\u0000\u0000MM".toByteArray(Charsets.US_ASCII))
        if (withXmp) seg(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x/>".toByteArray(Charsets.US_ASCII))
        seg(0xDB, ByteArray(65))
        out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 2, 1, 2, 3, 0xFF.toByte(), 0, 4))
        out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return out.toByteArray()
    }

    private class Segment(val marker: Int, val start: Int, val payload: ByteArray)

    private fun segments(jpeg: ByteArray): List<Segment> {
        val list = mutableListOf<Segment>()
        var pos = 2
        while (pos + 4 <= jpeg.size) {
            val marker = jpeg[pos + 1].toInt() and 0xFF
            if (marker == 0xDA) break
            val len = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            list += Segment(marker, pos, jpeg.copyOfRange(pos + 4, pos + 2 + len))
            pos += 2 + len
        }
        return list
    }

    private fun ByteArray.startsWith(s: String) = String(this, 0, minOf(size, s.length), Charsets.ISO_8859_1) == s

    private fun parse(xml: String) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(xml.byteInputStream())

    @Test
    fun depthMapKeepsThePhotoShapeAtTheNetworkResolution() {
        assertEquals(518 to 691, DynamicDepth.depthSize(3024, 4032))
        assertEquals(691 to 518, DynamicDepth.depthSize(4032, 3024))
        assertEquals(921 to 518, DynamicDepth.depthSize(4000, 2250))
        assertEquals(400 to 300, DynamicDepth.depthSize(400, 300))
    }

    @Test
    fun quantizeMapsNearestToBlackAndFarthestToWhite() {
        val q = DynamicDepth.quantize(floatArrayOf(10f, 0f, 5f, Float.NaN), clipFraction = 0.0)!!
        assertEquals(0, q[0].toInt() and 0xFF)
        assertEquals(255, q[1].toInt() and 0xFF)
        assertEquals(127, q[2].toInt() and 0xFF) // linear in disparity (RangeInverse)
        assertEquals(255, q[3].toInt() and 0xFF) // unknown counts as far
    }

    @Test
    fun quantizeClipsStrayPixels() {
        val d = FloatArray(1000) { (it % 100).toFloat() }
        d[0] = 1e6f // one wild near value
        val q = DynamicDepth.quantize(d, clipFraction = 0.005)!!
        assertEquals(0, q[0].toInt() and 0xFF)
        // Without clipping 99 would sit near 255 (far) next to the outlier; with it, it is near.
        assertEquals(0, q[99].toInt() and 0xFF)
    }

    @Test
    fun quantizeRejectsFlatOrEmptyDepth() {
        assertNull(DynamicDepth.quantize(FloatArray(100) { 3f }))
        assertNull(DynamicDepth.quantize(floatArrayOf(Float.NaN, Float.NaN)))
        assertNull(DynamicDepth.quantize(FloatArray(0)))
    }

    @Test
    fun deviceXmpIsAValidDepthPhoto() {
        val doc = parse(DynamicDepth.deviceXmp(depthJpegLength = 1234, originalJpegLength = 5678))
        val items = doc.getElementsByTagNameNS(container, "Item")
        assertEquals(3, items.length)
        fun attr(i: Int, n: String) = (items.item(i) as Element).getAttributeNS(item, n)
        assertEquals(listOf("0", "5678", "1234"), (0..2).map { attr(it, "Length") })
        assertEquals(listOf("primary_image", "aspicio/original", "aspicio/depthmap"), (0..2).map { attr(it, "DataURI") })
        assertTrue((0..2).all { attr(it, "Mime") == "image/jpeg" })
        val prof = doc.getElementsByTagNameNS(device, "Profile").item(0) as Element
        assertEquals("DepthPhoto", prof.getAttributeNS(profile, "Type"))
        val img = doc.getElementsByTagNameNS(camera, "Image").item(0) as Element
        assertEquals("Original", img.getAttributeNS(image, "ItemSemantic"))
        assertEquals("aspicio/original", img.getAttributeNS(image, "ItemURI"))
        val dm = doc.getElementsByTagNameNS(camera, "DepthMap").item(0) as Element
        assertEquals("RangeInverse", dm.getAttributeNS(depthMap, "Format"))
        assertEquals("aspicio/depthmap", dm.getAttributeNS(depthMap, "DepthURI"))
        assertEquals("Depth", dm.getAttributeNS(depthMap, "ItemSemantic"))
        assertTrue(dm.getAttributeNS(depthMap, "Near").toDouble() < dm.getAttributeNS(depthMap, "Far").toDouble())
    }

    @Test
    fun withoutAnOriginalTheCameraImageIsThePrimary() {
        val doc = parse(DynamicDepth.deviceXmp(depthJpegLength = 10, originalJpegLength = null))
        assertEquals(2, doc.getElementsByTagNameNS(container, "Item").length)
        val img = doc.getElementsByTagNameNS(camera, "Image").item(0) as Element
        assertEquals("Primary", img.getAttributeNS(image, "ItemSemantic"))
        assertEquals("primary_image", img.getAttributeNS(image, "ItemURI"))
    }

    @Test
    fun embedWritesLinkedXmpAndAppendsTheItemsInDirectoryOrder() {
        val primary = fakeJpeg()
        val original = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 9, 9, 0xFF.toByte(), 0xD9.toByte())
        val depth = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7, 0xFF.toByte(), 0xD9.toByte())
        val out = DynamicDepth.embed(primary, depth, original)
        assertNotNull(out)
        out!!
        // The items follow the primary JPEG, tightly packed, in the directory's order.
        assertArrayEquals(depth, out.copyOfRange(out.size - depth.size, out.size))
        assertArrayEquals(original, out.copyOfRange(out.size - depth.size - original.size, out.size - depth.size))
        val primaryOut = out.copyOfRange(0, out.size - depth.size - original.size)
        // The primary still ends in its own scan data + EOI, unchanged.
        val tail = primary.copyOfRange(primary.size - 12, primary.size)
        assertArrayEquals(tail, primaryOut.copyOfRange(primaryOut.size - 12, primaryOut.size))

        val segs = segments(primaryOut)
        // APP0, APP1 Exif, then the XMP segments, then the rest.
        assertEquals(listOf(0xE0, 0xE1, 0xE1, 0xE1, 0xDB), segs.map { it.marker })
        assertTrue(segs[1].payload.startsWith("Exif"))
        val standard = segs[2].payload
        assertTrue(standard.startsWith("http://ns.adobe.com/xap/1.0/\u0000"))
        val ext = segs[3].payload
        val extHeader = "http://ns.adobe.com/xmp/extension/\u0000"
        assertTrue(ext.startsWith(extHeader))
        val guid = String(ext, extHeader.length, 32, Charsets.US_ASCII)
        val body = ext.copyOfRange(extHeader.length + 32 + 8, ext.size)
        fun int(at: Int) = (0..3).fold(0) { acc, k -> (acc shl 8) or (ext[at + k].toInt() and 0xFF) }
        assertEquals(body.size, int(extHeader.length + 32)) // full length
        assertEquals(0, int(extHeader.length + 32 + 4)) // offset
        assertEquals(DynamicDepth.guid(body), guid)
        val standardXml = String(standard, 29, standard.size - 29, Charsets.UTF_8)
        val note = parse(standardXml).getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description")
            .item(0) as Element
        assertEquals(guid, note.getAttributeNS("http://ns.adobe.com/xmp/note/", "HasExtendedXMP"))
        // The extended packet lists the real lengths of what was appended.
        val doc = parse(String(body, Charsets.UTF_8))
        val items = doc.getElementsByTagNameNS(container, "Item")
        assertEquals(original.size.toString(), (items.item(1) as Element).getAttributeNS(item, "Length"))
        assertEquals(depth.size.toString(), (items.item(2) as Element).getAttributeNS(item, "Length"))
    }

    @Test
    fun embedRefusesWhatItCannotExtendSafely() {
        val depth = byteArrayOf(1, 2, 3)
        assertNull(DynamicDepth.embed(byteArrayOf(1, 2, 3, 4, 5), depth, null))
        assertNull(DynamicDepth.embed(fakeJpeg(withXmp = true), depth, null))
        val truncated = fakeJpeg().copyOfRange(0, 12)
        assertNull(DynamicDepth.embed(truncated, depth, null))
    }

    @Test
    fun guidIsUppercaseMd5() {
        assertEquals("D41D8CD98F00B204E9800998ECF8427E", DynamicDepth.guid(ByteArray(0)))
    }
}
