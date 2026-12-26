package com.fearmikey.camera.domain.model

import kotlin.math.abs

/**
 * The test pictures "Save Night test data" takes right after a Night photo, in the same session (debug
 * builds only, see NightTestData and NightTestSeriesCapture): the same view at several lens positions,
 * then with other camera processing. tools/night-harness/replay.py ranks their sharpness, which tells a
 * lens that is off from noise reduction that smears. Plain Kotlin (NightTestSeriesTest).
 */
object NightTestSeries {

    enum class Kind { FOCUS, AUTOFOCUS, PROCESSING, SHORT }

    /**
     * One picture. [focus] in diopters, null when the lens can't be set (or finds its own position:
     * [Kind.AUTOFOCUS]). [noiseReduction] and [edge] are the camera's mode numbers.
     */
    data class Step(val kind: Kind, val label: String, val focus: Float?, val noiseReduction: Int, val edge: Int)

    /** Blur circle between two neighboring lens positions, in picture pixels: enough to see, small enough to find the best. */
    private const val STEP_BLUR_PX = 5.0

    /** Used when the lens's data is incomplete: right for a 5x telephoto. */
    private const val DEFAULT_STEP = 0.06f
    private val STEP_RANGE = 0.03f..1f

    /** Lens positions in steps from the photo's: finer near it, and nearly to infinity and well toward the near side. */
    private val OFFSETS = listOf(-2, -1, 0, 1, 2, 4, 8)

    /**
     * Lens step in diopters that changes the blur circle by [STEP_BLUR_PX]: a point out of focus by D
     * diopters is f² / N * D wide on the sensor. [pixelMm]: width of a picture pixel on the sensor.
     */
    fun focusStep(focalMm: Float?, fNumber: Float?, pixelMm: Float?): Float {
        if (focalMm == null || fNumber == null || pixelMm == null || focalMm <= 0f || fNumber <= 0f || pixelMm <= 0f) return DEFAULT_STEP
        val pxPerDiopter = focalMm.toDouble() * focalMm / 1000.0 / fNumber / pixelMm
        return (STEP_BLUR_PX / pxPerDiopter).toFloat().coerceIn(STEP_RANGE.start, STEP_RANGE.endInclusive)
    }

    /** From far to near, without doubles where the range ends ([nearest]: LENS_INFO_MINIMUM_FOCUS_DISTANCE, 0 = fixed focus). */
    fun positions(chosen: Float, step: Float, nearest: Float): List<Float> {
        if (nearest <= 0f) return emptyList()
        return OFFSETS.map { (chosen + it * step).coerceIn(0f, nearest) }
            .fold(emptyList()) { kept, p -> if (kept.isEmpty() || abs(p - kept.last()) > step / 4) kept + p else kept }
    }

    /**
     * The whole series. [chosen]: lens position of the photo (null: unknown, or fixed focus). [photoNoiseReduction]: its mode.
     * The available modes are the camera's lists.
     */
    fun steps(
        chosen: Float?, step: Float, nearest: Float, autofocus: Boolean,
        photoNoiseReduction: Int, noiseReductions: List<Int>, edges: List<Int>,
    ): List<Step> = buildList {
        val focus = chosen?.takeIf { nearest > 0f }?.coerceIn(0f, nearest)
        if (focus != null) {
            for (p in positions(focus, step, nearest)) add(Step(Kind.FOCUS, "focus", p, photoNoiseReduction, EDGE_OFF))
        }
        // From the last, far-off position: it really has to search.
        if (autofocus && nearest > 0f) add(Step(Kind.AUTOFOCUS, "autofocus", null, photoNoiseReduction, EDGE_OFF))
        for ((mode, name) in NOISE_REDUCTIONS) {
            if (mode in noiseReductions || mode == photoNoiseReduction) add(Step(Kind.PROCESSING, "noise_reduction_$name", focus, mode, EDGE_OFF))
        }
        if (EDGE_FAST in edges) add(Step(Kind.PROCESSING, "edge_fast", focus, photoNoiseReduction, EDGE_FAST))
        add(Step(Kind.SHORT, "short_exposure", focus, photoNoiseReduction, EDGE_OFF))
    }

    /** Exposure of the [Kind.SHORT] picture relative to the photo's: too short for the hand to blur it. */
    const val SHORT_SHARE = 4

    /** Frames per step: the lens moves, and noise reduction that uses earlier frames has to forget them. */
    fun framesPerStep(frameNs: Long): Int = (SETTLE_NS / frameNs.coerceAtLeast(1L) + 1).toInt().coerceIn(2, 6)

