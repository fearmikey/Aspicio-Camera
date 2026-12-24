package com.fearmikey.camera.domain.model

import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Underwater color restoration. Water swallows red light first, then green, so everything
 * underwater turns blue-green, more so the deeper the subject is. This undoes a typical
 * amount of it in two ways:
 *
 * - In the camera ([cameraWhiteBalance]): when the camera lets the app set its color pipeline
 *   (MANUAL_POST_PROCESSING, calibration data, AWB off), the white balance is set for
 *   daylight filtered by [WATER_TRANSMISSION] instead of the camera's AWB, which can't reach
 *   that far into blue. The camera then applies it to the viewfinder, photos and video alike.
 * - In the app, for photos from cameras without that ([restore]): the photo is corrected after
 *   it is saved, adaptively: red is rebuilt from green where red is weak (red channel
 *   compensation, Ancuti et al. 2018) and a gray-world white balance follows, both bounded.
 *   [previewMatrix] is a fixed approximation of that for the viewfinder.
 *
 * Pure Kotlin (no Android types), unit-tested in UnderwaterColorTest.
 */
object UnderwaterColor {

    /**
     * Share of daylight's red, green and blue (linear sRGB) that reaches the subject and comes
     * back: clear blue-green water a few meters down. Red goes first (about half), green a
     * little, blue stays.
     */
    val WATER_TRANSMISSION = doubleArrayOf(0.45, 0.85, 1.0)

    /** The light's approximate color temperature, for picking between the two sensor calibrations. */
    const val WATER_KELVIN = 6500.0

    /** Highest gain the camera path may ask for on one channel (more is mostly noise). */
    const val MAX_GAIN = 8.0

    /** Gray-world gains of the software path stay within these (a scene that isn't blue stays near). */
    const val MIN_SOFT_GAIN = 0.6
    const val MAX_SOFT_GAIN = 3.0

    /**
     * The saved photo has to be corrected in the app ([restore]): Underwater is on and the camera
     * can't do it itself ([inCamera], CaptureEngine.underwaterInCamera).
     */
    fun correctsSavedPhoto(underwater: Boolean, inCamera: Boolean): Boolean = underwater && !inCamera

    /**
     * Whether a Portrait photo carries its depth and the photo without blur ([editableBlur]: the
     * setting). Not when it is corrected after saving: that only works on a photo without further
     * images (JpegSplice.hasExtraImages), and right colors matter more under water.
     */
    fun savesPortraitDepth(editableBlur: Boolean, underwater: Boolean, inCamera: Boolean): Boolean =
        editableBlur && !correctsSavedPhoto(underwater, inCamera)

    /** XYZ white point (Y = 1) of daylight (D65) seen through [WATER_TRANSMISSION]. */
    fun waterWhiteXyz(transmission: DoubleArray = WATER_TRANSMISSION): DoubleArray {
        val xyz = KelvinWhiteBalance.mulVec(SRGB_TO_XYZ_D65, transmission)
        return DoubleArray(3) { xyz[it] / xyz[1] }
    }

    /**
     * Camera2 gains (R, G, B; G = 1, all clamped to 1..[MAX_GAIN]) and color transform that turn
     * the water-filtered daylight neutral, from the sensor's calibration; null when the
     * calibration is unusable. Gains under 1 are lifted so the smallest is 1 (Camera2 gains
     * amplify), which only scales the picture's brightness; AE makes up for it.
     */
    fun cameraWhiteBalance(
        cal1: KelvinWhiteBalance.Calibration,
        cal2: KelvinWhiteBalance.Calibration?,
        transmission: DoubleArray = WATER_TRANSMISSION,
    ): KelvinWhiteBalance.Result? {
        val solved = KelvinWhiteBalance.solveForWhite(waterWhiteXyz(transmission), WATER_KELVIN, cal1, cal2) ?: return null
        val min = solved.gains.minOrNull() ?: return null
        if (min <= 0.0) return null
        val gains = DoubleArray(3) { (solved.gains[it] / minOf(1.0, min)).coerceIn(1.0, MAX_GAIN) }
        return KelvinWhiteBalance.Result(gains, solved.transform)
    }

    /** The parameters [restore] used for a photo (also logged). */
    data class Adjustment(val redFromGreen: Double, val gains: DoubleArray) {
        override fun equals(other: Any?) = other is Adjustment && redFromGreen == other.redFromGreen && gains.contentEquals(other.gains)
        override fun hashCode() = 31 * redFromGreen.hashCode() + gains.contentHashCode()
    }

