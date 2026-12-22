package com.fearmikey.camera.domain.model

/**
 * Picks the Camera2 CONTROL_VIDEO_STABILIZATION_MODE for a [VideoStabilization] setting, used
 * by every video path (CameraXProvider.applyProConfigLive, Camera2Provider lens video and
 * time-lapse). Pure so it is unit-tested.
 *
 * - OFF -> OFF.
 * - STANDARD -> PREVIEW_STABILIZATION (Android 13+, when the camera lists it): the same
 *   low-latency stabilization on the viewfinder and the recording. Otherwise like STRONG.
 * - STRONG -> ON, the vendor's legacy video stabilization (strongest, with look-ahead; the
 *   viewfinder is often not stabilized). OFF when the camera lists modes without ON.
 * - SMOOTH_PAN -> like STANDARD: this is what records wherever the app's own stabilizer can't
 *   (SmoothPanPolicy); with it running, CameraXProvider turns the camera's off.
 *
 * [availableModes] is CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES; null means unknown, which
 * keeps the old behavior (ON for STANDARD/STRONG).
 */
object VideoStabilizationPolicy {
    // Same values as CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_* (checked in the test).
    const val MODE_OFF = 0
    const val MODE_ON = 1
    const val MODE_PREVIEW_STABILIZATION = 2

    /** First Android version with PREVIEW_STABILIZATION (Build.VERSION_CODES.TIRAMISU). */
    const val PREVIEW_STABILIZATION_MIN_SDK = 33

    fun camera2Mode(setting: VideoStabilization, availableModes: IntArray?, sdkInt: Int): Int = when (setting) {
        VideoStabilization.OFF -> MODE_OFF
        VideoStabilization.STANDARD, VideoStabilization.SMOOTH_PAN ->
            if (sdkInt >= PREVIEW_STABILIZATION_MIN_SDK && availableModes?.contains(MODE_PREVIEW_STABILIZATION) == true) {
                MODE_PREVIEW_STABILIZATION
            } else {
                legacyOn(availableModes)
            }
        VideoStabilization.STRONG -> legacyOn(availableModes)
    }

    private fun legacyOn(availableModes: IntArray?): Int =
        if (availableModes == null || MODE_ON in availableModes) MODE_ON else MODE_OFF

    fun modeName(mode: Int): String = when (mode) {
        MODE_OFF -> "OFF"
        MODE_ON -> "ON"
        MODE_PREVIEW_STABILIZATION -> "PREVIEW_STABILIZATION"
        else -> "UNKNOWN($mode)"
    }

    /** Log line shared by both providers, e.g. "Video stabilization: STANDARD -> ON (camera lists [OFF, ON])". */
    fun describe(setting: VideoStabilization, availableModes: IntArray?, mode: Int): String =
        "Video stabilization: ${setting.name} -> ${modeName(mode)} (camera lists " +
            (availableModes?.joinToString(prefix = "[", postfix = "]") { modeName(it) } ?: "nothing") + ")"
}
