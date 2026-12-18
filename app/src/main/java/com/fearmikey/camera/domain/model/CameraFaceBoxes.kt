package com.fearmikey.camera.domain.model

import kotlin.math.abs

/**
 * Turns the camera's own face detection (Camera2 STATISTICS_FACES) into the face boxes the palm
 * timer works with, so GestureAnalyzer can skip its own face search (FaceLocator, most of its
 * per-frame cost) whenever the camera reports faces. Pure math, unit tested (CameraFaceBoxesTest).
 *
 * The palm timer's decisions (PalmTriggerPolicy, PalmRegions) take faces as FaceLocator's head
 * boxes in the analyzer's world-upright frame. So camera faces go through the same steps:
 *  1. crop-region normalized, sensor orientation (SensorFaceDetection) -> normalized in the
 *     analysis buffer (the analysis stream is the crop region center-cropped to its aspect);
 *  2. turned by the analyzer's rotation (image rotation + device rotation) to world-upright,
 *     like GestureAnalyzer's own crops (no mirroring: analysis frames aren't mirrored either);
 *  3. reshaped into FaceLocator's head box ([headBoxFromEyes]): eye distance = rectangle width /
 *     [FACE_WIDTH_PER_EYE] (1.65), eye midpoint = rectangle center x, [EYE_LINE] (15%) down from
 *     its top; so the policy sees the same head size and position it was tuned on;
 *  4. largest first, faces under [MIN_RELATIVE_SIZE] of the largest dropped (FaceLocator's rule).
 */
object CameraFaceBoxes {

    /**
     * A camera face rectangle is about this many eye distances wide. A Pixel's rectangle is tight
     * (just above the eyes to just below the mouth, about half the face's width; owner's phone
     * screenshot): its whole face is FaceBoxShape.DRAW_WIDTH (1.45) x the rectangle, and the
     * whole face is FaceLocator's head box width, 2.4 eye distances, so 2.4 / 1.45 = 1.65.
     */
    const val FACE_WIDTH_PER_EYE = 2.4f / FaceBoxShape.DRAW_WIDTH
    /** The eyes sit just below the rectangle's top edge (it starts just above the eyes). */
    const val EYE_LINE = 0.15f
    /** FaceLocator: group shots ignore faces much smaller than the main one. */
    const val MIN_RELATIVE_SIZE = 0.45f

    /**
     * FaceLocator's head box around the eye midpoint ([midX], [midY], pixels of a [width] x
     * [height] frame) for eyes [eye] pixels apart, normalized and clipped to the frame.
     */
    fun headBoxFromEyes(midX: Float, midY: Float, eye: Float, width: Int, height: Int): NormRect = NormRect(
        ((midX - 1.2f * eye) / width).coerceIn(0f, 1f),
        ((midY - 1.3f * eye) / height).coerceIn(0f, 1f),
        ((midX + 1.2f * eye) / width).coerceIn(0f, 1f),
        ((midY + 1.9f * eye) / height).coerceIn(0f, 1f),
    )

    /** An upright face rectangle (normalized in a [width] x [height] frame) -> FaceLocator's head box. */
    fun headBoxFromFaceRect(face: NormRect, width: Int, height: Int): NormRect {
        val eye = face.width * width / FACE_WIDTH_PER_EYE
        val midX = face.centerX * width
        val midY = (face.top + EYE_LINE * face.height) * height
        return headBoxFromEyes(midX, midY, eye, width, height)
    }

    /**
     * Camera faces (crop-region normalized, sensor orientation) -> head boxes in the analyzer's
     * world-upright frame. [bufferWidth] x [bufferHeight] is the analysis buffer as delivered
     * (sensor orientation), [rotation] the clockwise turn that makes it upright.
     */
    fun toUprightHeadBoxes(
        faces: List<NormRect>,
        cropWidth: Int,
        cropHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        rotation: Int,
    ): List<NormRect> {
        if (faces.isEmpty()) return emptyList()
        val area = ViewfinderMapping.streamArea(cropWidth, cropHeight, bufferWidth, bufferHeight)
        val turned = ((rotation % 360) + 360) % 360 % 180 != 0
        val uprightW = if (turned) bufferHeight else bufferWidth
        val uprightH = if (turned) bufferWidth else bufferHeight
        val upright = faces
            .map { ViewfinderMapping.rotate(ViewfinderMapping.cropToStream(it, area), rotation) }
            // Faces the analysis stream doesn't show (outside its crop of the sensor) don't count.
            .filter { it.centerX in 0f..1f && it.centerY in 0f..1f }
            .sortedByDescending { it.width * uprightW }
        val largest = upright.firstOrNull()?.width ?: return emptyList()
        return upright
            .filter { it.width >= largest * MIN_RELATIVE_SIZE }
            .map { headBoxFromFaceRect(it, uprightW, uprightH) }
    }
}

/**
 * The camera's recent face results, for matching to analysis frames by sensor timestamp (the
 * analysis ImageProxy carries the same SENSOR_TIMESTAMP as the capture result of its frame).
 * Thread-safe: written from the camera's result thread, read from the analysis thread.
 */
class CameraFaceHistory(private val capacity: Int = 16) {

    /** One capture result: [faces] crop-normalized in sensor orientation, largest first. */
    class Sample(val timestampNs: Long, val faces: List<NormRect>, val cropWidth: Int, val cropHeight: Int)

    private val samples = ArrayDeque<Sample>()
    private var lastFaceNs = Long.MIN_VALUE
    private var supported = false

    @Synchronized
    fun add(sample: Sample) {
        supported = true
        samples.addLast(sample)
        while (samples.size > capacity) samples.removeFirst()
        if (sample.faces.isNotEmpty()) lastFaceNs = maxOf(lastFaceNs, sample.timestampNs)
    }

    /** The camera stopped (rebind, other camera): forget everything. */
    @Synchronized
    fun clear() {
        samples.clear()
        lastFaceNs = Long.MIN_VALUE
        supported = false
    }

    /**
     * The result for the frame taken at [frameNs], or null when the analyzer should find faces
     * itself: no result within [maxSkewNs] of the frame (stale or missing), or the camera has not
     * reported a face for [quietNs] (it may list face detection and never report one, like the
     * emulator, or miss a face the framework detector finds).
     */
    @Synchronized
    fun facesFor(frameNs: Long, maxSkewNs: Long = MAX_SKEW_NS, quietNs: Long = QUIET_NS): Sample? {
        if (!supported || samples.isEmpty()) return null
        if (lastFaceNs == Long.MIN_VALUE || frameNs - lastFaceNs > quietNs) return null
        val nearest = samples.minByOrNull { abs(it.timestampNs - frameNs) } ?: return null
        return nearest.takeIf { abs(it.timestampNs - frameNs) <= maxSkewNs }
    }

    companion object {
        /** About three frames at 30 fps: older (or newer) results describe another moment. */
        const val MAX_SKEW_NS = 100_000_000L
        /** After this long without a face from the camera, the analyzer searches faces itself again. */
        const val QUIET_NS = 1_000_000_000L
    }
}
