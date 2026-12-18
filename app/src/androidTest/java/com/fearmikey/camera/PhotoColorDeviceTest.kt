package com.fearmikey.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Gainmap
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fearmikey.camera.data.engine.processing.ImageTags
import com.fearmikey.camera.data.repository.MediaSaver
import com.fearmikey.camera.domain.model.JpegIcc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * Ultra HDR and Rich color on a real Android 14+ runtime: the platform behavior the capture paths
 * rely on (gain maps through decode, region decode and createBitmap) and the app's own tagging
 * (ImageTags, MediaSaver). Run: am instrument -w -e class com.fearmikey.camera.PhotoColorDeviceTest
 */
@RunWith(AndroidJUnit4::class)
class PhotoColorDeviceTest {
    private val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)

    @Before
    fun needsAndroid14() = assumeTrue(Build.VERSION.SDK_INT >= 34)

    private fun photo(colorSpace: ColorSpace = ColorSpace.get(ColorSpace.Named.SRGB), gainmap: Boolean = true): Bitmap {
        val b = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888, false, colorSpace)
        for (y in 0 until 48) for (x in 0 until 64) b.setPixel(x, y, Color.rgb(x * 4, y * 5, 128))
        if (gainmap) {
            val contents = Bitmap.createBitmap(16, 12, Bitmap.Config.ALPHA_8)
            contents.eraseColor(Color.argb(200, 0, 0, 0))
            b.gainmap = Gainmap(contents).apply {
                setRatioMax(4f, 4f, 4f)
                displayRatioForFullHdr = 4f
            }
        }
        return b
    }

    private fun Bitmap.jpeg(): ByteArray = ByteArrayOutputStream().use {
        assertTrue(compress(Bitmap.CompressFormat.JPEG, 95, it))
        it.toByteArray()
    }

    private fun decode(bytes: ByteArray): Bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, ImageTags.decodeOptions())

    @Test
    fun gainmapSurvivesEncodeAndDecode() {
        val back = decode(photo().jpeg())
        assertTrue("decoded JPEG_R has a gain map", back.hasGainmap())
        assertEquals(4f, back.gainmap!!.ratioMax[0], 0.05f)
    }

    @Test
    fun rotateAndCropCarryTheGainmapAndColorSpace() {
        // CameraXProvider's rotation and viewfinder crop rely on this platform behavior.
        val src = decode(photo(p3).jpeg())
        val turned = Bitmap.createBitmap(src, 4, 4, 40, 30, Matrix().apply { postRotate(90f) }, true)
        assertTrue(turned.hasGainmap())
        assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, turned.colorSpace!!.id)
        assertEquals(30, turned.width)
    }

    @Test
    fun transformedKeepsTheGainmapWithoutTheShader() {
        // ImageTags.transformed: same result shape as createBitmap, gain map turned and cropped too.
        val src = decode(photo(p3).jpeg())
        val m = Matrix().apply { postRotate(90f) }
        val out = ImageTags.transformed(src, 4, 8, 40, 32, m, true)
        assertEquals(32, out.width)
        assertEquals(40, out.height)
        assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, out.colorSpace!!.id)
        assertTrue(out.hasGainmap())
        val map = out.gainmap!!.gainmapContents
        assertEquals(8, map.width)
        assertEquals(10, map.height)
        assertEquals(4f, out.gainmap!!.ratioMax[0], 0.05f)
        assertTrue("source keeps its gain map", src.hasGainmap())
        // Pixels match the platform's own transform (within rounding).
        val platform = Bitmap.createBitmap(src, 4, 8, 40, 32, m, true)
        for ((px, py) in listOf(5 to 7, 20 to 20, 30 to 35)) {
            val a = platform.getPixel(px, py)
            val b = out.getPixel(px, py)
            for (shift in listOf(16, 8, 0)) {
                assertTrue("pixel $px,$py", kotlin.math.abs((a shr shift and 0xFF) - (b shr shift and 0xFF)) <= 2)
            }
        }
    }

    @Test
    fun regionDecoderKeepsTheGainmap() {
        // Extended zoom decodes only the crop of an Ultra HDR frame.
        val bytes = photo(p3).jpeg()
        val region = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size)
            .run { try { decodeRegion(Rect(8, 8, 40, 32), null) } finally { recycle() } }
        assertEquals(32, region.width)
        assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, region.colorSpace!!.id)
        assertTrue("region decode of JPEG_R keeps the gain map", region.hasGainmap())
    }

    @Test
    fun carryTagsAProcessedPhotoLikeItsSource() {
        // GPU binning and Zoom Enhance make fresh (untagged sRGB) bitmaps of the same framing.
        val src = decode(photo(p3).jpeg())
        val processed = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        assertFalse(processed.hasGainmap())
        ImageTags.carry(src, processed)
        assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, processed.colorSpace!!.id)
        assertTrue(processed.hasGainmap())
        src.recycle() // the copy must not depend on the source
        val back = decode(processed.jpeg())
        assertTrue(back.hasGainmap())
        assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, back.colorSpace!!.id)
    }

    @Test
    fun linearProfilesOnCameraJpegsAreReadAsGammaEncoded() {
        // The Android 14 emulator's Ultra HDR JPEGs carry a linear-transfer profile.
        val linear = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888, false, ColorSpace.get(ColorSpace.Named.LINEAR_SRGB))
        assertTrue(ImageTags.normalizeDecoded(linear).colorSpace!!.isSrgb)
        val p3Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888, false, p3)
        assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, ImageTags.normalizeDecoded(p3Bitmap).colorSpace!!.id)
    }

    @Test
    fun carryLeavesSdrPhotosAlone() {
        val src = photo(gainmap = false)
        val processed = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
        ImageTags.carry(src, processed)
        assertFalse(processed.hasGainmap())
        assertTrue(processed.colorSpace!!.isSrgb)
    }

    @Test
    fun p3ProfileGoesOnCameraJpegsFromP3Sessions() {
        assertTrue(ImageTags.displayP3IccSegments.isNotEmpty())
        // The platform encoder tags sRGB too; a camera JPEG may carry that, or no profile at all.
        val srgbTagged = photo(gainmap = false).jpeg()
        val untagged = stripIcc(srgbTagged)
        assertFalse(JpegIcc.hasIccProfile(untagged))
        assertTrue(decode(untagged).colorSpace!!.isSrgb)
        for (bytes in listOf(untagged, srgbTagged)) {
            val fixed = ImageTags.ensureDisplayP3Profile(bytes)
            assertTrue(JpegIcc.hasIccProfile(fixed))
            assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, decode(fixed).colorSpace!!.id)
        }
    }

    private fun stripIcc(jpeg: ByteArray): ByteArray {
        val drop = JpegIcc.segments(jpeg).filter { s -> JpegIcc.iccSegments(jpeg).any { it.size == s.end - s.start && jpeg.copyOfRange(s.start, s.end).contentEquals(it) } }
        val out = ByteArrayOutputStream()
        var pos = 0
        for (s in drop) { out.write(jpeg, pos, s.start - pos); pos = s.end }
        out.write(jpeg, pos, jpeg.size - pos)
        return out.toByteArray()
    }

    @Test
    fun mediaSaverKeepsGainmapAndP3ThroughExif() {
        // MediaSaver rewrites EXIF after encoding; the gain map and profile must survive it.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val uri = MediaSaver(context).saveJpeg(photo(p3), "TEST_ULTRAHDR")
        assertNotNull(uri)
        try {
            val bytes = context.contentResolver.openInputStream(uri!!)!!.use { it.readBytes() }
            val back = decode(bytes)
            assertTrue("saved photo keeps the gain map", back.hasGainmap())
            assertEquals(ColorSpace.Named.DISPLAY_P3.ordinal, back.colorSpace!!.id)
        } finally {
            context.contentResolver.delete(uri!!, null, null)
        }
    }
}