    /**
     * Measures [argb] (ARGB_8888 pixels, sRGB) for [restore]: red compensation strength and
     * gray-world gains in linear light, from about [samples] pixels.
     */
    fun measure(argb: IntArray, samples: Int = 65536): Adjustment {
        if (argb.isEmpty()) return Adjustment(0.0, doubleArrayOf(1.0, 1.0, 1.0))
        val step = maxOf(1, argb.size / samples)
        var r = 0.0; var g = 0.0; var b = 0.0; var n = 0
        var i = 0
        while (i < argb.size) {
            val p = argb[i]
            r += LINEAR[p shr 16 and 0xFF]; g += LINEAR[p shr 8 and 0xFF]; b += LINEAR[p and 0xFF]
            n++
            i += step
        }
        r /= n; g /= n; b /= n
        // Red compensation only where green is ahead of red (a blue-green cast); alpha 1 as in the paper.
        val alpha = if (g > r) 1.0 else 0.0
        // Red after compensation, on average: R + alpha (G - R)(1 - R) G per pixel, approximated with the means.
        val rc = r + alpha * (g - r) * (1 - r) * g
        val gray = (rc + g + b) / 3.0
        fun gain(c: Double) = if (c <= 1e-6) MAX_SOFT_GAIN else (gray / c).coerceIn(MIN_SOFT_GAIN, MAX_SOFT_GAIN)
        return Adjustment(alpha, doubleArrayOf(gain(rc), gain(g), gain(b)))
    }

    /**
     * Restores [argb] in place (ARGB_8888 pixels, sRGB; alpha kept) with [adjustment] (from
     * [measure] of the same picture): red compensation, then the gains, in linear light.
     */
    fun restore(argb: IntArray, adjustment: Adjustment = measure(argb)) {
        val a = adjustment.redFromGreen
        val gr = adjustment.gains[0]; val gg = adjustment.gains[1]; val gb = adjustment.gains[2]
        for (i in argb.indices) {
            val p = argb[i]
            val r = LINEAR[p shr 16 and 0xFF]
            val g = LINEAR[p shr 8 and 0xFF]
            val b = LINEAR[p and 0xFF]
            val rc = r + a * (g - r).coerceAtLeast(0.0) * (1 - r) * g
            argb[i] = (p and -0x1000000) or (encode(rc * gr) shl 16) or (encode(g * gg) shl 8) or encode(b * gb)
        }
    }

    /**
     * A fixed 4 x 5 color matrix (android.graphics.ColorMatrix layout, sRGB values 0..255) that
     * approximates the correction for the viewfinder when the camera can't do it: the inverse
     * of [WATER_TRANSMISSION] (green = 1) as gamma-encoded gains, with part of green added to
     * red, as [restore] rebuilds red. Only a preview: the saved photo is corrected by [restore].
     */
    fun previewMatrix(transmission: DoubleArray = WATER_TRANSMISSION): FloatArray {
        val g = DoubleArray(3) { (transmission[1] / transmission[it]).pow(1 / 2.2) }
        val redFromGreen = PREVIEW_RED_FROM_GREEN
        return floatArrayOf(
            g[0].toFloat() * (1 - redFromGreen), g[0].toFloat() * redFromGreen, 0f, 0f, 0f,
            0f, g[1].toFloat(), 0f, 0f, 0f,
            0f, 0f, g[2].toFloat(), 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )
    }

    /** Camera2 COLOR_CORRECTION_TRANSFORM rationals for [m] (row-major 3x3). */
    fun toRationals(m: DoubleArray): IntArray = KelvinWhiteBalance.toRationals(m)

    private const val PREVIEW_RED_FROM_GREEN = 0.25f

    private val SRGB_TO_XYZ_D65 = doubleArrayOf(
        0.4124564, 0.3575761, 0.1804375,
        0.2126729, 0.7151522, 0.0721750,
        0.0193339, 0.1191920, 0.9503041,
    )

    /** sRGB 8-bit -> linear 0..1. */
    private val LINEAR = DoubleArray(256) { i ->
        val c = i / 255.0
        if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    /** Linear 0..1 (4096 steps) -> sRGB 8-bit. */
    private val ENCODE = IntArray(4097) { i ->
        val l = i / 4096.0
        val c = if (l <= 0.0031308) l * 12.92 else 1.055 * l.pow(1 / 2.4) - 0.055
        (c * 255.0).roundToInt().coerceIn(0, 255)
    }

    private fun encode(linear: Double): Int = ENCODE[(linear * 4096.0).roundToInt().coerceIn(0, 4096)]
}