    private const val SETTLE_NS = 210_000_000L

    /** Whether the lens is where it was sent. A camera that doesn't say ([actual] or [moving] null) counts as there. */
    fun arrived(wanted: Float?, actual: Float?, moving: Boolean?, step: Float): Boolean =
        moving != true && (wanted == null || actual == null || abs(actual - wanted) < step / 4)

    data class Crop(val x: Int, val y: Int, val width: Int, val height: Int)

    /** The middle of the picture, 5/16 of its width and height. */
    fun centerCrop(width: Int, height: Int): Crop {
        val w = width * 5 / 16 / 4 * 4
        val h = height * 5 / 16 / 4 * 4
        return Crop((width - w) / 4 * 2, (height - h) / 4 * 2, w, h)
    }

    /**
     * A second crop of the same size away from the middle, where [luma] has the most edges: the middle may
     * show a bare wall. Compares the means of 8 px blocks, so noise doesn't count.
     */
    fun detailCrop(luma: ByteArray, width: Int, height: Int): Crop {
        val center = centerCrop(width, height)
        val bw = width / BLOCK
        val bh = height / BLOCK
        val means = IntArray(bw * bh)
        for (y in 0 until bh * BLOCK step 2) for (x in 0 until bw * BLOCK step 2) {
            means[y / BLOCK * bw + x / BLOCK] += luma[y * width + x].toInt() and 0xFF
        }
        val perBlock = BLOCK * BLOCK / 4
        // Sums over the blocks above and to the left: any crop's edges in four lookups.
        val sums = IntArray((bw + 1) * (bh + 1))
        for (y in 0 until bh) for (x in 0 until bw) {
            val here = means[y * bw + x]
            val right = if (x + 1 < bw) abs(means[y * bw + x + 1] - here) else 0
            val down = if (y + 1 < bh) abs(means[(y + 1) * bw + x] - here) else 0
            val edge = if (maxOf(right, down) >= EDGE_LEVELS * perBlock) 1 else 0
            sums[(y + 1) * (bw + 1) + x + 1] = edge + sums[y * (bw + 1) + x + 1] + sums[(y + 1) * (bw + 1) + x] - sums[y * (bw + 1) + x]
        }
        val cw = center.width / BLOCK
        val ch = center.height / BLOCK
        var best = Crop(0, 0, center.width, center.height)
        var most = -1
        // Not right at the border: the hand moves on.
        val margin = minOf(bw - cw, bh - ch) / 8
        for (y in margin..bh - ch - margin step 4) for (x in margin..bw - cw - margin step 4) {
            if (abs(x * BLOCK - center.x) < center.width / 2 && abs(y * BLOCK - center.y) < center.height / 2) continue
            val edges = sums[(y + ch) * (bw + 1) + x + cw] - sums[y * (bw + 1) + x + cw] - sums[(y + ch) * (bw + 1) + x] + sums[y * (bw + 1) + x]
            if (edges > most) {
                most = edges
                best = Crop(x * BLOCK, y * BLOCK, center.width, center.height)
            }
        }
        return best
    }

    private const val BLOCK = 8
    private const val EDGE_LEVELS = 8

    // CameraMetadata.EDGE_MODE_* and NOISE_REDUCTION_MODE_*
    const val EDGE_OFF = 0
    const val EDGE_FAST = 1
    private val NOISE_REDUCTIONS = listOf(0 to "off", 3 to "minimal", 1 to "fast", 2 to "high_quality")
}

/**
 * The last value from the lens in use: white balance gains and matrix fit only the sensor they were
 * computed for. Until it has settled on a new lens there is none, up to [PATIENCE] frames. The first [STALE]
 * frames don't count: they can still carry the values and the verdict of the lens before.
 */
class LensValue<T : Any> {
    private var lens: String? = null
    private var frames = 0
    private var everSettled = false
    var value: T? = null
        private set

    fun update(lens: String?, settled: Boolean, read: () -> T?): T? {
        if (lens != this.lens) {
            this.lens = lens
            frames = 0
            everSettled = false
            value = null
        }
        frames++
        if (frames <= STALE) return null
        if (settled) everSettled = true
        // One that never settles: the newest, which is nearer to the truth than the one after a second.
        if (settled || (!everSettled && frames >= PATIENCE)) read()?.let { value = it }
        return value
    }

    companion object {
        const val PATIENCE = 30
        const val STALE = 5
    }
}
