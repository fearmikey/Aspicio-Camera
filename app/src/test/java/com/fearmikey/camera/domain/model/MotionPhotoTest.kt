package com.fearmikey.camera.domain.model

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element

class MotionPhotoTest {
    @get:Rule val folder = TemporaryFolder()

    private val camera = "http://ns.google.com/photos/1.0/camera/"
    private val container = "http://ns.google.com/photos/1.0/container/"
    private val item = "http://ns.google.com/photos/1.0/container/item/"
    private val xmp = "http://ns.adobe.com/xap/1.0/\u0000"

    private fun segment(marker: Int, payload: ByteArray) =
        byteArrayOf(0xFF.toByte(), marker.toByte(), ((payload.size + 2) shr 8).toByte(), (payload.size + 2).toByte()) + payload

    private val scan = byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0, 4, 1, 2, 11, 22, 33, 0xFF.toByte(), 0, 44, 0xFF.toByte(), 0xD9.toByte())
    private val exif = segment(0xE1, "Exif\u0000\u0000some exif".toByteArray())
    private val tables = segment(0xDB, ByteArray(65))
    private val gainMap = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + tables + scan

    private fun jpeg(vararg segments: ByteArray) = ByteArrayOutputStream().apply {
        write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
        segments.forEach { write(it) }
        write(tables)
        write(scan)
    }.toByteArray()

    /** As Android's encoder writes it for a bitmap with a gain map. */
    private fun ultraHdrXmp(length: Int) = """<x:xmpmeta
  xmlns:x="adobe:ns:meta/"
  x:xmptk="Adobe XMP Core 5.1.2">
  <rdf:RDF
    xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
    <rdf:Description
      xmlns:Container="$container"
      xmlns:Item="$item"
      xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/"
      hdrgm:Version="1.0">
      <Container:Directory>
        <rdf:Seq>
          <rdf:li
            rdf:parseType="Resource">
            <Container:Item
              Item:Semantic="Primary"
              Item:Mime="image/jpeg"/>
          </rdf:li>
          <rdf:li
            rdf:parseType="Resource">
            <Container:Item
              Item:Semantic="GainMap"
              Item:Mime="image/jpeg"
              Item:Length="$length"/>
          </rdf:li>
        </rdf:Seq>
      </Container:Directory>
    </rdf:Description>
  </rdf:RDF>
</x:xmpmeta>
"""

    private fun xmpOf(file: ByteArray): Element {
        val s = JpegSplice.headerSegments(file)!!.single { String(file, it.start + 4, minOf(xmp.length, it.end - it.start - 4), Charsets.ISO_8859_1) == xmp }
        val text = String(file, s.start + 4 + xmp.length, s.end - s.start - 4 - xmp.length, Charsets.UTF_8)
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(text.byteInputStream()).documentElement
    }

    private fun items(xmp: Element): List<Element> = xmp.getElementsByTagNameNS(container, "Item").let { l -> List(l.length) { l.item(it) as Element } }

    private fun saved(jpeg: ByteArray) = folder.newFile().apply { writeBytes(MotionPhoto.reserve(jpeg)!!) }

    private fun attach(photo: File, clip: ByteArray, atUs: Long): Boolean {
        val video = folder.newFile().apply { writeBytes(clip) }
        return RandomAccessFile(photo, "rw").use { MotionPhoto.attach(it.channel, it.channel, video, atUs) }
    }

    @Test
    fun `video is last and the photo before it unchanged`() {
        val jpeg = jpeg(exif)
        val photo = saved(jpeg)
        val before = photo.readBytes()
        assertEquals(before.size, JpegSplice.imageEnd(before))
        val clip = ByteArray(5000) { it.toByte() }
        assertTrue(attach(photo, clip, 1_480_000))

        val file = photo.readBytes()
        assertEquals(before.size + clip.size, file.size)
        assertArrayEquals(clip, file.copyOfRange(file.size - clip.size, file.size))
        // Only the reserved segment differs; EXIF, tables and picture are the camera's.
        assertEquals(before.size, JpegSplice.imageEnd(file))
        assertArrayEquals(jpeg.copyOfRange(0, 2 + exif.size), file.copyOfRange(0, 2 + exif.size))
        val tail = tables.size + scan.size
        assertArrayEquals(jpeg.copyOfRange(jpeg.size - tail, jpeg.size), file.copyOfRange(before.size - tail, before.size))

        val xmp = xmpOf(file)
        val description = xmp.getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0) as Element
        assertEquals("1", description.getAttributeNS(camera, "MotionPhoto"))
        assertEquals("1", description.getAttributeNS(camera, "MotionPhotoVersion"))
        assertEquals("1480000", description.getAttributeNS(camera, "MotionPhotoPresentationTimestampUs"))
        val (primary, video) = items(xmp)
        assertEquals("Primary", primary.getAttributeNS(item, "Semantic"))
        assertEquals("MotionPhoto", video.getAttributeNS(item, "Semantic"))
        assertEquals("video/mp4", video.getAttributeNS(item, "Mime"))
        assertEquals("5000", video.getAttributeNS(item, "Length"))
    }

    @Test
    fun `gain map stays in place and is listed before the video`() {
        val mpf = segment(0xE2, "MPF\u0000index".toByteArray())
        val jpeg = jpeg(exif, segment(0xE1, (xmp + ultraHdrXmp(gainMap.size)).toByteArray()), mpf) + gainMap
        val photo = saved(jpeg)
        val before = photo.readBytes()
        assertTrue(attach(photo, ByteArray(777), 5))
        val file = photo.readBytes()
        val end = JpegSplice.imageEnd(file)!!
        assertArrayEquals(gainMap, file.copyOfRange(end, end + gainMap.size))
        assertEquals(file.size, end + gainMap.size + 777)
        // The index counts from its own segment to the gain map.
        fun distance(f: ByteArray) = JpegSplice.imageEnd(f)!! - JpegSplice.headerSegments(f)!!.single { it.marker == 0xE2 }.start
        assertEquals(distance(jpeg), distance(file))
        assertEquals(distance(jpeg), distance(before))
        val items = items(xmpOf(file))
        assertEquals(listOf("Primary", "GainMap", "MotionPhoto"), items.map { it.getAttributeNS(item, "Semantic") })
        assertEquals(listOf(gainMap.size.toString(), "777"), items.drop(1).map { it.getAttributeNS(item, "Length") })
        val description = xmpOf(file).getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0) as Element
        assertEquals("1.0", description.getAttributeNS("http://ns.adobe.com/hdr-gain-map/1.0/", "Version"))
    }

    @Test
    fun `photo with other xmp keeps it`() {
        val other = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">" +
            "<rdf:Description rdf:about=\"\" xmlns:a=\"http://a/\" a:b=\"c\"/></rdf:RDF></x:xmpmeta>"
        val photo = saved(jpeg(exif, segment(0xE1, (xmp + other).toByteArray())))
        assertTrue(attach(photo, ByteArray(10), 0))
        val description = xmpOf(photo.readBytes()).getElementsByTagNameNS("http://www.w3.org/1999/02/22-rdf-syntax-ns#", "Description").item(0) as Element
        assertEquals("c", description.getAttributeNS("http://a/", "b"))
        assertEquals(2, items(description).size)
    }

    @Test
    fun `photo without room or with a clip already stays as it is`() {
        val plain = folder.newFile().apply { writeBytes(jpeg(exif)) }
        val before = plain.readBytes()
        assertFalse(attach(plain, ByteArray(10), 0))
        assertArrayEquals(before, plain.readBytes())

        val photo = saved(jpeg(exif))
        assertTrue(attach(photo, ByteArray(10), 0))
        val once = photo.readBytes()
        assertFalse(attach(photo, ByteArray(10), 0))
        assertArrayEquals(once, photo.readBytes())
        assertNull(MotionPhoto.reserve(once))
        assertNull(MotionPhoto.reserve(ByteArray(20)))
    }

    @Test
    fun `failure while writing puts the photo back`() {
        val photo = saved(jpeg(exif))
        val before = photo.readBytes()
        val gone = File(folder.root, "missing.mp4")
        val result = runCatching { RandomAccessFile(photo, "rw").use { MotionPhoto.attach(it.channel, it.channel, gone, 0) } }
        assertTrue(result.isFailure)
        assertArrayEquals(before, photo.readBytes())
    }

    @Test
    fun `index before the xmp leaves the photo without a clip`() {
        val mpf = segment(0xE2, "MPF\u0000index".toByteArray())
        assertNull(MotionPhoto.reserve(jpeg(exif, mpf, segment(0xE1, (xmp + ultraHdrXmp(gainMap.size)).toByteArray())) + gainMap))
    }

    @Test
    fun `numbers of any length fit the room`() {
        val text = MotionPhoto.withVideo(ultraHdrXmp(Int.MAX_VALUE), Long.MAX_VALUE, Long.MAX_VALUE)
        assertNotNull(text)
        assertTrue(text!!.length - ultraHdrXmp(Int.MAX_VALUE).length < 1000)
    }

    @Test
    fun `file name ends in MP`() {
        assertEquals("IMG_20270101_120000_123.MP.jpg", MotionPhoto.fileName("IMG_20270101_120000_123.jpg"))
        assertEquals("IMG_1.MP.jpg", MotionPhoto.fileName("IMG_1.MP.jpg"))
        // As MediaStore gets it; it adds .jpg itself.
        assertEquals("IMG_20270101_120000_123.MP", MotionPhoto.fileName("IMG_20270101_120000_123"))
    }

    @Test
    fun `only plain photos in Photo mode`() {
        val on = UserPreferences(motionPhoto = true)
        assertFalse(UserPreferences().motionPhoto)
        assertFalse(UserPreferences().motionPhotoSound)
        assertFalse(MotionPhoto.records(UserPreferences(), CameraMode.PHOTO, false))
        assertTrue(MotionPhoto.records(on, CameraMode.PHOTO, false))
        assertTrue(MotionPhoto.records(on, CameraMode.PHOTO, true))
        CameraMode.entries.filter { it != CameraMode.PHOTO }.forEach { assertFalse(MotionPhoto.records(on, it, false)) }
        assertFalse(MotionPhoto.records(on.copy(saveMode = ImageSaveMode.RAW_JPEG), CameraMode.PHOTO, false))
        val hdr = on.copy(hdrPhoto = true, lightMode = LightMode.NONE)
        assertEquals(hdr.hdrPhotoActive, !MotionPhoto.records(hdr, CameraMode.PHOTO, false))
        // The front camera takes neither.
        assertTrue(MotionPhoto.records(on.copy(saveMode = ImageSaveMode.RAW_JPEG), CameraMode.PHOTO, true))
    }
}
