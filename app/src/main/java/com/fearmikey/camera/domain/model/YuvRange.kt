package com.fearmikey.camera.domain.model

import kotlin.math.roundToInt

/**
 * Which 8-bit code values a YUV_420_888 camera frame uses. Android's cameras deliver JFIF: BT.601
 * with Y, Cb and Cr from 0 to 255, unless the frame's data space says otherwise. Decoding such a
 * frame as video (black at 16, white at 235) turns the shadows of a dark photo black.
 */
object YuvRange {
    // android.hardware.DataSpace: the range is in bits 27..29 (DataSpace.getRange, API 33).
    private const val RANGE_MASK = 7 shl 27
    private const val RANGE_LIMITED = 2 shl 27

    /** [dataSpace]: Image.getDataSpace(), null where Android doesn't report it (before 13). */
    fun isFull(dataSpace: Int?): Boolean = dataSpace == null || dataSpace and RANGE_MASK != RANGE_LIMITED

    /** The luma [histogram] (256 bins) of a limited-range frame, stretched to 0 (black)..255 (white). */
    fun expandLuma(histogram: IntArray): IntArray = IntArray(256).also { out ->
        histogram.forEachIndexed { code, count -> out[((code - 16) * 255.0 / 219.0).roundToInt().coerceIn(0, 255)] += count }
    }
}
