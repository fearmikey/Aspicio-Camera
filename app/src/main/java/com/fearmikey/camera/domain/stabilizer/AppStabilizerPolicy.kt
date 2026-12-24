package com.fearmikey.camera.domain.stabilizer

/**
 * Whether a video with Stabilization on Standard is recorded with the app's own stabilizer or left to
 * the phone's. Decided before each recording from facts, never from the phone's name; the user isn't
 * asked or told (the log says why). Further conditions: speed and memory ([AppStabilizerBudget]).
 *
 * Two things are left out on purpose. The zoom: a clip keeps what it starts with, and the phone's
 * stabilization fails in clips that zoom in later (the owner's 10x to 0.5x to 10x, 2026-12-22). The
 * light: this one needs the lens's optical stabilization off, which should cost sharpness in the
 * dark, but at 1/30 s and 10x, the longest exposure a 30 fps video can have, the owner's clips blurred no
 * more than with the phone's strongest. Test data records the ISO, should darker scenes differ.
 */
object AppStabilizerPolicy {
    /** What the settings ask for; known before a camera is bound. */
    data class Request(
        val standard: Boolean, val frontCamera: Boolean, val fullHd: Boolean, val fps: Int?, val hdr: Boolean,
    )

    /** What the phone can do; asked at bind time. */
    data class Device(
        val gyro: Boolean,
        /** SENSOR_INFO_TIMESTAMP_SOURCE is REALTIME: frames and gyro share a clock. */
        val sharedClock: Boolean,
        /** LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, null or empty without optical stabilization. */
        val opticalModes: IntArray?,
        /**
         * How late the gyro is stamped has been measured ([GyroDelayBook]). Android sets no useful bound for it, and
         * at 10x 5 to 10 ms unaccounted for leave as much shake as the phone's stabilization or more
         * (tools/pan-harness, run.sh choice).
         */
        val gyroOffsetKnown: Boolean,
    )

    /** Null when it can run, else why not (for the log). */
    fun refusal(r: Request): String? = when {
        !r.standard -> "Stabilization isn't on Standard"
        r.frontCamera -> "front camera"
        !r.fullHd -> "only 1080p so far"
        r.fps == 60 -> "only 30 fps so far"
        r.hdr -> "no HDR video so far"
        else -> null
    }

    fun refusal(d: Device): String? = when {
        !d.gyro -> "no gyroscope"
        !d.sharedClock -> "camera and gyroscope don't share a clock"
        !d.gyroOffsetKnown -> "this phone's gyroscope delay isn't known yet"
        d.opticalModes != null && d.opticalModes.isNotEmpty() && OPTICAL_OFF !in d.opticalModes ->
            // The lens would move the picture without the gyro knowing: correcting for shake it already
            // took out puts that shake back in.
            "optical stabilization can't be turned off"
        else -> null
    }

    /** CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF. */
    const val OPTICAL_OFF = 0
}
