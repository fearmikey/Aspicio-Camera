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
    /** Taken from a neighboring frame: this frame's own result hasn't come (yet). */
    val estimated: Boolean = false,
    /** What the choice of [focalPx] was made from, for the debug recording. */
    val report: Report? = null,
    /**
     * Nothing steadied this frame, so its picture moves exactly as the phone turns: electronic stabilization is
     * reported off, and optical too, or the lens has none. False when in doubt.
     */
    val unsteadied: Boolean = false,
) {
    /** The camera's own words. Focal lengths in pixels per radian, 0 = not known. */
    data class Report(
        val focalActive: Double, val focalNominal: Double, val focalMain: Double, val source: FocalChoice.Source,
        val focalMm: Float?, val opticalMode: Int?, val electronicMode: Int?,
        /** What the app asked for, to compare with the above. */
        val opticalAsked: Int? = null, val electronicAsked: Int? = null,
        /** Sensitivity and the gain added after it (100 = none). */
        val iso: Int? = null, val boost: Int? = null,
    )

    /** Middle of the exposure of the row at [share] of the video's height along the readout. */
    fun rowNanos(share: Double): Long =
        startNanos + exposureNanos / 2 + (skewNanos * (firstRow + share * rowSpan)).toLong()

    val middleNanos: Long get() = rowNanos(0.5)
}

/**
 * Which pixels per radian to believe. The active lens's own data (id, focal length, crop) is the most
 * exact, but its three parts can disagree around a lens change, or for good: LENS_FOCAL_LENGTH isn't
 * documented to follow the lens in use. An error of several times makes the correction itself shake
 * the picture. The main lens times the zoom ratio is only good to a few percent, which is enough
 * (tools/pan-harness), and depends on nothing but the frame's zoom ratio: it decides.
 */
class FocalChoice {
    enum class Source { ACTIVE, NOMINAL, MAIN }

    class Picked(val view: LensView.Result, val source: Source)

    private val trusted = BooleanArray(2) { true }

    /**
     * [active]: active lens with the focal length the result reports. [nominal]: the same with the
     * one in the lens's description. [main]: main lens x zoom ratio. Null when nothing is known.
     */
    fun pick(active: LensView.Result?, nominal: LensView.Result?, main: LensView.Result?): Picked? {
        if (main == null) return active?.let { Picked(it, Source.ACTIVE) } ?: nominal?.let { Picked(it, Source.NOMINAL) }
        for ((i, c) in listOf(active, nominal).withIndex()) {
            if (c == null) continue
            val off = c.focalPx / main.focalPx
            // Once off, it has to come closer to count again: no flipping at the limit.
            val limit = if (trusted[i]) MAX_OFF else BACK_AT
            trusted[i] = off < limit && off > 1 / limit
            if (trusted[i]) return Picked(c, if (i == 0) Source.ACTIVE else Source.NOMINAL)
        }
        return Picked(main, Source.MAIN)
    }

    private companion object {
        const val MAX_OFF = 1.2
        const val BACK_AT = 1.1
    }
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

    /**
     * [view] with the rows a lens reads for it, when only the lens is known and not its crop: that
     * many pixels per radian take a centered part of its sensor. The telephoto at 10x reads about a
     * third of its rows, the main lens zoomed to 10x would read a tenth; the time between the
     * picture's first and last row, which leans fast moves, differs as much.
     */
    fun withRowsOf(view: Result, focalMm: Float, sensorWidthMm: Float, pixelArrayWidth: Int, activeHeight: Int, streamHeight: Int): Result {
        if (focalMm <= 0 || sensorWidthMm <= 0 || pixelArrayWidth <= 0 || activeHeight <= 0 || view.focalPx <= 0) return view
        val onSensor = focalMm.toDouble() / sensorWidthMm * pixelArrayWidth
        val span = streamHeight * onSensor / view.focalPx / activeHeight
        return if (span > 1) view else view.copy(firstRow = (1 - span) / 2, rowSpan = span)
    }
}
