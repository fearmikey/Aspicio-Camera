package com.fearmikey.camera.domain.model

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A photo in memory whose streams can fail; opening it for writing empties it, like "wt". */
private class FakePhoto(var bytes: ByteArray) {
    var opened = 0
    /** What happens on the nth opening for writing (from 1), after [failAfter] bytes. */
    var failure: (Int) -> Throwable? = { null }
    var failAfter = 0

    fun read(): InputStream = bytes.inputStream()

    fun write(): OutputStream {
        val error = failure(++opened)
        bytes = ByteArray(0)
        return object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (error != null && bytes.size + len > failAfter) {
                    bytes += b.copyOfRange(off, off + failAfter - bytes.size)
                    throw error
                }
                bytes += b.copyOfRange(off, off + len)
            }
        }
    }
}

private fun <T> withScratchFile(block: (File) -> T): T {
    val file = File.createTempFile("photo", ".jpg")
    return try { block(file) } finally { file.delete() }
}

/** [photo] with the metadata the app adds, or null when it is left alone. */
internal fun withMetadata(photo: ByteArray, type: PhotoType?, depth: ByteArray? = null, original: ByteArray? = null): ByteArray? {
    val store = FakePhoto(photo)
    return if (withScratchFile { PhotoMetadata(store::read, store::write).add(it, type, depth, original) }) store.bytes else null
}

class PhotoMetadataTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** SOI, EXIF, a scan larger than the copy buffer, EOI. */
    private val photo = bytes(0xFF, 0xD8, 0xFF, 0xE1, 0, 8) + "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) +
        bytes(0xFF, 0xDA, 0, 2) + ByteArray(200_000) { (it % 251).toByte() } + bytes(0xFF, 0xD9)
    private val item = bytes(0xFF, 0xD8, 7, 0xFF, 0xD9)

    private fun add(store: FakePhoto, depth: ByteArray? = null) =
        withScratchFile { PhotoMetadata(store::read, store::write).add(it, PhotoType.PORTRAIT, depth, depth) }

    @Test
    fun keepsEveryByteOfALargePhoto() {
        val segment = PhotoType.NIGHT.segment()
        val out = withMetadata(photo, PhotoType.NIGHT)!!
        assertArrayEquals(photo.copyOf(12) + segment + photo.copyOfRange(12, photo.size), out)
    }

    @Test
    fun runningOutOfMemoryAnywhereInTheRewritePutsThePhotoBack() {
        // Before the first byte, in the header, in the picture, in the images behind it.
        for (after in listOf(0, 5, 100_000, photo.size + 1000)) {
            for (error in listOf(OutOfMemoryError("test"), IOException("disk full"))) {
                val store = FakePhoto(photo).apply { failAfter = after; failure = { if (it == 1) error else null } }
                assertThrows(error.javaClass) { add(store, depth = ByteArray(5000)) }
                assertArrayEquals("failed after $after bytes", photo, store.bytes)
            }
        }
    }

    @Test
    fun triesAgainWhenPuttingThePhotoBackFailsToo() {
        val store = FakePhoto(photo).apply { failAfter = 70_000; failure = { if (it <= 3) OutOfMemoryError("test $it") else null } }
        val thrown = assertThrows(OutOfMemoryError::class.java) { add(store) }
        assertEquals("test 1", thrown.message)
        assertArrayEquals(photo, store.bytes)
    }

    @Test
    fun runningOutOfMemoryBeforeTheRewriteNeverTouchesThePhoto() {
        val store = FakePhoto(photo)
        val noMemory = object : InputStream() {
            override fun read() = throw OutOfMemoryError("test")
            override fun read(b: ByteArray, off: Int, len: Int) = throw OutOfMemoryError("test")
        }
        assertThrows(OutOfMemoryError::class.java) {
            withScratchFile { PhotoMetadata({ noMemory }, store::write).add(it, PhotoType.NIGHT) }
        }
        assertEquals(0, store.opened)
    }

    @Test
    fun leavesPhotosAloneThatCannotBeExtended() {
        for (bad in listOf(bytes(1, 2, 3, 4), ByteArray(0), photo.copyOf(9), photo.copyOf(12))) {
            val store = FakePhoto(bad)
            assertFalse(add(store, depth = item))
            assertEquals(0, store.opened)
        }
        assertNull(withMetadata(photo, type = null))
        // A second time: it has XMP already.
        assertNull(withMetadata(withMetadata(photo, PhotoType.NIGHT)!!, PhotoType.NIGHT))
    }

    @Test
    fun onlyDepthCountsAsExtraImages() {
        // Underwater's correction after saving works on a photo that only has its type.
        assertFalse(JpegSplice.hasExtraImages(withMetadata(photoWithTables(), PhotoType.PORTRAIT)!!))
        assertTrue(JpegSplice.hasExtraImages(withMetadata(photoWithTables(), PhotoType.PORTRAIT, item, item)!!))
    }

    /** A photo whose scan [JpegSplice.imageEnd] can follow. */
    private fun photoWithTables() = photo.copyOf(12) + bytes(0xFF, 0xDB, 0, 3, 0, 0xFF, 0xDA, 0, 2, 1, 2, 3, 0xFF, 0xD9)
}
