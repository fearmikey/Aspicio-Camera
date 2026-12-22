package com.fearmikey.camera.domain.stabilizer

/**
 * What the camera reports about one frame, as far as the stabilizer needs it. Times are in the
 * gyro's clock (elapsedRealtimeNanos).
 */
data class FrameView(
    /** SENSOR_TIMESTAMP: the first row of the sensor starts exposing. */
    val startNanos: Long,
    val exposureNanos: Long,
    /** SENSOR_ROLLING_SHUTTER_SKEW: from the sensor's first row to its last. */
    val skewNanos: Long,
    /** Pixels per radian in the middle of the video frame, for the lens and zoom of this frame. */
    val focalPx: Double,
    /** Which part of the sensor's rows the video shows: first row and span, as shares of its height. */
    val firstRow: Double = 0.0,
    val rowSpan: Double = 1.0,
    val zoom: Float = 1f,
    val lens: String? = null,
    /** The lens is held still (or has no optical stabilization): the gyro tells the whole story. */
    val lensStill: Boolean = true,
) {
    /** Middle of the exposure of the row at [share] of the video's height along the readout. */
    fun rowNanos(share: Double): Long =
        startNanos + exposureNanos / 2 + (skewNanos * (firstRow + share * rowSpan)).toLong()

    val middleNanos: Long get() = rowNanos(0.5)
}

/** Pixels per radian and rows used, from Camera2 lens data. */
object LensView {
    data class Result(val focalPx: Double, val firstRow: Double, val rowSpan: Double)

    /**
     * [focalMm] and [sensorWidthMm] with [pixelArrayWidth] give the lens's pixels per radian on the
     * sensor. The crop ([cropWidth] x [cropHeight] from row [cropTop], in active array pixels) is
     * what the zoom leaves; the [streamWidth] x [streamHeight] video (long side first) is the
     * largest centered part of it with the video's shape.
     */
    fun of(
        focalMm: Float, sensorWidthMm: Float, pixelArrayWidth: Int, activeHeight: Int,
        cropWidth: Double, cropHeight: Double, cropTop: Double,
        streamWidth: Int, streamHeight: Int,
    ): Result? {
        if (focalMm <= 0 || sensorWidthMm <= 0 || pixelArrayWidth <= 0 || activeHeight <= 0 || cropWidth <= 0 || cropHeight <= 0) return null
        val onSensor = focalMm.toDouble() / sensorWidthMm * pixelArrayWidth
        // Sensor pixels per video pixel.
        val scale = minOf(cropWidth / streamWidth, cropHeight / streamHeight)
        val rows = streamHeight * scale
        return Result(
            focalPx = onSensor / scale,
            firstRow = (cropTop + (cropHeight - rows) / 2) / activeHeight,
            rowSpan = rows / activeHeight,
        )
    }
}
