package com.fearmikey.camera.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoColorTest {
    private val ultraHdrFormat = 1 // CameraX OUTPUT_FORMAT_JPEG_ULTRA_HDR
    private val jpegFormat = 0

    @Test
    fun ultraHdrIsOnByDefaultAndRichColorOff() {
        // Matches the Pixel camera's defaults.
        val prefs = UserPreferences()
        assertTrue(prefs.ultraHdr)
        assertFalse(prefs.richColor)
    }

    @Test
    fun ultraHdrOnlyForPhotoMode() {
        val on = UserPreferences(ultraHdr = true)
        assertTrue(PhotoColor.wantsUltraHdr(on, CameraMode.PHOTO))
        // Processed or analysis-only modes bind a plain JPEG ImageCapture.
        for (mode in CameraMode.entries - CameraMode.PHOTO) {
            assertFalse(mode.name, PhotoColor.wantsUltraHdr(on, mode))
        }
        assertFalse(PhotoColor.wantsUltraHdr(UserPreferences(ultraHdr = false), CameraMode.PHOTO))
    }

    @Test
    fun ultraHdrNeedsTheCameraAndAndroid14() {
        val both = setOf(jpegFormat, ultraHdrFormat)
        assertTrue(PhotoColor.bindUltraHdr(true, 34, both, ultraHdrFormat))
        assertTrue(PhotoColor.bindUltraHdr(true, 35, both, ultraHdrFormat))
        assertFalse(PhotoColor.bindUltraHdr(true, 33, both, ultraHdrFormat))
        assertFalse(PhotoColor.bindUltraHdr(true, 34, setOf(jpegFormat), ultraHdrFormat))
        assertFalse(PhotoColor.bindUltraHdr(false, 34, both, ultraHdrFormat))
    }

    @Test
    fun displayP3OnlyWhenEverySessionFormatSupportsIt() {
        val p3 = setOf(PhotoColor.FORMAT_PRIVATE, PhotoColor.FORMAT_YUV_420_888, PhotoColor.FORMAT_JPEG)
        val hdr = listOf(PhotoColor.FORMAT_PRIVATE, PhotoColor.FORMAT_JPEG)
        assertTrue(PhotoColor.useDisplayP3(true, 34, CapturePipeline.HDR, p3, hdr))
        assertTrue(PhotoColor.useDisplayP3(true, 34, CapturePipeline.NIGHT, p3, listOf(PhotoColor.FORMAT_PRIVATE, PhotoColor.FORMAT_YUV_420_888)))
        // RAW + JPEG: the camera didn't list RAW for P3, so the session stays sRGB.
        assertFalse(
            PhotoColor.useDisplayP3(true, 34, CapturePipeline.RAW_STILL, p3, hdr + PhotoColor.FORMAT_RAW_SENSOR)
        )
        assertTrue(PhotoColor.useDisplayP3(true, 34, CapturePipeline.RAW_STILL, p3, hdr))
        assertFalse(PhotoColor.useDisplayP3(false, 34, CapturePipeline.HDR, p3, hdr))
        assertFalse(PhotoColor.useDisplayP3(true, 33, CapturePipeline.HDR, p3, hdr))
        assertFalse(PhotoColor.useDisplayP3(true, 34, CapturePipeline.HDR, emptySet(), hdr))
        assertFalse(PhotoColor.useDisplayP3(true, 34, CapturePipeline.HDR, p3, emptyList()))
    }

    @Test
    fun displayP3NeverForPipelinesThatCantKeepIt() {
        val p3 = setOf(PhotoColor.FORMAT_PRIVATE, PhotoColor.FORMAT_YUV_420_888, PhotoColor.FORMAT_JPEG)
        val all = p3.toList()
        for (p in CapturePipeline.entries - PhotoColor.CAMERA2_P3_PIPELINES) {
            assertFalse(p.name, PhotoColor.useDisplayP3(true, 34, p, p3, all))
        }
        // Every P3 pipeline is a Camera2 one (CameraX has no color-space option).
        assertTrue(PhotoColor.CAMERA2_P3_PIPELINES.all { it.usesCamera2 })
    }

    @Test
    fun logLineNamesTheFallback() {
        assertEquals("Ultra HDR off", PhotoColor.describeUltraHdr(wanted = false, bound = false))
        assertEquals("Ultra HDR on (JPEG_R)", PhotoColor.describeUltraHdr(wanted = true, bound = true))
        assertEquals("Ultra HDR unsupported -> JPEG", PhotoColor.describeUltraHdr(wanted = true, bound = false))
    }
}
