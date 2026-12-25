package com.fearmikey.camera.domain.model

import kotlin.math.max

/**
 * How much of a camera JPEG the 12 MP photo decodes (GpuImageProcessor), unit-tested in
 * PixelBinningTest. The decoder can average 2 x 2 (or 4 x 4) pixels while it reads, which is what
 * the graphics chip does with the full frame, for a quarter of the memory.
 */
object PixelBinning {
    /** The photo's size: larger frames are reduced to it. */
    const val TARGET_PIXELS = 12_500_000L

    /** Never decode to less than this: a larger, unprocessed photo is better than a smaller one. */
    private const val MIN_PIXELS = 8_000_000L

    /** Decoder steps (BitmapFactory's inSampleSize: 1, 2, 4) to get a frame to at most [maxPixels]. */
    fun sampleSize(width: Int, height: Int, maxPixels: Long): Int {
        var sample = 1
        while (pixels(width, height, sample) > maxPixels) sample = nextSample(width, height, sample) ?: return sample
        return sample
    }

    /** The next smaller decode after memory ran out at [sample], or null when it would be too small. */
    fun nextSample(width: Int, height: Int, sample: Int): Int? =
        (sample * 2).takeIf { pixels(width, height, it) >= MIN_PIXELS }

    /** Whether the graphics chip can hold the frame as one texture; else the CPU reduces it. */
    fun fitsTexture(width: Int, height: Int, maxTextureSide: Int): Boolean = max(width, height) <= maxTextureSide

    private fun pixels(width: Int, height: Int, sample: Int): Long = (width / sample).toLong() * (height / sample)
}
