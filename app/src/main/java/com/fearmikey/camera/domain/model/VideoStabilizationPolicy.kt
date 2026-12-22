package com.fearmikey.camera.domain.model

/**
 * Picks the Camera2 stabilization controls for a [VideoStabilization] setting, used by every
 * video path (CameraXProvider.applyProConfigLive, Camera2Provider lens video and time-lapse).
 * Android has no strength control, only which stabilizers run. Pure so it is unit-tested.
 *
 * - OFF -> no electronic stabilization, and the optical one off too where the camera lets it be
 *   switched (the recording template may leave it on).
 * - STANDARD -> PREVIEW_STABILIZATION (Android 13+, when the camera lists it): the same low-latency
 *   stabilization on the viewfinder and the recording. Otherwise like STRONG.
 * - STRONG -> ON, the vendor's legacy video stabilization (strongest, with look-ahead; the
 *   viewfinder is often not stabilized). OFF when the camera lists modes without ON.
 * - SMOOTH_PAN -> the app's own stabilizer (SmoothPanPolicy): both of the camera's off. Where it
 *   can't run, [withoutOwn] makes it STANDARD, with everything that goes with that ([forZoom]).
 *
 * With electronic stabilization the optical mode isn't set: PREVIEW_STABILIZATION overrides it
 * and the camera picks what fits (CaptureRequest docs), and ON keeps what it always used.
 *
 * Optical stabilization alone is not offered: it is meant to take the blur out of single frames,
 * and a test build that recorded with it jittered more in slow pans at 10x than STANDARD does.
 */
object VideoStabilizationPolicy {
    // Same values as CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_* (checked in the test).
    const val MODE_OFF = 0
    const val MODE_ON = 1
    const val MODE_PREVIEW_STABILIZATION = 2

    // Same values as CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_* (checked in the test).
    const val OPTICAL_OFF = 0
    const val OPTICAL_ON = 1

    /** First Android version with PREVIEW_STABILIZATION (Build.VERSION_CODES.TIRAMISU). */
    const val PREVIEW_STABILIZATION_MIN_SDK = 33

    /** CONTROL_VIDEO_STABILIZATION_MODE and LENS_OPTICAL_STABILIZATION_MODE (null = leave it to the camera). */
    data class Choice(val videoMode: Int, val opticalMode: Int?)

    /**
     * [videoModes] is CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES (null = unknown, which keeps ON
     * for the electronic settings), [opticalModes] LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION
     * (null = no optical stabilization).
     */
    fun choose(setting: VideoStabilization, videoModes: IntArray?, opticalModes: IntArray?, sdkInt: Int): Choice = when (setting) {
        VideoStabilization.OFF, VideoStabilization.SMOOTH_PAN ->
            Choice(MODE_OFF, OPTICAL_OFF.takeIf { opticalModes?.contains(OPTICAL_OFF) == true })
        VideoStabilization.STANDARD ->
            Choice(previewOrLegacy(videoModes, sdkInt), null)
        VideoStabilization.STRONG -> Choice(legacyOn(videoModes), null)
    }

    /** What the camera is to do for [setting]: SMOOTH_PAN is STANDARD unless the app's own stabilizer runs. */
    fun withoutOwn(setting: VideoStabilization, ownRunning: Boolean): VideoStabilization =
        if (setting == VideoStabilization.SMOOTH_PAN && !ownRunning) VideoStabilization.STANDARD else setting

    private fun previewOrLegacy(videoModes: IntArray?, sdkInt: Int): Int =
        if (sdkInt >= PREVIEW_STABILIZATION_MIN_SDK && videoModes?.contains(MODE_PREVIEW_STABILIZATION) == true) {
            MODE_PREVIEW_STABILIZATION
        } else {
            legacyOn(videoModes)
        }

    private fun legacyOn(videoModes: IntArray?): Int =
        if (videoModes == null || MODE_ON in videoModes) MODE_ON else MODE_OFF

    /** Standard records with Strong from this zoom on, see [forZoom]. */
    const val STRONG_FROM_ZOOM = 7f
    /** ...and goes back below this one, so a zoom resting near the limit doesn't flip back and forth. */
    const val STRONG_UNTIL_ZOOM = 6f

    /**
     * The setting to use at [zoom] (1 = the main camera): STANDARD becomes STRONG for far zoom, OFF,
     * STRONG and SMOOTH_PAN stay as chosen. The caller decides before a recording starts and keeps it for the
     * whole clip: switching can make the camera reconfigure its streams.
     *
     * Why 7x: in handheld pans at 10x (Pixel 10 Pro XL) Strong had a third to half of Standard's
     * jitter in slow and medium pans. How far shake moves the picture depends on the total zoom,
     * whichever lens makes it, so the limit is not per lens. 5x is untested, so it stays Standard;
     * 7x is halfway between the two presets.
     *
     * Only where the camera lists ON, and only up to 1080p at 30 fps ([guaranteedSize]): beyond
     * that Android doesn't promise that ON stabilizes at all, and Standard might be the better one.
     */
    fun forZoom(
        setting: VideoStabilization,
        zoom: Float,
        strongNow: Boolean,
        videoModes: IntArray?,
        guaranteedSize: Boolean,
    ): VideoStabilization = when {
        setting != VideoStabilization.STANDARD || !guaranteedSize || videoModes?.contains(MODE_ON) != true -> setting
        zoom >= (if (strongNow) STRONG_UNTIL_ZOOM else STRONG_FROM_ZOOM) -> VideoStabilization.STRONG
        else -> setting
    }

    fun modeName(mode: Int): String = when (mode) {
        MODE_OFF -> "OFF"
        MODE_ON -> "ON"
        MODE_PREVIEW_STABILIZATION -> "PREVIEW_STABILIZATION"
        else -> "UNKNOWN($mode)"
    }

    private fun opticalName(mode: Int?): String = when (mode) {
        null -> "camera's choice"
        OPTICAL_OFF -> "OFF"
        OPTICAL_ON -> "ON"
        else -> "UNKNOWN($mode)"
    }

    /** What a CaptureResult reports, for the log. */
    fun describeReported(videoMode: Int?, opticalMode: Int?): String =
        "electronic ${videoMode?.let(::modeName) ?: "not reported"}, " +
            "optical ${opticalMode?.let(::opticalName) ?: "not reported"}"

    /**
     * Log line shared by both providers, e.g. "Video stabilization: STANDARD -> electronic ON,
     * optical camera's choice (camera lists electronic [OFF, ON], optical [OFF, ON])".
     */
    fun describe(setting: VideoStabilization, videoModes: IntArray?, opticalModes: IntArray?, choice: Choice): String {
        val video = videoModes?.joinToString(prefix = "[", postfix = "]") { modeName(it) } ?: "nothing"
        val optical = opticalModes?.joinToString(prefix = "[", postfix = "]") { opticalName(it) } ?: "nothing"
        return "Video stabilization: ${setting.name} -> electronic ${modeName(choice.videoMode)}, " +
            "optical ${opticalName(choice.opticalMode)} (camera lists electronic $video, optical $optical)"
    }
}
