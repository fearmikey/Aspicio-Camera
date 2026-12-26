package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image

/**
 * Streams a YUV_420_888 burst into a native accumulator one frame at a time, so
 * only a single camera buffer needs to be held. Night aligns each frame (shift, turn, rolling
 * shutter; NightAlign.cpp) to the sharpest of the first three; Long exposure to the first one
 * (median-threshold-bitmap translation, refined to sub-pixel as the median over up to three
 * textured patches). Not thread-safe: feed frames from one thread.
 *
 * Night ([longExposure] = false): 12-bit sum, brightened to a night-mode look (bright, with
 * contrast and true blacks) in linear light.
 * [zoom]: zoomed in, the same shake moves the picture further, and Night searches further for it.
 * Long exposure: linear-light average (what one continuous exposure records) with
 * light-trail recovery for clipped moving highlights. Both finish at 16 bits, sharpen once
 * and dither to 8 bits (see [finish]).
 */
class NightStacker(val width: Int, val height: Int, val longExposure: Boolean = false, zoom: Float = 1f) {

    private var ptr: Long = NativeVisionBridge.nativeNightCreate(width, height, longExposure, zoom)
    private val range = FrameRange(if (longExposure) "Long exposure" else "Night")

    val frameCount: Int
        get() = if (ptr != 0L) NativeVisionBridge.nativeNightFrameCount(ptr) else 0

    /** Night picks its own brightness: the user's exposure correction ([ev] stops) goes on top of it. */
    fun setExposureBias(ev: Double) {
        if (ptr != 0L) NativeVisionBridge.nativeNightSetBias(ptr, Math.pow(2.0, ev).toFloat())
    }

    /** Adds [image] to the stack and closes it. Returns false if the frame was rejected. */
    fun addFrame(image: Image): Boolean {
        image.use {
            if (ptr == 0L || it.format != ImageFormat.YUV_420_888) return false
            if (it.width != width || it.height != height) return false
            val y = it.planes[0]
            val u = it.planes[1]
            val v = it.planes[2]
            return NativeVisionBridge.nativeNightAddFrame(
                ptr, y.buffer, u.buffer, v.buffer, y.rowStride, u.rowStride, u.pixelStride,
                range.isFull(it)
            )
        }
    }

    /**
     * Produces the merged, upright image. [minGain] is exposure the sensor settings could not
     * reach, applied in linear light with a highlight roll-off. Night additionally brightens
     * dark scenes automatically, by at most [maxGain] (what the collected light supports, see
     * NightExposure.MAX_MERGED_SENSITIVITY); Long exposure keeps the metered brightness. Returns null
     * if no frame was accepted.
     */
    fun finish(rotationDegrees: Int, minGain: Float = 1f, maxGain: Float = Float.MAX_VALUE): Bitmap? {
        if (ptr == 0L || frameCount == 0) return null
        val swap = rotationDegrees % 180 != 0
        val out = Bitmap.createBitmap(
            if (swap) height else width,
            if (swap) width else height,
            Bitmap.Config.ARGB_8888
        )
        return if (NativeVisionBridge.nativeNightFinish(ptr, out, rotationDegrees, minGain, maxGain)) {
            out
        } else {
            out.recycle()
            null
        }
    }

    /**
     * Small copy of the merge so far (1/[PREVIEW_SCALE] size), turned by [rotationDegrees] and
     * brightened like the final photo, for the viewfinder. Null until the reference is picked.
     */
    fun preview(rotationDegrees: Int, minGain: Float = 1f, maxGain: Float = Float.MAX_VALUE): Bitmap? {
        if (ptr == 0L) return null
        val w = width / PREVIEW_SCALE
        val h = height / PREVIEW_SCALE
        val swap = rotationDegrees % 180 != 0
        val out = Bitmap.createBitmap(if (swap) h else w, if (swap) w else h, Bitmap.Config.ARGB_8888)
        if (NativeVisionBridge.nativeNightPreview(ptr, out, rotationDegrees, minGain, maxGain)) return out
        out.recycle()
        return null
    }

    /** What the merge did with each frame, its noise and tone map, one line each (debug test data). */
    fun report(): String = if (ptr != 0L) NativeVisionBridge.nativeNightReport(ptr) else ""

    fun release() {
        if (ptr != 0L) {
            NativeVisionBridge.nativeNightRelease(ptr)
            ptr = 0L
        }
    }

    private companion object {
        const val PREVIEW_SCALE = 4
    }
}
