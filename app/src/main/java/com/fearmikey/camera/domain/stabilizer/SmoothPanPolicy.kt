package com.fearmikey.camera.domain.stabilizer

/**
 * Whether a video is recorded with the app's own stabilizer (Stabilization > Smooth pan). It is
 * experimental and starts narrow: 1080p, 30 fps, SDR, back camera. Everything else gets Standard.
 */
object SmoothPanPolicy {
    /** What the settings ask for; known before a camera is bound. */
    data class Request(
        val selected: Boolean, val frontCamera: Boolean, val fullHd: Boolean, val fps: Int?, val hdr: Boolean,
    )

    /** What the phone can do; asked at bind time. */
    data class Device(
        val gyro: Boolean,
        /** SENSOR_INFO_TIMESTAMP_SOURCE is REALTIME: frames and gyro share a clock. */
        val sharedClock: Boolean,
        /** LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, null or empty without optical stabilization. */
        val opticalModes: IntArray?,
        val lowMemory: Boolean,
    )

    /** Null when Smooth pan can run, else why not (for the log). */
    fun refusal(r: Request): String? = when {
        !r.selected -> "not selected"
        r.frontCamera -> "front camera"
        !r.fullHd -> "only 1080p so far"
        r.fps == 60 -> "only 30 fps so far"
        r.hdr -> "no HDR video so far"
        else -> null
    }

    fun refusal(d: Device): String? = when {
        !d.gyro -> "no gyroscope"
        !d.sharedClock -> "camera and gyroscope don't share a clock"
        d.opticalModes != null && d.opticalModes.isNotEmpty() && OPTICAL_OFF !in d.opticalModes ->
            "optical stabilization can't be turned off"
        d.lowMemory -> "low-memory phone"
        else -> null
    }

    /**
     * LENS_OPTICAL_STABILIZATION_MODE to request with Smooth pan; null = the camera has none. Off:
     * the lens would move the picture without the gyro knowing, and correcting for shake it already
     * took out puts that shake back in.
     */
    fun opticalMode(modes: IntArray?): Int? = OPTICAL_OFF.takeIf { modes != null && it in modes }

    /** CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF. */
    const val OPTICAL_OFF = 0
}
