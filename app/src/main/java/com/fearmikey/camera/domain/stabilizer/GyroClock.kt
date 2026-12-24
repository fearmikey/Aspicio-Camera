package com.fearmikey.camera.domain.stabilizer

/**
 * How late a phone stamps its gyro samples against its camera frames, although both use the same
 * clock (a gyro's own filter delays it by a few ms, and no Android API tells). Uncorrected, a few
 * ms are the largest leftover shake at 10x.
 *
 * Measured per phone model from a recorded clip and its test data (tools/pan-harness/verdict.py
 * prints it). Phones that weren't measured keep their own stabilization (AppStabilizerPolicy).
 */
object GyroClock {
    /**
     * Pixel 10 Pro XL, Android 17, one clip of 2026-12-22: +2.6 ms at 10x on the telephoto (95%:
     * 2.4 to 2.8), +2.8 ms at 1x on the main lens (2.4 to 3.0), the same in every quarter of the clip.
     */
    private val LATE_MS = mapOf("Pixel 10 Pro XL" to 2.6)

    /** To subtract from SensorEvent.timestamp, null when never measured. [model] is Build.MODEL. */
    fun lateNanos(model: String): Long? = LATE_MS[model]?.let { (it * 1e6).toLong() }
}
