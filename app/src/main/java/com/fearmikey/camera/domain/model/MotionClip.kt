package com.fearmikey.camera.domain.model

import kotlin.math.min
import kotlin.math.roundToInt

/** One encoded picture or piece of sound; [timeUs] counts on the camera's clock. */
class ClipSample(val timeUs: Long, val isKey: Boolean, val data: ByteArray)

/**
 * The last seconds of the viewfinder, encoded, in memory: what a motion photo's clip starts with
 * was shown before the shutter was pressed. Not thread-safe. Unit-tested in MotionClipTest.
 */
class ClipBuffer {
    private val samples = ArrayDeque<ClipSample>()

    val bytes: Int get() = samples.sumOf { it.data.size }
    val startUs: Long? get() = samples.firstOrNull()?.timeUs

    fun add(sample: ClipSample) {
        samples.addLast(sample)
    }

    fun clear() = samples.clear()

    /** Forgets what isn't needed to play from [timeUs] on: playing starts at a key picture. */
    fun keepFrom(timeUs: Long) {
        val first = samples.indexOfLast { it.isKey && it.timeUs <= timeUs }
        repeat(first.coerceAtLeast(0)) { samples.removeFirst() }
    }

    /** What plays from [fromUs] to [toUs]. It starts with the key picture at or before [fromUs], else with the first one there is. */
    fun cut(fromUs: Long, toUs: Long): List<ClipSample> {
        val first = samples.indexOfLast { it.isKey && it.timeUs <= fromUs }.takeIf { it >= 0 } ?: samples.indexOfFirst { it.isKey }
        return if (first < 0) emptyList() else samples.drop(first).takeWhile { it.timeUs <= toUs }
    }
}

/** How long, how large and which way up a motion photo's clip is. Unit-tested in MotionClipTest. */
object MotionClip {
    const val BEFORE_US = 1_500_000L
    const val AFTER_US = 1_500_000L

    /** A clip may start at any key picture, so they come at least this often. */
    const val KEY_EVERY_US = 500_000L

    /** Shorter than this (the app was left right at the shutter) isn't worth a clip. */
    const val SHORTEST_US = 300_000L

    private const val MAX_SHORT = 1080
    private const val MAX_LONG = 1920

    /**
     * Size of the clip of an upright [width] x [height] viewfinder stream, of which the photo keeps
     * the middle in the shape [aspect] (long/short; null = all of it): at most 1080p, never larger
     * than the stream, in steps of [stepX] and [stepY] the encoder takes.
     */
    fun size(width: Int, height: Int, aspect: Float?, stepX: Int = 2, stepY: Int = 2): Pair<Int, Int> {
        val box = aspect?.let { FrameGeometry.centerCrop(width, height, it) } ?: FrameGeometry.Box(0, 0, width, height)
        val scale = minOf(1f, MAX_SHORT.toFloat() / min(box.width, box.height), MAX_LONG.toFloat() / maxOf(box.width, box.height))
        fun steps(length: Int, step: Int) = ((length * scale).roundToInt() / step * step).coerceAtLeast(step)
        return steps(box.width, stepX) to steps(box.height, stepY)
    }

    /**
     * The middle part (width and height, 0..1) of a [width] x [height] picture that fills a
     * [clipWidth] x [clipHeight] clip undistorted. [extraCrop]: zoom past the camera's own ([ExtendedZoom]).
     */
    fun visible(width: Int, height: Int, clipWidth: Int, clipHeight: Int, extraCrop: Float): Pair<Float, Float> {
        val stream = width.toFloat() / height
        val clip = clipWidth.toFloat() / clipHeight
        val zoom = extraCrop.coerceAtLeast(1f)
        return if (stream > clip) clip / stream / zoom to 1f / zoom else 1f / zoom to stream / clip / zoom
    }

    /**
     * Clockwise turn that makes the clip stand like the photo. Its pictures are upright for a phone
     * held upright, [deviceDegrees] is how the phone is held (Surface.ROTATION_* in degrees).
     * [unmirrored]: a front camera's clip that was turned back from how the viewfinder mirrors it.
     */
    fun rotation(deviceDegrees: Int, unmirrored: Boolean): Int = if (unmirrored) deviceDegrees % 360 else (360 - deviceDegrees) % 360

    /** H.264 at about 9 Mbit/s for 1080 x 1440. */
    fun bitRate(width: Int, height: Int): Int = (width * height * 30 * 0.2f).toInt()
}
