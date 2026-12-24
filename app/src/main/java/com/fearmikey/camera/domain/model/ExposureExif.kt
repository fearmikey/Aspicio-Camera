package com.fearmikey.camera.domain.model

import kotlin.math.abs
import kotlin.math.roundToLong

/** The exposure time as android.media.ExifInterface can store it. */
object ExposureExif {
    /** ExifInterface keeps ExposureTime as a whole number of 1/10000 s and cuts off the rest. */
    private const val STEPS_PER_SECOND = 10_000
    /** Largest error worth writing down (about 1/14 stop). */
    private const val MAX_ERROR = 0.05

    /**
     * Value for ExifInterface.TAG_EXPOSURE_TIME (seconds), or null when the stored time would be
     * wrong: 1/8000 s would be read back as 1/10000 s, and a shorter one as 0.
     */
    fun seconds(exposureNs: Long): String? {
        val steps = exposureNs / 1e9 * STEPS_PER_SECOND
        val stored = steps.roundToLong()
        if (stored <= 0 || abs(stored - steps) > MAX_ERROR * steps) return null
        // Half a step more, so that cutting off gives the rounded number.
        return ((stored + 0.5) / STEPS_PER_SECOND).toString()
    }
}
