package com.fearmikey.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Gainmap
import android.media.ExifInterface
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fearmikey.camera.domain.model.JpegSplice
import com.fearmikey.camera.domain.model.MotionPhoto
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A clip behind an Ultra HDR photo as Android's own encoder writes it: the photo keeps its gain map, EXIF and pixels. */
@RunWith(AndroidJUnit4::class)
class MotionPhotoDeviceTest {
    private val cache: File = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    @Test
    fun ultraHdrPhotoKeepsItsGainMap() {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val photo = File.createTempFile("ultra", ".jpg", cache)
        val clip = File.createTempFile("clip", ".mp4", cache)
        try {
            val base = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 120, 40)) }
            val map = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(90, 90, 90)) }
            base.gainmap = Gainmap(map).apply { setRatioMax(4f, 4f, 4f) }
            val bytes = ByteArrayOutputStream().also { base.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
            photo.writeBytes(bytes)
            ExifInterface(photo.path).apply { setAttribute(ExifInterface.TAG_MODEL, "Test"); saveAttributes() }
            val before = BitmapFactory.decodeFile(photo.path)
            assertNotNull("the encoder wrote no gain map", before.gainmap)

            val roomy = MotionPhoto.reserve(photo.readBytes())
            assertNotNull("no room", roomy)
            photo.writeBytes(roomy!!)
            check(photo, before, "with room")

            clip.writeBytes(ByteArray(50_000) { (it * 7).toByte() })
            assertTrue(RandomAccessFile(photo, "rw").use { MotionPhoto.attach(it.channel, it.channel, clip, 1_500_000) })
            check(photo, before, "with clip")
            val file = photo.readBytes()
            assertTrue(clip.readBytes().contentEquals(file.copyOfRange(file.size - 50_000, file.size)))
            assertTrue(JpegSplice.imageEnd(file)!! < file.size - 50_000) // the gain map is between
        } finally {
            photo.delete()
            clip.delete()
        }
    }

    private fun check(photo: File, before: Bitmap, what: String) {
        val now = BitmapFactory.decodeFile(photo.path)
        assertTrue("$what: pixels", now.sameAs(before))
        assertNotNull("$what: gain map", now.gainmap)
        assertEquals(what, before.gainmap!!.gainmapContents.width, now.gainmap!!.gainmapContents.width)
        assertEquals(what, before.gainmap!!.ratioMax.toList(), now.gainmap!!.ratioMax.toList())
        assertEquals(what, "Test", ExifInterface(photo.path).getAttribute(ExifInterface.TAG_MODEL))
    }
}
