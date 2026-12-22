package com.fearmikey.camera.data.engine.stabilizer

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.util.Log
import com.fearmikey.camera.domain.stabilizer.FrameView
import com.fearmikey.camera.domain.stabilizer.LensView

/**
 * Turns capture results into [FrameView]s: timing, and pixels per radian of the lens in use. On a
 * logical camera (several lenses behind one zoom) Android 15+ reports the crop on the active lens's
 * own sensor; before that the main lens and the zoom ratio give nearly the same number.
 */
internal class FrameViewReader(private val manager: CameraManager, private val cameraId: String) {
    private class Lens(val focalMm: Float?, val sensorWidthMm: Float, val pixelWidth: Int, val active: Rect)

    private val lenses = HashMap<String, Lens?>()

    private fun lens(id: String): Lens? = lenses.getOrPut(id) {
        try {
            val c = manager.getCameraCharacteristics(id)
            Lens(
                c[CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS]?.firstOrNull(),
                c[CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE]!!.width,
                c[CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE]!!.width,
                c[CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE]!!,
            )
        } catch (e: Exception) {
            Log.w(TAG, "No lens data for camera $id: ${e.message}")
            null
        }
    }

    /** Null when the result lacks what the stabilizer needs. [long] x [short]: the video stream. */
    fun read(result: TotalCaptureResult, long: Int, short: Int): FrameView? {
        val start = result[CaptureResult.SENSOR_TIMESTAMP] ?: return null
        // This frame's own zoom: during a glide it differs from frame to frame, and from what was asked for.
        val zoom = result[CaptureResult.CONTROL_ZOOM_RATIO]
        val active = result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID]
        val view = onActiveLens(result, active, long, short) ?: zoom?.let { onMainLens(it, long, short) } ?: return null
        val optical = result[CaptureResult.LENS_OPTICAL_STABILIZATION_MODE]
        return FrameView(
            startNanos = start,
            exposureNanos = result[CaptureResult.SENSOR_EXPOSURE_TIME] ?: 0L,
            skewNanos = result[CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW] ?: 0L,
            focalPx = view.focalPx,
            firstRow = view.firstRow,
            rowSpan = view.rowSpan,
            zoom = zoom ?: 0f,
            lens = active,
            lensStill = optical != CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON,
        )
    }

    private fun onActiveLens(result: TotalCaptureResult, id: String?, long: Int, short: Int): LensView.Result? {
        if (id == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
        val crop = result[CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_SENSOR_CROP_REGION] ?: return null
        val lens = lens(id) ?: return null
        val focal = result[CaptureResult.LENS_FOCAL_LENGTH] ?: lens.focalMm ?: return null
        return LensView.of(
            focal, lens.sensorWidthMm, lens.pixelWidth, lens.active.height(),
            crop.width().toDouble(), crop.height().toDouble(), crop.top.toDouble(), long, short,
        )
    }

    private fun onMainLens(zoom: Float, long: Int, short: Int): LensView.Result? {
        val lens = lens(cameraId) ?: return null
        val w = lens.active.width() / zoom.toDouble()
        val h = lens.active.height() / zoom.toDouble()
        return LensView.of(
            lens.focalMm ?: return null, lens.sensorWidthMm, lens.pixelWidth, lens.active.height(),
            w, h, (lens.active.height() - h) / 2, long, short,
        )
    }

    private companion object { const val TAG = "SmoothPan" }
}
