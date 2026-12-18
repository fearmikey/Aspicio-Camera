package com.fearmikey.camera.domain.model

/**
 * "Ultra HDR" and "Rich color" photo decisions, kept free of Android types so they are unit-tested
 * (PhotoColorTest). Android format and color-space ids are passed in as plain ints.
 *
 * Ultra HDR: CameraX's ImageCapture writes JPEG_R (a normal JPEG plus a gain map) in Photo mode
 * where the camera lists it. The plain photo is saved by CameraX as is; the 12 MP (GPU-binned),
 * extended-zoom and Zoom Enhance photos carry the gain map over to the photo they save, because
 * they only scale, crop and turn the frame. Every other mode binds a plain JPEG ImageCapture.
 *
 * Rich color: CameraX 1.5 has no color-space option, so Display P3 is only used by the Camera2
 * captures ([CAMERA2_P3_PIPELINES]), on Android 14+, when the camera lists Display P3 for every
 * stream format of that session. Their bitmaps are tagged Display P3 and saved with its ICC profile.
 */
object PhotoColor {
    /** android.graphics.ImageFormat ids used in the session checks. */
    const val FORMAT_PRIVATE = 0x22
    const val FORMAT_YUV_420_888 = 0x23
    const val FORMAT_JPEG = 0x100
    const val FORMAT_RAW_SENSOR = 0x20
    /** ImageFormat.JPEG_R (Android 14): what an Ultra HDR ImageCapture hands to in-memory captures. */
    const val FORMAT_JPEG_R = 0x1005

    /** Camera output formats holding JPEG bytes (decoded with BitmapFactory, gain map included). */
    fun isJpegFormat(format: Int): Boolean = format == FORMAT_JPEG || format == FORMAT_JPEG_R

    /** First Android version with JPEG_R, gain maps on Bitmap and camera color spaces (14). */
    const val MIN_SDK = 34

    /** Camera2 captures that keep Display P3 from the sensor to the saved file. */
    val CAMERA2_P3_PIPELINES: Set<CapturePipeline> = setOf(
        CapturePipeline.HDR,
        CapturePipeline.NIGHT,
        CapturePipeline.LONG_EXPOSURE,
        CapturePipeline.RAW_STILL,
    )

    /** The user wants Ultra HDR photos from the CameraX ImageCapture bound for [mode]. */
    fun wantsUltraHdr(prefs: UserPreferences, mode: CameraMode): Boolean =
        prefs.ultraHdr && mode == CameraMode.PHOTO

    /**
     * Ultra HDR is bound when wanted and the camera lists it ([supportedOutputFormats] holds
     * CameraX's ImageCaptureCapabilities formats, [ultraHdrFormat] is OUTPUT_FORMAT_JPEG_ULTRA_HDR).
     */
    fun bindUltraHdr(wanted: Boolean, sdkInt: Int, supportedOutputFormats: Set<Int>, ultraHdrFormat: Int): Boolean =
        wanted && sdkInt >= MIN_SDK && ultraHdrFormat in supportedOutputFormats

    /**
     * A Camera2 session for [pipeline] uses Display P3 when Rich color is on, the phone runs
     * Android 14+, and the camera lists Display P3 for every format in [sessionFormats]
     * ([p3Formats] = ColorSpaceProfiles.getSupportedImageFormatsForColorSpace(DISPLAY_P3)).
     * A RAW stream counts too: when the camera doesn't list it, RAW + JPEG stays sRGB rather
     * than risking a session the camera rejects.
     */
    fun useDisplayP3(
        richColor: Boolean,
        sdkInt: Int,
        pipeline: CapturePipeline,
        p3Formats: Set<Int>,
        sessionFormats: Collection<Int>,
    ): Boolean = richColor && sdkInt >= MIN_SDK && pipeline in CAMERA2_P3_PIPELINES &&
        sessionFormats.isNotEmpty() && sessionFormats.all { it in p3Formats }

    /** One logcat line per bind / capture, so a phone log shows what each photo was saved as. */
    fun describeUltraHdr(wanted: Boolean, bound: Boolean): String = when {
        !wanted -> "Ultra HDR off"
        bound -> "Ultra HDR on (JPEG_R)"
        else -> "Ultra HDR unsupported -> JPEG"
    }
}
