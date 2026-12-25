package com.fearmikey.camera.data.engine.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.Image
import android.util.Log
import com.fearmikey.camera.domain.model.ExtendedZoom
import com.fearmikey.camera.domain.model.FrameGeometry
import com.fearmikey.camera.domain.model.ZoomBurstPlan

/**
 * Zoom Enhance's burst: streams the YUV_420_888 frames of a burst taken far past a lens into
 * the native multi-frame super-resolution merge (ZoomBurst.cpp), one frame at a time, so only
 * one camera buffer is held. Each frame is reduced to the merge grid as it arrives.
 * Not thread-safe: feed frames and [finish] from one thread at a time.
 *
 * @param plan the burst (grid and crop, sensor orientation).
 * @param rotationDegrees clockwise turn that makes the frames upright.
 * @param aspect the viewfinder's shape (long/short) the pictures are center-cropped to; null = none.
 */
class ZoomBurstMerger(
    val plan: ZoomBurstPlan,
    val rotationDegrees: Int,
    val aspect: Float?,
) {
    private var ptr: Long = NativeVisionBridge.nativeZoomBurstCreate(plan.gridWidth, plan.gridHeight, plan.crop)

    private val range = FrameRange("Zoom burst")

    val isValid: Boolean get() = ptr != 0L

    /** Adds [image] to the merge and closes it. False when it was not usable. */
    fun addFrame(image: Image): Boolean {
        image.use {
            if (ptr == 0L || it.format != ImageFormat.YUV_420_888) return false
            val y = it.planes[0]
            val u = it.planes[1]
            val v = it.planes[2]
            return NativeVisionBridge.nativeZoomBurstAddFrame(
                ptr, y.buffer, u.buffer, v.buffer, it.width, it.height, y.rowStride, u.rowStride, u.pixelStride,
                range.isFull(it)
            )
        }
    }

    /**
     * The merged burst, upright and cropped to the viewfinder, at the merge's own size: what Zoom
     * Enhance upscales, in the brightness and color of [photo] ([uprightPhoto]). Null when no frame arrived or memory ran out. Releases the merge.
     */
    fun finish(photo: Bitmap): Result? {
        if (ptr == 0L) return null
        val swap = rotationDegrees % 180 != 0
        var grid: Bitmap? = null
        try {
            grid = Bitmap.createBitmap(
                if (swap) plan.gridHeight else plan.gridWidth, if (swap) plan.gridWidth else plan.gridHeight, Bitmap.Config.ARGB_8888,
            )
            val counts = IntArray(4)
            if (!NativeVisionBridge.nativeZoomBurstFinish(ptr, rotationDegrees, photo, grid, counts)) {
                grid.recycle()
                return null
            }
            return Result(cropToView(grid), received = counts[0], merged = counts[1], matchedPercent = counts[2], blownPercent = counts[3])
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "No memory for the merged burst", e)
            grid?.recycle()
            return null
        } finally {
            release()
        }
    }

    /**
     * The burst's full-size photo ([jpeg], in the sensor's orientation) made upright and framed
     * like the merge: cropped to the viewfinder and, past the camera's maximum zoom, to the
     * merge's own crop, scaled back to full size (as any other extended-zoom photo). Null when
     * it can't be decoded.
     */
    fun uprightPhoto(jpeg: ByteArray): Bitmap? = try {
        decodeUpright(jpeg)
    } catch (e: OutOfMemoryError) {
        Log.e(TAG, "No memory for the burst's photo", e)
        null
    }

    private fun decodeUpright(jpeg: ByteArray): Bitmap? {
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.let { ImageTags.normalizeDecoded(it) } ?: return null
        val view = aspect?.let { FrameGeometry.centerCrop(decoded.width, decoded.height, it) }
            ?: FrameGeometry.Box(0, 0, decoded.width, decoded.height)
        val box = ExtendedZoom.cropBox(view, plan.crop)
        val matrix = Matrix().apply {
            if (box.width != view.width) postScale(view.width.toFloat() / box.width, view.height.toFloat() / box.height)
            postRotate(rotationDegrees.toFloat())
        }
        return Bitmap.createBitmap(decoded, box.left, box.top, box.width, box.height, matrix, true).also {
            if (it !== decoded) decoded.recycle()
        }
    }

    /** Center crop to the viewfinder's shape (the stream was picked with it, so this is small). */
    private fun cropToView(bitmap: Bitmap): Bitmap {
        val shape = aspect ?: return bitmap
        val box = FrameGeometry.centerCrop(bitmap.width, bitmap.height, shape)
        if (box.width == bitmap.width && box.height == bitmap.height) return bitmap
        return Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    fun release() {
        if (ptr != 0L) {
            NativeVisionBridge.nativeZoomBurstRelease(ptr)
            ptr = 0L
        }
    }

    class Result(val grid: Bitmap, val received: Int, val merged: Int, val matchedPercent: Int, val blownPercent: Int)

    private companion object {
        const val TAG = "ZoomBurstMerger"
    }
}
