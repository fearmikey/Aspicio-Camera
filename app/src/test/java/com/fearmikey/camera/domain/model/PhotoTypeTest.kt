package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

class PhotoTypeTest {
    private val gcamera = "http://ns.google.com/photos/1.0/camera/"
    private val xap = "http://ns.adobe.com/xap/1.0/\u0000"
    private val exif = segment(0xE1, "Exif\u0000\u0000MM".toByteArray(Charsets.US_ASCII))
    private val rest = segment(0xDB, ByteArray(65)) + bytes(0xFF, 0xDA, 0, 2, 1, 2, 3, 0xFF, 0xD9)

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun segment(marker: Int, payload: ByteArray): ByteArray {
        val n = payload.size + 2
        return bytes(0xFF, marker, n shr 8, n and 0xFF) + payload
    }

    /** The XMP packets (standard ones) of [jpeg]. */
    private fun packets(jpeg: ByteArray): List<String> =
        JpegSplice.headerSegments(jpeg)!!.map { String(jpeg, it.start + 4, it.end - it.start - 4, Charsets.UTF_8) }
            .filter { it.startsWith(xap) }.map { it.removePrefix(xap) }

    private fun description(xml: String): Element = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(xml.byteInputStream())
        .getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0) as Element

    /** The entries of the type list of a packet: `SpecialTypeID` > `Bag` > `li`. */
    private fun types(d: Element): List<String> {
        val rdf = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
        val property = d.getElementsByTagNameNS(gcamera, "SpecialTypeID").item(0) as Element? ?: return emptyList()
        val items = (property.getElementsByTagNameNS(rdf, "Bag").item(0) as Element).getElementsByTagNameNS(rdf, "li")
        return List(items.length) { items.item(it).textContent }
    }

    @Test
    fun nightPhotoNamesItsTypeAndKeepsEverythingElse() {
        val photo = bytes(0xFF, 0xD8) + exif + rest
        val out = withMetadata(photo, PhotoType.NIGHT)!!
        // The ID Google Photos looks for (checked with Google Photos 7.67 and 8.4), as the list Pixel Camera reads.
        assertEquals(
            listOf("com.google.android.apps.camera.gallery.specialtype.SpecialType-NIGHT"),
            types(description(packets(out).single())),
        )
        // Right behind the EXIF; without that segment it is the same file.
        val head = 2 + exif.size
        assertArrayEquals(photo.copyOf(head), out.copyOf(head))
        assertArrayEquals(rest, out.copyOfRange(out.size - rest.size, out.size))
        assertEquals(1, JpegSplice.headerSegments(out)!!.size - JpegSplice.headerSegments(photo)!!.size)
    }

    @Test
    fun depthPhotoHasOnePacketWithTypeAndLink() {
        val photo = bytes(0xFF, 0xD8) + exif + rest
        val item = bytes(0xFF, 0xD8, 7, 0xFF, 0xD9)
        val d = description(packets(withMetadata(photo, PhotoType.PORTRAIT, item, item)!!).single())
        assertEquals(listOf(PhotoType.PORTRAIT.specialTypeId), types(d))
        assertEquals(32, d.getAttributeNS("http://ns.adobe.com/xmp/note/", "HasExtendedXMP").length)
        val plain = description(packets(withMetadata(photo, null, item, item)!!).single())
        assertTrue(types(plain).isEmpty())
    }

    @Test
    fun leavesPhotosAloneThatCannotBeExtended() {
        assertNull(withMetadata(byteArrayOf(1, 2, 3, 4), PhotoType.NIGHT))
        val withXmp = bytes(0xFF, 0xD8) + segment(0xE1, (xap + "<x/>").toByteArray(Charsets.US_ASCII)) + rest
        assertNull(withMetadata(withXmp, PhotoType.NIGHT))
    }
}
